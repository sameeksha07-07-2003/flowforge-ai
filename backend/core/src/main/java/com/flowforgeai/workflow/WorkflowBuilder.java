package com.flowforgeai.workflow;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.flowforgeai.workflow.WorkflowDefinition.Issue;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
class WorkflowBuilder {
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final WorkflowActivityProviders providers;
    private final WorkflowAudit audit;
    private final WorkflowConnections connections;
    private final Workflows workflows;

    WorkflowBuilder(JdbcClient jdbc, JsonMapper json, WorkflowActivityProviders providers, WorkflowAudit audit,
                    WorkflowConnections connections, Workflows workflows) {
        this.jdbc = jdbc;
        this.json = json;
        this.providers = providers;
        this.audit = audit;
        this.connections = connections;
        this.workflows = workflows;
    }

    BuilderState load(UUID owner, UUID id) {
        return jdbc.sql("""
                SELECT w.id, w.name, w.status, w.active_version, d.definition::text,
                       coalesce(d.revision, 0) AS draft_revision, v.draft_revision AS active_revision,
                       CASE WHEN NOT s.paused THEN s.next_run_at END AS next_run_at, s.paused AS schedule_paused,
                       v.definition -> 'trigger' ->> 'timeZone' AS active_time_zone
                FROM workflows w
                LEFT JOIN workflow_drafts d ON d.workflow_id = w.id
                LEFT JOIN workflow_versions v ON v.workflow_id = w.id AND v.version = w.active_version
                LEFT JOIN workflow_schedules s ON s.workflow_id = w.id AND s.version = w.active_version
                WHERE w.id = :id AND w.owner_id = :owner AND w.deleted_at IS NULL
                """)
                .param("id", id).param("owner", owner)
                .query((rs, row) -> {
                    String definition = rs.getString("definition");
                    var next = rs.getObject("next_run_at", OffsetDateTime.class);
                    return new BuilderState(rs.getObject("id", UUID.class), rs.getString("name"),
                            Workflows.Status.valueOf(rs.getString("status")), rs.getInt("draft_revision"),
                            rs.getObject("active_version", Integer.class), rs.getObject("active_revision", Integer.class),
                            definition == null ? WorkflowDefinition.EMPTY : json.readValue(definition, WorkflowDefinition.class),
                            next == null ? null : next.toInstant(), rs.getString("active_time_zone"), rs.getBoolean("schedule_paused"));
                })
                .optional().orElseThrow(WorkflowController::unavailable);
    }

    @Transactional
    public BuilderState createGeneratedDraft(UUID owner, WorkflowDraftGenerator.Draft draft) {
        var workflow = workflows.create(owner, draft.name(), draft.description());
        return save(owner, workflow.id(), 0, draft.definition());
    }

