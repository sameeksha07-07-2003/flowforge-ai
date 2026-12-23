package com.flowforgeai.workflow;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.flowforgeai.auth.RequestLimits;
import com.flowforgeai.mail.GmailMailSender;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WorkflowActivityProvidersTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_OLLAMA", matches = "true")
    void localModelBuildsSimpleAndBranchedDrafts() throws Exception {
        var json = new JsonMapper();
        var builder = RestClient.builder();
        var providers = new WorkflowActivityProviders(builder, new CloudflareWorkflowAi(builder, json, "", "", ""),
                "ollama", "", "", "qwen2.5:1.5b", "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var generator = new WorkflowDraftGenerator(providers, json, factory.getValidator());
            var simple = generator.generate("Fetch https://jsonplaceholder.typicode.com/posts/1 and summarize its title and body in two short sentences.").definition();
            assertThat(simple.nodes()).extracting(WorkflowDefinition.Node::type).containsExactly("API_CALL", "AI_SUMMARY");
            assertThat(simple.edges()).containsExactly(new WorkflowDefinition.Edge(simple.nodes().get(0).id(),
                    simple.nodes().get(1).id(), WorkflowDefinition.Outcome.SUCCESS));
            assertThat(simple.activationIssues()).isEmpty();

            var draft = generator.generate("""
                    Create a manual workflow named AI Decision Testing.

                    1. Fetch a post using GET from https://jsonplaceholder.typicode.com/posts/1.

                    2. Use AI Extract to extract the post ID into a field named post_id with Number data type.

                    3. Use AI Classify on the extracted output with two categories:
                       - first: Post ID is 1.
                       - other: Post ID is any number other than 1.

                    4. Add a Condition using the AI Classify output. Compare the /label field with "first" using the Equals operator and Text data type.

                    5. If True, fetch https://jsonplaceholder.typicode.com/posts/2 using GET.

                    6. If False, fetch https://jsonplaceholder.typicode.com/posts/3 using GET.

                    Connect the first four activities through their Success paths. Connect the last two API calls through the Condition's True and False paths respectively.
                    """.strip()).definition();
            var nodes = draft.nodes();
            assertThat(draft.activationIssues()).isEmpty();
            assertThat(nodes).extracting(WorkflowDefinition.Node::type)
                    .containsExactly("API_CALL", "AI_EXTRACT", "AI_CLASSIFY", "CONDITION", "API_CALL", "API_CALL");
            assertThat(nodes.get(1).config().extractionFields()).singleElement().satisfies(field -> {
                assertThat(field.name()).isEqualTo("post_id");
                assertThat(field.valueType()).isEqualTo("NUMBER");
            });
            assertThat(nodes.get(3).config().rule().path()).isEqualTo("/label");
            assertThat(nodes.get(3).config().rule().value()).isEqualTo("first");
            assertThat(nodes.get(4).config().url()).endsWith("/posts/2");
            assertThat(nodes.get(5).config().url()).endsWith("/posts/3");
            assertThat(draft.edges()).containsExactlyInAnyOrder(
                    new WorkflowDefinition.Edge(nodes.get(0).id(), nodes.get(1).id(), WorkflowDefinition.Outcome.SUCCESS),
                    new WorkflowDefinition.Edge(nodes.get(1).id(), nodes.get(2).id(), WorkflowDefinition.Outcome.SUCCESS),
                    new WorkflowDefinition.Edge(nodes.get(2).id(), nodes.get(3).id(), WorkflowDefinition.Outcome.SUCCESS),
                    new WorkflowDefinition.Edge(nodes.get(3).id(), nodes.get(4).id(), WorkflowDefinition.Outcome.TRUE),
                    new WorkflowDefinition.Edge(nodes.get(3).id(), nodes.get(5).id(), WorkflowDefinition.Outcome.FALSE));
        }
    }

    @Test
    void structuredActivitiesUseEachProviderSchemaAndCredentialContract() {
        var json = new JsonMapper();
        var schema = json.readTree("""
                {"type":"object","additionalProperties":false,"required":["label"],
                 "properties":{"label":{"type":"string","enum":["urgent","routine"]}}}
                """);
        String output = "{\"label\":\"urgent\"}";
        for (String provider : List.of("openai", "ollama", "cloudflare")) {
            var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
                var payload = json.readTree(body);
                String response;
                switch (provider) {
                    case "openai" -> {
                        assertThat(request.getURI()).isEqualTo(URI.create("https://api.openai.com/v1/responses"));
                        assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer test-openai");
                        var format = payload.path("text").path("format");
                        assertThat(format.path("name").asText()).isEqualTo("workflow_activity");
                        assertThat(format.path("schema")).isEqualTo(schema);
                        assertThat(format.path("strict").asBoolean()).isTrue();
                        assertThat(payload.path("store").asBoolean(true)).isFalse();
                        response = json.writeValueAsString(Map.of("status", "completed", "output", List.of(Map.of("type", "message",
                                "content", List.of(Map.of("type", "output_text", "text", output))))));
                    }
                    case "ollama" -> {
                        assertThat(request.getURI()).isEqualTo(URI.create("http://127.0.0.1:11434/api/chat"));
                        assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
                        assertThat(payload.path("format")).isEqualTo(schema);
                        assertThat(payload.path("options").path("temperature").asInt()).isZero();
                        assertThat(payload.path("messages").get(1).path("content").asText()).isEqualTo("Account blocked");
                        response = json.writeValueAsString(Map.of("done", true, "message", Map.of("content", output)));
                    }
                    default -> {
                        assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer test-cloudflare");
                        assertThat(payload.path("response_format").path("json_schema")).isEqualTo(schema);
                        assertThat(payload.path("max_tokens").asInt()).isEqualTo(800);
                        response = "{\"success\":true,\"result\":{\"response\":" + output + "}}";
                    }
                }
                var result = new MockClientHttpResponse(response.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return result;
            });
            var cloudflare = new CloudflareWorkflowAi(builder, json, "0123456789abcdef0123456789abcdef", "test-cloudflare",
                    "@cf/meta/llama-3.3-70b-instruct-fp8-fast");
            var providers = new WorkflowActivityProviders(builder, cloudflare, provider, "test-openai", "test-model", "qwen2.5:1.5b",
                    "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));
            var result = providers.generateStructured("Account blocked", "Classify the input.", schema, 800);
            assertThat(result.succeeded()).as(provider).isTrue();
            assertThat(result.output()).isEqualTo(output);
        }
    }

    @Test
    void refusedOrIncompleteOpenAiOutputAndDuplicateCloudflareFieldsAreRejected() {
        var json = new JsonMapper();
        var schema = json.readTree("{\"type\":\"object\"}");
        for (String response : List.of(
                "{\"status\":\"incomplete\",\"output\":[]}",
                "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"Cannot answer\"}]}]}",
                "{\"success\":true,\"result\":{\"response\":{\"label\":\"urgent\",\"label\":\"routine\"}}}")) {
            var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
                var result = new MockClientHttpResponse(response.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return result;
            });
            String provider = response.startsWith("{\"success\"") ? "cloudflare" : "openai";
            var cloudflare = new CloudflareWorkflowAi(builder, json, "0123456789abcdef0123456789abcdef", "test-cloudflare",
                    "@cf/meta/llama-3.3-70b-instruct-fp8-fast");
            var providers = new WorkflowActivityProviders(builder, cloudflare, provider, "test-openai", "test-model", "qwen2.5:1.5b",
                    "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));
            var result = providers.generateStructured("Source", "Classify", schema, 800);
            assertThat(result.succeeded()).isFalse();
            assertThat(result.output()).isNull();
        }
    }

    @Test
    void ollamaGeneratesStructuredDraftsWithoutOpenAiCredentials() {
        var json = new JsonMapper();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(request.getURI()).isEqualTo(URI.create("http://127.0.0.1:11434/api/chat"));
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
            var payload = json.readTree(body);
            assertThat(payload.path("format").path("type").asText()).isEqualTo("object");
            assertThat(payload.path("messages").get(5).path("content").asText()).isEqualTo("Build a draft");
            assertThat(payload.path("messages").get(4).path("content").asText()).contains("TRUE", "FALSE", "dependencies");
            var response = new MockClientHttpResponse("{\"done\":true,\"message\":{\"content\":\"{}\"}}"
                    .getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });
        var providers = new WorkflowActivityProviders(builder, new CloudflareWorkflowAi(builder, json, "", "", ""),
                "ollama", "test-openai-key", "cloud-model", "qwen2.5:1.5b",
                "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));
        var result = providers.generateDraft("Build a draft", "Return a JSON object", json.readTree("{}"),
                json.readTree("{\"type\":\"object\"}"));
        assertThat(result.succeeded()).isTrue();
        assertThat(result.output()).isEqualTo("{}");
    }
    @Test
    void ollamaUsesLocalModelWithoutSendingOpenAiCredentials() {
        var json = new JsonMapper();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(request.getURI()).isEqualTo(URI.create("http://127.0.0.1:11434/v1/responses"));
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
            var payload = json.readTree(body);
            assertThat(payload.path("model").asText()).isEqualTo("qwen2.5:1.5b");
            assertThat(payload.path("input").asText()).isEqualTo("Three orders today.");
            assertThat(payload.path("instructions").asText()).contains("Use one sentence.");
            assertThat(payload.path("store").asBoolean(true)).isFalse();
            var response = new MockClientHttpResponse("""
                    {"status":"completed","output":[{"type":"message","content":[
                        {"type":"output_text","text":"Three orders were placed today."}]}]}
                    """.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });
        var providers = new WorkflowActivityProviders(builder, new CloudflareWorkflowAi(builder, json, "", "", ""),
                "ollama", "test-openai-key", "cloud-model", "qwen2.5:1.5b",
                "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));

        var result = providers.summarize("Three orders today.", "Use one sentence.");

        assertThat(result.succeeded()).isTrue();
        assertThat(result.output()).isEqualTo("Three orders were placed today.");
    }

    @Test
    void cloudflareCanSummarizeAndReturnADraftUsingItsOwnCredentials() {
        String account = "0123456789abcdef0123456789abcdef";
        String model = "@cf/meta/llama-3.3-70b-instruct-fp8-fast";
        var json = new JsonMapper();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(request.getURI()).isEqualTo(URI.create("https://api.cloudflare.com/client/v4/accounts/" + account + "/ai/run/" + model));
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer test-workers-ai-token");
            var payload = json.readTree(body);
            String message = payload.path("messages").get(1).path("content").asText();
            String responseBody;
            if ("Build a draft".equals(message)) {
                assertThat(payload.path("response_format").path("json_schema").path("type").asText()).isEqualTo("object");
                responseBody = "{\"success\":true,\"result\":{\"response\":{\"name\":\"Summary demo\"}}}";
            } else {
                assertThat(message).isEqualTo("Three orders today.");
                assertThat(payload.has("response_format")).isFalse();
                assertThat(payload.path("messages").get(0).path("content").asText()).contains("Use one sentence.");
                responseBody = "{\"success\":true,\"result\":{\"response\":\"Three orders arrived.\"}}";
            }
            var response = new MockClientHttpResponse(responseBody.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });
        var cloudflare = new CloudflareWorkflowAi(builder, json, account, "test-workers-ai-token", model);
        var providers = new WorkflowActivityProviders(builder, cloudflare, "cloudflare", "unused-openai-key",
                "cloud-model", "local-model", "http://127.0.0.1:11434", "", "", "", mock(GmailMailSender.class), "resend", mock(RequestLimits.class));

        assertThat(providers.summarize("Three orders today.", "Use one sentence.").output()).isEqualTo("Three orders arrived.");
        var draft = providers.generateDraft("Build a draft", "Return JSON", json.readTree("{}"), json.readTree("{\"type\":\"object\"}"));
        assertThat(draft.succeeded()).isTrue();
        assertThat(json.readTree(draft.output()).path("name").asText()).isEqualTo("Summary demo");
    }

    @Test
    void serverGmailWorksForEveryAccountAndPreservesSavedResendConnections() {
        var json = new JsonMapper();
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var gmail = mock(GmailMailSender.class);
        var limits = mock(RequestLimits.class);
        when(gmail.configured()).thenReturn(true);
        when(gmail.send("recipient@yahoo.com", "Summary", "Hello"))
                .thenReturn(new GmailMailSender.Delivery(200, "gmail-receipt", null));
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(request.getURI()).isEqualTo(URI.create("https://api.resend.com/emails"));
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer saved-test-key");
            var response = new MockClientHttpResponse("{\"id\":\"resend-receipt\"}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });
        var providers = new WorkflowActivityProviders(builder, new CloudflareWorkflowAi(builder, json, "", "", ""),
                "openai", "", "", "local", "http://127.0.0.1:11434", "", "", "", gmail, "gmail", limits);
        var graph = json.readValue("""
                {"nodes":[{"id":"a44dd45f-9d90-4669-856d-f6c12fd575ec","type":"SEND_EMAIL","x":0,"y":0,
                "config":{"name":"Send","recipient":"recipient@yahoo.com","subject":"Summary","message":"Hello"}}],"edges":[]}
                """, WorkflowDefinition.class);

        assertThat(providers.configurationIssues(graph)).isEmpty();
        assertThat(providers.send(other, "recipient@yahoo.com", "Summary", "Hello", "other/step").succeeded()).isTrue();
        var sent = providers.send(owner, "recipient@yahoo.com", "Summary", "Hello", "run/step");
        assertThat(sent.succeeded()).isTrue();
        assertThat(sent.output()).contains("Accepted by Gmail", "gmail-receipt");
        verify(gmail, times(2)).send("recipient@yahoo.com", "Summary", "Hello");
        verify(limits).reserveWorkflowEmail(owner, "recipient@yahoo.com");
        verify(limits).reserveWorkflowEmail(other, "recipient@yahoo.com");
        doThrow(new RequestLimits.EmailLimitExceeded("Your daily FlowForge email limit has been reached."))
                .when(limits).reserveWorkflowEmail(owner, "recipient@yahoo.com");
        var limited = providers.send(owner, "recipient@yahoo.com", "Summary", "Hello", "next/step");
        assertThat(limited.succeeded()).isFalse();
        assertThat(limited.statusCode()).isEqualTo(429);
        verify(gmail, times(2)).send(anyString(), anyString(), anyString());

        var connection = new WorkflowConnections.Connection(UUID.randomUUID(), "Saved", WorkflowConnections.Kind.RESEND, "sender@example.com");
        var resend = providers.send("recipient@yahoo.com", "Summary", "Hello", "run/step",
                new WorkflowConnections.Access(connection, "saved-test-key"));
        assertThat(resend.succeeded()).isTrue();
        assertThat(resend.output()).contains("Accepted by Resend", "resend-receipt");
    }
}
