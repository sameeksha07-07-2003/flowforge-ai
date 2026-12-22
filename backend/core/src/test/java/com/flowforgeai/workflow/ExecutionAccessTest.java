package com.flowforgeai.workflow;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.opentelemetry.context.Context;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowforge.auth.secure-cookies=false", "flowforge.auth.policy-version=test-version",
        "flowforge.workflow.poll-ms=100", "flowforge.workflow.retry-delay-seconds=1",
        "flowforge.workflow.allowed-http-hosts=example.com,jsonplaceholder.typicode.com",
        "flowforge.workflow.connections-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "flowforge.workflow.ai-summary-provider=openai",
        "flowforge.workflow.openai-key=test-openai", "flowforge.workflow.openai-model=test-summary-model",
        "flowforge.workflow.resend-key=", "flowforge.workflow.resend-fallback-key=test-resend",
        "flowforge.workflow.email-from=workflow@example.com",
        "flowforge.mail.gmail-client-id=test-gmail-client", "flowforge.mail.gmail-client-secret=test-gmail-secret",
        "management.server.port=0", "management.tracing.sampling.probability=1.0"
})
class ExecutionAccessTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "Q7!cloudP";
    private static final String FIRST_POST = "https://jsonplaceholder.typicode.com/posts/1";
    private static final String MISSING_POST = "https://jsonplaceholder.typicode.com/posts/999999";
    private static final String POST_JSON = "{\"id\":1,\"title\":\"First post\",\"body\":\"Sample post text\"}";
    private static final String AUTHENTICATED_API = "https://example.com/authenticated";
    private static final String API_KEY = "test-saved-api-key";
    private static final String ROTATED_KEY = "test-rotated-api-key";
    private static final String EMAIL_KEY = "test-saved-email-key";
    private static final String GENERATED_PLAN = """
            {"name":"Summarize a post","description":"A generated workflow draft.","nodes":[
              {"type":"API_CALL","name":"Fetch a post","method":"GET","url":"https://jsonplaceholder.typicode.com/posts/1","sourceIndex":-1,"dependencies":[]},
              {"type":"AI_SUMMARY","name":"Summarize","instructions":"Write one sentence.","sourceIndex":0,"dependencies":[]}
            ]}
            """;
    private static final String GENERATED_AI_PLAN = """
            {"name":"Classify post","description":"Extract and classify a post.","nodes":[
              {"type":"API_CALL","name":"Fetch a post","method":"GET","url":"https://jsonplaceholder.typicode.com/posts/1","sourceIndex":-1,"dependencies":[]},
              {"type":"AI_EXTRACT","name":"Extract","sourceIndex":0,"extractionFields":[{"name":"post_id","valueType":"NUMBER","description":"Post ID"}],"dependencies":[]},
              {"type":"AI_CLASSIFY","name":"Classify","sourceIndex":1,"categories":[{"label":"first","description":"Post ID 1"},{"label":"other","description":"Other post IDs"}],"dependencies":[]},
              {"type":"CONDITION","name":"Route","sourceIndex":2,"rule":{"path":"/label","operator":"EQ","valueType":"TEXT","value":"first"},"dependencies":[]},
              {"type":"API_CALL","name":"True branch","sourceIndex":-1,"method":"GET","url":"https://jsonplaceholder.typicode.com/posts/2","dependencies":[{"from":3,"outcome":"TRUE"}]},
              {"type":"API_CALL","name":"False branch","sourceIndex":-1,"method":"GET","url":"https://jsonplaceholder.typicode.com/posts/3","dependencies":[{"from":3,"outcome":"FALSE"}]}
            ]}
            """;
    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    @Autowired JdbcClient jdbc;
    @Autowired ExecutionStore store;
    @Autowired AtomicBoolean providerRecovered;
    @Autowired BlockingQueue<ProviderRequest> providerRequests;
    @Autowired RecordingSpans spans;

    @BeforeEach
    void clearRateLimits() {
        jdbc.sql("DELETE FROM request_rate_limits").update();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("FLOWFORGE_TEST_DB_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("FLOWFORGE_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("FLOWFORGE_TEST_DB_PASSWORD"));
    }

    @Test
    void tracesManualRunAcrossWorkerThreadsAndExposesMetricsOnlyOnManagementPort() throws Exception {
        var owner = authenticated("Trace Test Owner");
        String resource = "/api/workflows/" + owner.json("POST", "/api/workflows",
                Map.of("name", "Trace Test"), 201).path("id").asText();
        UUID step = UUID.randomUUID();
        owner.json("PUT", resource + "/draft", Map.of("revision", 0, "definition",
                Map.of("nodes", List.of(apiStep(step, "Fetch", FIRST_POST, 24, 24)), "edges", List.of())), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 1), 200);
        var response = owner.request("POST", resource + "/run?secret=trace-test-secret", null, null);
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.headers().firstValue("X-Request-Id")).isPresent();
        String run = JSON.readTree(response.body()).path("runId").asText();
        await(owner, run, "SUCCEEDED");
        String stored = jdbc.sql("SELECT traceparent FROM workflow_runs WHERE id = :id")
                .param("id", UUID.fromString(run)).query(String.class).single();
        assertThat(stored).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
        String traceId = stored.split("-")[1];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (spans.forTrace(traceId).stream().noneMatch(span -> span.getName().equals("workflow.execute"))
                && System.nanoTime() < deadline) Thread.sleep(20);
        var recorded = spans.forTrace(traceId);
        var enqueue = recorded.stream().filter(span -> span.getName().equals("workflow.enqueue.manual")).findFirst().orElseThrow();
        var worker = recorded.stream().filter(span -> span.getName().equals("workflow.execute")).findFirst().orElseThrow();
        var activity = recorded.stream().filter(span -> span.getName().equals("workflow.activity")).findFirst().orElseThrow();
        assertThat(worker.getParentSpanId()).isEqualTo(enqueue.getSpanId());
        assertThat(worker.getAttributes().get(AttributeKey.stringKey("flowforge.claim.source"))).isEqualTo("DATABASE");
        assertThat(activity.getParentSpanId()).isEqualTo(worker.getSpanId());
        assertThat(recorded).anyMatch(span -> span.getSpanId().equals(enqueue.getParentSpanId())
                && span.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER);
        assertThat(recorded.toString()).doesNotContain("trace-test-secret");

        var client = HttpClient.newHttpClient();
        var scrape = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort
                + "/actuator/prometheus")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body()).contains("flowforge_workflow_activity_seconds_count", "flowforge_workflow_transitions_total",
                        "flowforge_workflow_queue_wait_seconds_count")
                .doesNotContain(run, traceId, "trace-test-secret");
        var publicScrape = owner.request("GET", "/actuator/prometheus", null, null);
        assertThat(publicScrape.statusCode()).isIn(401, 403, 404);
        var hidden = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort
                + "/actuator/env")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(hidden.statusCode()).isIn(401, 403, 404);
    }

    @Test
    void deploymentHealthIsReachableWithoutSigningIn() throws Exception {
        assertThat(new Browser().json("GET", "/api/health", null, 200).path("status").asText()).isEqualTo("UP");
    }

    @Test
    void structuredAiActivitiesProduceValidatedOutputsAndSelectBothConditionRoutes() throws Exception {
        providerRequests.clear();
        var owner = authenticated("Structured AI Owner");
        String resource = "/api/workflows/" + owner.json("POST", "/api/workflows", Map.of("name", "Classify posts"), 201).path("id").asText();
        UUID source = UUID.randomUUID(), extract = UUID.randomUUID(), classify = UUID.randomUUID(), condition = UUID.randomUUID();
        UUID yes = UUID.randomUUID(), no = UUID.randomUUID();
        var fetch = apiStep(source, "Fetch", FIRST_POST, 24, 24);
        var extractStep = providerStep(extract, "AI_EXTRACT", Map.of("name", "Extract ID", "sourceStepId", source,
                "extractionFields", List.of(Map.of("name", "post_id", "valueType", "NUMBER", "description", "Post ID"))));
        var classifier = providerStep(classify, "AI_CLASSIFY", Map.of("name", "Categorize", "sourceStepId", extract,
                "categories", List.of(Map.of("label", "first", "description", "ID 1"), Map.of("label", "other", "description", "Other IDs"))));
        var trueBranch = step(yes, "First post", "/yes", 480, 24);
        var falseBranch = step(no, "Other post", "/no", 480, 144);
        var edges = List.of(edge(source, extract, "SUCCESS"), edge(extract, classify, "SUCCESS"), edge(classify, condition, "SUCCESS"),
                edge(condition, yes, "TRUE"), edge(condition, no, "FALSE"));
        var invalid = owner.json("POST", resource + "/validate", Map.of("nodes",
                List.of(fetch, extractStep, classifier, classificationRule(condition, classify, "unknown"), trueBranch, falseBranch), "edges", edges), 200);
        assertThat(invalid.path("issues").toString()).contains("configured category labels");
        var badConfig = owner.json("POST", resource + "/validate", Map.of("nodes", List.of(fetch,
                providerStep(extract, "AI_EXTRACT", Map.of("name", "Duplicate", "sourceStepId", source, "extractionFields",
                        List.of(Map.of("name", "x", "valueType", "NUMBER"), Map.of("name", "x", "valueType", "OTHER")))),
                providerStep(classify, "AI_CLASSIFY", Map.of("name", "Duplicate categories", "sourceStepId", extract,
                        "categories", List.of(Map.of("label", "First"), Map.of("label", "first"))))), "edges", edges.subList(0, 2)), 200);
        assertThat(badConfig.path("issues").toString()).contains("extractionFields.1.name", "extractionFields.1.valueType", "categories.1.label");
        assertThat(providerRequests).isEmpty();

        for (int revision = 0; revision < 2; revision++) {
            boolean expected = revision == 0;
            var definition = Map.of("nodes", List.of(fetch, extractStep, classifier,
                    classificationRule(condition, classify, expected ? "first" : "other"), trueBranch, falseBranch), "edges", edges);
            assertThat(owner.json("POST", resource + "/validate", definition, 200).path("valid").asBoolean()).isTrue();
            var run = saveActivateAndRun(owner, resource, revision, definition, "SUCCEEDED");
            assertThat(activity(run, extract).path("outputPreview").asText()).isEqualTo("{\"post_id\":1}");
            assertThat(activity(run, classify).path("outputPreview").asText()).isEqualTo("{\"label\":\"first\"}");
            assertThat(activity(run, condition).path("outputPreview").asText()).isEqualTo(Boolean.toString(expected));
            assertThat(activity(run, yes).path("status").asText()).isEqualTo(expected ? "SUCCEEDED" : "SKIPPED");
            assertThat(activity(run, no).path("status").asText()).isEqualTo(expected ? "SKIPPED" : "SUCCEEDED");
            var extractionRequest = providerRequests.remove();
            assertThat(extractionRequest.body().path("input").asText()).isEqualTo(POST_JSON);
            assertThat(extractionRequest.body().path("text").path("format").path("schema").path("properties").has("post_id")).isTrue();
            assertThat(providerRequests.remove().body().path("input").asText()).isEqualTo("{\"post_id\":1}");
            assertThat(providerRequests).isEmpty();
        }
    }

    @Test
    void malformedStructuredAiOutputFollowsFailurePathWithoutRetryOrLeakingOutput() throws Exception {
        providerRequests.clear();
        var owner = authenticated("Invalid AI Output Owner");
        String resource = "/api/workflows/" + owner.json("POST", "/api/workflows", Map.of("name", "Invalid output"), 201).path("id").asText();
        UUID source = UUID.randomUUID(), extract = UUID.randomUUID(), success = UUID.randomUUID(), failed = UUID.randomUUID();
        var definition = Map.of("nodes", List.of(apiStep(source, "Fetch", FIRST_POST, 24, 24),
                providerStep(extract, "AI_EXTRACT", Map.of("name", "Extract", "sourceStepId", source,
                        "instructions", "Simulate invalid output", "extractionFields", List.of(Map.of("name", "post_id", "valueType", "NUMBER")))),
                step(success, "Valid output", "/valid", 480, 24), step(failed, "Invalid output", "/invalid", 480, 144)),
                "edges", List.of(edge(source, extract, "SUCCESS"), edge(extract, success, "SUCCESS"), edge(extract, failed, "FAILURE")));
        var run = saveActivateAndRun(owner, resource, 0, definition, "FAILED");
        var result = activity(run, extract);
        assertThat(result.path("status").asText()).isEqualTo("FAILED");
        assertThat(result.path("responseStatus").asInt()).isEqualTo(200);
        assertThat(result.path("attemptCount").asInt()).isEqualTo(1);
        assertThat(result.path("outputPreview").isNull()).isTrue();
        assertThat(result.path("detail").asText()).contains("invalid value for field post_id");
        assertThat(activity(run, success).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(run, failed).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(providerRequests).hasSize(1);
        providerRequests.clear();
    }

    private static Map<String, Object> classificationRule(UUID id, UUID source, String label) {
        return providerStep(id, "CONDITION", Map.of("name", "Check category", "sourceStepId", source,
                "rule", Map.of("path", "/label", "valueType", "TEXT", "operator", "EQ", "value", label)));
    }

    @Test
    void summaryAndEmailUseTheSelectedOutcomeAndApprovedStepOutput() throws Exception {
        providerRequests.clear();
        providerRecovered.set(false);
        Browser owner = authenticated("Provider Flow Owner");
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Sales Summary Delivery"), 201);
        String resource = "/api/workflows/" + created.path("id").asText();
        UUID source = UUID.randomUUID();
        UUID summary = UUID.randomUUID();
        UUID delivery = UUID.randomUUID();
        UUID alert = UUID.randomUUID();
        var summaryStep = providerStep(summary, "AI_SUMMARY", Map.of("name", "Summarize Sales",
                "sourceStepId", source, "instructions", "Highlight the important sales figures."));
        var deliveryStep = providerStep(delivery, "SEND_EMAIL", Map.of("name", "Send Summary", "sourceStepId", summary,
                "recipient", "manager@example.com", "subject", "Sales report", "message", "Today's report"));
        var alertStep = providerStep(alert, "SEND_EMAIL", Map.of("name", "Send Alert", "includeFailureDetails", true,
                "recipient", "manager@example.com", "subject", "Sales feed failed"));
        var edges = List.of(Map.of("from", source, "to", summary, "outcome", "SUCCESS"),
                Map.of("from", summary, "to", delivery, "outcome", "SUCCESS"),
                Map.of("from", source, "to", alert, "outcome", "FAILURE"));
        var definition = Map.of("nodes", List.of(apiStep(source, "Fetch Sales", FIRST_POST, 24, 24), summaryStep, deliveryStep, alertStep),
                "edges", edges);
        var invalid = Map.of("nodes", definition.get("nodes"), "edges", edges.subList(1, 3));
        var rejected = owner.json("POST", resource + "/validate", invalid, 200);
        assertThat(rejected.path("valid").asBoolean()).isFalse();
        assertThat(rejected.path("issues").toString()).contains(summary.toString(), "sourceStepId");

        assertThat(owner.json("POST", resource + "/validate", definition, 200).path("valid").asBoolean()).isTrue();
        owner.json("PUT", resource + "/draft", Map.of("revision", 0, "definition", definition), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 1), 200);
        assertThat(providerRequests).isEmpty();
        String first = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        var succeeded = await(owner, first, "SUCCEEDED");
        assertThat(activity(succeeded, summary).path("outputPreview").asText()).isEqualTo("Sales summary from the API.");
        assertThat(activity(succeeded, delivery).path("outputPreview").asText()).contains("simulated-message-id");
        assertThat(activity(succeeded, alert).path("status").asText()).isEqualTo("SKIPPED");
        var summaryRequest = providerRequests.remove();
        assertThat(summaryRequest.uri()).isEqualTo(URI.create("https://api.openai.com/v1/responses"));
        assertThat(summaryRequest.authorization()).isEqualTo("Bearer test-openai");
        assertThat(summaryRequest.body().path("model").asText()).isEqualTo("test-summary-model");
        assertThat(summaryRequest.body().path("store").asBoolean(true)).isFalse();
        assertThat(summaryRequest.body().path("input").asText()).isEqualTo(POST_JSON);
        assertThat(summaryRequest.body().path("instructions").asText()).contains("Highlight the important sales figures.");
        var emailRequest = providerRequests.remove();
        assertThat(emailRequest.uri()).isEqualTo(URI.create("https://api.resend.com/emails"));
        assertThat(emailRequest.authorization()).isEqualTo("Bearer test-resend");
        assertThat(emailRequest.idempotencyKey()).isEqualTo("flowforge/" + first + "/" + delivery);
        assertThat(emailRequest.body().path("from").asText()).isEqualTo("workflow@example.com");
        assertThat(emailRequest.body().path("to").get(0).asText()).isEqualTo("manager@example.com");
        assertThat(emailRequest.body().path("subject").asText()).isEqualTo("Sales report");
        assertThat(emailRequest.body().path("text").asText()).isEqualTo("Today's report\n\nSales summary from the API.");
        assertThat(providerRequests).isEmpty();

        var failing = Map.of("nodes", List.of(apiStep(source, "Fetch Sales", MISSING_POST, 24, 24), summaryStep, deliveryStep, alertStep),
                "edges", edges);
        owner.json("PUT", resource + "/draft", Map.of("revision", 1, "definition", failing), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 2), 200);
        String second = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        var failed = await(owner, second, "FAILED");
        assertThat(activity(failed, source).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(activity(failed, source).path("responseStatus").asInt()).isEqualTo(404);
        assertThat(activity(failed, summary).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(failed, delivery).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(failed, alert).path("status").asText()).isEqualTo("SUCCEEDED");
        var alertRequest = providerRequests.remove();
        assertThat(alertRequest.idempotencyKey()).isEqualTo("flowforge/" + second + "/" + alert);
        assertThat(alertRequest.body().path("subject").asText()).isEqualTo("Sales feed failed");
        assertThat(alertRequest.body().path("text").asText()).contains("Fetch Sales", "API returned HTTP 404.");
        assertThat(providerRequests).isEmpty();
    }

    @Test
    void dataProcessAndConditionKeepTypedOutputAndJoinOnlyTheSelectedRoute() throws Exception {
        Browser owner = authenticated("Condition Flow Owner");
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Post Decisions"), 201);
        String resource = "/api/workflows/" + created.path("id").asText();
        UUID source = UUID.randomUUID();
        UUID mapping = UUID.randomUUID();
        UUID condition = UUID.randomUUID();
        UUID whenTrue = UUID.randomUUID();
        UUID whenFalse = UUID.randomUUID();
        UUID join = UUID.randomUUID();
        var sourceStep = step(source, "Fetch Post", "/decision-source", 24, 24);
        var mapped = providerStep(mapping, "DATA_PROCESS", Map.of("name", "Keep Post Fields", "sourceStepId", source,
                "mappings", List.of(Map.of("path", "/post/id", "name", "postId"), Map.of("path", "/post/title"),
                        Map.of("path", "/post/tags/0", "name", "firstTag"), Map.of("path", "/post/a~1b", "name", "flagged"),
                        Map.of("path", "/post/nullable"))));
        var trueStep = step(whenTrue, "True Route", "/true-route", 480, 24);
        var falseStep = step(whenFalse, "False Route", "/false-route", 480, 144);
        var sharedStep = providerStep(join, "DATA_PROCESS", Map.of("name", "Shared Next Step", "sourceStepId", mapping,
                "mappings", List.of(Map.of("path", "/title"))));
        var edges = List.of(edge(source, mapping, "SUCCESS"), edge(mapping, condition, "SUCCESS"), edge(condition, whenTrue, "TRUE"),
                edge(condition, whenFalse, "FALSE"), edge(mapping, whenTrue, "SUCCESS"),
                edge(whenTrue, join, "SUCCESS"), edge(whenFalse, join, "SUCCESS"), edge(mapping, join, "SUCCESS"));
        var trueRule = numberRule(condition, mapping, "/postId", "0");
        var trueNodes = List.of(sourceStep, mapped, trueRule, trueStep, falseStep, sharedStep);
        var definition = Map.of("nodes", trueNodes, "edges", edges);
        var branchOnlySource = providerStep(join, "DATA_PROCESS", Map.of("name", "Shared Next Step", "sourceStepId", whenTrue,
                "mappings", List.of(Map.of("path", "/stub"))));
        var invalidSource = owner.json("POST", resource + "/validate", Map.of("nodes",
                List.of(sourceStep, mapped, trueRule, trueStep, falseStep, branchOnlySource), "edges", edges), 200);
        assertThat(invalidSource.path("valid").asBoolean()).isFalse();
        assertThat(invalidSource.path("issues").toString()).contains("available on every route");

        var invalidEdge = owner.json("POST", resource + "/validate", Map.of("nodes", trueNodes, "edges",
                List.of(edge(condition, whenTrue, "SUCCESS"))), 200);
        assertThat(invalidEdge.path("issues").toString()).contains("Use True or False");
        var invalidConfig = owner.json("POST", resource + "/validate", Map.of("nodes", List.of(sourceStep,
                providerStep(mapping, "DATA_PROCESS", Map.of("name", "Duplicate Fields", "sourceStepId", source,
                        "mappings", List.of(Map.of("path", "/post/id", "name", "x"), Map.of("path", "/post/title", "name", "x")))),
                numberRule(condition, mapping, "/x", "abc")), "edges", edges.subList(0, 2)), 200);
        assertThat(invalidConfig.path("issues").toString()).contains("mappings.1.name", "rule.value");

        var succeeded = saveActivateAndRun(owner, resource, 0, definition, "SUCCEEDED");
        var output = JSON.readTree(activity(succeeded, mapping).path("outputPreview").asText());
        assertThat(output).isEqualTo(JSON.readTree("""
                {"postId":1,"title":"First post","firstTag":"news","flagged":true,"nullable":null}
                """));
        assertThat(activity(succeeded, mapping).path("responseStatus").isNull()).isTrue();
        assertThat(activity(succeeded, condition).path("outputPreview").asText()).isEqualTo("true");
        assertThat(activity(succeeded, whenTrue).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(activity(succeeded, whenFalse).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(succeeded, join).path("attemptCount").asInt()).isEqualTo(1);

        var falseRule = numberRule(condition, mapping, "/postId", "1");
        var falseRun = saveActivateAndRun(owner, resource, 1,
                Map.of("nodes", List.of(sourceStep, mapped, falseRule, trueStep, falseStep, sharedStep), "edges", edges), "SUCCEEDED");
        assertThat(activity(falseRun, condition).path("outputPreview").asText()).isEqualTo("false");
        assertThat(activity(falseRun, whenTrue).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(falseRun, whenFalse).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(activity(falseRun, join).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(activity(falseRun, join).path("outputPreview").asText()).isEqualTo("{\"title\":\"First post\"}");

        var badType = numberRule(condition, mapping, "/title", "0");
        var badRun = saveActivateAndRun(owner, resource, 2,
                Map.of("nodes", List.of(sourceStep, mapped, badType, trueStep, falseStep, sharedStep), "edges", edges), "FAILED");
        assertThat(activity(badRun, condition).path("detail").asText()).contains("expected a number at /title");
        for (UUID step : List.of(whenTrue, whenFalse, join)) assertThat(activity(badRun, step).path("status").asText()).isEqualTo("SKIPPED");

        var missing = numberRule(condition, mapping, "/missing", "0");
        var missingRun = saveActivateAndRun(owner, resource, 3,
                Map.of("nodes", List.of(sourceStep, mapped, missing, trueStep, falseStep, sharedStep), "edges", edges), "FAILED");
        assertThat(activity(missingRun, condition).path("detail").asText()).contains("missing the field /missing");
        assertThat(activity(missingRun, join).path("attemptCount").asInt()).isZero();

        var failedPath = apiStep(whenTrue, "True Route", MISSING_POST, 480, 24);
        var failedBranch = saveActivateAndRun(owner, resource, 4,
                Map.of("nodes", List.of(sourceStep, mapped, trueRule, failedPath, falseStep, sharedStep), "edges", edges), "FAILED");
        assertThat(activity(failedBranch, whenTrue).path("status").asText()).isEqualTo("FAILED");
        assertThat(activity(failedBranch, join).path("status").asText()).isEqualTo("SKIPPED");
    }

    private JsonNode saveActivateAndRun(Browser owner, String resource, int revision, Map<String, ?> definition, String status) throws Exception {
        owner.json("PUT", resource + "/draft", Map.of("revision", revision, "definition", definition), 200);
        var validation = owner.json("POST", resource + "/validate", definition, 200);
        assertThat(validation.path("valid").asBoolean()).as("%s", validation).isTrue();
        owner.json("POST", resource + "/activate", Map.of("revision", revision + 1), 200);
        String run = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        return await(owner, run, status);
    }

    private static Map<String, Object> numberRule(UUID id, UUID source, String field, String threshold) {
        return providerStep(id, "CONDITION", Map.of("name", "Check Post", "sourceStepId", source,
                "rule", Map.of("path", field, "valueType", "NUMBER", "operator", "GT", "value", threshold)));
    }

    private static Map<String, Object> edge(UUID from, UUID to, String outcome) {
        return Map.of("from", from, "to", to, "outcome", outcome);
    }

    @Test
    void expiredRunContinuesFromSavedOutputWithoutRepeatingTheApiCall() throws Exception {
        var owner = authenticated("Checkpoint Owner");
        UUID source = UUID.randomUUID();
        UUID mapping = UUID.randomUUID();
        UUID condition = UUID.randomUUID();
        var mapped = providerStep(mapping, "DATA_PROCESS", Map.of("name", "Keep Post ID", "sourceStepId", source,
                "mappings", List.of(Map.of("path", "/id", "name", "postId"))));
        var job = interruptedRun(owner, List.of(apiStep(source, "Fetch Post", FIRST_POST, 24, 24), mapped,
                numberRule(condition, mapping, "/postId", "70")), List.of(edge(source, mapping, "SUCCESS"),
                edge(mapping, condition, "SUCCESS")));
        seedAttempt(job.id(), source, "SUCCEEDED", "{\"id\":71}");
        expireLease(job.id());

        var run = await(owner, job.id().toString(), "SUCCEEDED");
        assertThat(run.path("run").path("id").asText()).isEqualTo(job.id().toString());
        assertThat(run.path("run").path("version").asInt()).isEqualTo(1);
        assertThat(activity(run, source).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(activity(run, mapping).path("outputPreview").asText()).isEqualTo("{\"postId\":71}");
        assertThat(activity(run, condition).path("outputPreview").asText()).isEqualTo("true");
    }

    @Test
    void staleWorkerCannotSaveOverAnotherClaimAndAnInterruptedGetCanRetry() throws Exception {
        var owner = authenticated("Read Recovery Owner");
        UUID source = UUID.randomUUID();
        UUID sibling = UUID.randomUUID();
        var job = interruptedRun(owner, List.of(apiStep(source, "Fetch Post", FIRST_POST, 24, 24),
                apiStep(sibling, "Fetch Again", FIRST_POST, 24, 150)), List.of());
        seedAttempt(job.id(), source, "RUNNING", null);
        seedAttempt(job.id(), sibling, "RUNNING", null);
        jdbc.sql("UPDATE workflow_runs SET lease_token = :token WHERE id = :run")
                .param("token", UUID.randomUUID()).param("run", job.id()).update();
        assertThatThrownBy(() -> store.finishStep(job, source, 1, ExecutionStore.StepStatus.SUCCEEDED,
                new HttpActivity.Result(200, "stale", null, false), Instant.now(), null))
                .isInstanceOf(ExecutionStore.LeaseLost.class);
        expireLease(job.id());

        var run = await(owner, job.id().toString(), "SUCCEEDED");
        assertThat(activity(run, source).path("attemptCount").asInt()).isEqualTo(2);
        assertThat(activity(run, sibling).path("attemptCount").asInt()).isEqualTo(2);
        assertThat(activity(run, source).path("outputPreview").asText()).isEqualTo(POST_JSON);
        assertThat(run.path("attempts").get(0).path("detail").asText()).contains("Worker stopped");
    }

    @Test
    void independentReadsOverlapAndTheirJoinWaitsForARetry() throws Exception {
        var owner = authenticated("Parallel Workflow Owner");
        UUID left = UUID.randomUUID();
        UUID right = UUID.randomUUID();
        UUID join = UUID.randomUUID();
        var mapped = providerStep(join, "DATA_PROCESS", Map.of("name", "Keep Post ID", "sourceStepId", left,
                "mappings", List.of(Map.of("path", "/id", "name", "postId"))));
        var job = interruptedRun(owner, List.of(step(left, "Read Left", "/parallel-left", 24, 24),
                step(right, "Read Right", "/parallel-right", 24, 150), mapped),
                List.of(edge(left, join, "SUCCESS"), edge(right, join, "SUCCESS")));
        expireLease(job.id());

        var run = await(owner, job.id().toString(), "SUCCEEDED");
        var leftResult = activity(run, left);
        var rightResult = activity(run, right);
        var joinResult = activity(run, join);
        assertThat(leftResult.path("attemptCount").asInt()).isEqualTo(2);
        assertThat(rightResult.path("attemptCount").asInt()).isEqualTo(1);
        assertThat(joinResult.path("outputPreview").asText()).isEqualTo("{\"postId\":1}");
        assertThat(Instant.parse(joinResult.path("startedAt").asText()))
                .isAfterOrEqualTo(Instant.parse(leftResult.path("finishedAt").asText()))
                .isAfterOrEqualTo(Instant.parse(rightResult.path("finishedAt").asText()));
    }

    @Test
    void interruptedEmailNeedsReviewWithoutSendingAnotherMessage() throws Exception {
        providerRequests.clear();
        var owner = authenticated("Email Recovery Owner");
        UUID email = UUID.randomUUID();
        var job = interruptedRun(owner, List.of(providerStep(email, "SEND_EMAIL", Map.of("name", "Send Alert",
                "recipient", "manager@example.com", "subject", "Test alert", "message", "Test message"))), List.of());
        seedAttempt(job.id(), email, "RUNNING", null);
        expireLease(job.id());

        var run = await(owner, job.id().toString(), "NEEDS_REVIEW");
        assertThat(activity(run, email).path("status").asText()).isEqualTo("NEEDS_REVIEW");
        assertThat(activity(run, email).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(run.path("attempts").get(0).path("finishedAt").isTextual()).isTrue();
        assertThat(providerRequests).isEmpty();
    }

    private ExecutionStore.Job interruptedRun(Browser owner, List<?> nodes, List<?> edges) throws Exception {
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Recovery Test"), 201);
        UUID workflow = UUID.fromString(created.path("id").asText());
        String resource = "/api/workflows/" + workflow;
        owner.json("PUT", resource + "/draft", Map.of("revision", 0, "definition", Map.of("nodes", nodes, "edges", edges)), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 1), 200);
        UUID run = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO workflow_runs (id, workflow_id, version, invocation, status, created_at, started_at, lease_until, lease_token)
                VALUES (:run, :workflow, 1, 'MANUAL', 'RUNNING', now(), now(), now() + interval '2 minutes', :token)
                """).param("run", run).param("workflow", workflow).param("token", token).update();
        return new ExecutionStore.Job(run, token, null, null, null);
    }

    private void seedAttempt(UUID run, UUID step, String status, String output) {
        jdbc.sql("""
                INSERT INTO workflow_run_steps (run_id, step_id, status, attempt_count, started_at, finished_at, output_preview)
                VALUES (:run, :step, :status, 1, now(), CASE WHEN :status = 'SUCCEEDED' THEN now() END, :output)
                """).param("run", run).param("step", step).param("status", status).param("output", output).update();
        jdbc.sql("""
                INSERT INTO workflow_step_attempts (run_id, step_id, attempt, started_at, finished_at)
                SELECT run_id, step_id, 1, started_at, finished_at FROM workflow_run_steps WHERE run_id = :run AND step_id = :step
                """).param("run", run).param("step", step).update();
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE workflow_runs SET lease_until = now() - interval '1 second' WHERE id = :run").param("run", run).update();
    }

    @Test
    void approvedConnectionsUseEncryptedOwnerScopedKeysAndProtectRunOutputs() throws Exception {
        providerRequests.clear();
        var owner = authenticated("Connection Owner");
        var other = authenticated("Other Connection Owner");
        var api = owner.json("POST", "/api/connections", Map.of("kind", "API", "name", "Data API",
                "scope", "https://example.com", "key", API_KEY), 201);
        var resend = owner.json("POST", "/api/connections", Map.of("kind", "RESEND", "name", "Alerts",
                "scope", "alerts@example.com", "key", EMAIL_KEY), 201);
        String apiId = api.path("id").asText();
        String apiPath = "/api/connections/" + apiId;
        var stored = jdbc.sql("SELECT encrypted_key FROM workflow_connections WHERE id = :id")
                .param("id", UUID.fromString(apiId)).query(byte[].class).single();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(API_KEY);
        assertThat(owner.json("GET", "/api/connections", null, 200).toString()).doesNotContain(API_KEY, EMAIL_KEY);
        assertThat(other.json("GET", "/api/connections", null, 200).path("items").size()).isZero();
        assertThat(other.request("DELETE", apiPath, null, null).statusCode()).isEqualTo(404);
        assertThat(owner.request("POST", apiPath + "/test", Map.of("url", FIRST_POST), null).statusCode()).isEqualTo(400);
        assertThat(owner.json("POST", apiPath + "/test", Map.of("url", AUTHENTICATED_API), 200).path("succeeded").asBoolean()).isTrue();
        assertThat(owner.request("PUT", apiPath + "/key", Map.of("key", ROTATED_KEY), null).statusCode()).isEqualTo(204);

        UUID source = UUID.randomUUID();
        UUID email = UUID.randomUUID();
        var definition = Map.of("nodes", List.of(Map.of("id", source, "type", "API_CALL", "x", 24, "y", 24,
                        "config", Map.of("name", "Fetch Protected Data", "method", "GET", "url", AUTHENTICATED_API, "connectionId", apiId)),
                providerStep(email, "SEND_EMAIL", Map.of("name", "Send Alert", "connectionId", resend.path("id").asText(),
                        "sourceStepId", source, "recipient", "manager@example.com", "subject", "Alert"))),
                "edges", List.of(edge(source, email, "SUCCESS")));
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Saved Credentials"), 201);
        String resource = "/api/workflows/" + created.path("id").asText();
        var run = saveActivateAndRun(owner, resource, 0, definition, "SUCCEEDED");
        assertThat(activity(run, source).path("outputPreview").asText()).contains("[redacted]").doesNotContain(ROTATED_KEY);
        var outgoing = providerRequests.remove();
        assertThat(outgoing.authorization()).isEqualTo("Bearer " + EMAIL_KEY);
        assertThat(outgoing.body().path("from").asText()).isEqualTo("alerts@example.com");
        assertThat(outgoing.body().path("text").asText()).contains("[redacted]").doesNotContain(ROTATED_KEY);
        assertThat(owner.request("DELETE", apiPath, null, null).statusCode()).isEqualTo(204);
        var audit = owner.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity");
        assertThat(audit.toString()).contains("CONNECTION_CREATED", "CONNECTION_KEY_ROTATED", "CONNECTION_DELETED")
                .doesNotContain(API_KEY, ROTATED_KEY, EMAIL_KEY);
        assertThat(audit.get(0).path("action").asText()).isEqualTo("CONNECTION_DELETED");
        assertThat(audit.get(0).path("connectionId").asText()).isEqualTo(apiId);
        assertThat(audit.get(0).path("connectionName").asText()).isEqualTo("Data API");
        assertThat(audit.get(0).path("actorName").asText()).isEqualTo("Connection Owner");
        assertThat(audit.get(0).path("version").isNull()).isTrue();
        assertThat(other.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity").size()).isZero();
        assertThat(owner.request("DELETE", apiPath, null, null).statusCode()).isEqualTo(404);
        assertThat(jdbc.sql("SELECT count(*) FROM workflow_audit_events WHERE connection_id = :id AND action = 'CONNECTION_DELETED'")
                .param("id", UUID.fromString(apiId)).query(Long.class).single()).isEqualTo(1);
        String missing = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        assertThat(activity(await(owner, missing, "FAILED"), source).path("detail").asText()).contains("connection is unavailable");

        var otherWorkflow = other.json("POST", "/api/workflows", Map.of("name", "Another Workflow"), 201);
        var invalid = other.json("POST", "/api/workflows/" + otherWorkflow.path("id").asText() + "/validate", definition, 200);
        assertThat(invalid.path("valid").asBoolean()).isFalse();
        assertThat(invalid.path("issues").toString()).contains("connectionId");
    }

    @Test
    void gmailConnectionsRequireOwnerConsentAndRunWithTheConnectedSender() throws Exception {
        providerRequests.clear();
        var owner = authenticated("Gmail Connection Owner");
        var other = authenticated("Different Gmail Owner");
        String root = "/api/connections";
        String start = root + "/gmail/start";
        String callback = root + "/gmail/callback?code=first&state=";
        assertThat(owner.json("GET", root, null, 200).path("gmailConfigured").asBoolean()).isTrue();
        assertThat(owner.request("POST", root, Map.of("kind", "GMAIL", "scope", "fake@gmail.com", "name", "Fake", "key", "fake-refresh"), null)
                .statusCode()).isEqualTo(400);
        String authorizationUrl = owner.json("POST", start, null, 200).path("authorizationUrl").asText();
        var params = UriComponentsBuilder.fromUriString(authorizationUrl).build().getQueryParams();
        String state = params.getFirst("state");
        assertThat(authorizationUrl).startsWith("https://accounts.google.com/o/oauth2/v2/auth?");
        assertThat(params.getFirst("code_challenge_method")).isEqualTo("S256");
        assertThat(other.request("GET", callback + state, null, null).headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=expired"));
        assertThat(owner.request("GET", callback + "wrong-state", null, null).headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=expired"));
        assertThat(owner.request("GET", callback + state, null, null).headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=connected"));
        assertThat(owner.request("GET", callback + state, null, null).headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=expired"));

        var connection = owner.json("GET", root, null, 200).path("items").get(0);
        String id = connection.path("id").asText();
        assertThat(connection.path("kind").asText()).isEqualTo("GMAIL");
        assertThat(connection.path("scope").asText()).isEqualTo("first-sender@gmail.com");
        assertThat(connection.toString()).doesNotContain("refresh-first");
        assertThat(new String(jdbc.sql("SELECT encrypted_key FROM workflow_connections WHERE id = :id")
                .param("id", UUID.fromString(id)).query(byte[].class).single(), StandardCharsets.ISO_8859_1)).doesNotContain("refresh-first");
        assertThat(other.json("GET", root, null, 200).path("items").size()).isZero();
        assertThat(other.request("POST", root + "/" + id + "/test", Map.of("recipient", "recipient@yahoo.com"), null).statusCode()).isEqualTo(404);
        assertThat(other.request("POST", start + "?connectionId=" + id, null, null).statusCode()).isEqualTo(404);
        assertThat(owner.request("PUT", root + "/" + id + "/key", Map.of("key", "fake-refresh"), null).statusCode()).isEqualTo(400);

        // Reconnecting the same verified Gmail keeps all approved workflow references intact.
        String reconnectStart = start + "?connectionId=" + id;
        String wrongUrl = owner.json("POST", reconnectStart, null, 200).path("authorizationUrl").asText();
        String wrongState = UriComponentsBuilder.fromUriString(wrongUrl).build().getQueryParams().getFirst("state");
        assertThat(owner.request("GET", root + "/gmail/callback?code=second&state=" + wrongState, null, null)
                .headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=wrong-account"));
        String reconnectUrl = owner.json("POST", reconnectStart, null, 200).path("authorizationUrl").asText();
        String reconnectState = UriComponentsBuilder.fromUriString(reconnectUrl).build().getQueryParams().getFirst("state");
        assertThat(owner.request("GET", callback + reconnectState, null, null).headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=connected"));
        assertThat(owner.json("GET", root, null, 200).path("items").size()).isEqualTo(1);
        assertThat(owner.json("GET", root, null, 200).path("items").get(0).path("id").asText()).isEqualTo(id);

        String secondUrl = other.json("POST", start, null, 200).path("authorizationUrl").asText();
        String secondState = UriComponentsBuilder.fromUriString(secondUrl).build().getQueryParams().getFirst("state");
        assertThat(other.request("GET", root + "/gmail/callback?code=second&state=" + secondState, null, null)
                .headers().firstValue("Location")).hasValueSatisfying(value -> assertThat(value).endsWith("gmail=connected"));
        var second = other.json("GET", root, null, 200).path("items").get(0);
        assertThat(second.path("scope").asText()).isEqualTo("second-sender@gmail.com");
        assertThat(other.json("POST", root + "/" + second.path("id").asText() + "/test", Map.of("recipient", "recipient@outlook.com"), 200)
                .path("succeeded").asBoolean()).isTrue();
        assertThat(providerRequests.remove().authorization()).isEqualTo("Bearer send-second");

        UUID email = UUID.randomUUID();
        var definition = Map.of("nodes", List.of(providerStep(email, "SEND_EMAIL", Map.of("name", "Send alert", "connectionId", id,
                "message", "Workflow message", "recipient", "recipient@yahoo.com", "subject", "Alert"))), "edges", List.of());
        String resource = "/api/workflows/" + owner.json("POST", "/api/workflows", Map.of("name", "Gmail workflow"), 201).path("id").asText();
        String otherResource = "/api/workflows/" + other.json("POST", "/api/workflows", Map.of("name", "Other workflow"), 201).path("id").asText();
        assertThat(other.json("POST", otherResource + "/validate", definition, 200).path("valid").asBoolean()).isFalse();
        var run = saveActivateAndRun(owner, resource, 0, definition, "SUCCEEDED");
        assertThat(activity(run, email).path("outputPreview").asText()).contains("Accepted by Gmail");
        assertThat(providerRequests.remove().authorization()).isEqualTo("Bearer send-first");
        assertThat(owner.request("DELETE", root + "/" + id, null, null).statusCode()).isEqualTo(204);
        String missing = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        assertThat(activity(await(owner, missing, "FAILED"), email).path("detail").asText()).contains("connection is unavailable");
    }

    @Test
    void manualAndScheduledRunsUseApprovedGraphsAndRouteOutcomes() throws Exception {
        Browser owner = authenticated("Execution Owner");
        Browser other = authenticated("Second Owner");
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Sales Workflow"), 201);
        UUID workflow = UUID.fromString(created.path("id").asText());
        String resource = "/api/workflows/" + workflow;
        assertThat(owner.request("POST", resource + "/run", null, null).statusCode()).isEqualTo(409);
        UUID primary = UUID.randomUUID();
        UUID summary = UUID.randomUUID();
        UUID alert = UUID.randomUUID();
        var edges = List.of(Map.of("from", primary, "to", summary, "outcome", "SUCCESS"),
                Map.of("from", primary, "to", alert, "outcome", "FAILURE"));
        var normal = Map.of("nodes", List.of(step(primary, "Fetch Sales", "/source", 24, 24),
                step(summary, "Summary Route", "/summary", 260, 24), step(alert, "Alert Route", "/alert", 260, 135)), "edges", edges);
        owner.json("PUT", resource + "/draft", Map.of("revision", 0, "definition", normal), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 1), 200);
        String first = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        var success = await(owner, first, "SUCCEEDED");
        assertThat(success.path("run").path("version").asInt()).isEqualTo(1);
        assertThat(activity(success, summary).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(activity(success, alert).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(success, primary).path("outputPreview").asText()).contains("stub");
        assertThat(other.request("GET", "/api/executions/" + first, null, null).statusCode()).isEqualTo(404);
        assertThat(other.request("POST", resource + "/run", null, null).statusCode()).isEqualTo(404);
        assertThat(other.json("GET", "/api/executions", null, 200).path("total").asInt()).isZero();

        var failing = Map.of("nodes", List.of(step(primary, "Fetch Sales", "/transient", 24, 24),
                step(summary, "Summary Route", "/summary", 260, 24), step(alert, "Alert Route", "/alert", 260, 135)), "edges", edges,
                "trigger", Map.of("mode", "SCHEDULED", "frequency", "DAILY", "time", "09:00", "timeZone", "Asia/Kolkata"));
        var preview = owner.json("POST", resource + "/validate", failing, 200);
        assertThat(preview.path("valid").asBoolean()).isTrue();
        assertThat(Instant.parse(preview.path("nextRunAt").asText())).isAfter(Instant.now());
        owner.json("PUT", resource + "/draft", Map.of("revision", 1, "definition", failing), 200);
        var approved = owner.json("POST", resource + "/activate", Map.of("revision", 2), 200);
        assertThat(approved.path("activeVersion").asInt()).isEqualTo(2);
        jdbc.sql("UPDATE workflow_schedules SET next_run_at = CURRENT_TIMESTAMP - interval '1 second' WHERE workflow_id = :workflow")
                .param("workflow", workflow).update();
        String scheduled = awaitScheduledRun(workflow);
        await(owner, scheduled, "WAITING_RETRY");
        var failed = await(owner, scheduled, "FAILED");
        assertThat(failed.path("run").path("invocation").asText()).isEqualTo("SCHEDULED");
        assertThat(failed.path("run").path("version").asInt()).isEqualTo(2);
        assertThat(activity(failed, primary).path("attemptCount").asInt()).isEqualTo(3);
        assertThat(activity(failed, primary).path("responseStatus").asInt()).isEqualTo(503);
        assertThat(activity(failed, summary).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(activity(failed, alert).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(failed.path("attempts").size()).isEqualTo(4);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM workflow_runs WHERE workflow_id = :workflow AND invocation = 'SCHEDULED'")
                .param("workflow", workflow).query(Long.class).single()).isEqualTo(1);
        var history = owner.json("GET", "/api/executions?q=Sales&status=FAILED&days=7", null, 200);
        assertThat(history.path("total").asInt()).isEqualTo(1);
        assertThat(history.path("counts").path("total").asInt()).isEqualTo(2);
        assertThat(owner.json("GET", "/api/executions/" + first, null, 200).path("definition").path("nodes").get(0)
                .path("config").path("url").asText()).endsWith("/source");

        providerRecovered.set(true);
        assertThat(other.request("POST", "/api/executions/" + scheduled + "/resume", Map.of("stepId", primary), null)
                .statusCode()).isEqualTo(404);
        assertThat(owner.request("POST", "/api/executions/" + scheduled + "/resume", Map.of("stepId", primary), null)
                .statusCode()).isEqualTo(204);
        var resumed = await(owner, scheduled, "SUCCEEDED");
        assertThat(activity(resumed, primary).path("attemptCount").asInt()).isEqualTo(4);
        assertThat(activity(resumed, alert).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(activity(resumed, summary).path("status").asText()).isEqualTo("SUCCEEDED");
        var resumedEvent = owner.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity").get(0);
        assertThat(resumedEvent.path("action").asText()).isEqualTo("RUN_RESUMED");
        assertThat(resumedEvent.path("runId").asText()).isEqualTo(scheduled);
        assertThat(resumedEvent.path("stepId").asText()).isEqualTo(primary.toString());
        assertThat(resumedEvent.path("version").asInt()).isEqualTo(2);

        providerRecovered.set(false);
        String canceledId = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        await(owner, canceledId, "WAITING_RETRY");
        assertThat(owner.request("POST", "/api/executions/" + canceledId + "/cancel", null, null).statusCode()).isEqualTo(204);
        var canceled = await(owner, canceledId, "CANCELED");
        assertThat(activity(canceled, primary).path("status").asText()).isEqualTo("CANCELED");
        assertThat(owner.request("POST", "/api/executions/" + canceledId + "/cancel", null, null).statusCode()).isEqualTo(204);
        var canceledEvent = owner.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity").get(0);
        assertThat(canceledEvent.path("action").asText()).isEqualTo("RUN_CANCELED");
        assertThat(canceledEvent.path("runId").asText()).isEqualTo(canceledId);
        assertThat(jdbc.sql("SELECT count(*) FROM workflow_audit_events WHERE run_id = :run AND action = 'RUN_CANCELED'")
                .param("run", UUID.fromString(canceledId)).query(Long.class).single()).isEqualTo(1);
        owner.json("PUT", resource + "/draft", Map.of("revision", 2, "definition", normal), 200);
        var manual = owner.json("POST", resource + "/activate", Map.of("revision", 3), 200);
        assertThat(manual.path("activeVersion").asInt()).isEqualTo(3);
        assertThat(manual.path("nextRunAt").isNull()).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM workflow_schedules WHERE workflow_id = :workflow")
                .param("workflow", workflow).query(Long.class).single()).isZero();
        assertThat(owner.request("DELETE", resource, null, null).statusCode()).isEqualTo(204);
    }

    @Test
    void recurrenceUsesConfiguredTimeZoneAndStartsAfterTheReferenceTime() {
        var daily = new WorkflowTrigger(WorkflowTrigger.Mode.SCHEDULED, WorkflowTrigger.Frequency.DAILY,
                "09:00", "Asia/Kolkata", null);
        var weekly = new WorkflowTrigger(WorkflowTrigger.Mode.SCHEDULED, WorkflowTrigger.Frequency.WEEKLY,
                "09:00", "Asia/Kolkata", DayOfWeek.MONDAY);
        assertThat(daily.nextAfter(Instant.parse("2026-12-07T03:29:59Z"))).isEqualTo(Instant.parse("2026-12-07T03:30:00Z"));
        assertThat(daily.nextAfter(Instant.parse("2026-12-07T03:30:00Z"))).isEqualTo(Instant.parse("2026-12-08T03:30:00Z"));
        assertThat(weekly.nextAfter(Instant.parse("2026-12-07T03:30:00Z"))).isEqualTo(Instant.parse("2026-12-14T03:30:00Z"));
    }

    @Test
    void pauseAndResumeControlsOnlyFutureSchedulesAndPreservesThePauseOnActivation() throws Exception {
        var owner = authenticated("Schedule Owner");
        var other = authenticated("Another Schedule Owner");
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Schedule Controls"), 201);
        UUID workflow = UUID.fromString(created.path("id").asText());
        String resource = "/api/workflows/" + workflow;
        String schedule = resource + "/schedule";
        var zone = ZoneId.of("Asia/Kolkata");
        String time = ZonedDateTime.now(zone).plusHours(2).format(DateTimeFormatter.ofPattern("HH:mm"));
        var trigger = Map.of("mode", "SCHEDULED", "frequency", "DAILY", "time", time, "timeZone", zone.getId());
        UUID source = UUID.randomUUID();
        assertThat(owner.request("PUT", schedule, Map.of("paused", true), null).statusCode()).isEqualTo(409);
        owner.json("PUT", resource + "/draft", Map.of("revision", 0, "definition", Map.of("trigger", trigger,
                "nodes", List.of(apiStep(source, "Fetch Post", FIRST_POST, 24, 24)), "edges", List.of())), 200);
        owner.json("POST", resource + "/activate", Map.of("revision", 1), 200);
        assertThat(other.request("PUT", schedule, Map.of("paused", true), null).statusCode()).isEqualTo(404);
        var paused = owner.json("PUT", schedule, Map.of("paused", true), 200);
        assertThat(paused.path("schedulePaused").asBoolean()).isTrue();
        assertThat(paused.path("nextRunAt").isNull()).isTrue();
        owner.json("PUT", schedule, Map.of("paused", true), 200);
        makeScheduleDue(workflow);
        store.enqueueDue(Instant.now());
        assertThat(jdbc.sql("SELECT count(*) FROM workflow_runs WHERE workflow_id = :id AND invocation = 'SCHEDULED'")
                .param("id", workflow).query(Long.class).single()).isZero();
        String manual = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        assertThat(await(owner, manual, "SUCCEEDED").path("run").path("invocation").asText()).isEqualTo("MANUAL");

        owner.json("PUT", resource + "/draft", Map.of("revision", 1, "definition", Map.of("trigger", trigger,
                "nodes", List.of(apiStep(source, "Updated Post Fetch", FIRST_POST, 24, 24)), "edges", List.of())), 200);
        assertThat(owner.json("POST", resource + "/activate", Map.of("revision", 2), 200).path("schedulePaused").asBoolean()).isTrue();
        var resumed = owner.json("PUT", schedule, Map.of("paused", false), 200);
        assertThat(resumed.path("schedulePaused").asBoolean()).isFalse();
        assertThat(Instant.parse(resumed.path("nextRunAt").asText())).isAfter(Instant.now());
        var audit = owner.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity");
        assertThat(audit.size()).isEqualTo(4);
        assertThat(audit.get(0).path("action").asText()).isEqualTo("SCHEDULE_RESUMED");
        assertThat(audit.get(0).path("version").asInt()).isEqualTo(2);
        assertThat(audit.get(2).path("action").asText()).isEqualTo("SCHEDULE_PAUSED");
        assertThat(audit.get(2).path("actorName").asText()).isEqualTo("Schedule Owner");
        makeScheduleDue(workflow);
        assertThat(await(owner, awaitScheduledRun(workflow), "SUCCEEDED").path("run").path("version").asInt()).isEqualTo(2);
    }

    private void makeScheduleDue(UUID workflow) {
        jdbc.sql("UPDATE workflow_schedules SET next_run_at = now() - interval '1 second' WHERE workflow_id = :id")
                .param("id", workflow).update();
    }

    @Test
    void dashboardCountsRunsAndShowsAuditHistoryOnlyForTheirOwner() throws Exception {
        var owner = authenticated("Dashboard Owner");
        var other = authenticated("Other Dashboard Owner");
        var created = owner.json("POST", "/api/workflows", Map.of("name", "Run Metrics"), 201);
        String resource = "/api/workflows/" + created.path("id").asText();
        UUID source = UUID.randomUUID();
        saveActivateAndRun(owner, resource, 0, Map.of("nodes", List.of(apiStep(source, "Fetch Post", FIRST_POST, 24, 24)),
                "edges", List.of()), "SUCCEEDED");
        saveActivateAndRun(owner, resource, 1, Map.of("nodes", List.of(apiStep(source, "Fetch Missing Post", MISSING_POST, 24, 24)),
                "edges", List.of()), "FAILED");
        var dashboard = owner.json("GET", "/api/executions/dashboard", null, 200);
        var metrics = dashboard.path("metrics");
        assertThat(metrics.path("total").asLong()).isEqualTo(2);
        assertThat(metrics.path("succeeded").asLong()).isEqualTo(1);
        assertThat(metrics.path("failed").asLong()).isEqualTo(1);
        assertThat(metrics.path("averageDurationMs").isIntegralNumber()).isTrue();
        var latest = dashboard.path("recentActivity").get(0);
        assertThat(latest.path("action").asText()).isEqualTo("ACTIVATED");
        assertThat(latest.path("version").asInt()).isEqualTo(2);
        assertThat(latest.path("actorName").asText()).isEqualTo("Dashboard Owner");
        var isolated = other.json("GET", "/api/executions/dashboard", null, 200);
        assertThat(isolated.path("metrics").path("total").asLong()).isZero();
        assertThat(isolated.path("recentActivity").size()).isZero();
    }

    @Test
    void restoresAnOlderVersionAsADraftWithoutChangingTheActiveRunOrSchedule() throws Exception {
        var owner = authenticated("Version History Owner");
        var other = authenticated("Other Version History User");
        UUID workflow = UUID.fromString(owner.json("POST", "/api/workflows", Map.of("name", "Version history"), 201).path("id").asText());
        String resource = "/api/workflows/" + workflow;
        String versions = resource + "/versions";
        assertThat(owner.json("GET", versions, null, 200).path("items").size()).isZero();
        assertThat(new Browser().request("GET", versions, null, null).statusCode()).isEqualTo(401);
        assertThat(other.request("GET", versions, null, null).statusCode()).isEqualTo(404);

        UUID step = UUID.randomUUID();
        String time = ZonedDateTime.now(ZoneId.of("UTC")).plusHours(2).format(DateTimeFormatter.ofPattern("HH:mm"));
        var firstDefinition = Map.of("nodes", List.of(apiStep(step, "Original step", FIRST_POST, 30, 40)),
                "edges", List.of(), "trigger", Map.of("mode", "SCHEDULED", "frequency", "DAILY", "time", time, "timeZone", "UTC"));
        var secondDefinition = Map.of("nodes", List.of(apiStep(step, "Updated step", MISSING_POST, 300, 140)), "edges", List.of());
        var firstRun = saveActivateAndRun(owner, resource, 0, firstDefinition, "SUCCEEDED");
        var secondRun = saveActivateAndRun(owner, resource, 1, secondDefinition, "FAILED");
        assertThat(firstRun.path("run").path("version").asInt()).isEqualTo(1);
        assertThat(secondRun.path("run").path("version").asInt()).isEqualTo(2);

        var firstPage = owner.json("GET", versions + "?size=1", null, 200);
        assertThat(firstPage.path("items").size()).isEqualTo(1);
        assertThat(firstPage.path("items").get(0).path("version").asInt()).isEqualTo(2);
        assertThat(firstPage.path("items").get(0).path("active").asBoolean()).isTrue();
        assertThat(firstPage.path("items").get(0).path("steps").asInt()).isEqualTo(1);
        assertThat(firstPage.path("nextBefore").asInt()).isEqualTo(2);
        var lastPage = owner.json("GET", versions + "?size=1&before=2", null, 200);
        assertThat(lastPage.path("items").get(0).path("version").asInt()).isEqualTo(1);
        assertThat(lastPage.path("items").get(0).path("active").asBoolean()).isFalse();
        assertThat(lastPage.path("items").get(0).path("triggerMode").asText()).isEqualTo("SCHEDULED");
        assertThat(lastPage.path("nextBefore").isNull()).isTrue();
        assertThat(owner.request("GET", versions + "?size=21", null, null).statusCode()).isEqualTo(400);
        var original = owner.json("GET", versions + "/1", null, 200).path("definition");
        assertThat(original.path("nodes").get(0).path("config").path("url").asText()).isEqualTo(FIRST_POST);
        assertThat(other.request("GET", versions + "/1", null, null).statusCode()).isEqualTo(404);
        assertThat(other.request("POST", versions + "/1/restore", Map.of("revision", 2), null).statusCode()).isEqualTo(404);
        assertThat(owner.request("POST", versions + "/1/restore", Map.of("revision", 1), null).statusCode()).isEqualTo(409);
        assertThat(owner.request("POST", versions + "/99/restore", Map.of("revision", 2), null).statusCode()).isEqualTo(404);

        var restored = owner.json("POST", versions + "/1/restore", Map.of("revision", 2), 200);
        assertThat(restored.path("definition")).isEqualTo(original);
        assertThat(restored.path("draftRevision").asInt()).isEqualTo(3);
        assertThat(restored.path("activeVersion").asInt()).isEqualTo(2);
        assertThat(restored.path("activeRevision").asInt()).isEqualTo(2);
        assertThat(restored.path("nextRunAt").isNull()).isTrue();
        assertThat(owner.json("POST", versions + "/1/restore", Map.of("revision", 3), 200).path("draftRevision").asInt()).isEqualTo(3);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM workflow_audit_events
                WHERE workflow_id = :workflow AND action = 'VERSION_RESTORED' AND version = 1
                """).param("workflow", workflow).query(Long.class).single()).isEqualTo(1);
        assertThat(owner.json("GET", "/api/executions/dashboard", null, 200).path("recentActivity").get(0).path("action").asText())
                .isEqualTo("VERSION_RESTORED");

        String stillActive = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        assertThat(await(owner, stillActive, "FAILED").path("run").path("version").asInt()).isEqualTo(2);
        var activated = owner.json("POST", resource + "/activate", Map.of("revision", 3), 200);
        assertThat(activated.path("activeVersion").asInt()).isEqualTo(3);
        assertThat(activated.path("definition")).isEqualTo(original);
        assertThat(activated.path("nextRunAt").isString()).isTrue();
        String rolledBack = owner.json("POST", resource + "/run", null, 202).path("runId").asText();
        assertThat(await(owner, rolledBack, "SUCCEEDED").path("run").path("version").asInt()).isEqualTo(3);
        var past = owner.json("GET", "/api/executions/" + secondRun.path("run").path("id").asText(), null, 200);
        assertThat(past.path("definition")).isEqualTo(secondRun.path("definition"));
        assertThat(owner.json("GET", versions + "/1", null, 200).path("definition")).isEqualTo(original);
        assertThat(owner.json("GET", versions, null, 200).path("items").size()).isEqualTo(3);
        owner.json("DELETE", resource, null, 204);
        assertThat(owner.request("GET", versions, null, null).statusCode()).isEqualTo(404);
    }

    @Test
    void aiCreatesAnEditableManualDraftAndRejectsAnInvalidGraph() throws Exception {
        providerRequests.clear();
        var owner = authenticated("AI Draft Owner");
        var draft = owner.json("POST", "/api/workflows/ai-draft", Map.of("prompt", "Read the sample post and summarize it."), 201);
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("activeVersion").isNull()).isTrue();
        assertThat(draft.path("definition").path("trigger").path("mode").asText()).isEqualTo("MANUAL");
        var steps = draft.path("definition").path("nodes");
        assertThat(steps.get(1).path("config").path("sourceStepId").asText()).isEqualTo(steps.get(0).path("id").asText());
        assertThat(providerRequests.remove().body().path("text").path("format").path("name").asText()).isEqualTo("workflow_draft");
        assertThat(providerRequests).isEmpty();
        String workflow = "/api/workflows/" + draft.path("id").asText();
        assertThat(owner.request("POST", workflow + "/run", null, null).statusCode()).isEqualTo(409);
        assertThat(owner.request("POST", "/api/workflows/ai-draft", Map.of("prompt", "Test an invalid cycle."), null).statusCode()).isEqualTo(422);
        assertThat(providerRequests).hasSize(2);
        providerRequests.clear();
        assertThat(owner.json("GET", "/api/workflows", null, 200).path("total").asLong()).isEqualTo(1);
        owner.json("POST", workflow + "/activate", Map.of("revision", draft.path("draftRevision").asInt()), 200);
        String run = owner.json("POST", workflow + "/run", null, 202).path("runId").asText();
        await(owner, run, "SUCCEEDED");
        providerRequests.clear();
        var advanced = owner.json("POST", "/api/workflows/ai-draft",
                Map.of("prompt", "Extract and classify the post ID with a malformed dependency on the first attempt."), 201);
        var advancedNodes = advanced.path("definition").path("nodes");
        assertThat(advancedNodes.size()).isEqualTo(6);
        assertThat(advancedNodes.get(1).path("type").asText()).isEqualTo("AI_EXTRACT");
        assertThat(advancedNodes.get(1).path("config").path("extractionFields").get(0).path("name").asText()).isEqualTo("post_id");
        assertThat(advancedNodes.get(2).path("config").path("categories").get(1).path("label").asText()).isEqualTo("other");
        var firstRequest = providerRequests.remove().body();
        var correctionRequest = providerRequests.remove().body();
        assertThat(correctionRequest.path("instructions").asText()).contains("previous plan was invalid", "earlier node");
        assertThat(providerRequests).isEmpty();
        var sentSchema = firstRequest.path("text").path("format").path("schema");
        assertThat(sentSchema.path("properties").path("nodes").path("items").path("properties").path("type").path("enum").toString())
                .contains("AI_EXTRACT", "AI_CLASSIFY");
        assertThat(advanced.path("definition").path("edges").size()).isEqualTo(5);
        String advancedResource = "/api/workflows/" + advanced.path("id").asText();
        for (int index = 1; index <= 4; index++) {
            assertThat(advancedNodes.get(index).path("x").asInt()).isGreaterThan(advancedNodes.get(index - 1).path("x").asInt());
        }
        assertThat(advancedNodes.get(4).path("x").asInt()).isEqualTo(advancedNodes.get(5).path("x").asInt());
        assertThat(advancedNodes.get(4).path("y").asInt()).isLessThan(advancedNodes.get(5).path("y").asInt());
        var moved = JSON.readValue(advanced.path("definition").toString(), WorkflowDefinition.class);
        var scrambled = new WorkflowDefinition(moved.nodes().stream().map(node ->
                new WorkflowDefinition.Node(node.id(), node.type(), 0, 0, node.config())).toList(), moved.edges(), moved.trigger());
        var layoutRequest = Map.of("nodes", scrambled.nodes(), "edges", scrambled.edges(), "trigger", scrambled.trigger());
        var rearranged = owner.json("POST", advancedResource + "/layout", layoutRequest, 200);
        assertThat(JSON.readValue(rearranged.toString(), WorkflowDefinition.class)).isEqualTo(moved);
        assertThat(authenticated("Other Layout User").request("POST", advancedResource + "/layout", layoutRequest, null).statusCode()).isEqualTo(404);
        assertThat(owner.json("GET", advancedResource + "/builder", null, 200).path("draftRevision").asInt())
                .isEqualTo(advanced.path("draftRevision").asInt());
        owner.json("POST", advancedResource + "/activate", Map.of("revision", advanced.path("draftRevision").asInt()), 200);
        String advancedRun = owner.json("POST", advancedResource + "/run", null, 202).path("runId").asText();
        var details = await(owner, advancedRun, "SUCCEEDED");
        assertThat(activity(details, UUID.fromString(advancedNodes.get(4).path("id").asText())).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(activity(details, UUID.fromString(advancedNodes.get(5).path("id").asText())).path("status").asText()).isEqualTo("SKIPPED");
    }

    private static Map<String, Object> step(UUID id, String name, String path, int x, int y) {
        return apiStep(id, name, "https://example.com" + path, x, y);
    }

    private static Map<String, Object> apiStep(UUID id, String name, String url, int x, int y) {
        return Map.of("id", id, "type", "API_CALL", "x", x, "y", y,
                "config", Map.of("name", name, "method", "GET", "url", url));
    }

    private static Map<String, Object> providerStep(UUID id, String type, Map<String, ?> config) {
        return Map.of("id", id, "type", type, "x", 260, "y", 36, "config", config);
    }

    private Browser authenticated(String name) throws Exception {
        var browser = new Browser();
        String email = UUID.randomUUID() + "@example.com";
        browser.json("POST", "/api/auth/signup", Map.of("fullName", name, "email", email, "password", PASSWORD,
                "policyVersion", "test-version", "termsAccepted", true), 201);
        String login = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
        assertThat(browser.request("POST", "/api/auth/login", null, login).statusCode()).isEqualTo(204);
        return browser;
    }

    private JsonNode await(Browser browser, String id, String status) throws Exception {
        JsonNode latest = null;
        long until = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < until) {
            latest = browser.json("GET", "/api/executions/" + id, null, 200);
            if (status.equals(latest.path("run").path("status").asText())) return latest;
            Thread.sleep(75);
        }
        throw new AssertionError("Execution did not reach " + status + ": " + latest);
    }

    private String awaitScheduledRun(UUID workflow) throws InterruptedException {
        long until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < until) {
            var run = jdbc.sql("SELECT id FROM workflow_runs WHERE workflow_id = :workflow AND invocation = 'SCHEDULED'")
                    .param("workflow", workflow).query(UUID.class).optional();
            if (run.isPresent()) return run.get().toString();
            Thread.sleep(75);
        }
        throw new AssertionError("Scheduled execution did not start.");
    }

    private static JsonNode activity(JsonNode details, UUID step) {
        for (JsonNode node : details.path("steps")) if (step.toString().equals(node.path("stepId").asText())) return node;
        throw new AssertionError("Step result missing.");
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        private final String host = "http://127.0.0.1:" + port;

        JsonNode json(String method, String path, Map<String, ?> data, int expected) throws Exception {
            var result = request(method, path, data, null);
            assertThat(result.statusCode()).as("%s %s: %s", method, path, result.body()).isEqualTo(expected);
            return result.body().isEmpty() ? null : JSON.readTree(result.body());
        }

        HttpResponse<String> request(String method, String path, Map<String, ?> data, String form) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create(host + path));
            if (!"GET".equals(method)) {
                var csrf = json("GET", "/api/auth/csrf", null, 200);
                builder.header(csrf.path("headerName").asText(), csrf.path("token").asText());
            }
            String body = form != null ? form : data == null ? null : JSON.writeValueAsString(data);
            if (body != null) builder.header("Content-Type", form == null ? "application/json" : "application/x-www-form-urlencoded");
            return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private record ProviderRequest(URI uri, String authorization, String idempotencyKey, JsonNode body) {}

    static class RecordingSpans implements SpanProcessor {
        private final List<SpanData> completed = new CopyOnWriteArrayList<>();

        List<SpanData> forTrace(String traceId) {
            return completed.stream().filter(span -> span.getTraceId().equals(traceId)).toList();
        }

        @Override public void onStart(Context parent, ReadWriteSpan span) {}
        @Override public boolean isStartRequired() { return false; }
        @Override public void onEnd(ReadableSpan span) { completed.add(span.toSpanData()); }
        @Override public boolean isEndRequired() { return true; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubApi {
        @Bean RecordingSpans recordingSpans() { return new RecordingSpans(); }
        @Bean AtomicBoolean providerRecovered() { return new AtomicBoolean(); }
        @Bean BlockingQueue<ProviderRequest> providerRequests() { return new LinkedBlockingQueue<>(); }
        @Bean RestClientCustomizer simulatedProviders(BlockingQueue<ProviderRequest> requests) {
            return builder -> builder.requestInterceptor((request, body, execution) -> {
                var uri = request.getURI();
                if (uri.toString().equals("https://oauth2.googleapis.com/token")) {
                    String form = new String(body, StandardCharsets.UTF_8);
                    String account = form.contains("code=second") || form.contains("refresh_token=refresh-second") ? "second" : "first";
                    String response = form.contains("grant_type=authorization_code")
                            ? "{\"access_token\":\"identity-" + account + "\",\"refresh_token\":\"refresh-" + account
                                + "\",\"scope\":\"openid https://www.googleapis.com/auth/gmail.send\",\"expires_in\":3600}"
                            : "{\"access_token\":\"send-" + account + "\",\"expires_in\":3600}";
                    return providerResponse(response);
                }
                if (uri.toString().equals("https://openidconnect.googleapis.com/v1/userinfo")) {
                    String account = "Bearer identity-second".equals(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)) ? "second" : "first";
                    return providerResponse("{\"email\":\"" + account + "-sender@gmail.com\",\"email_verified\":true}");
                }
                var input = JSON.readTree(body);
                String response = switch (uri.toString()) {
                    case "https://api.openai.com/v1/responses" -> completedAiResponse(input);
                    case "https://api.resend.com/emails" -> "{\"id\":\"simulated-message-id\"}";
                    case "https://gmail.googleapis.com/gmail/v1/users/me/messages/send" -> "{\"id\":\"simulated-gmail-id\"}";
                    default -> throw new java.io.IOException("Unexpected provider request in test.");
                };
                requests.add(new ProviderRequest(uri, request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION),
                        request.getHeaders().getFirst("Idempotency-Key"), input));
                return providerResponse(response);
            });
        }
        private static MockClientHttpResponse providerResponse(String body) {
            var result = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return result;
        }
        private static String completedAiResponse(JsonNode input) {
            var format = input.path("text").path("format");
            String output = switch (format.path("name").asText()) {
                case "workflow_draft" -> {
                    String prompt = input.path("input").asText();
                    if (prompt.contains("invalid cycle")) yield GENERATED_PLAN.replace("\"sourceIndex\":0", "\"sourceIndex\":1");
                    if (prompt.contains("malformed dependency") && !input.path("instructions").asText().contains("previous plan was invalid")) {
                        yield GENERATED_AI_PLAN.replace("\"from\":3,\"outcome\":\"TRUE\"", "\"from\":6,\"outcome\":\"TRUE\"");
                    }
                    yield prompt.contains("Extract and classify") ? GENERATED_AI_PLAN : GENERATED_PLAN;
                }
                case "workflow_activity" -> {
                    if (input.path("instructions").asText().contains("Simulate invalid output")) yield "{\"post_id\":\"wrong type\"}";
                    yield format.path("schema").path("properties").has("label") ? "{\"label\":\"first\"}" : "{\"post_id\":1}";
                }
                default -> "Sales summary from the API.";
            };
            return JSON.writeValueAsString(Map.of("status", "completed", "output", List.of(Map.of("type", "message", "content",
                    List.of(Map.of("type", "output_text", "text", output))))));
        }
        @Bean @Primary HttpActivity testActivity(AtomicBoolean recovered) {
            var parallelReads = new CountDownLatch(2);
            var leftAttempts = new AtomicInteger();
            return (call, bearer) -> switch (call.url()) {
                case AUTHENTICATED_API -> ("HEAD".equals(call.method()) ? API_KEY : ROTATED_KEY).equals(bearer)
                        ? new HttpActivity.Result(200, "{\"authorization\":\"Bearer " + bearer + "\"}", null, false)
                        : new HttpActivity.Result(401, null, "The API did not accept the key.", false);
                case FIRST_POST -> new HttpActivity.Result(200, POST_JSON, null, false);
                case MISSING_POST -> new HttpActivity.Result(404, "{}", "API returned HTTP 404.", false);
                case "https://example.com/decision-source" -> new HttpActivity.Result(200, """
                        {"post":{"id":1,"title":"First post","tags":["news"],"a/b":true,"nullable":null},"unused":"ignored"}
                        """, null, false);
                case "https://example.com/parallel-left", "https://example.com/parallel-right" -> {
                    boolean retry = call.url().endsWith("parallel-left") && leftAttempts.incrementAndGet() == 1;
                    parallelReads.countDown();
                    try {
                        if (!parallelReads.await(3, TimeUnit.SECONDS)) {
                            yield new HttpActivity.Result(500, null, "The other read did not start concurrently.", false);
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        yield new HttpActivity.Result(null, null, "The test read was interrupted.", false);
                    }
                    yield retry ? new HttpActivity.Result(503, null, "Simulate a retry.", true)
                            : new HttpActivity.Result(200, POST_JSON, null, false);
                }
                default -> call.url().endsWith("/transient") && !recovered.get()
                        ? new HttpActivity.Result(503, null, "Test provider unavailable.", true)
                        : new HttpActivity.Result(200, "{\"stub\":true}", null, false);
            };
        }
    }
}
