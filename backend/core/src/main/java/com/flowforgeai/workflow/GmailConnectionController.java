package com.flowforgeai.workflow;

import java.io.Serializable;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import com.flowforgeai.auth.AuthProperties;
import com.flowforgeai.mail.GmailMailSender;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/connections/gmail")
class GmailConnectionController {
    private static final String PENDING = "flowforge.gmail.connection";
    private final WorkflowConnections connections;
    private final GmailMailSender gmail;
    private final String publicOrigin;
    private final SecureRandom random = new SecureRandom();

    GmailConnectionController(WorkflowConnections connections, GmailMailSender gmail, AuthProperties properties) {
        this.connections = connections;
        this.gmail = gmail;
        this.publicOrigin = properties.publicOrigin();
    }

    @PostMapping("/start")
    Start start(Authentication authentication, HttpServletRequest request, @RequestParam(required = false) UUID connectionId) {
        if (!connections.gmailConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Gmail connections are not configured on the server.");
        }
        String state = secret();
        String verifier = secret();
        UUID owner = WorkflowController.owner(authentication);
        String expectedSender = connectionId == null ? null : connections.gmailSender(owner, connectionId);
        request.getSession().setAttribute(PENDING, new Pending(owner,
                state, verifier, connectionId, expectedSender, Instant.now().plusSeconds(600)));
        return new Start(gmail.authorizationUrl(redirectUri(), state, challenge(verifier), expectedSender));
    }

    @GetMapping("/callback")
    ResponseEntity<Void> callback(Authentication authentication, HttpServletRequest request,
                                  @RequestParam(required = false) String state,
                                  @RequestParam(required = false) String code,
                                  @RequestParam(required = false) String error) {
        var session = request.getSession(false);
        UUID owner = WorkflowController.owner(authentication);
        if (session == null || !(session.getAttribute(PENDING) instanceof Pending pending)
                || !owner.equals(pending.owner()) || !pending.expiresAt().isAfter(Instant.now())
                || !pending.state().equals(state)) {
            return redirect("expired");
        }
        session.removeAttribute(PENDING);
        if (error != null) return redirect("cancelled");
        if (code == null || code.isBlank() || code.length() > 4096 || !connections.gmailConfigured()) {
            return redirect("failed");
        }
        try {
            var authorization = gmail.authorize(code, redirectUri(), pending.verifier());
            if (pending.expectedSender() != null && !pending.expectedSender().equals(authorization.email())) return redirect("wrong-account");
            connections.connectGmail(owner, authorization, pending.connectionId());
            return redirect("connected");
        } catch (RestClientException | IllegalArgumentException | ResponseStatusException | DataAccessException failure) {
            // Provider errors can contain authorization codes or tokens. Never pass them to the browser.
            return redirect("failed");
        }
    }

    private String redirectUri() { return publicOrigin + "/api/connections/gmail/callback"; }

    private ResponseEntity<Void> redirect(String result) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(URI.create(publicOrigin + "/connections?gmail=" + result)).build();
    }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable.", unavailable);
        }
    }

    record Start(String authorizationUrl) {}

    private record Pending(UUID owner, String state, String verifier, UUID connectionId, String expectedSender, Instant expiresAt) implements Serializable {
        @Override public String toString() { return "Pending Gmail authorization"; }
    }
}
