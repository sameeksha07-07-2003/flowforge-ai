package com.flowforgeai.workflow;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class WorkflowAudit {
    private final JdbcClient jdbc;

    WorkflowAudit(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void append(UUID workflow, int version, UUID actor, Action action) {
        jdbc.sql("""
                INSERT INTO workflow_audit_events (workflow_id, version, actor_id, action)
                VALUES (:workflow, :version, :actor, :action)
                """).param("workflow", workflow).param("version", version).param("actor", actor)
                .param("action", action.name()).update();
    }

    List<Event> recent(UUID owner) {
        return jdbc.sql("""
                SELECT e.id, w.name, e.version, u.full_name, e.action, e.occurred_at
                FROM workflow_audit_events e
                JOIN workflows w ON w.id = e.workflow_id
                JOIN app_users u ON u.id = e.actor_id
                WHERE w.owner_id = :owner
                ORDER BY e.occurred_at DESC, e.id DESC LIMIT 10
                """).param("owner", owner).query((rs, row) -> new Event(rs.getLong("id"), rs.getString("name"),
                rs.getInt("version"), rs.getString("full_name"), Action.valueOf(rs.getString("action")),
                ExecutionStore.instant(rs, "occurred_at"))).list();
    }

    enum Action { ACTIVATED, SCHEDULE_PAUSED, SCHEDULE_RESUMED, VERSION_RESTORED }

    record Event(long id, String workflowName, int version, String actorName, Action action, Instant occurredAt) {}
}
