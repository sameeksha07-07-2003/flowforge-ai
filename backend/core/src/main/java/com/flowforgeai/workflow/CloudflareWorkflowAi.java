package com.flowforgeai.workflow;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.flowforgeai.workflow.HttpActivity.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

@Component
class CloudflareWorkflowAi {
    private final RestClient client;
    private final String accountId;
    private final String token;
    private final String model;

    CloudflareWorkflowAi(RestClient.Builder builder,
                         @Value("${flowforge.workflow.cloudflare-account-id:}") String accountId,
                         @Value("${flowforge.workflow.cloudflare-token:}") String token,
                         @Value("${flowforge.workflow.cloudflare-model:@cf/meta/llama-3.3-70b-instruct-fp8-fast}") String model) {
        this.accountId = accountId.strip();
        this.token = token.strip();
        this.model = model.strip();
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(45));
        client = builder.clone().baseUrl("https://api.cloudflare.com").requestFactory(factory).build();
    }

    String configurationIssue() {
        if (!accountId.matches("[A-Fa-f0-9]{32}") || token.isBlank()) {
            return "Set the Cloudflare account ID and Workers AI token in the server environment.";
        }
        return model.matches("@[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")
                ? null : "Set FLOWFORGE_CLOUDFLARE_AI_MODEL to a Workers AI model name.";
    }

    Result generate(String input, String instructions, JsonNode schema) {
        var payload = new HashMap<String, Object>();
        payload.put("messages", List.of(Map.of("role", "system", "content", instructions), Map.of("role", "user", "content", input)));
        payload.put("max_tokens", schema == null ? 800 : 2400);
        payload.put("stream", false);
        if (schema != null) {
            payload.put("temperature", 0);
            payload.put("response_format", Map.of("type", "json_schema", "json_schema", schema));
        }
        try {
            var response = client.post().uri("/client/v4/accounts/{account}/ai/run/" + model, accountId)
                    .headers(headers -> headers.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON)
                    .body(payload).retrieve().toEntity(JsonNode.class);
            var document = response.getBody();
            if (document == null || !document.path("success").asBoolean()) {
                return new Result(null, null, "Cloudflare Workers AI could not complete the request.", false);
            }
            var content = document.path("result").path("response");
            String output = schema != null && content.isObject() ? content.toString() : content.asText().strip();
            if (output.isEmpty()) return new Result(null, null, "Cloudflare Workers AI returned no content.", false);
            return new Result(response.getStatusCode().value(), output.replace("\0", "\ufffd"), null, false);
        } catch (RestClientResponseException rejected) {
            int status = rejected.getStatusCode().value();
            return new Result(status, null, "Cloudflare Workers AI rejected the request (HTTP " + status + ").", false);
        } catch (RestClientException unavailable) {
            return new Result(null, null, "Could not complete the Cloudflare Workers AI request.", false);
        }
    }
}
