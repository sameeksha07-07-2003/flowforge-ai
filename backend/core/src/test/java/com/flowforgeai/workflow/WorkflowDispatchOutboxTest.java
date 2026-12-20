package com.flowforgeai.workflow;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowforge.workflow.rabbit-enabled=true", "flowforge.workflow.outbox-publisher-enabled=false",
        "flowforge.workflow.jobs-enabled=false", "flowforge.workflow.scheduler-enabled=false",
        "spring.rabbitmq.dynamic=false"
})
class WorkflowDispatchOutboxTest {
    @Autowired JdbcClient jdbc;
    @Autowired Workflows workflows;
    @Autowired WorkflowBuilder builder;
    @Autowired ExecutionStore store;
    @Autowired WorkflowDispatchOutbox outbox;
    @Autowired WorkflowTelemetry telemetry;
    @Autowired WorkflowActivityProviders providers;
    @Autowired WorkflowAiActivities ai;
    @Autowired WorkflowDataActivities data;
    @Autowired WorkflowConnections connections;
    @Autowired TransactionTemplate transactions;
    @Autowired(required = false) ExecutionJobs worker;
    @Autowired(required = false) WorkflowScheduleJobs scheduler;
    @Autowired(required = false) WorkflowDispatchRelay autoRelay;

    private UUID owner;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        ExecutionAccessTest.database(registry);
    }

    @BeforeEach
    void createOwner() {
        owner = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_users (id, full_name, email, google_subject, policy_version)
                VALUES (:id, 'Outbox Test', :email, :subject, 'test')
                """).param("id", owner).param("email", owner + "@example.com").param("subject", owner.toString()).update();
    }

    @AfterEach
    void clearPendingTestRuns() {
        jdbc.sql("""
                DELETE FROM workflow_dispatch_outbox WHERE run_id IN (
                    SELECT r.id FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id WHERE w.owner_id = :owner)
                """).param("owner", owner).update();
        jdbc.sql("""
                UPDATE workflow_runs SET status = 'CANCELED', finished_at = CURRENT_TIMESTAMP,
                    lease_token = NULL, lease_until = NULL, next_attempt_at = NULL
                WHERE workflow_id IN (SELECT id FROM workflows WHERE owner_id = :owner)
                    AND status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY')
                """).param("owner", owner).update();
        jdbc.sql("DELETE FROM workflow_schedules WHERE workflow_id IN (SELECT id FROM workflows WHERE owner_id = :owner)")
                .param("owner", owner).update();
    }

    @Test
    void apiOnlyRoleLeavesJobsDurableUntilAPublisherOrWorkerIsAvailable() {
        assertThat(worker).isNull();
        assertThat(scheduler).isNull();
        assertThat(autoRelay).isNull();
        UUID workflow = fixture(WorkflowTrigger.MANUAL).workflow();

        UUID run = store.manual(owner, workflow);
        assertThat(store.manual(owner, workflow)).isEqualTo(run);
        assertThat(pending(run)).isEqualTo(1);
    }

    @Test
    void concurrentTriggersOfOneWorkflowShareOneLiveRunAndNotification() throws Exception {
        UUID workflow = fixture(WorkflowTrigger.MANUAL).workflow();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Callable<UUID>>();
            for (int i = 0; i < 16; i++) tasks.add(() -> store.manual(owner, workflow));
            var runs = new ArrayList<UUID>();
            for (var result : threads.invokeAll(tasks)) runs.add(result.get());
            assertThat(runs).hasSize(16).containsOnly(runs.getFirst());
            assertThat(pending(runs.getFirst())).isEqualTo(1);
            assertThat(jdbc.sql("SELECT count(*) FROM workflow_runs WHERE workflow_id = :workflow")
                    .param("workflow", workflow).query(Long.class).single()).isEqualTo(1);
        }
    }

    @Test
    void oneDatabasePollDrainsABoundedBatchOfAvailableRuns() {
        var runs = new ArrayList<UUID>();
        for (int i = 0; i < ExecutionJobs.MAX_POLL_BATCH + 2; i++) {
            runs.add(store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow()));
        }
        var pollingWorker = new ExecutionJobs(store, (call, bearer) -> new HttpActivity.Result(200, "{}", null, false),
                providers, ai, data, connections, telemetry, 1);

        pollingWorker.runs();
        assertThat(jdbc.sql("SELECT count(*) FROM workflow_runs WHERE id IN (:runs) AND status = 'SUCCEEDED'")
                .param("runs", runs).query(Long.class).single()).isEqualTo(ExecutionJobs.MAX_POLL_BATCH);
        pollingWorker.runs();
        assertThat(jdbc.sql("SELECT count(*) FROM workflow_runs WHERE id IN (:runs) AND status = 'SUCCEEDED'")
                .param("runs", runs).query(Long.class).single()).isEqualTo(runs.size());
    }

    @Test
    void runAndNotificationCommitOrRollBackTogether() {
        UUID workflow = fixture(WorkflowTrigger.MANUAL).workflow();

        UUID rolledBack = transactions.execute(status -> {
            UUID run = store.manual(owner, workflow);
            assertThat(pending(run)).isEqualTo(1);
            status.setRollbackOnly();
            return run;
        });
        assertThat(pending(rolledBack)).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM workflow_runs WHERE id = :run")
                .param("run", rolledBack).query(Long.class).single()).isZero();
        assertThat(pending(store.manual(owner, workflow))).isEqualTo(1);
    }

    @Test
    void oneScheduledOccurrenceCreatesOneOutboxNotification() {
        UUID workflow = fixture(new WorkflowTrigger(WorkflowTrigger.Mode.SCHEDULED,
                WorkflowTrigger.Frequency.DAILY, "09:00", "UTC", null)).workflow();
        jdbc.sql("UPDATE workflow_schedules SET next_run_at = CURRENT_TIMESTAMP - interval '1 minute' WHERE workflow_id = :id")
                .param("id", workflow).update();

        Instant now = Instant.now();
        store.enqueueDue(now);
        store.enqueueDue(now);
        UUID run = jdbc.sql("SELECT id FROM workflow_runs WHERE workflow_id = :id AND invocation = 'SCHEDULED'")
                .param("id", workflow).query(UUID.class).single();
        assertThat(pending(run)).isEqualTo(1);
        String stored = jdbc.sql("SELECT traceparent FROM workflow_runs WHERE id = :id")
                .param("id", run).query(String.class).single();
        assertThat(stored).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
        var notification = outbox.claim(now).orElseThrow();
        assertThat(notification.traceparent()).isEqualTo(stored);
        assertThat(store.claim(now, run).orElseThrow().traceparent()).isEqualTo(stored);
    }

    @Test
    void distinctRelaysClaimDistinctNotifications() throws Exception {
        UUID first = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        UUID second = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        Instant now = Instant.now();
        Callable<WorkflowDispatchOutbox.Notification> claim = () -> outbox.claim(now).orElseThrow();

        try (var threads = Executors.newFixedThreadPool(2)) {
            var futures = threads.invokeAll(List.of(claim, claim));
            var one = futures.get(0).get();
            var two = futures.get(1).get();
            assertThat(List.of(one.runId(), two.runId())).containsExactlyInAnyOrder(first, second);
            assertThat(one.id()).isNotEqualTo(two.id());
            assertThat(outbox.complete(one)).isTrue();
            assertThat(outbox.complete(two)).isTrue();
        }
    }

    @Test
    void expiredPublisherLeaseCanBeRecoveredAndStaleCompletionIsRejected() {
        UUID run = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        Instant now = Instant.now();
        var old = outbox.claim(now).orElseThrow();
        assertThat(old.runId()).isEqualTo(run);
        assertThat(outbox.claim(now)).isEmpty();
        var replacement = outbox.claim(now.plusSeconds(31)).orElseThrow();

        assertThat(replacement.id()).isEqualTo(old.id());
        assertThat(replacement.token()).isNotEqualTo(old.token());
        assertThat(replacement.attempts()).isEqualTo(2);
        outbox.retry(old, now);
        assertThat(outbox.complete(old)).isFalse();
        assertThat(outbox.claim(now.plusSeconds(31))).isEmpty();
        assertThat(outbox.complete(replacement)).isTrue();
    }

    @Test
    void brokerOutageRetainsNotificationAndRetriesWithTheSameMessageId() {
        UUID run = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        List<String> messageIds = new ArrayList<>();
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            messageIds.add(correlation.getId());
            Message message = invocation.getArgument(2);
            assertThat(message.getMessageProperties().getMessageId()).isEqualTo(correlation.getId());
            assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
            assertThat(message.getMessageProperties().getContentType()).isEqualTo(MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
            assertThat(new String(message.getBody(), StandardCharsets.US_ASCII)).isEqualTo(run.toString());
            if (messageIds.size() == 1) throw new AmqpException("Simulated broker outage");
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(""), eq(WorkflowRabbit.READY_QUEUE), any(Message.class), any(CorrelationData.class));
        var relay = new WorkflowDispatchRelay(outbox, rabbit, telemetry);

        relay.publishPending();
        assertThat(pending(run)).isEqualTo(1);
        assertThat(messageIds).hasSize(1);
        makeRetryDue(run);
        relay.publishPending();

        assertThat(pending(run)).isZero();
        assertThat(messageIds).containsExactly(messageIds.getFirst(), messageIds.getFirst());
    }

    @Test
    void negativeConfirmsAndUnroutableMessagesRemainDurable() {
        UUID run = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        List<String> messageIds = new ArrayList<>();
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            messageIds.add(correlation.getId());
            if (messageIds.size() == 1) {
                correlation.getFuture().complete(new CorrelationData.Confirm(false, "nack"));
            } else {
                if (messageIds.size() == 2) correlation.setReturned(new ReturnedMessage(
                        MessageBuilder.withBody(new byte[0]).build(), 312, "NO_ROUTE", "", WorkflowRabbit.READY_QUEUE));
                correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            }
            return null;
        }).when(rabbit).send(eq(""), eq(WorkflowRabbit.READY_QUEUE), any(Message.class), any(CorrelationData.class));
        var relay = new WorkflowDispatchRelay(outbox, rabbit, telemetry);

        relay.publishPending();
        assertThat(pending(run)).isEqualTo(1);
        makeRetryDue(run);
        relay.publishPending();
        assertThat(pending(run)).isEqualTo(1);
        makeRetryDue(run);
        relay.publishPending();
        assertThat(pending(run)).isZero();
        assertThat(messageIds).hasSize(3).containsOnly(messageIds.getFirst());
    }

    @Test
    void databasePollingCompletesRunAndRetiresObsoleteNotification() {
        Fixture fixture = fixture(WorkflowTrigger.MANUAL);
        UUID run = store.manual(owner, fixture.workflow());
        var job = store.claim(Instant.now()).orElseThrow();
        assertThat(job.id()).isEqualTo(run);
        assertThat(job.traceparent()).isNotBlank();
        int attempt = store.beginStep(job, fixture.step(), Instant.now());
        store.finishStep(job, fixture.step(), attempt, ExecutionStore.StepStatus.SUCCEEDED,
                new HttpActivity.Result(200, "{}", null, false), Instant.now(), null);
        store.finish(job, ExecutionStore.RunStatus.SUCCEEDED, null, Instant.now());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);

        new WorkflowDispatchRelay(outbox, rabbit, telemetry).publishPending();

        assertThat(pending(run)).isZero();
        verifyNoInteractions(rabbit);
        assertThat(store.claim(Instant.now())).isEmpty();
    }

    @Test
    void duplicateOrUnknownNotificationCannotClaimAnUnrelatedRun() {
        UUID first = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        UUID second = store.manual(owner, fixture(WorkflowTrigger.MANUAL).workflow());
        Instant now = Instant.now();

        assertThat(store.claim(now, second)).get().extracting(ExecutionStore.Job::id).isEqualTo(second);
        assertThat(store.claim(now, second)).isEmpty();
        assertThat(store.claim(now, UUID.randomUUID())).isEmpty();
        assertThat(store.claim(now)).get().extracting(ExecutionStore.Job::id).isEqualTo(first);
    }

    @Test
    void resumedRunCreatesANewNotificationWithItsExistingIdentity() {
        Fixture fixture = fixture(WorkflowTrigger.MANUAL);
        UUID run = store.manual(owner, fixture.workflow());
        var original = outbox.claim(Instant.now()).orElseThrow();
        assertThat(outbox.complete(original)).isTrue();
        var job = store.claim(Instant.now()).orElseThrow();
        assertThat(job.id()).isEqualTo(run);
        assertThat(job.traceparent()).isEqualTo(original.traceparent()).isNotBlank();
        int attempt = store.beginStep(job, fixture.step(), Instant.now());
        store.finishStep(job, fixture.step(), attempt, ExecutionStore.StepStatus.FAILED,
                new HttpActivity.Result(404, null, "API returned HTTP 404.", false), Instant.now(), null);
        store.finish(job, ExecutionStore.RunStatus.FAILED, "API failed.", Instant.now());

        store.resume(owner, run, fixture.step());

        var resumed = outbox.claim(Instant.now()).orElseThrow();
        assertThat(resumed.runId()).isEqualTo(run);
        assertThat(resumed.id()).isNotEqualTo(original.id());
        assertThat(resumed.traceparent()).isNotBlank().isNotEqualTo(original.traceparent());
        assertThat(store.claim(Instant.now(), run).orElseThrow().traceparent()).isEqualTo(resumed.traceparent());
        assertThat(store.progress(run)).singleElement().satisfies(step -> {
            assertThat(step.attempts()).isEqualTo(1);
            assertThat(step.status()).isEqualTo(ExecutionStore.StepStatus.PENDING);
        });
    }

    private Fixture fixture(WorkflowTrigger trigger) {
        UUID workflow = workflows.create(owner, "Outbox integration test", "").id();
        var config = new WorkflowDefinition.ActivityConfig("Fetch fixture", "GET", "https://jsonplaceholder.typicode.com/posts/1",
                null, null, null, null, null, false, List.of(), null, null, List.of(), List.of());
        var step = new WorkflowDefinition.Node(UUID.randomUUID(), "API_CALL", 24, 24, config);
        builder.save(owner, workflow, 0, new WorkflowDefinition(List.of(step), List.of(), trigger));
        builder.activate(owner, workflow, 1);
        return new Fixture(workflow, step.id());
    }

    private long pending(UUID run) {
        return jdbc.sql("SELECT COUNT(*) FROM workflow_dispatch_outbox WHERE run_id = :run")
                .param("run", run).query(Long.class).single();
    }

    private void makeRetryDue(UUID run) {
        jdbc.sql("UPDATE workflow_dispatch_outbox SET available_at = CURRENT_TIMESTAMP - interval '1 second' WHERE run_id = :run")
                .param("run", run).update();
    }

    private record Fixture(UUID workflow, UUID step) {}
}
