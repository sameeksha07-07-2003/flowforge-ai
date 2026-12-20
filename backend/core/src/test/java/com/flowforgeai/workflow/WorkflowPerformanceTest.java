package com.flowforgeai.workflow;

import java.net.CookieManager;
import java.lang.management.ManagementFactory;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.flowforgeai.FlowForgeApplication;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opt-in, closed local benchmark. Real HTTP authentication, PostgreSQL, worker scheduling,
 * and RabbitMQ are exercised; external HTTP responses have a fixed simulated delay.
 */
@EnabledIfEnvironmentVariable(named = "FLOWFORGE_RUN_PERFORMANCE_TESTS", matches = "true")
@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
class WorkflowPerformanceTest {
    private static final int USERS = 5;
    private static final int RUNS_PER_USER = 10;
    private static final int ACTIVITY_DELAY_MS = 100;
    private static final JsonMapper JSON = new JsonMapper();

    @Test
    void databasePollingBurst() throws Exception {
        try (var api = start("api", false, false);
             var worker = start("worker", true, false)) {
            measure("database-one-worker", api);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_RABBIT_PORT", matches = "[0-9]+")
    void brokerBurstScalesAcrossWorkers() throws Exception {
        try (var api = start("api", false, true);
             var worker = start("worker-one", true, true)) {
            measure("rabbit-one-worker", api);
            double beforeScale = claims(worker);
            assertThat(beforeScale).isEqualTo(USERS * RUNS_PER_USER);
            try (var second = start("worker-two", true, true)) {
                measure("rabbit-two-workers", api);
                double firstCount = claims(worker) - beforeScale;
                double secondCount = claims(second);
                assertThat(firstCount).isPositive();
                assertThat(secondCount).isPositive();
                assertThat(firstCount + secondCount).isEqualTo(USERS * RUNS_PER_USER);
                System.out.printf(Locale.ROOT, "FLOWFORGE_BENCHMARK worker_one_claims=%.0f worker_two_claims=%.0f%n",
                        firstCount, secondCount);
                double firstBefore = claims(worker);
                double secondBefore = claims(second);
                try (var third = start("worker-three", true, true)) {
                    measure("rabbit-three-workers", api);
                    double first = claims(worker) - firstBefore;
                    double secondWorker = claims(second) - secondBefore;
                    double thirdWorker = claims(third);
                    assertThat(first).isPositive();
                    assertThat(secondWorker).isPositive();
                    assertThat(thirdWorker).isPositive();
                    assertThat(first + secondWorker + thirdWorker).isEqualTo(USERS * RUNS_PER_USER);
                    System.out.printf(Locale.ROOT,
                            "FLOWFORGE_BENCHMARK worker_one_claims=%.0f worker_two_claims=%.0f worker_three_claims=%.0f%n",
                            first, secondWorker, thirdWorker);
                }
            }
        }
    }

    @Test
    void workflowCrudLatency() throws Exception {
        try (var api = start("crud-api", false, false);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            api.getBean(JdbcClient.class).sql("DELETE FROM request_rate_limits").update();
            int port = api.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
            var clients = new ArrayList<Browser>();
            var futures = new ArrayList<Future<List<CrudTiming>>>();
            try {
                for (int user = 0; user < USERS; user++) {
                    var browser = new Browser(port);
                    clients.add(browser);
                    browser.signIn();
                }
                for (var browser : clients) {
                    futures.add(executor.submit(() -> {
                        var results = new ArrayList<CrudTiming>();
                        for (int index = 0; index < RUNS_PER_USER; index++) {
                            long start = System.nanoTime();
                            var created = browser.request("POST", "/api/workflows", Map.of("name", "CRUD test " + index), false, 201);
                            results.add(new CrudTiming("create", elapsedMs(start)));
                            String resource = "/api/workflows/" + created.path("id").asText();
                            start = System.nanoTime();
                            browser.request("GET", resource + "/builder", null, false, 200);
                            results.add(new CrudTiming("read", elapsedMs(start)));
                            start = System.nanoTime();
                            browser.request("PATCH", resource, Map.of("name", "Updated", "revision", created.path("revision").asInt()), false, 200);
                            results.add(new CrudTiming("update", elapsedMs(start)));
                            start = System.nanoTime();
                            browser.request("DELETE", resource, null, false, 204);
                            results.add(new CrudTiming("delete", elapsedMs(start)));
                        }
                        return results;
                    }));
                }
                var timings = new ArrayList<CrudTiming>();
                for (var future : futures) timings.addAll(future.get(45, TimeUnit.SECONDS));
                assertThat(timings).hasSize(USERS * RUNS_PER_USER * 4);
                for (String operation : List.of("create", "read", "update", "delete")) {
                    var values = timings.stream().filter(timing -> timing.operation().equals(operation)).map(CrudTiming::milliseconds).toList();
                    System.out.printf(Locale.ROOT, "FLOWFORGE_CRUD operation=%s requests=%d p50=%.2fms p95=%.2fms%n",
                            operation, values.size(), percentile(values, 50), percentile(values, 95));
                }
            } finally {
                clients.forEach(Browser::close);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_RUN_FAULT_TESTS", matches = "true")
    void workerProcessCrashRecoversOnlyReplayableActivity(@TempDir Path directory) throws Exception {
        try (var api = start("api", false, false);
             var browser = new Browser(api.getEnvironment().getRequiredProperty("local.server.port", Integer.class))) {
            UUID owner = browser.signIn();
            UUID safe = createRun(api, browser, owner, "GET");
            UUID unsafe = createRun(api, browser, owner, "POST");
            List<UUID> runs = List.of(safe, unsafe);
            JdbcClient jdbc = api.getBean(JdbcClient.class);
            var victims = new ArrayList<Process>();
            long killed;
            try {
                victims.add(startCrashWorker(directory, "first"));
                victims.add(startCrashWorker(directory, "second"));
                long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
                long running;
                do {
                    running = jdbc.sql("SELECT count(*) FROM workflow_run_steps WHERE run_id IN (:runs) AND status = 'RUNNING'")
                            .param("runs", runs).query(Long.class).single();
                    if (running == 2) break;
                    assertThat(victims).allMatch(Process::isAlive);
                    Thread.sleep(50);
                } while (System.nanoTime() < deadline);
                assertThat(running).as("Both workers reached an unfinished activity").isEqualTo(2);
                killed = System.nanoTime();
            } finally {
                for (var victim : victims) victim.destroyForcibly();
                for (var victim : victims) assertThat(victim.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }

            // No lease timestamp is edited. The surviving worker waits for the actual lease to expire.
            try (var survivor = start("survivor", true, false)) {
                var timings = awaitRuns(jdbc, runs);
                assertThat(timings).anyMatch(t -> t.id().equals(safe) && t.status().equals("SUCCEEDED"))
                        .anyMatch(t -> t.id().equals(unsafe) && t.status().equals("NEEDS_REVIEW"));
                var store = api.getBean(ExecutionStore.class);
                assertThat(store.progress(safe)).anyMatch(p -> p.status() == ExecutionStore.StepStatus.SUCCEEDED && p.attempts() == 2);
                assertThat(store.progress(unsafe)).singleElement().satisfies(p -> {
                    assertThat(p.status()).isEqualTo(ExecutionStore.StepStatus.NEEDS_REVIEW);
                    assertThat(p.attempts()).isEqualTo(1);
                });
                System.out.printf(Locale.ROOT,
                        "FLOWFORGE_FAULT worker_processes_killed=2 safe_get=SUCCEEDED safe_attempts=2 "
                                + "unsafe_post=NEEDS_REVIEW unsafe_attempts=1 recovery_wall=%.2fs%n",
                        (System.nanoTime() - killed) / 1_000_000_000.0);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_RUN_FAULT_TESTS", matches = "true")
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_BROKER_OFFLINE", matches = "true")
    @EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_RABBIT_PORT", matches = "[0-9]+")
    void brokerOfflineFallsBackToDatabase() throws Exception {
        int port = Integer.parseInt(System.getenv("FLOWFORGE_TEST_RABBIT_PORT"));
        assertThatThrownBy(() -> {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            }
        }).isInstanceOf(IOException.class);
        try (var api = start("offline-api", false, true);
             var worker = start("offline-worker", true, true)) {
            measure("rabbit-offline-database-fallback", api);
            var claims = worker.getBean(MeterRegistry.class).find("flowforge.workflow.claims")
                    .tag("source", "DATABASE").tag("previous_status", "QUEUED").counter();
            assertThat(claims).isNotNull();
            assertThat(claims.count()).isEqualTo(USERS * RUNS_PER_USER);
            var retries = api.getBean(MeterRegistry.class).find("flowforge.workflow.dispatch").tag("outcome", "RETRY").timer();
            assertThat(retries).isNotNull();
            assertThat(retries.count()).isPositive();
            System.out.printf(Locale.ROOT, "FLOWFORGE_FAULT broker_offline=true database_claims=%.0f dispatch_retries=%d%n",
                    claims.count(), retries.count());
        }
    }

    private static ConfigurableApplicationContext start(String role, boolean worker, boolean broker) {
        return start(role, worker, broker, StubActivity.class);
    }

    private static double claims(ConfigurableApplicationContext worker) {
        return worker.getBean(MeterRegistry.class).find("flowforge.workflow.claims")
                .tag("previous_status", "QUEUED").counters().stream().mapToDouble(Counter::count).sum();
    }

    private static ConfigurableApplicationContext start(String role, boolean worker, boolean broker, Class<?> fixture) {
        var properties = new ArrayList<>(List.of(
                "spring.application.name=flowforge-benchmark-" + role,
                "server.port=0", "server.address=127.0.0.1", "management.server.port=-1",
                "management.tracing.export.enabled=false", "management.metrics.use-global-registry=false",
                "spring.datasource.url=" + System.getenv("FLOWFORGE_TEST_DB_URL"),
                "spring.datasource.username=" + System.getenv("FLOWFORGE_TEST_DB_USER"),
                "spring.datasource.password=" + System.getenv("FLOWFORGE_TEST_DB_PASSWORD"),
                "flowforge.auth.secure-cookies=false", "flowforge.auth.policy-version=benchmark",
                "flowforge.auth.google-client-id=", "flowforge.auth.google-client-secret=",
                "flowforge.workflow.jobs-enabled=" + worker, "flowforge.workflow.scheduler-enabled=false",
                "flowforge.workflow.rabbit-enabled=" + broker,
                "flowforge.workflow.outbox-publisher-enabled=" + (broker && !worker),
                "flowforge.workflow.run-poll-ms=1000", "flowforge.workflow.outbox-poll-ms=250",
                "flowforge.workflow.allowed-http-hosts=jsonplaceholder.typicode.com",
                "flowforge.workflow.openai-key=", "flowforge.workflow.cloudflare-token=",
                "flowforge.workflow.resend-key=", "flowforge.workflow.resend-fallback-key="));
        if (broker) {
            properties.addAll(List.of("spring.rabbitmq.host=127.0.0.1",
                    "spring.rabbitmq.port=" + System.getenv("FLOWFORGE_TEST_RABBIT_PORT"),
                    "spring.rabbitmq.username=flowforge_ci", "spring.rabbitmq.password=ci-test-only"));
        }
        return new SpringApplicationBuilder(FlowForgeApplication.class, fixture)
                .registerShutdownHook(false)
                .initializers(context -> TestPropertyValues.of(properties).applyTo(context))
                .run();
    }

    private static UUID createRun(ConfigurableApplicationContext api, Browser browser, UUID owner, String method) throws Exception {
        UUID workflow = api.getBean(Workflows.class).create(owner, "Crash fixture " + method, "").id();
        WorkflowBuilder builder = api.getBean(WorkflowBuilder.class);
        builder.save(owner, workflow, 0, definition(method));
        builder.activate(owner, workflow, 1);
        return UUID.fromString(browser.request("POST", "/api/workflows/" + workflow + "/run", null, false, 202)
                .path("runId").asText());
    }

    private static Process startCrashWorker(Path directory, String name) throws IOException {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path arguments = directory.resolve(name + ".args");
        Files.writeString(arguments, "-cp\n\"" + classpath.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\"\n" + CrashWorker.class.getName() + "\n");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "@" + arguments)
                .redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile());
        process.environment().put("FLOWFORGE_TEST_CRASH_CHILD", "true");
        return process.start();
    }

    private static void measure(String name, ConfigurableApplicationContext api) throws Exception {
        JdbcClient jdbc = api.getBean(JdbcClient.class);
        Workflows workflows = api.getBean(Workflows.class);
        WorkflowBuilder builder = api.getBean(WorkflowBuilder.class);
        int port = api.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        var clients = new ArrayList<Browser>();
        var workload = new ArrayList<WorkItem>();
        try {
            // Every benchmark uses isolated synthetic accounts. Separate setup budgets from the timed workload.
            jdbc.sql("DELETE FROM request_rate_limits").update();
            for (int user = 0; user < USERS; user++) {
                var browser = new Browser(port);
                clients.add(browser);
                UUID owner = browser.signIn();
                for (int item = 0; item < RUNS_PER_USER; item++) {
                    UUID workflow = workflows.create(owner, "Benchmark " + item, "").id();
                    builder.save(owner, workflow, 0, definition());
                    builder.activate(owner, workflow, 1);
                    workload.add(new WorkItem(browser, workflow));
                }
            }

            var receipts = new ArrayList<Receipt>();
            var gate = new CountDownLatch(1);
            long started;
            long cpuStart;
            var heapPeak = new AtomicLong(heapUsed());
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = new ArrayList<Future<Receipt>>();
                for (var item : workload) {
                    futures.add(executor.submit(() -> {
                        gate.await();
                        long requestStart = System.nanoTime();
                        var run = item.browser().request("POST", "/api/workflows/" + item.workflow() + "/run", null, false, 202);
                        return new Receipt(UUID.fromString(run.path("runId").asText()),
                                (System.nanoTime() - requestStart) / 1_000_000.0);
                    }));
                }
                started = System.nanoTime();
                cpuStart = processCpuTime();
                gate.countDown();
                for (var future : futures) receipts.add(future.get(15, TimeUnit.SECONDS));
            }
            List<UUID> runIds = receipts.stream().map(Receipt::run).toList();
            assertThat(runIds).doesNotHaveDuplicates().hasSize(USERS * RUNS_PER_USER);
            List<RunTiming> timings = awaitRuns(jdbc, runIds, heapPeak);
            double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
            long cpuNanos = processCpuTime() - cpuStart;
            assertThat(timings).allMatch(timing -> "SUCCEEDED".equals(timing.status()));
            var attempts = jdbc.sql("""
                    SELECT count(*) AS activities, sum(attempt_count) AS attempts
                    FROM workflow_run_steps WHERE run_id IN (:runs)
                    """).param("runs", runIds).query((rs, row) -> new AttemptCounts(
                    rs.getLong("activities"), rs.getLong("attempts"))).single();
            assertThat(attempts.activities()).isEqualTo(runIds.size() * 3L);
            assertThat(attempts.attempts()).isEqualTo(attempts.activities());
            var requests = receipts.stream().map(Receipt::requestMs).toList();
            var queue = timings.stream().map(RunTiming::queueMs).toList();
            var elapsed = timings.stream().map(RunTiming::elapsedMs).toList();
            System.out.printf(Locale.ROOT,
                    "FLOWFORGE_BENCHMARK name=%s runs=%d activities=%d throughput=%.2f/s wall=%.2fs "
                            + "http_p50=%.2fms http_p95=%.2fms queue_p95=%.2fms execution_p95=%.2fms "
                            + "jvm_cpu_ms=%.2f observed_heap_peak_mib=%.2f%n",
                    name, runIds.size(), attempts.activities(), runIds.size() / seconds, seconds,
                    percentile(requests, 50), percentile(requests, 95), percentile(queue, 95), percentile(elapsed, 95),
                    cpuNanos / 1_000_000.0, heapPeak.get() / 1_048_576.0);
        } finally {
            clients.forEach(Browser::close);
        }
    }

    private static List<RunTiming> awaitRuns(JdbcClient jdbc, List<UUID> ids) throws InterruptedException {
        return awaitRuns(jdbc, ids, new AtomicLong());
    }

    private static List<RunTiming> awaitRuns(JdbcClient jdbc, List<UUID> ids, AtomicLong heapPeak) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
        List<RunTiming> timings;
        do {
            heapPeak.accumulateAndGet(heapUsed(), Math::max);
            timings = jdbc.sql("""
                    SELECT id, status, extract(epoch FROM (started_at - created_at)) * 1000 AS queue_ms,
                        extract(epoch FROM (finished_at - created_at)) * 1000 AS elapsed_ms
                    FROM workflow_runs WHERE id IN (:ids)
                    """).param("ids", ids).query((rs, row) -> new RunTiming(rs.getObject("id", UUID.class), rs.getString("status"),
                    rs.getDouble("queue_ms"), rs.getDouble("elapsed_ms"))).list();
            if (timings.size() == ids.size() && timings.stream().noneMatch(timing ->
                    List.of("QUEUED", "RUNNING", "WAITING_RETRY").contains(timing.status()))) return timings;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The workload did not finish within 75 seconds.");
    }

    private static double percentile(List<Double> values, int rank) {
        var sorted = values.stream().sorted().toList();
        int index = (int) Math.ceil(sorted.size() * rank / 100.0) - 1;
        return sorted.get(Math.max(0, index));
    }

    private static long processCpuTime() {
        return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
    }

    private static long heapUsed() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static double elapsedMs(long started) {
        return (System.nanoTime() - started) / 1_000_000.0;
    }

    private static WorkflowDefinition definition() {
        return definition("GET");
    }

    private static WorkflowDefinition definition(String method) {
        UUID source = UUID.randomUUID(), transform = UUID.randomUUID(), condition = UUID.randomUUID();
        var fetch = new WorkflowDefinition.ActivityConfig("Test response", method, "https://jsonplaceholder.typicode.com/posts/1",
                null, null, null, null, null, false, List.of(), null, null, List.of(), List.of());
        var mapping = new WorkflowDefinition.ActivityConfig("Extract ID", null, null, source, null, null, null, null,
                false, List.of(new WorkflowDefinition.FieldMapping("/id", "postId")), null, null, List.of(), List.of());
        var rule = new WorkflowDefinition.ActivityConfig("Verify ID", null, null, transform, null, null, null, null,
                false, List.of(), new WorkflowDefinition.ConditionRule("/postId", "EQ", "NUMBER", "1"), null, List.of(), List.of());
        return new WorkflowDefinition(List.of(
                new WorkflowDefinition.Node(source, "API_CALL", 24, 24, fetch),
                new WorkflowDefinition.Node(transform, "DATA_PROCESS", 240, 24, mapping),
                new WorkflowDefinition.Node(condition, "CONDITION", 480, 24, rule)),
                List.of(new WorkflowDefinition.Edge(source, transform, WorkflowDefinition.Outcome.SUCCESS),
                        new WorkflowDefinition.Edge(transform, condition, WorkflowDefinition.Outcome.SUCCESS)), WorkflowTrigger.MANUAL);
    }

    private static final class Browser implements AutoCloseable {
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(
                new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        private final String origin;
        private String csrfHeader;
        private String csrfToken;

        Browser(int port) { origin = "http://127.0.0.1:" + port; }

        UUID signIn() throws Exception {
            String email = UUID.randomUUID() + "@example.com";
            String password = "T7!fixture-benchmark";
            refreshCsrf();
            request("POST", "/api/auth/signup", Map.of("fullName", "Benchmark User", "email", email,
                    "password", password, "policyVersion", "benchmark", "termsAccepted", true), false, 201);
            refreshCsrf();
            String credentials = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            request("POST", "/api/auth/login", credentials, true, 204);
            refreshCsrf();
            return UUID.fromString(request("GET", "/api/auth/me", null, false, 200).path("id").asText());
        }

        private void refreshCsrf() throws Exception {
            var csrf = request("GET", "/api/auth/csrf", null, false, 200);
            csrfHeader = csrf.path("headerName").asText();
            csrfToken = csrf.path("token").asText();
        }

        JsonNode request(String method, String path, Object data, boolean form, int expected) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(15));
            if (!"GET".equals(method)) request.header(csrfHeader, csrfToken);
            String body = data == null ? null : form ? (String) data : JSON.writeValueAsString(data);
            if (body != null) request.header("Content-Type", form ? "application/x-www-form-urlencoded" : "application/json");
            var response = client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("%s %s", method, path).isEqualTo(expected);
            return response.body().isEmpty() ? null : JSON.readTree(response.body());
        }

        @Override public void close() { client.close(); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubActivity {
        @Bean @Primary HttpActivity benchmarkActivity() {
            return (call, bearer) -> {
                try {
                    Thread.sleep(ACTIVITY_DELAY_MS);
                    return new HttpActivity.Result(200, "{\"id\":1}", null, false);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return new HttpActivity.Result(null, null, "Fixture interrupted.", false);
                }
            };
        }
    }

    /** Launch only in a disposable child JVM so the parent can terminate a real worker process. */
    public static class CrashWorker {
        public static void main(String[] args) throws InterruptedException {
            if (!"true".equals(System.getenv("FLOWFORGE_TEST_CRASH_CHILD"))) throw new IllegalStateException("Use the fault test.");
            try (var context = start("crash-worker", true, false, BlockingActivity.class)) {
                new CountDownLatch(1).await();
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BlockingActivity {
        @Bean @Primary HttpActivity crashFixture() {
            return (call, bearer) -> {
                try {
                    Thread.sleep(Duration.ofSeconds(60));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                return new HttpActivity.Result(500, null, "The crash test did not terminate this fixture.", false);
            };
        }
    }

    private record WorkItem(Browser browser, UUID workflow) {}
    private record Receipt(UUID run, double requestMs) {}
    private record RunTiming(UUID id, String status, double queueMs, double elapsedMs) {}
    private record AttemptCounts(long activities, long attempts) {}
    private record CrudTiming(String operation, double milliseconds) {}
}
