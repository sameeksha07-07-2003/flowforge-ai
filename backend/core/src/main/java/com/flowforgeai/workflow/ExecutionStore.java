package com.flowforgeai.workflow;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
class ExecutionStore {
    static final String LIVE = "'QUEUED', 'RUNNING', 'WAITING_RETRY'";
    private final JdbcClient jdbc;
    private final JsonMapper json;

    ExecutionStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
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
                WHERE s.next_run_at <= :now AND w.deleted_at IS NULL AND w.status = 'ACTIVE'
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
        jdbc.sql("""
                INSERT INTO workflow_runs (id, workflow_id, version, invocation, scheduled_at, status, created_at, finished_at, detail)
                VALUES (:id, :workflow, :version, :invocation, :scheduled, :status, :now, :finished, :detail)
                ON CONFLICT (workflow_id, scheduled_at) DO NOTHING
                """).param("id", id).param("workflow", workflow).param("version", version)
                .param("invocation", due == null ? "MANUAL" : "SCHEDULED").param("scheduled", timestamp(due))
                .param("status", skip ? "SKIPPED" : "QUEUED").param("now", timestamp(now)).param("finished", skip ? timestamp(now) : null)
                .param("detail", skip ? "A previous run was still in progress." : null).update();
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
                RETURNING r.id
                """).param("now", timestamp(now)).query(UUID.class).list();
        for (UUID id : deleted) closeUnfinished(id, now, "CANCELED", "Workflow deleted.");
        var interrupted = jdbc.sql("""
                UPDATE workflow_runs SET status = 'FAILED', finished_at = :now, lease_until = NULL, detail = 'Execution was interrupted.'
                WHERE status = 'RUNNING' AND lease_until <= :now RETURNING id
                """).param("now", timestamp(now)).query(UUID.class).list();
        for (UUID id : interrupted) {
            closeUnfinished(id, now, "FAILED", "Execution was interrupted.");
        }
        return jdbc.sql("""
                WITH claimed AS (
                    UPDATE workflow_runs SET status = 'RUNNING', started_at = coalesce(started_at, :now),
                        next_attempt_at = NULL, lease_until = :lease
                    WHERE id = (SELECT id FROM workflow_runs
                        WHERE status = 'QUEUED' OR (status = 'WAITING_RETRY' AND next_attempt_at <= :now)
                        ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                    RETURNING id, workflow_id, version
                )
                SELECT c.id, v.definition::text FROM claimed c
                JOIN workflow_versions v ON v.workflow_id = c.workflow_id AND v.version = c.version
                """).param("now", timestamp(now)).param("lease", timestamp(now.plusSeconds(90)))
                .query((rs, row) -> new Job(rs.getObject("id", UUID.class), definition(rs.getString("definition")))).optional();
    }

    List<Progress> progress(UUID run) {
        return jdbc.sql("SELECT step_id, status, attempt_count, retry_count, output_preview, detail FROM workflow_run_steps WHERE run_id = :run")
                .param("run", run).query((rs, row) -> new Progress(rs.getObject("step_id", UUID.class),
                        StepStatus.valueOf(rs.getString("status")), rs.getInt("attempt_count"), rs.getInt("retry_count"),
                        rs.getString("output_preview"), rs.getString("detail"))).list();
    }

    boolean shouldStop(UUID run) {
        return jdbc.sql("""
                SELECT r.cancel_requested OR w.deleted_at IS NOT NULL OR r.status <> 'RUNNING'
                FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id WHERE r.id = :run
                """).param("run", run).query(Boolean.class).single();
    }

    @Transactional
    public int beginStep(UUID run, UUID step, Instant now) {
        int count = jdbc.sql("""
                INSERT INTO workflow_run_steps (run_id, step_id, status, started_at, attempt_count)
                VALUES (:run, :step, 'RUNNING', :now, 1)
                ON CONFLICT (run_id, step_id) DO UPDATE SET status = 'RUNNING',
                    started_at = coalesce(workflow_run_steps.started_at, EXCLUDED.started_at), finished_at = NULL,
                    next_retry_at = NULL, response_status = NULL, output_preview = NULL, detail = NULL,
                    attempt_count = workflow_run_steps.attempt_count + 1
                RETURNING attempt_count
                """).param("run", run).param("step", step).param("now", timestamp(now)).query(Integer.class).single();
        jdbc.sql("INSERT INTO workflow_step_attempts (run_id, step_id, attempt, started_at) VALUES (:run, :step, :attempt, :now)")
                .param("run", run).param("step", step).param("attempt", count).param("now", timestamp(now)).update();
        jdbc.sql("UPDATE workflow_runs SET lease_until = :lease WHERE id = :run")
                .param("run", run).param("lease", timestamp(now.plusSeconds(90))).update();
        return count;
    }

    @Transactional
    public void finishStep(UUID run, UUID step, int attempt, StepStatus status, HttpActivity.Result result, Instant now, Instant retryAt) {
        jdbc.sql("""
                UPDATE workflow_step_attempts SET finished_at = :now, response_status = :response, detail = :detail
                WHERE run_id = :run AND step_id = :step AND attempt = :attempt
                """).param("run", run).param("step", step).param("attempt", attempt).param("now", timestamp(now))
                .param("response", result.statusCode()).param("detail", result.detail()).update();
        jdbc.sql("""
                UPDATE workflow_run_steps SET status = :status, finished_at = :finished, next_retry_at = :retry,
                    response_status = :response, output_preview = :output, detail = :detail, retry_count = retry_count + :increment
                WHERE run_id = :run AND step_id = :step
                """).param("run", run).param("step", step).param("status", status.name())
                .param("finished", retryAt == null ? timestamp(now) : null).param("retry", timestamp(retryAt))
                .param("response", result.statusCode()).param("output", result.output()).param("detail", result.detail())
                .param("increment", retryAt == null ? 0 : 1).update();
        if (retryAt != null) {
            jdbc.sql("UPDATE workflow_runs SET status = 'WAITING_RETRY', next_attempt_at = :next, lease_until = NULL WHERE id = :run")
                    .param("run", run).param("next", timestamp(retryAt)).update();
        }
    }

    void skipStep(UUID run, UUID step, Instant now) {
        jdbc.sql("""
                INSERT INTO workflow_run_steps (run_id, step_id, status, finished_at, detail)
                VALUES (:run, :step, 'SKIPPED', :now, 'The required predecessor outcome did not occur.')
                ON CONFLICT (run_id, step_id) DO UPDATE SET status = 'SKIPPED', finished_at = EXCLUDED.finished_at,
                    detail = EXCLUDED.detail
                """).param("run", run).param("step", step).param("now", timestamp(now)).update();
    }

    @Transactional
    public void finish(UUID run, RunStatus status, String detail, Instant now) {
        jdbc.sql("""
                UPDATE workflow_runs SET status = :status, detail = :detail, finished_at = :now,
                    next_attempt_at = NULL, lease_until = NULL WHERE id = :run AND status = 'RUNNING'
                """).param("run", run).param("status", status.name()).param("detail", detail).param("now", timestamp(now)).update();
        if (status == RunStatus.CANCELED || status == RunStatus.FAILED) closeUnfinished(run, now, status.name(), detail);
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
        String status = jdbc.sql("""
                SELECT r.status FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id
                WHERE r.id = :run AND w.owner_id = :owner AND w.deleted_at IS NULL FOR UPDATE OF r
                """).param("owner", owner).param("run", run).query(String.class).optional().orElseThrow(ExecutionStore::notFound);
        if ("RUNNING".equals(status)) {
            jdbc.sql("UPDATE workflow_runs SET cancel_requested = true WHERE id = :run").param("run", run).update();
        } else if ("QUEUED".equals(status) || "WAITING_RETRY".equals(status)) {
            jdbc.sql("""
                    UPDATE workflow_runs SET status = 'CANCELED', finished_at = :now, next_attempt_at = NULL, detail = 'Canceled by the user.'
                    WHERE id = :run
                    """).param("now", timestamp(now)).param("run", run).update();
            closeUnfinished(run, now, "CANCELED", "Canceled by the user.");
        }
    }

    @Transactional
    public void resume(UUID owner, UUID run, UUID failedStep) {
        var plan = jdbc.sql("""
                SELECT r.workflow_id, r.status, v.definition::text FROM workflow_runs r
                JOIN workflows w ON w.id = r.workflow_id
                JOIN workflow_versions v ON v.workflow_id = r.workflow_id AND v.version = r.version
                WHERE r.id = :run AND w.owner_id = :owner AND w.deleted_at IS NULL FOR UPDATE OF w, r
                """).param("run", run).param("owner", owner).query((rs, row) -> new ResumePlan(
                rs.getObject("workflow_id", UUID.class), RunStatus.valueOf(rs.getString("status")), definition(rs.getString("definition"))))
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
        jdbc.sql("""
                UPDATE workflow_runs SET status = 'QUEUED', finished_at = NULL, detail = NULL, cancel_requested = false WHERE id = :run
                """).param("run", run).update();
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

    enum RunStatus { QUEUED, RUNNING, WAITING_RETRY, SUCCEEDED, FAILED, SKIPPED, CANCELED }
    enum StepStatus {
        PENDING, RUNNING, WAITING_RETRY, SUCCEEDED, FAILED, SKIPPED, CANCELED;
        boolean terminal() { return this == SUCCEEDED || this == FAILED || this == SKIPPED || this == CANCELED; }
    }

    record Job(UUID id, WorkflowDefinition definition) {}
    record Progress(UUID id, StepStatus status, int attempts, int retries, String output, String detail) {}
    private record Active(Integer version) {}
    private record Schedule(UUID workflow, int version, Instant dueAt, WorkflowDefinition definition) {}
    private record ResumePlan(UUID workflow, RunStatus status, WorkflowDefinition definition) {}
}
