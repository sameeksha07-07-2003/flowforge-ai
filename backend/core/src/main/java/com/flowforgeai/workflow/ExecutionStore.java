package com.flowforgeai.workflow;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import io.opentelemetry.context.Context;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
class ExecutionStore {
    static final String LIVE = "'QUEUED', 'RUNNING', 'WAITING_RETRY'";
    static final int MAX_STEP_RETRIES = 2;
    private static final int LEASE_SECONDS = 20;
    private static final String UNKNOWN_OUTCOME = "The worker stopped before saving the activity result. Check the external service before running this action again.";
    private static final String OWNED = "id = :run AND status = 'RUNNING' AND lease_token = :token AND lease_until > :now";
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final WorkflowDispatchOutbox outbox;
    private final WorkflowTelemetry telemetry;
    private final WorkflowAudit audit;

    ExecutionStore(JdbcClient jdbc, JsonMapper json, WorkflowDispatchOutbox outbox, WorkflowTelemetry telemetry, WorkflowAudit audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.outbox = outbox;
        this.telemetry = telemetry;
        this.audit = audit;
    }

    @Transactional
    public UUID manual(UUID owner, UUID workflow) {
        var active = jdbc.sql("""
                SELECT id, active_version FROM workflows
                WHERE id = :workflow AND owner_id = :owner AND deleted_at IS NULL FOR UPDATE
                """).param("workflow", workflow).param("owner", owner)
                .query((rs, row) -> new Active(rs.getObject("active_version", Integer.class)))
                .optional().orElseThrow(WorkflowController::unavailable);
        if (active.version() == null) throw conflict("Activate a workflow version before running it.");
        return live(workflow).orElseGet(() -> enqueue(workflow, active.version(), null, Instant.now(), false));
    }

    @Transactional
    public void enqueueDue(Instant now) {
        var due = jdbc.sql("""
                SELECT w.id, s.version, s.next_run_at, v.definition::text
                FROM workflow_schedules s
                JOIN workflows w ON w.id = s.workflow_id AND w.active_version = s.version
                JOIN workflow_versions v ON v.workflow_id = s.workflow_id AND v.version = s.version
                WHERE NOT s.paused AND s.next_run_at <= :now AND w.deleted_at IS NULL AND w.status = 'ACTIVE'
                ORDER BY s.next_run_at LIMIT 20 FOR UPDATE OF w SKIP LOCKED
                """).param("now", timestamp(now)).query((rs, row) -> new Schedule(rs.getObject("id", UUID.class),
                rs.getInt("version"), instant(rs, "next_run_at"), definition(rs.getString("definition")))).list();
        for (var schedule : due) {
            boolean busy = live(schedule.workflow()).isPresent();
            enqueue(schedule.workflow(), schedule.version(), schedule.dueAt(), now, busy);
            jdbc.sql("UPDATE workflow_schedules SET next_run_at = :next WHERE workflow_id = :id")
                    .param("next", timestamp(schedule.definition().trigger().nextAfter(now))).param("id", schedule.workflow()).update();
        }
    }

    private UUID enqueue(UUID workflow, int version, Instant due, Instant now, boolean skip) {
        UUID id = UUID.randomUUID();
        RunStatus status = skip ? RunStatus.SKIPPED : RunStatus.QUEUED;
        try (var trace = telemetry.start(due == null ? "workflow.enqueue.manual" : "workflow.enqueue.scheduled",
                due == null ? Context.current() : Context.root(), id)) {
            int inserted = jdbc.sql("""
                    INSERT INTO workflow_runs (id, workflow_id, version, invocation, scheduled_at, status, created_at, finished_at, detail, traceparent)
                    VALUES (:id, :workflow, :version, :invocation, :scheduled, :status, :now, :finished, :detail, :traceparent)
                    ON CONFLICT (workflow_id, scheduled_at) DO NOTHING
                    """).param("id", id).param("workflow", workflow).param("version", version)
                    .param("invocation", due == null ? "MANUAL" : "SCHEDULED").param("scheduled", timestamp(due))
                    .param("status", status.name()).param("now", timestamp(now)).param("finished", skip ? timestamp(now) : null)
                    .param("detail", skip ? "A previous run was still in progress." : null).param("traceparent", trace.traceparent()).update();
            if (inserted != 0) {
                if (!skip) outbox.recordReady(id, now);
                telemetry.transition(id, status, trace.traceparent());
                trace.outcome(status.name(), false);
            }
        }
        return id;
    }

