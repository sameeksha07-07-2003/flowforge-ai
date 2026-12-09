package com.flowforgeai.workflow;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
class Workflows {
    private static final String FIELDS = "id, name, description, status, revision, active_version, created_at, updated_at";
    private static final String VISIBLE = "owner_id = :owner AND deleted_at IS NULL";
    private static final String MATCHES = VISIBLE + """
             AND status = COALESCE(:status, status)
             AND name ILIKE :pattern ESCAPE '!'
            """;

    private final JdbcClient jdbc;

    Workflows(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Workflow create(UUID owner, String name, String description) {
        return jdbc.sql("""
                INSERT INTO workflows (id, owner_id, name, description)
                VALUES (:id, :owner, :name, :description)
                RETURNING %s
                """.formatted(FIELDS))
                .param("id", UUID.randomUUID()).param("owner", owner)
                .param("name", name).param("description", description)
                .query(Workflows::row).single();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkflowPage list(UUID owner, String nameQuery, Status status, int page, int size) {
        String pattern = "%" + nameQuery.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        String statusName = status == null ? null : status.name();
        long total = filteredQuery("SELECT COUNT(*) FROM workflows", owner, statusName, pattern)
                .query(Long.class).single();
        List<Workflow> items = filteredQuery("SELECT " + FIELDS + " FROM workflows", owner, statusName, pattern,
                " ORDER BY updated_at DESC, id DESC LIMIT :size OFFSET :offset")
                .param("size", size).param("offset", (long) (page - 1) * size)
                .query(Workflows::row).list();
        return new WorkflowPage(items, page, size, total);
    }

    Optional<Workflow> update(UUID owner, UUID id, String name, String description, int revision) {
        return jdbc.sql("""
                UPDATE workflows
                SET name = :name, description = :description, revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                WHERE %s AND id = :id AND revision = :revision
                RETURNING %s
                """.formatted(VISIBLE, FIELDS))
                .param("owner", owner).param("id", id).param("revision", revision)
                .param("name", name).param("description", description)
                .query(Workflows::row).optional();
    }

    boolean exists(UUID owner, UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM workflows WHERE " + VISIBLE + " AND id = :id)")
                .param("owner", owner).param("id", id).query(Boolean.class).single();
    }

    boolean delete(UUID owner, UUID id) {
        return jdbc.sql("UPDATE workflows SET deleted_at = CURRENT_TIMESTAMP WHERE " + VISIBLE + " AND id = :id")
                .param("owner", owner).param("id", id).update() == 1;
    }

    WorkflowStats stats(UUID owner) {
        return jdbc.sql("""
                SELECT COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE status = 'ACTIVE') AS active,
                       COUNT(*) FILTER (WHERE status = 'DRAFT') AS draft,
                       COUNT(*) FILTER (WHERE status = 'INACTIVE') AS inactive
                FROM workflows WHERE %s
                """.formatted(VISIBLE))
                .param("owner", owner)
                .query((rs, unused) -> new WorkflowStats(rs.getLong("total"), rs.getLong("active"),
                        rs.getLong("draft"), rs.getLong("inactive")))
                .single();
    }

    private JdbcClient.StatementSpec filteredQuery(String select, UUID owner, String status, String pattern, String suffix) {
        return jdbc.sql(select + " WHERE " + MATCHES + suffix)
                .param("owner", owner).param("status", status, Types.VARCHAR).param("pattern", pattern);
    }

    private JdbcClient.StatementSpec filteredQuery(String select, UUID owner, String status, String pattern) {
        return filteredQuery(select, owner, status, pattern, "");
    }

    private static Workflow row(ResultSet rs, int unused) throws SQLException {
        return new Workflow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"),
                Status.valueOf(rs.getString("status")), rs.getInt("revision"),
                rs.getObject("active_version", Integer.class),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }

    enum Status { DRAFT, ACTIVE, INACTIVE }

    record Workflow(UUID id, String name, String description, Status status, int revision, Integer activeVersion,
                    Instant createdAt, Instant updatedAt) {}

    record WorkflowPage(List<Workflow> items, int page, int size, long total) {}

    record WorkflowStats(long total, long active, long draft, long inactive) {}
}
