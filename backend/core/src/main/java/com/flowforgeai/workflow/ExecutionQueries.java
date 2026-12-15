package com.flowforgeai.workflow;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.flowforgeai.workflow.ExecutionStore.RunStatus;
import com.flowforgeai.workflow.ExecutionStore.StepStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.flowforgeai.workflow.ExecutionStore.instant;
import static com.flowforgeai.workflow.ExecutionStore.timestamp;

@Repository
class ExecutionQueries {
    private static final String RUN_FIELDS = """
            r.id, r.workflow_id, w.name AS workflow_name, r.version, r.invocation, r.status, r.scheduled_at,
            r.created_at, r.started_at, r.finished_at, r.detail, r.cancel_requested
            """;
    private static final String FROM = " FROM workflow_runs r JOIN workflows w ON w.id = r.workflow_id ";
    private static final String FILTER = """
            WHERE w.owner_id = :owner AND r.created_at >= :since
                AND (w.name ILIKE :pattern ESCAPE '!' OR r.id::text ILIKE :pattern ESCAPE '!')
            """;
    private final JdbcClient jdbc;
    private final ExecutionStore store;
    private final WorkflowAudit audit;

    ExecutionQueries(JdbcClient jdbc, ExecutionStore store, WorkflowAudit audit) {
        this.jdbc = jdbc;
        this.store = store;
        this.audit = audit;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(UUID owner, Instant since) {
        var metrics = jdbc.sql("""
                SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE r.status = 'SUCCEEDED') AS succeeded,
                       COUNT(*) FILTER (WHERE r.status = 'FAILED') AS failed,
                       COUNT(*) FILTER (WHERE r.status = 'NEEDS_REVIEW') AS needs_review,
                       CAST(AVG(EXTRACT(EPOCH FROM (r.finished_at - r.started_at)) * 1000)
                            FILTER (WHERE r.status IN ('SUCCEEDED', 'FAILED', 'NEEDS_REVIEW')) AS bigint) AS average_ms
                """ + FROM + " WHERE w.owner_id = :owner AND r.created_at >= :since")
                .param("owner", owner).param("since", timestamp(since)).query((rs, row) -> new DashboardMetrics(
                rs.getLong("total"), rs.getLong("succeeded"), rs.getLong("failed"), rs.getLong("needs_review"),
                rs.getObject("average_ms", Long.class))).single();
        return new Dashboard(metrics, audit.recent(owner));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(UUID owner, String search, RunStatus status, Instant since, int page, int size) {
        String pattern = "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var stats = filtered("""
                SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE r.status = 'SUCCEEDED') AS succeeded,
                       COUNT(*) FILTER (WHERE r.status = 'FAILED') AS failed,
                       COUNT(*) FILTER (WHERE r.status = 'QUEUED') AS queued,
                       COUNT(*) FILTER (WHERE r.status = 'RUNNING') AS running,
                       COUNT(*) FILTER (WHERE r.status = 'WAITING_RETRY') AS waiting_retry,
                       COUNT(*) FILTER (WHERE r.status = 'CANCELED') AS canceled,
                       COUNT(*) FILTER (WHERE r.status = 'SKIPPED') AS skipped
                """, owner, pattern, since, "").query((rs, row) -> new Counts(rs.getLong("total"), rs.getLong("succeeded"),
                rs.getLong("failed"), rs.getLong("queued"), rs.getLong("running"), rs.getLong("waiting_retry"),
                rs.getLong("canceled"), rs.getLong("skipped"))).single();
        String statusName = status == null ? null : status.name();
        String statusFilter = " AND r.status = coalesce(:status, r.status) ";
        long matches = filtered("SELECT COUNT(*)", owner, pattern, since, statusFilter)
                .param("status", statusName, Types.VARCHAR).query(Long.class).single();
        var items = filtered("SELECT " + RUN_FIELDS, owner, pattern, since, statusFilter +
                "ORDER BY coalesce(r.started_at, r.scheduled_at, r.created_at) DESC, r.id DESC LIMIT :size OFFSET :offset")
                .param("status", statusName, Types.VARCHAR).param("size", size).param("offset", (long) (page - 1) * size)
                .query(ExecutionQueries::run).list();
        return new History(items, page, size, matches, stats);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details details(UUID owner, UUID id) {
        var base = jdbc.sql("SELECT " + RUN_FIELDS + ", v.definition::text" + FROM + """
                JOIN workflow_versions v ON v.workflow_id = r.workflow_id AND v.version = r.version
                WHERE r.id = :id AND w.owner_id = :owner
                """).param("owner", owner).param("id", id).query((rs, row) ->
                new DetailsBase(run(rs, row), store.definition(rs.getString("definition")))).optional().orElseThrow(ExecutionStore::notFound);
        var steps = jdbc.sql("""
                SELECT step_id, status, attempt_count, retry_count, started_at, finished_at, next_retry_at,
                       response_status, output_preview, detail
                FROM workflow_run_steps WHERE run_id = :id
                """).param("id", id).query((rs, row) -> new Activity(rs.getObject("step_id", UUID.class),
                StepStatus.valueOf(rs.getString("status")), rs.getInt("attempt_count"), rs.getInt("retry_count"),
                instant(rs, "started_at"), instant(rs, "finished_at"), instant(rs, "next_retry_at"),
                rs.getObject("response_status", Integer.class), rs.getString("output_preview"), rs.getString("detail"))).list();
        var attempts = jdbc.sql("""
                SELECT step_id, attempt, started_at, finished_at, response_status, detail
                FROM workflow_step_attempts WHERE run_id = :id ORDER BY started_at, attempt
                """).param("id", id).query((rs, row) -> new Attempt(rs.getObject("step_id", UUID.class), rs.getInt("attempt"),
                instant(rs, "started_at"), instant(rs, "finished_at"), rs.getObject("response_status", Integer.class), rs.getString("detail"))).list();
        return new Details(base.run(), base.definition(), steps, attempts);
    }

    private JdbcClient.StatementSpec filtered(String select, UUID owner, String pattern, Instant since, String suffix) {
        return jdbc.sql(select + FROM + FILTER + suffix).param("owner", owner).param("pattern", pattern).param("since", timestamp(since));
    }

    private static Run run(ResultSet rs, int row) throws SQLException {
        return new Run(rs.getObject("id", UUID.class), rs.getObject("workflow_id", UUID.class), rs.getString("workflow_name"),
                rs.getInt("version"), rs.getString("invocation"), RunStatus.valueOf(rs.getString("status")),
                instant(rs, "created_at"), instant(rs, "scheduled_at"), instant(rs, "started_at"), instant(rs, "finished_at"),
                rs.getString("detail"), rs.getBoolean("cancel_requested"));
    }

    record Run(UUID id, UUID workflowId, String workflowName, int version, String invocation, RunStatus status, Instant createdAt,
               Instant scheduledAt, Instant startedAt, Instant finishedAt, String detail, boolean cancelRequested) {}
    record Counts(long total, long succeeded, long failed, long queued, long running, long waitingRetry, long canceled, long skipped) {}
    record History(List<Run> items, int page, int size, long total, Counts counts) {}
    record DashboardMetrics(long total, long succeeded, long failed, long needsReview, Long averageDurationMs) {}
    record Dashboard(DashboardMetrics metrics, List<WorkflowAudit.Event> recentActivity) {}
    record Activity(UUID stepId, StepStatus status, int attemptCount, int retryCount, Instant startedAt, Instant finishedAt,
                    Instant nextRetryAt, Integer responseStatus, String outputPreview, String detail) {}
    record Attempt(UUID stepId, int attempt, Instant startedAt, Instant finishedAt, Integer responseStatus, String detail) {}
    record Details(Run run, WorkflowDefinition definition, List<Activity> steps, List<Attempt> attempts) {}
    private record DetailsBase(Run run, WorkflowDefinition definition) {}
}
