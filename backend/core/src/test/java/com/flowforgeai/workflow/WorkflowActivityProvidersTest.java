package com.flowforgeai.workflow;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowActivityProvidersTest {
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
                    "http://127.0.0.1:11434", "", "", "");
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
                    "http://127.0.0.1:11434", "", "", "");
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
            assertThat(payload.path("messages").get(3).path("content").asText()).isEqualTo("Build a draft");
            var response = new MockClientHttpResponse("{\"done\":true,\"message\":{\"content\":\"{}\"}}"
                    .getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });
        var providers = new WorkflowActivityProviders(builder, new CloudflareWorkflowAi(builder, json, "", "", ""),
                "ollama", "test-openai-key", "cloud-model", "qwen2.5:1.5b",
                "http://127.0.0.1:11434", "", "", "");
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
                "http://127.0.0.1:11434", "", "", "");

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
                "cloud-model", "local-model", "http://127.0.0.1:11434", "", "", "");

        assertThat(providers.summarize("Three orders today.", "Use one sentence.").output()).isEqualTo("Three orders arrived.");
        var draft = providers.generateDraft("Build a draft", "Return JSON", json.readTree("{}"), json.readTree("{\"type\":\"object\"}"));
        assertThat(draft.succeeded()).isTrue();
        assertThat(json.readTree(draft.output()).path("name").asText()).isEqualTo("Summary demo");
    }
}