    private java.util.Optional<UUID> live(UUID workflow) {
        return jdbc.sql("SELECT id FROM workflow_runs WHERE workflow_id = :workflow AND status IN (" + LIVE + ")")
                .param("workflow", workflow).query(UUID.class).optional();
    }

    @Transactional
    public java.util.Optional<Job> claim(Instant now) {
        var deleted = jdbc.sql("""
                UPDATE workflow_runs r SET status = 'CANCELED', finished_at = :now, next_attempt_at = NULL, detail = 'Workflow deleted.'
                FROM workflows w WHERE w.id = r.workflow_id AND w.deleted_at IS NOT NULL AND r.status IN ('QUEUED', 'WAITING_RETRY')
                RETURNING r.id, r.traceparent
                """).param("now", timestamp(now)).query((rs, row) -> new CanceledRun(
                rs.getObject("id", UUID.class), rs.getString("traceparent"))).list();
        for (var run : deleted) {
            closeUnfinished(run.id(), now, "CANCELED", "Workflow deleted.");
            telemetry.transition(run.id(), RunStatus.CANCELED, run.traceparent());
        }
        return claimMatching(now, null);
    }

    @Transactional
    public java.util.Optional<Job> claim(Instant now, UUID runId) {
        return claimMatching(now, Objects.requireNonNull(runId));
    }

    private java.util.Optional<Job> claimMatching(Instant now, UUID runId) {
        // A broker notification can only claim its own queued run. Polling also recovers expired leases and retries.
        String eligible = runId == null ? """
                status = 'QUEUED' OR (status = 'WAITING_RETRY' AND next_attempt_at <= :now)
                OR (status = 'RUNNING' AND (lease_until IS NULL OR lease_until <= :now))
                """ : """
                id = :run AND status = 'QUEUED' AND EXISTS (
                    SELECT 1 FROM workflows w WHERE w.id = workflow_runs.workflow_id AND w.deleted_at IS NULL)
                """;
        UUID token = UUID.randomUUID();
        var statement = jdbc.sql("""
                WITH candidate AS (
                    SELECT id, status, started_at FROM workflow_runs
                    WHERE %s
                    ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE workflow_runs r SET status = 'RUNNING', started_at = coalesce(r.started_at, :now),
                        next_attempt_at = NULL, lease_until = :lease, lease_token = :token
                    FROM candidate WHERE r.id = candidate.id
                    RETURNING r.id, r.workflow_id, r.version, r.traceparent, r.created_at,
                        candidate.status AS previous_status, candidate.started_at IS NULL AS first_start
                )
                SELECT c.id, c.previous_status, c.traceparent, c.created_at, c.first_start, v.definition::text, w.owner_id FROM claimed c
                JOIN workflow_versions v ON v.workflow_id = c.workflow_id AND v.version = c.version
                JOIN workflows w ON w.id = c.workflow_id
                """.formatted(eligible)).param("now", timestamp(now)).param("lease", timestamp(now.plusSeconds(LEASE_SECONDS)))
                .param("token", token);
        if (runId != null) statement.param("run", runId);
        var claim = statement.query((rs, row) -> new Claim(new Job(rs.getObject("id", UUID.class), token, rs.getObject("owner_id", UUID.class),
                        definition(rs.getString("definition")), rs.getString("traceparent")), rs.getString("previous_status"),
                        rs.getBoolean("first_start") ? Duration.between(instant(rs, "created_at"), now) : null)).optional();
        return claim.flatMap(picked -> {
            Job job = picked.job();
            if (job.traceparent() == null) {
                // Executions created before the migration receive a trace on their first claim.
                try (var trace = telemetry.start("workflow.trace.recovered", Context.root(), job.id())) {
                    String parent = trace.traceparent();
                    owned("UPDATE workflow_runs SET traceparent = :traceparent WHERE " + OWNED, job, now)
                            .param("traceparent", parent).update();
                    job = new Job(job.id(), job.token(), job.owner(), job.definition(), parent);
                }
            }
            telemetry.claimed(job.id(), picked.previousStatus(), job.traceparent(),
                    runId == null ? "DATABASE" : "RABBITMQ", picked.queueWait());
            if ("RUNNING".equals(picked.previousStatus())) {
                try (var trace = telemetry.start("workflow.recover", WorkflowTelemetry.restored(job.traceparent()), job.id())) {
                    boolean recovered = recover(job, now);
                    trace.outcome(recovered ? "RECOVERED" : "NEEDS_REVIEW", !recovered);
                    if (!recovered) return java.util.Optional.empty();
                }
            }
            return java.util.Optional.of(job);
        });
    }

