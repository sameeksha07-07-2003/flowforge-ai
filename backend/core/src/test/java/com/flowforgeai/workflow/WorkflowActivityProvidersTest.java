package com.flowforgeai.workflow;

import java.net.URI;
import java.nio.charset.StandardCharsets;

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
        var providers = new WorkflowActivityProviders(builder, "ollama", "test-openai-key", "cloud-model", "qwen2.5:1.5b",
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
        var providers = new WorkflowActivityProviders(builder, "ollama", "test-openai-key", "cloud-model", "qwen2.5:1.5b",
                "http://127.0.0.1:11434", "", "", "");

        var result = providers.summarize("Three orders today.", "Use one sentence.");

        assertThat(result.succeeded()).isTrue();
        assertThat(result.output()).isEqualTo("Three orders were placed today.");
    }
}
