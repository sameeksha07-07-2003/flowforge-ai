package com.flowforgeai.workflow;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class WorkflowConnections {
    private static final int NONCE_LENGTH = 12;
    static final String UNAVAILABLE = "The selected connection is unavailable or does not match this activity.";
    private final JdbcClient jdbc;
    private final PublicHttpActivity publicHttp;
    private final WorkflowAudit audit;
    private final SecretKeySpec encryptionKey;
    private final SecureRandom random = new SecureRandom();

    WorkflowConnections(JdbcClient jdbc, PublicHttpActivity publicHttp, WorkflowAudit audit,
                        @Value("${flowforge.workflow.connections-key:}") String key) {
        this.jdbc = jdbc;
        this.publicHttp = publicHttp;
        this.audit = audit;
        encryptionKey = key.isBlank() ? null : configuredKey(key.strip());
    }

    private static SecretKeySpec configuredKey(String value) {
        try {
            byte[] key = Base64.getDecoder().decode(value);
            if (key.length == 32) return new SecretKeySpec(key, "AES");
        } catch (IllegalArgumentException ignored) {
            // Report how to fix the setting without including its value.
        }
        throw new IllegalStateException("FLOWFORGE_CONNECTIONS_ENCRYPTION_KEY must contain 32 bytes encoded as Base64.");
    }

    ConnectionList list(UUID owner) {
        var entries = jdbc.sql("""
                SELECT id, name, kind, scope FROM workflow_connections WHERE owner_id = :owner ORDER BY created_at DESC, id
                """).param("owner", owner).query((rs, row) -> new Connection(rs.getObject("id", UUID.class), rs.getString("name"),
                Kind.valueOf(rs.getString("kind")), rs.getString("scope"))).list();
        return new ConnectionList(encryptionKey != null, entries);
    }

    @Transactional
    public Connection create(UUID owner, Kind kind, String name, String scope, String key) {
        requireConfiguration();
        if (name.isBlank() || name.indexOf(0) >= 0) throw badRequest("Enter a valid connection name.");
        String approvedScope = kind == Kind.API ? requireApprovedOrigin(scope) : requireSender(scope);
        var connection = new Connection(UUID.randomUUID(), name.strip(), kind, approvedScope);
        jdbc.sql("""
                INSERT INTO workflow_connections (id, owner_id, kind, name, scope, encrypted_key)
                VALUES (:id, :owner, :kind, :name, :scope, :key)
                """).param("id", connection.id()).param("owner", owner).param("kind", kind.name()).param("name", connection.name())
                .param("scope", approvedScope).param("key", encrypt(owner, connection, key)).update();
        audit.connection(owner, connection.id(), connection.name(), WorkflowAudit.Action.CONNECTION_CREATED);
        return connection;
    }

    @Transactional
    public void replaceKey(UUID owner, UUID id, String key) {
        requireConfiguration();
        var connection = lookup(owner, id).orElseThrow(WorkflowConnections::notFound).connection();
        if (jdbc.sql("UPDATE workflow_connections SET encrypted_key = :key WHERE id = :id AND owner_id = :owner")
                .param("key", encrypt(owner, connection, key)).param("id", id).param("owner", owner).update() == 0) {
            throw notFound();
        }
        audit.connection(owner, id, connection.name(), WorkflowAudit.Action.CONNECTION_KEY_ROTATED);
    }

    @Transactional
    public void delete(UUID owner, UUID id) {
        String name = jdbc.sql("DELETE FROM workflow_connections WHERE id = :id AND owner_id = :owner RETURNING name")
                .param("id", id).param("owner", owner).query(String.class).optional().orElseThrow(WorkflowConnections::notFound);
        audit.connection(owner, id, name, WorkflowAudit.Action.CONNECTION_DELETED);
    }

    Optional<Access> forStep(UUID owner, WorkflowDefinition.Node node) {
        Kind kind = Kind.forActivity(node.type());
        if (kind == null || encryptionKey == null) return Optional.empty();
        return lookup(owner, node.config().connectionId()).filter(saved -> saved.connection().kind() == kind)
                .filter(saved -> kind != Kind.API || saved.connection().scope().equals(httpsOrigin(node.config().url())))
                .flatMap(saved -> decrypt(owner, saved));
    }

    Access forTest(UUID owner, UUID id) {
        requireConfiguration();
        var saved = lookup(owner, id).orElseThrow(WorkflowConnections::notFound);
        return decrypt(owner, saved).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Replace this connection’s key to use it."));
    }

    private Optional<Stored> lookup(UUID owner, UUID id) {
        return jdbc.sql("""
                SELECT name, kind, scope, encrypted_key FROM workflow_connections WHERE id = :id AND owner_id = :owner
                """).param("id", id).param("owner", owner).query((rs, row) -> new Stored(
                new Connection(id, rs.getString("name"), Kind.valueOf(rs.getString("kind")), rs.getString("scope")),
                rs.getBytes("encrypted_key"))).optional();
    }

    private byte[] encrypt(UUID owner, Connection connection, String value) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, owner, connection, nonce).doFinal(value.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not encrypt the connection key.", failure);
        }
    }

    private Optional<Access> decrypt(UUID owner, Stored stored) {
        if (stored.encodedKey().length < NONCE_LENGTH + 16) return Optional.empty();
        try {
            var contents = ByteBuffer.wrap(stored.encodedKey());
            byte[] nonce = new byte[NONCE_LENGTH];
            contents.get(nonce);
            byte[] encrypted = new byte[contents.remaining()];
            contents.get(encrypted);
            byte[] clear = cipher(Cipher.DECRYPT_MODE, owner, stored.connection(), nonce).doFinal(encrypted);
            return Optional.of(new Access(stored.connection(), new String(clear, StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            return Optional.empty();
        }
    }

    private Cipher cipher(int mode, UUID owner, Connection connection, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, encryptionKey, new GCMParameterSpec(128, nonce));
        cipher.updateAAD((owner + ":" + connection.id() + ":" + connection.kind() + ":" + connection.scope())
                .getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private String requireApprovedOrigin(String value) {
        String origin = httpsOrigin(value);
        if (origin == null) throw badRequest("Enter an approved HTTPS origin, such as https://api.example.com.");
        URI uri = URI.create(value);
        if ((!uri.getPath().isEmpty() && !uri.getPath().equals("/")) || uri.getRawQuery() != null || !publicHttp.approved(uri)) {
            throw badRequest("Enter an HTTPS origin from the workflow host allowlist without a path or query.");
        }
        return origin;
    }

    static String httpsOrigin(String value) {
        try {
            URI uri = URI.create(value);
            if (uri.getHost() != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
                    && uri.getRawFragment() == null && (uri.getPort() == -1 || uri.getPort() == 443)) {
                return "https://" + uri.getHost().toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid URLs cannot match a saved origin.
        }
        return null;
    }

    private static String requireSender(String value) {
        if (!value.matches("[^@<>\\s\\p{Cntrl}]+@[^@<>\\s\\p{Cntrl}]+\\.[^@<>\\s\\p{Cntrl}]+")) {
            throw badRequest("Enter a verified Resend sender email address.");
        }
        return value;
    }

    private void requireConfiguration() {
        if (encryptionKey == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Set FLOWFORGE_CONNECTIONS_ENCRYPTION_KEY on the server to save or use connections.");
    }

    static ResponseStatusException badRequest(String detail) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "Connection not found."); }

    enum Kind {
        API, RESEND;

        static Kind forActivity(String type) {
            return switch (type) {
                case "API_CALL" -> API;
                case "SEND_EMAIL" -> RESEND;
                default -> null;
            };
        }
    }

    record Connection(UUID id, String name, Kind kind, String scope) {}
    record ConnectionList(boolean configured, List<Connection> items) {}
    record Access(Connection connection, String key) {
        @Override public String toString() { return "Connection access for " + connection.id(); }
    }
    private record Stored(Connection connection, byte[] encodedKey) {}
}
