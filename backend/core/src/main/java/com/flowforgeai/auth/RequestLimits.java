package com.flowforgeai.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Shared, fixed-window request budgets. PostgreSQL supplies the clock and serializes competing updates. */
@Component
public class RequestLimits {
    enum Policy {
        LOGIN_IP(80, 300), LOGIN_ACCOUNT(10, 300), SIGNUP_IP(15, 300),
        GOOGLE_IP(30, 300), GOOGLE_REDIRECT_IP(60, 300), FORGOT_IP(20, 300),
        RESET_IP(20, 300), RESET_ACCOUNT(3, 900), CSRF_IP(120, 300), CSRF_ACCOUNT(180, 60),
        WORKSPACE_READ(300, 60), WORKSPACE_WRITE(60, 60), WORKFLOW_CREATE(20, 3600),
        EXECUTION_START(20, 60), AI_DRAFT(10, 3600),
        SHARED_EMAIL_ACCOUNT(20, 86400), SHARED_EMAIL_RECIPIENT(10, 86400),
        SHARED_EMAIL_WORKFLOW(100, 86400), SHARED_EMAIL_RECOVERY(50, 86400);

        final int maximum;
        final int windowSeconds;

        Policy(int maximum, int windowSeconds) {
            this.maximum = maximum;
            this.windowSeconds = windowSeconds;
        }
    }

    private final JdbcClient jdbc;

    RequestLimits(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Reserve all shared mailbox budgets together before giving a worker permission to send. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserveWorkflowEmail(UUID owner, String recipient) {
        reserve(Policy.SHARED_EMAIL_ACCOUNT, owner.toString(), "Your daily FlowForge email limit has been reached.");
        reserve(Policy.SHARED_EMAIL_RECIPIENT, AuthService.normalizeEmail(recipient), "The daily FlowForge email limit for this recipient has been reached.");
        reserve(Policy.SHARED_EMAIL_WORKFLOW, "gmail", "FlowForge's daily shared email limit has been reached.");
    }

    /** Keep password-recovery capacity independent of workflow email use. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reservePasswordRecoveryEmail() {
        reserve(Policy.SHARED_EMAIL_RECOVERY, "gmail", "The daily password recovery email limit has been reached.");
    }

    private void reserve(Policy policy, String subject, String reason) {
        int wait = acquire(policy, subject);
        if (wait > 0) throw new EmailLimitExceeded(reason);
    }

    public static final class EmailLimitExceeded extends RuntimeException {
        public EmailLimitExceeded(String message) { super(message); }
    }

    /** Returns zero when admitted, or the remaining window in seconds when limited. */
    int acquire(Policy policy, String subject) {
        byte[] hash = subjectHash(subject);
        boolean admitted = jdbc.sql("""
                INSERT INTO request_rate_limits AS limits (policy, subject_hash, used, expires_at)
                VALUES (:policy, :subject, 1, statement_timestamp() + make_interval(secs => :seconds))
                ON CONFLICT (policy, subject_hash) DO UPDATE SET
                    used = CASE WHEN limits.expires_at <= statement_timestamp() THEN 1 ELSE limits.used + 1 END,
                    expires_at = CASE WHEN limits.expires_at <= statement_timestamp() THEN EXCLUDED.expires_at ELSE limits.expires_at END
                WHERE limits.expires_at <= statement_timestamp() OR limits.used < :maximum
                RETURNING used
                """).param("policy", policy.name()).param("subject", hash)
                .param("seconds", policy.windowSeconds).param("maximum", policy.maximum)
                .query(Integer.class).optional().isPresent();
        if (admitted) return 0;

        // Rejected requests leave the counter and expiry unchanged. Read the latest committed expiry.
        return jdbc.sql("""
                SELECT greatest(1, ceil(extract(epoch FROM expires_at - statement_timestamp())))::integer
                FROM request_rate_limits WHERE policy = :policy AND subject_hash = :subject AND used >= :maximum
                """).param("policy", policy.name()).param("subject", hash).param("maximum", policy.maximum)
                .query(Integer.class).optional().orElse(1);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void removeExpired() {
        jdbc.sql("""
                WITH expired AS (
                    SELECT policy, subject_hash FROM request_rate_limits
                    WHERE expires_at <= statement_timestamp()
                    ORDER BY expires_at LIMIT 10000 FOR UPDATE SKIP LOCKED
                )
                DELETE FROM request_rate_limits limits USING expired
                WHERE limits.policy = expired.policy AND limits.subject_hash = expired.subject_hash
                """).update();
    }

    private static byte[] subjectHash(String subject) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable.", impossible);
        }
    }
}
