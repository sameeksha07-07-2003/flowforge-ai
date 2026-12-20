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

    void connection(UUID actor, UUID connection, String name, Action action) {
        jdbc.sql("""
                INSERT INTO workflow_audit_events (actor_id, action, connection_id, connection_name)
                VALUES (:actor, :action, :connection, :name)
                """).param("actor", actor).param("action", action.name()).param("connection", connection)
                .param("name", name).update();
    }

    void execution(UUID workflow, int version, UUID actor, UUID run, UUID step, Action action) {
        jdbc.sql("""
                INSERT INTO workflow_audit_events (workflow_id, version, actor_id, action, run_id, step_id)
                VALUES (:workflow, :version, :actor, :action, :run, :step)
                """).param("workflow", workflow).param("version", version).param("actor", actor)
                .param("action", action.name()).param("run", run).param("step", step).update();
    }

    List<Event> recent(UUID owner) {
        return jdbc.sql("""
                SELECT e.id, w.name, e.version, u.full_name, e.action, e.occurred_at,
                       e.connection_id, e.connection_name, e.run_id, e.step_id
                FROM workflow_audit_events e
                LEFT JOIN workflows w ON w.id = e.workflow_id
                JOIN app_users u ON u.id = e.actor_id
                WHERE w.owner_id = :owner OR (e.workflow_id IS NULL AND e.actor_id = :owner)
                ORDER BY e.occurred_at DESC, e.id DESC LIMIT 10
                """).param("owner", owner).query((rs, row) -> new Event(rs.getLong("id"), rs.getString("name"),
                rs.getObject("version", Integer.class), rs.getString("full_name"), Action.valueOf(rs.getString("action")),
                ExecutionStore.instant(rs, "occurred_at"), rs.getObject("connection_id", UUID.class),
                rs.getString("connection_name"), rs.getObject("run_id", UUID.class), rs.getObject("step_id", UUID.class))).list();
    }

    enum Action { ACTIVATED, SCHEDULE_PAUSED, SCHEDULE_RESUMED, VERSION_RESTORED,
        CONNECTION_CREATED, CONNECTION_KEY_ROTATED, CONNECTION_DELETED, RUN_RESUMED, RUN_CANCEL_REQUESTED, RUN_CANCELED }

    record Event(long id, String workflowName, Integer version, String actorName, Action action, Instant occurredAt,
                 UUID connectionId, String connectionName, UUID runId, UUID stepId) {}
}
