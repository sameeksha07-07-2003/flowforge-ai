package com.flowforgeai.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class Accounts {
    private static final String USER_FIELDS = "id, full_name, email, password_hash, google_subject";
    private final JdbcClient jdbc;

    Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Account> byId(UUID id) {
        return jdbc.sql("SELECT " + USER_FIELDS + " FROM app_users WHERE id = :id")
                .param("id", id).query(Accounts::row).optional();
    }

    Optional<Account> byEmail(String email) {
        return jdbc.sql("SELECT " + USER_FIELDS + " FROM app_users WHERE email = :email")
                .param("email", email).query(Accounts::row).optional();
    }

    Optional<Account> byGoogleSubject(String subject) {
        return jdbc.sql("SELECT " + USER_FIELDS + " FROM app_users WHERE google_subject = :subject")
                .param("subject", subject).query(Accounts::row).optional();
    }

    Optional<Account> insert(String name, String email, String hash, String googleSubject, String policyVersion) {
        return jdbc.sql("""
                INSERT INTO app_users (id, full_name, email, password_hash, google_subject, policy_version)
                VALUES (:id, :name, :email, :hash, :subject, :policy)
                ON CONFLICT DO NOTHING RETURNING %s
                """.formatted(USER_FIELDS))
                .param("id", UUID.randomUUID()).param("name", name).param("email", email)
                .param("hash", hash).param("subject", googleSubject).param("policy", policyVersion)
                .query(Accounts::row).optional();
    }

    void insertReset(UUID user, String tokenHash, Instant expiresAt) {
        jdbc.sql("DELETE FROM password_reset_tokens WHERE expires_at <= CURRENT_TIMESTAMP").update();
        jdbc.sql("""
                INSERT INTO password_reset_tokens (token_hash, user_id, expires_at)
                VALUES (:hash, :id, :expires)
                """).param("hash", tokenHash).param("id", user).param("expires", Timestamp.from(expiresAt)).update();
    }

    Optional<UUID> lockAccountForReset(String tokenHash) {
        return jdbc.sql("""
                SELECT u.id FROM app_users u JOIN password_reset_tokens r ON r.user_id = u.id
                WHERE r.token_hash = :hash AND r.expires_at > CURRENT_TIMESTAMP
                FOR UPDATE OF u
                """).param("hash", tokenHash).query(UUID.class).optional();
    }

    boolean consumeReset(String tokenHash) {
        return jdbc.sql("""
                DELETE FROM password_reset_tokens
                WHERE token_hash = :hash AND expires_at > CURRENT_TIMESTAMP
                """).param("hash", tokenHash).update() == 1;
    }

    void replacePassword(UUID id, String hash) {
        jdbc.sql("UPDATE app_users SET password_hash = :hash WHERE id = :id")
                .param("hash", hash).param("id", id).update();
        jdbc.sql("DELETE FROM password_reset_tokens WHERE user_id = :id").param("id", id).update();
        jdbc.sql("DELETE FROM spring_session WHERE principal_name = :principal")
                .param("principal", id.toString()).update();
    }

    private static Account row(ResultSet rs, int ignored) throws SQLException {
        return new Account(rs.getObject("id", UUID.class), rs.getString("full_name"),
                rs.getString("email"), rs.getString("password_hash"), rs.getString("google_subject"));
    }

    record Account(UUID id, String fullName, String email, String passwordHash, String googleSubject) {}
}