    @Transactional
    public BuilderState save(UUID owner, UUID id, int revision, WorkflowDefinition definition) {
        lockWorkflow(owner, id);
        var saved = load(owner, id);
        checkRevision(revision, saved);
        ensureValid(definition.structureIssues());
        if (definition.equals(saved.definition())) return saved;

        jdbc.sql("""
                INSERT INTO workflow_drafts (workflow_id, revision, definition)
                VALUES (:id, :revision, CAST(:definition AS jsonb))
                ON CONFLICT (workflow_id) DO UPDATE
                SET revision = EXCLUDED.revision, definition = EXCLUDED.definition
                """)
                .param("id", id).param("revision", revision + 1).param("definition", json.writeValueAsString(definition))
                .update();
        jdbc.sql("UPDATE workflows SET updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id).update();
        return load(owner, id);
    }

    @Transactional
    public BuilderState activate(UUID owner, UUID id, int revision) {
        lockWorkflow(owner, id);
        var draft = load(owner, id);
        checkRevision(revision, draft);
        ensureValid(activationIssues(owner, draft.definition()));
        if (draft.activeRevision() != null && draft.activeRevision() == revision) return draft;

        int version = draft.activeVersion() == null ? 1 : draft.activeVersion() + 1;
        jdbc.sql("""
                INSERT INTO workflow_versions (workflow_id, version, draft_revision, definition)
                SELECT workflow_id, :version, revision, definition FROM workflow_drafts WHERE workflow_id = :id
                """)
                .param("version", version).param("id", id).update();
        jdbc.sql("""
                UPDATE workflows SET active_version = :version, status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE id = :id
                """)
                .param("version", version).param("id", id).update();
        Instant next = draft.definition().trigger().nextAfter(Instant.now());
        if (next == null) {
            jdbc.sql("DELETE FROM workflow_schedules WHERE workflow_id = :id").param("id", id).update();
        } else {
            jdbc.sql("""
                    INSERT INTO workflow_schedules (workflow_id, version, next_run_at) VALUES (:id, :version, :next)
                    ON CONFLICT (workflow_id) DO UPDATE SET version = EXCLUDED.version, next_run_at = EXCLUDED.next_run_at
                    """).param("id", id).param("version", version).param("next", next.atOffset(ZoneOffset.UTC)).update();
        }
        audit.append(id, version, owner, WorkflowAudit.Action.ACTIVATED);
        return load(owner, id);
    }

    private void lockWorkflow(UUID owner, UUID id) {
        jdbc.sql("""
                SELECT id FROM workflows WHERE id = :id AND owner_id = :owner AND deleted_at IS NULL FOR UPDATE
                """)
                .param("id", id).param("owner", owner).query(UUID.class)
                .optional().orElseThrow(WorkflowController::unavailable);
    }

    @Transactional
    public BuilderState setSchedulePaused(UUID owner, UUID id, boolean paused) {
        lockWorkflow(owner, id);
        var schedule = jdbc.sql("""
                SELECT s.paused, s.version, v.definition::text FROM workflow_schedules s
                JOIN workflow_versions v ON v.workflow_id = s.workflow_id AND v.version = s.version
                WHERE s.workflow_id = :id
                """).param("id", id).query((rs, row) -> new ScheduleState(rs.getBoolean("paused"), rs.getInt("version"),
                json.readValue(rs.getString("definition"), WorkflowDefinition.class).trigger())).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Activate a scheduled version first."));
        if (schedule.paused() != paused) {
            Instant next = paused ? null : schedule.trigger().nextAfter(Instant.now());
            jdbc.sql("""
                    UPDATE workflow_schedules SET paused = :paused, next_run_at = coalesce(:next, next_run_at) WHERE workflow_id = :id
                    """).param("id", id).param("paused", paused).param("next", ExecutionStore.timestamp(next)).update();
            audit.append(id, schedule.version(), owner, paused ? WorkflowAudit.Action.SCHEDULE_PAUSED : WorkflowAudit.Action.SCHEDULE_RESUMED);
        }
        return load(owner, id);
    }

    private static void checkRevision(int expected, BuilderState current) {
        if (expected != current.draftRevision()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This draft changed. Reload it before continuing.");
        }
    }

    private static void ensureValid(List<Issue> issues) {
        if (!issues.isEmpty()) throw new InvalidDefinition(issues);
    }

    List<Issue> activationIssues(UUID owner, WorkflowDefinition definition) {
        var issues = new java.util.ArrayList<>(definition.activationIssues());
        issues.addAll(providers.configurationIssues(definition));
        for (var node : definition.nodes()) {
            if (node.config().connectionId() != null && connections.forStep(owner, node).isEmpty()) {
                issues.add(new Issue(node.id(), "connectionId", WorkflowConnections.UNAVAILABLE));
            }
        }
        return issues;
    }

    record BuilderState(UUID id, String name, Workflows.Status status, int draftRevision, Integer activeVersion,
                        Integer activeRevision, WorkflowDefinition definition, Instant nextRunAt, String activeTimeZone, boolean schedulePaused) {}

    private record ScheduleState(boolean paused, int version, WorkflowTrigger trigger) {}

    static final class InvalidDefinition extends RuntimeException {
        private final List<Issue> issues;

        InvalidDefinition(List<Issue> issues) {
            this.issues = List.copyOf(issues);
        }

        List<Issue> issues() {
            return issues;
        }
    }
}
