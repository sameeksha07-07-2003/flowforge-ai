package com.flowforgeai.workflow;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class PublicHttpActivity implements HttpActivity {
    private static final int OUTPUT_LIMIT = 8_192;
    private final Set<String> hosts;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    PublicHttpActivity(@Value("${flowforge.workflow.allowed-http-hosts:jsonplaceholder.typicode.com}") String allowedHosts) {
        hosts = Arrays.stream(allowedHosts.split(",")).map(String::strip).filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    boolean approved(URI url) {
        String host = url.getHost();
        return host != null && "https".equalsIgnoreCase(url.getScheme()) && hosts.contains(host.toLowerCase(Locale.ROOT))
                && url.getRawUserInfo() == null && (url.getPort() == -1 || url.getPort() == 443);
    }

    @Override
    public Result execute(WorkflowDefinition.ApiCall call, String bearer) {
        URI url = URI.create(call.url());
        String host = url.getHost();
        if (!approved(url)) {
            return new Result(null, null, "This URL requires HTTPS and a host configured for workflow execution.", false);
        }
        try {
            if (Arrays.stream(InetAddress.getAllByName(host)).anyMatch(PublicHttpActivity::restricted)) {
                return new Result(null, null, "The configured host resolved to a restricted network address.", false);
            }
        } catch (UnknownHostException unavailable) {
            return new Result(null, null, "The API host could not be resolved.", true);
        }

        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.5")
                .method(call.method(), HttpRequest.BodyPublishers.noBody());
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        var pending = client.sendAsync(request.build(), ignored -> new Preview());
        try {
            var response = pending.get(12, TimeUnit.SECONDS);
            int status = response.statusCode();
            return new Result(status, response.body(), status >= 200 && status < 300 ? null : "API returned HTTP " + status + ".",
                    status == 408 || status == 429 || status >= 500);
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            return new Result(null, null, "The API call timed out.", true);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return new Result(null, null, "The API call was interrupted.", false);
        } catch (ExecutionException unavailable) {
            return new Result(null, null, "Could not reach the API.", true);
        }
    }

    private static boolean restricted(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return true;
        byte[] bytes = address.getAddress();
        if (bytes.length == 16) return (bytes[0] & 0xfe) == 0xfc;
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 0 || first >= 224 || first == 100 && second >= 64 && second <= 127
                || first == 198 && (second == 18 || second == 19);
    }

    private static final class Preview implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> output = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<String> getBody() { return output; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                int count = Math.min(buffer.remaining(), OUTPUT_LIMIT - bytes.size());
                byte[] chunk = new byte[count];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
                if (buffer.hasRemaining()) {
                    output.complete(text() + "\n[Preview truncated]");
                    subscription.cancel();
                    return;
                }
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable failure) { output.completeExceptionally(failure); }
        @Override public void onComplete() { output.complete(text()); }
        private String text() { return bytes.toString(StandardCharsets.UTF_8).replace("\0", "\ufffd"); }
    }
}
