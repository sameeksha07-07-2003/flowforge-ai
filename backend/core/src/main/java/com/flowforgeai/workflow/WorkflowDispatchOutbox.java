package com.flowforgeai.workflow;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.flowforgeai.workflow.ExecutionStore.timestamp;

/** Stores ready notifications in the same database transaction as the run. */
@Repository
class WorkflowDispatchOutbox {
    private static final int LEASE_SECONDS = 30;
    private final JdbcClient jdbc;
    private final boolean enabled;

    WorkflowDispatchOutbox(JdbcClient jdbc,
                           @Value("${flowforge.workflow.rabbit-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordReady(UUID run, Instant now) {
        if (!enabled) return;
        jdbc.sql("""
                INSERT INTO workflow_dispatch_outbox (id, run_id, created_at, available_at)
                VALUES (:id, :run, :now, :now)
                """).param("id", UUID.randomUUID()).param("run", run).param("now", timestamp(now)).update();
    }

    Optional<Notification> claim(Instant now) {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT o.id, r.status, r.traceparent FROM workflow_dispatch_outbox o
                    JOIN workflow_runs r ON r.id = o.run_id
                    WHERE o.available_at <= :now AND (o.lease_until IS NULL OR o.lease_until <= :now)
                    ORDER BY o.available_at, o.created_at, o.id LIMIT 1 FOR UPDATE OF o SKIP LOCKED
                )
                UPDATE workflow_dispatch_outbox o SET lease_token = :token, lease_until = :lease,
                    attempts = o.attempts + 1
                FROM candidate WHERE o.id = candidate.id
                RETURNING o.id, o.run_id, o.attempts, candidate.status, candidate.traceparent
                """).param("now", timestamp(now)).param("lease", timestamp(now.plusSeconds(LEASE_SECONDS)))
                .param("token", token).query((rs, row) -> new Notification(rs.getObject("id", UUID.class),
                        rs.getObject("run_id", UUID.class), token, rs.getInt("attempts"), "QUEUED".equals(rs.getString("status")),
                        rs.getString("traceparent")))
                .optional();
    }

    boolean complete(Notification notification) {
        return jdbc.sql("DELETE FROM workflow_dispatch_outbox WHERE id = :id AND lease_token = :token")
                .param("id", notification.id()).param("token", notification.token()).update() == 1;
    }

    void retry(Notification notification, Instant now) {
        long delay = Math.min(60, 1L << Math.min(notification.attempts() - 1, 6));
        jdbc.sql("""
                UPDATE workflow_dispatch_outbox SET available_at = :next, lease_token = NULL, lease_until = NULL
                WHERE id = :id AND lease_token = :token
                """).param("next", timestamp(now.plusSeconds(delay))).param("id", notification.id())
                .param("token", notification.token()).update();
    }

    record Notification(UUID id, UUID runId, UUID token, int attempts, boolean queued, String traceparent) {}
}