    private boolean recover(Job job, Instant now) {
        var interrupted = progress(job.id()).stream().filter(step -> step.status() == StepStatus.RUNNING).toList();
        if (interrupted.stream().anyMatch(step -> !safeToRepeat(job, step.id()))) {
            finish(job, RunStatus.NEEDS_REVIEW, UNKNOWN_OUTCOME, now);
            return false;
        }
        for (var step : interrupted) {
            boolean retry = step.retries() < MAX_STEP_RETRIES;
            String detail = retry ? "Worker stopped during this attempt. The step can safely be retried."
                    : "The worker stopped and this step has no automatic retries left.";
            finishStep(job, step.id(), step.attempts(), retry ? StepStatus.PENDING : StepStatus.FAILED,
                    new HttpActivity.Result(null, null, detail, false), now, null);
        }
        return true;
    }

    private boolean safeToRepeat(Job job, UUID step) {
        return job.definition().nodes().stream().filter(node -> node.id().equals(step)).anyMatch(ExecutionStore::safeToRepeat);
    }

    static boolean safeToRepeat(WorkflowDefinition.Node node) {
        return switch (node.type()) {
            case "DATA_PROCESS", "CONDITION" -> true;
            case "API_CALL" -> HttpActivity.replayable(node.config().method());
            default -> false;
        };
    }

    List<Progress> progress(UUID run) {
        return jdbc.sql("SELECT step_id, status, attempt_count, retry_count, output_preview, detail, next_retry_at FROM workflow_run_steps WHERE run_id = :run")
                .param("run", run).query((rs, row) -> new Progress(rs.getObject("step_id", UUID.class),
                        StepStatus.valueOf(rs.getString("status")), rs.getInt("attempt_count"), rs.getInt("retry_count"),
                        rs.getString("output_preview"), rs.getString("detail"), instant(rs, "next_retry_at"))).list();
    }

    boolean shouldStop(Job job, Instant now) {
        return jdbc.sql("""
                SELECT r.cancel_requested OR w.deleted_at IS NOT NULL
                FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id WHERE r.id = :run
                    AND r.status = 'RUNNING' AND r.lease_token = :token AND r.lease_until > :now
                """).param("run", job.id()).param("token", job.token()).param("now", timestamp(now))
                .query(Boolean.class).optional().orElseThrow(LeaseLost::new);
    }

    void renewLease(Job job, Instant now) {
        owned("UPDATE workflow_runs SET lease_until = greatest(lease_until, :lease) WHERE " + OWNED, job, now)
                .param("lease", timestamp(now.plusSeconds(LEASE_SECONDS))).update();
    }

    private JdbcClient.StatementSpec owned(String sql, Job job, Instant now) {
        return jdbc.sql(sql).param("run", job.id()).param("token", job.token()).param("now", timestamp(now));
    }

