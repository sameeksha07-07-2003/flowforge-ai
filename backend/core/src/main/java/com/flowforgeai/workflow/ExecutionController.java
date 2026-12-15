package com.flowforgeai.workflow;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.flowforgeai.workflow.ExecutionStore.RunStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/executions")
class ExecutionController {
    private final ExecutionQueries queries;
    private final ExecutionStore store;

    ExecutionController(ExecutionQueries queries, ExecutionStore store) {
        this.queries = queries;
        this.store = store;
    }

    @GetMapping
    ExecutionQueries.History list(Authentication authentication, @RequestParam(defaultValue = "") String q,
                                  @RequestParam(required = false) RunStatus status,
                                  @RequestParam(defaultValue = "7") int days, @RequestParam(defaultValue = "1") int page,
                                  @RequestParam(defaultValue = "8") int size) {
        if (q.length() > 120 || days < 0 || days > 365 || page < 1 || size < 1 || size > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid execution filter.");
        }
        Instant since = days == 0 ? Instant.EPOCH : Instant.now().minus(days, ChronoUnit.DAYS);
        return queries.history(WorkflowController.owner(authentication), q.strip(), status, since, page, size);
    }

    @GetMapping("/{id}")
    ExecutionQueries.Details details(Authentication authentication, @PathVariable UUID id) {
        return queries.details(WorkflowController.owner(authentication), id);
    }

    @GetMapping("/dashboard")
    ExecutionQueries.Dashboard dashboard(Authentication authentication) {
        return queries.dashboard(WorkflowController.owner(authentication), Instant.now().minus(7, ChronoUnit.DAYS));
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<Void> cancel(Authentication authentication, @PathVariable UUID id) {
        store.cancel(WorkflowController.owner(authentication), id, Instant.now());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/resume")
    ResponseEntity<Void> resume(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody Resume form) {
        store.resume(WorkflowController.owner(authentication), id, form.stepId());
        return ResponseEntity.noContent().build();
    }

    record Resume(@NotNull UUID stepId) {}
}
