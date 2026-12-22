package com.flowforgeai.workflow;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/connections")
class ConnectionController {
    private static final String KEY_PATTERN = "[A-Za-z0-9._~+/-]+={0,2}";
    private final WorkflowConnections connections;
    private final HttpActivity http;
    private final WorkflowActivityProviders providers;

    ConnectionController(WorkflowConnections connections, HttpActivity http, WorkflowActivityProviders providers) {
        this.connections = connections;
        this.http = http;
        this.providers = providers;
    }

    @GetMapping
    WorkflowConnections.ConnectionList list(Authentication authentication) {
        return connections.list(WorkflowController.owner(authentication));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowConnections.Connection create(Authentication authentication, @Valid @RequestBody Create form) {
        return connections.create(WorkflowController.owner(authentication), form.kind(), form.name(), form.scope().strip(), form.key());
    }

    @PutMapping("/{id}/key")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replaceKey(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody Key form) {
        connections.replaceKey(WorkflowController.owner(authentication), id, form.key());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Authentication authentication, @PathVariable UUID id) {
        connections.delete(WorkflowController.owner(authentication), id);
    }

    @PostMapping("/{id}/test")
    TestResult test(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody Test form) {
        var access = connections.forTest(WorkflowController.owner(authentication), id);
        if (access.connection().kind() == WorkflowConnections.Kind.API) {
            if (form.url() == null || !access.connection().scope().equals(WorkflowConnections.httpsOrigin(form.url().strip()))) {
                throw WorkflowConnections.badRequest("Enter an HTTPS test URL on the saved API origin.");
            }
            var response = http.execute(new WorkflowDefinition.ApiCall("Connection test", "HEAD", form.url().strip()), access.key());
            return new TestResult(response.succeeded(), response.succeeded() ? "The API returned a successful response." : response.detail());
        }
        if (form.recipient() == null || form.recipient().isBlank()) throw WorkflowConnections.badRequest("Enter a test recipient.");
        String provider = access.connection().kind() == WorkflowConnections.Kind.GMAIL ? "Gmail" : "Resend";
        var response = providers.send(form.recipient(), "FlowForge connection test", "This message verifies your saved " + provider + " connection.",
                "flowforge/connection-test/" + UUID.randomUUID(), access);
        return new TestResult(response.succeeded(), response.succeeded() ? provider + " accepted the test email. Check your inbox." : response.detail());
    }

    record Create(@NotNull WorkflowConnections.Kind kind, @NotBlank @Size(max = 80) String name,
                  @NotBlank @Size(max = 254) String scope,
                  @NotBlank @Size(min = 8, max = 2048) @Pattern(regexp = KEY_PATTERN) String key) {}
    record Key(@NotBlank @Size(min = 8, max = 2048) @Pattern(regexp = KEY_PATTERN) String key) {}
    record Test(@Size(max = 2048) String url, @Email @Size(max = 254) String recipient) {}
    record TestResult(boolean succeeded, String detail) {}
}