    private void requireLease(Job job, Instant now) {
        if (owned("SELECT id FROM workflow_runs WHERE " + OWNED + " FOR UPDATE", job, now)
                .query(UUID.class).optional().isEmpty()) throw new LeaseLost();
    }

    @Transactional
    public int beginStep(Job job, UUID step, Instant now) {
        int extended = owned("UPDATE workflow_runs SET lease_until = greatest(lease_until, :lease) WHERE " + OWNED, job, now)
                .param("lease", timestamp(now.plusSeconds(LEASE_SECONDS))).update();
        if (extended == 0) throw new LeaseLost();
        int count = jdbc.sql("""
                INSERT INTO workflow_run_steps (run_id, step_id, status, started_at, attempt_count)
                VALUES (:run, :step, 'RUNNING', :now, 1)
                ON CONFLICT (run_id, step_id) DO UPDATE SET status = 'RUNNING',
                    started_at = coalesce(workflow_run_steps.started_at, EXCLUDED.started_at), finished_at = NULL,
                    next_retry_at = NULL, response_status = NULL, output_preview = NULL, detail = NULL,
                    attempt_count = workflow_run_steps.attempt_count + 1
                RETURNING attempt_count
                """).param("run", job.id()).param("step", step).param("now", timestamp(now)).query(Integer.class).single();
        jdbc.sql("INSERT INTO workflow_step_attempts (run_id, step_id, attempt, started_at) VALUES (:run, :step, :attempt, :now)")
                .param("run", job.id()).param("step", step).param("attempt", count).param("now", timestamp(now)).update();
        return count;
    }

    @Transactional
    public void finishStep(Job job, UUID step, int attempt, StepStatus status, HttpActivity.Result result, Instant now, Instant retryAt) {
        requireLease(job, now);
        jdbc.sql("""
                UPDATE workflow_step_attempts SET finished_at = :now, response_status = :response, detail = :detail
                WHERE run_id = :run AND step_id = :step AND attempt = :attempt
                """).param("run", job.id()).param("step", step).param("attempt", attempt).param("now", timestamp(now))
                .param("response", result.statusCode()).param("detail", result.detail()).update();
        jdbc.sql("""
                UPDATE workflow_run_steps SET status = :status, finished_at = :finished, next_retry_at = :retry,
                    response_status = :response, output_preview = :output, detail = :detail, retry_count = retry_count + :increment
                WHERE run_id = :run AND step_id = :step
                """).param("run", job.id()).param("step", step).param("status", status.name())
                .param("finished", status.terminal() ? timestamp(now) : null).param("retry", timestamp(retryAt))
                .param("response", result.statusCode()).param("output", result.output()).param("detail", result.detail())
                .param("increment", retryAt != null || status == StepStatus.PENDING ? 1 : 0).update();
    }

    void waitForRetry(Job job, Instant retryAt, Instant now) {
        int updated = owned("""
                UPDATE workflow_runs SET status = 'WAITING_RETRY', next_attempt_at = :next, lease_until = NULL, lease_token = NULL WHERE
                """ + OWNED, job, now).param("next", timestamp(retryAt)).update();
        if (updated == 0) throw new LeaseLost();
        telemetry.transition(job.id(), RunStatus.WAITING_RETRY, job.traceparent());
    }

    @Transactional
    public void skipStep(Job job, UUID step, Instant now) {
        requireLease(job, now);
        jdbc.sql("""
                INSERT INTO workflow_run_steps (run_id, step_id, status, finished_at, detail)
                VALUES (:run, :step, 'SKIPPED', :now, 'The required predecessor outcome did not occur.')
                ON CONFLICT (run_id, step_id) DO UPDATE SET status = 'SKIPPED', finished_at = EXCLUDED.finished_at,
                    detail = EXCLUDED.detail, next_retry_at = NULL
                """).param("run", job.id()).param("step", step).param("now", timestamp(now)).update();
    }

