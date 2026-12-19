package com.flowforgeai.workflow;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_RABBIT_PORT", matches = "[0-9]+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowforge.workflow.rabbit-enabled=true", "flowforge.workflow.run-poll-ms=60000",
        "spring.rabbitmq.username=flowforge_ci", "spring.rabbitmq.password=ci-test-only"
})
class RabbitWorkflowTest {
    @Autowired JdbcClient jdbc;
    @Autowired Workflows workflows;
    @Autowired WorkflowBuilder builder;
    @Autowired ExecutionStore store;
    @Autowired ExecutionJobs worker;

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        ExecutionAccessTest.database(registry);
        registry.add("spring.rabbitmq.port", () -> System.getenv("FLOWFORGE_TEST_RABBIT_PORT"));
    }

    @Test
    void committedRunWakesRabbitWorkerBeforeDatabasePolling() throws Exception {
        UUID owner = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_users (id, full_name, email, google_subject, policy_version)
                VALUES (:id, 'Rabbit Test', :email, :subject, 'test')
                """).param("id", owner).param("email", owner + "@example.com").param("subject", owner.toString()).update();
        UUID workflow = workflows.create(owner, "Rabbit integration test", "").id();
        var config = new WorkflowDefinition.ActivityConfig("Fetch fixture", "GET", "https://jsonplaceholder.typicode.com/posts/1",
                null, null, null, null, null, false, List.of(), null, null);
        var step = new WorkflowDefinition.Node(UUID.randomUUID(), "API_CALL", 24, 24, config);
        builder.save(owner, workflow, 0, new WorkflowDefinition(List.of(step), List.of(), WorkflowTrigger.MANUAL));
        builder.activate(owner, workflow, 1);

        UUID run = store.manual(owner, workflow);
        assertThat(awaitStatus(run)).isEqualTo("SUCCEEDED");
        assertThat(awaitOutboxEmpty(run)).isTrue();
        worker.wake();
        worker.wake();
        assertThat(store.progress(run)).singleElement().satisfies(progress -> {
            assertThat(progress.attempts()).isEqualTo(1);
            assertThat(progress.output()).isEqualTo("{\"id\":1}");
        });
    }

    private boolean awaitOutboxEmpty(UUID run) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        do {
            long count = jdbc.sql("SELECT COUNT(*) FROM workflow_dispatch_outbox WHERE run_id = :run")
                    .param("run", run).query(Long.class).single();
            if (count == 0) return true;
            TimeUnit.MILLISECONDS.sleep(50);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private String awaitStatus(UUID run) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        String status;
        do {
            status = jdbc.sql("SELECT status FROM workflow_runs WHERE id = :run")
                    .param("run", run).query(String.class).single();
            if (!List.of("QUEUED", "RUNNING").contains(status)) return status;
            TimeUnit.MILLISECONDS.sleep(50);
        } while (System.nanoTime() < deadline);
        return status;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubApi {
        @Bean @Primary HttpActivity rabbitFixture() {
            return (call, bearer) -> new HttpActivity.Result(200, "{\"id\":1}", null, false);
        }
    }
}
