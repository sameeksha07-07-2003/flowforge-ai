package com.flowforgeai.workflow;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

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
    @Autowired RabbitTemplate rabbit;
    @Autowired RabbitAdmin admin;
    @MockitoSpyBean ExecutionJobs worker;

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
                null, null, null, null, null, false, List.of(), null, null, List.of(), List.of());
        var step = new WorkflowDefinition.Node(UUID.randomUUID(), "API_CALL", 24, 24, config);
        builder.save(owner, workflow, 0, new WorkflowDefinition(List.of(step), List.of(), WorkflowTrigger.MANUAL));
        builder.activate(owner, workflow, 1);

        UUID run = store.manual(owner, workflow);
        assertThat(awaitStatus(run)).isEqualTo("SUCCEEDED");
        assertThat(awaitOutboxEmpty(run)).isTrue();
        UUID notification = UUID.randomUUID();
        publish(notification, run.toString(), MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        publish(notification, run.toString(), MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        verify(worker, timeout(10_000).times(3)).wake(run);
        assertThat(store.progress(run)).singleElement().satisfies(progress -> {
            assertThat(progress.attempts()).isEqualTo(1);
            assertThat(progress.output()).isEqualTo("{\"id\":1}");
        });
    }

    @Test
    void invalidAndSerializedMessagesAreDeadLetteredWithoutExecutingWork() throws Exception {
        UUID malformed = UUID.randomUUID();
        publish(malformed, "not a run id", MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        assertDeadLetter(malformed, "rejected");

        UUID serialized = UUID.randomUUID();
        publish(serialized, UUID.randomUUID().toString(), MessageProperties.CONTENT_TYPE_SERIALIZED_OBJECT);
        assertDeadLetter(serialized, "rejected");
        verify(worker, never()).wake(any(UUID.class));
    }

    @Test
    void temporaryConsumerFailuresAreRetriedWithDelayAndThenAcknowledged() throws Exception {
        UUID run = UUID.randomUUID();
        var attempts = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (attempts.incrementAndGet() < 3) throw new TransientDataAccessResourceException("Simulated outage");
            invocation.callRealMethod();
            recovered.countDown();
            return null;
        }).when(worker).wake(run);

        long started = System.nanoTime();
        publish(UUID.randomUUID(), run.toString(), MessageProperties.CONTENT_TYPE_TEXT_PLAIN);

        assertThat(recovered.await(15, TimeUnit.SECONDS)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofSeconds(2));
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(rabbit.receive(WorkflowRabbit.DEAD_QUEUE, 500)).isNull();
    }

    @Test
    void repeatedConsumerFailureExhaustsBrokerDeliveryLimit() throws Exception {
        UUID run = UUID.randomUUID();
        UUID notification = UUID.randomUUID();
        doThrow(new TransientDataAccessResourceException("Simulated persistent outage")).when(worker).wake(run);

        publish(notification, run.toString(), MessageProperties.CONTENT_TYPE_TEXT_PLAIN);

        Message dead = assertDeadLetter(notification, "delivery_limit");
        assertThat(new String(dead.getBody(), StandardCharsets.US_ASCII)).isEqualTo(run.toString());
        verify(worker, times(WorkflowRabbit.DELIVERY_LIMIT + 1)).wake(run);
    }

    @Test
    void deadLetterIsRetainedWhenItsDestinationIsTemporarilyUnavailable() throws Exception {
        var binding = new Binding(WorkflowRabbit.DEAD_QUEUE, Binding.DestinationType.QUEUE,
                WorkflowRabbit.DEAD_EXCHANGE, WorkflowRabbit.DEAD_QUEUE, null);
        UUID notification = UUID.randomUUID();
        admin.removeBinding(binding);
        try {
            publish(notification, "invalid", MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
            assertThat(rabbit.receive(WorkflowRabbit.DEAD_QUEUE, 1000)).isNull();
        } finally {
            admin.declareBinding(binding);
        }
        // The default broker confirm timeout for dead-letter transfers is three minutes.
        // CI shortens it so the same test completes quickly on its disposable broker.
        assertDeadLetter(notification, "rejected", 210_000);
    }

    private void publish(UUID notification, String body, String contentType) throws Exception {
        var correlation = new CorrelationData(notification.toString());
        var message = MessageBuilder.withBody(body.getBytes(StandardCharsets.US_ASCII))
                .setMessageId(notification.toString()).setContentType(contentType)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build();
        rabbit.send("", WorkflowRabbit.READY_QUEUE, message, correlation);
        assertThat(correlation.getFuture().get(5, TimeUnit.SECONDS).ack()).isTrue();
        assertThat(correlation.getReturned()).isNull();
    }

    private Message assertDeadLetter(UUID expected, String reason) {
        return assertDeadLetter(expected, reason, 20_000);
    }

    private Message assertDeadLetter(UUID expected, String reason, long timeoutMs) {
        Message dead = rabbit.receive(WorkflowRabbit.DEAD_QUEUE, timeoutMs);
        assertThat(dead).isNotNull();
        assertThat(dead.getMessageProperties().getMessageId()).isEqualTo(expected.toString());
        assertThat(dead.getMessageProperties().getXDeathHeader()).anySatisfy(death ->
                assertThat(death.get("reason").toString()).isEqualTo(reason));
        return dead;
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