    @Transactional
    public void finish(Job job, RunStatus status, String detail, Instant now) {
        int updated = owned("""
                UPDATE workflow_runs SET status = :status, detail = :detail, finished_at = :now,
                    next_attempt_at = NULL, lease_until = NULL, lease_token = NULL WHERE
                """ + OWNED, job, now).param("status", status.name()).param("detail", detail).update();
        if (updated == 0) throw new LeaseLost();
        if (status != RunStatus.SUCCEEDED) closeUnfinished(job.id(), now, status.name(), detail);
        telemetry.transition(job.id(), status, job.traceparent());
    }

    @Transactional
    public void fail(Job job, String detail, Instant now) {
        requireLease(job, now);
        boolean uncertain = progress(job.id()).stream().anyMatch(step -> step.status() == StepStatus.RUNNING && !safeToRepeat(job, step.id()));
        finish(job, uncertain ? RunStatus.NEEDS_REVIEW : RunStatus.FAILED, uncertain ? UNKNOWN_OUTCOME : detail, now);
    }

    private void closeUnfinished(UUID run, Instant now, String status, String detail) {
        jdbc.sql("""
                UPDATE workflow_run_steps SET status = :status, finished_at = :now, detail = :detail, next_retry_at = NULL
                WHERE run_id = :run AND status IN ('RUNNING', 'WAITING_RETRY')
                """).param("run", run).param("now", timestamp(now)).param("status", status).param("detail", detail).update();
        jdbc.sql("""
                UPDATE workflow_step_attempts SET finished_at = :now, detail = :detail WHERE run_id = :run AND finished_at IS NULL
                """).param("run", run).param("now", timestamp(now)).param("detail", detail).update();
    }

    @Transactional
    public void cancel(UUID owner, UUID run, Instant now) {
        var state = jdbc.sql("""
                SELECT r.status, r.traceparent, r.workflow_id, r.version, r.cancel_requested
                FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id
                WHERE r.id = :run AND w.owner_id = :owner AND w.deleted_at IS NULL FOR UPDATE OF r
                """).param("owner", owner).param("run", run).query((rs, row) -> new RunState(
                rs.getString("status"), rs.getString("traceparent"), rs.getObject("workflow_id", UUID.class),
                rs.getInt("version"), rs.getBoolean("cancel_requested"))).optional().orElseThrow(ExecutionStore::notFound);
        String status = state.status();
        if ("RUNNING".equals(status) && !state.cancelRequested()) {
            jdbc.sql("UPDATE workflow_runs SET cancel_requested = true WHERE id = :run").param("run", run).update();
            audit.execution(state.workflow(), state.version(), owner, run, null, WorkflowAudit.Action.RUN_CANCEL_REQUESTED);
        } else if ("QUEUED".equals(status) || "WAITING_RETRY".equals(status)) {
            jdbc.sql("""
                    UPDATE workflow_runs SET status = 'CANCELED', finished_at = :now, next_attempt_at = NULL, detail = 'Canceled by the user.'
                    WHERE id = :run
                    """).param("now", timestamp(now)).param("run", run).update();
            closeUnfinished(run, now, "CANCELED", "Canceled by the user.");
            audit.execution(state.workflow(), state.version(), owner, run, null, WorkflowAudit.Action.RUN_CANCELED);
            telemetry.transition(run, RunStatus.CANCELED, state.traceparent());
        }
    }

    @Transactional
    public void resume(UUID owner, UUID run, UUID failedStep) {
        var plan = jdbc.sql("""
                SELECT r.workflow_id, r.version, r.status, v.definition::text FROM workflow_runs r
                JOIN workflows w ON w.id = r.workflow_id
                JOIN workflow_versions v ON v.workflow_id = r.workflow_id AND v.version = r.version
                WHERE r.id = :run AND w.owner_id = :owner AND w.deleted_at IS NULL FOR UPDATE OF w, r
                """).param("run", run).param("owner", owner).query((rs, row) -> new ResumePlan(
                rs.getObject("workflow_id", UUID.class), rs.getInt("version"), RunStatus.valueOf(rs.getString("status")),
                definition(rs.getString("definition"))))
                .optional().orElseThrow(ExecutionStore::notFound);
        var node = plan.definition().nodes().stream().filter(step -> step.id().equals(failedStep)).findFirst();
        if (plan.status() != RunStatus.FAILED || node.isEmpty() || !"API_CALL".equals(node.get().type()) || !HttpActivity.replayable(node.get().config().method())
                || progress(run).stream().noneMatch(step -> step.id().equals(failedStep) && step.status() == StepStatus.FAILED)) {
            throw conflict("Choose a failed GET or HEAD step to resume this run.");
        }
        if (live(plan.workflow()).isPresent()) throw conflict("This workflow already has a run in progress.");
        var reset = new java.util.HashSet<UUID>();
        reset.add(failedStep);
        boolean added;
        do {
            added = false;
            for (var edge : plan.definition().edges()) {
                if (reset.contains(edge.from())) added |= reset.add(edge.to());
            }
        } while (added);
        jdbc.sql("""
                UPDATE workflow_run_steps SET status = 'PENDING', finished_at = NULL, next_retry_at = NULL,
                    response_status = NULL, output_preview = NULL, detail = NULL, retry_count = 0
                WHERE run_id = :run AND step_id IN (:steps) AND (status = 'SKIPPED' OR (step_id = :failed AND status = 'FAILED'))
                """).param("run", run).param("steps", reset).param("failed", failedStep).update();
        try (var trace = telemetry.start("workflow.resume", Context.current(), run)) {
            jdbc.sql("""
                    UPDATE workflow_runs SET status = 'QUEUED', finished_at = NULL, detail = NULL, cancel_requested = false,
                        traceparent = :traceparent WHERE id = :run
                    """).param("run", run).param("traceparent", trace.traceparent()).update();
            outbox.recordReady(run, Instant.now());
            audit.execution(plan.workflow(), plan.version(), owner, run, failedStep, WorkflowAudit.Action.RUN_RESUMED);
            telemetry.transition(run, RunStatus.QUEUED, trace.traceparent());
        }
    }

    WorkflowDefinition definition(String document) {
        return json.readValue(document, WorkflowDefinition.class);
    }

    static OffsetDateTime timestamp(Instant value) { return value == null ? null : value.atOffset(ZoneOffset.UTC); }

    static Instant instant(ResultSet rs, String field) throws SQLException {
        OffsetDateTime value = rs.getObject(field, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found."); }

    private static ResponseStatusException conflict(String detail) { return new ResponseStatusException(HttpStatus.CONFLICT, detail); }

    enum RunStatus { QUEUED, RUNNING, WAITING_RETRY, SUCCEEDED, FAILED, SKIPPED, CANCELED, NEEDS_REVIEW }
    enum StepStatus {
        PENDING, RUNNING, WAITING_RETRY, SUCCEEDED, FAILED, SKIPPED, CANCELED, NEEDS_REVIEW;
        boolean terminal() { return this != PENDING && this != RUNNING && this != WAITING_RETRY; }
    }

    static final class LeaseLost extends RuntimeException {}

    record Job(UUID id, UUID token, UUID owner, WorkflowDefinition definition, String traceparent) {}
    record Progress(UUID id, StepStatus status, int attempts, int retries, String output, String detail, Instant retryAt) {}
    private record Claim(Job job, String previousStatus, Duration queueWait) {}
    private record CanceledRun(UUID id, String traceparent) {}
    private record RunState(String status, String traceparent, UUID workflow, int version, boolean cancelRequested) {}
    private record Active(Integer version) {}
    private record Schedule(UUID workflow, int version, Instant dueAt, WorkflowDefinition definition) {}
    private record ResumePlan(UUID workflow, int version, RunStatus status, WorkflowDefinition definition) {}
}
