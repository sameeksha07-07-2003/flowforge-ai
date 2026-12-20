package com.flowforgeai.workflow;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.flowforgeai.workflow.Workflows.Status;
import com.flowforgeai.workflow.Workflows.Workflow;
import com.flowforgeai.workflow.Workflows.WorkflowPage;
import com.flowforgeai.workflow.Workflows.WorkflowStats;
import com.flowforgeai.workflow.WorkflowBuilder.BuilderState;
import com.flowforgeai.workflow.WorkflowDefinition.Issue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/workflows")
class WorkflowController {
    private final Workflows workflows;
    private final WorkflowBuilder builder;
    private final ExecutionStore executions;
    private final WorkflowDraftGenerator generator;

    WorkflowController(Workflows workflows, WorkflowBuilder builder, ExecutionStore executions, WorkflowDraftGenerator generator) {
        this.workflows = workflows;
        this.builder = builder;
        this.executions = executions;
        this.generator = generator;
    }

    @PostMapping
    ResponseEntity<Workflow> create(Authentication authentication, @Valid @RequestBody CreateWorkflow form) {
        var created = workflows.create(owner(authentication), form.name(), form.description());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    WorkflowPage list(Authentication authentication, @RequestParam(defaultValue = "") String q,
                      @RequestParam(required = false) Status status,
                      @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        String nameQuery = q.strip();
        if (page < 1 || size < 1 || size > 100 || nameQuery.length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a valid page, page size and search term.");
        }
        return workflows.list(owner(authentication), nameQuery, status, page, size);
    }

    @PostMapping("/ai-draft")
    ResponseEntity<BuilderState> createAiDraft(Authentication authentication, @Valid @RequestBody DraftPrompt request) {
        var draft = generator.generate(request.prompt().strip());
        return ResponseEntity.status(HttpStatus.CREATED).body(builder.createGeneratedDraft(owner(authentication), draft));
    }

    @GetMapping("/stats")
    WorkflowStats stats(Authentication authentication) {
        return workflows.stats(owner(authentication));
    }

    @GetMapping("/{id}/builder")
    BuilderState builder(Authentication authentication, @PathVariable UUID id) {
        return builder.load(owner(authentication), id);
    }

    @PutMapping("/{id}/draft")
    BuilderState saveDraft(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody SaveDraft form) {
        return builder.save(owner(authentication), id, form.revision(), form.definition());
    }

    @PostMapping("/{id}/validate")
    Validation validateDraft(Authentication authentication, @PathVariable UUID id,
                             @Valid @RequestBody WorkflowDefinition definition) {
        if (!workflows.exists(owner(authentication), id)) throw unavailable();
        var issues = builder.activationIssues(owner(authentication), definition);
        Instant next = definition.trigger().issues().isEmpty() ? definition.trigger().nextAfter(Instant.now()) : null;
        return new Validation(issues.isEmpty(), issues, next);
    }

    @PostMapping("/{id}/layout")
    WorkflowDefinition arrangeDraft(Authentication authentication, @PathVariable UUID id,
                                    @Valid @RequestBody WorkflowDefinition definition) {
        if (!workflows.exists(owner(authentication), id)) throw unavailable();
        return WorkflowLayout.arrange(definition);
    }

    @GetMapping("/{id}/versions")
    WorkflowBuilder.VersionPage versions(Authentication authentication, @PathVariable UUID id,
                                         @RequestParam(required = false) Integer before,
                                         @RequestParam(defaultValue = "10") int size) {
        if (size < 1 || size > 20 || before != null && before < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid version history page.");
        }
        return builder.versions(owner(authentication), id, before, size);
    }

    @GetMapping("/{id}/versions/{version}")
    WorkflowBuilder.VersionDetails version(Authentication authentication, @PathVariable UUID id, @PathVariable int version) {
        return builder.version(owner(authentication), id, version);
    }

    @PostMapping("/{id}/versions/{version}/restore")
    BuilderState restoreVersion(Authentication authentication, @PathVariable UUID id, @PathVariable int version,
                                @Valid @RequestBody Activate form) {
        return builder.restoreVersion(owner(authentication), id, version, form.revision());
    }

    @PostMapping("/{id}/activate")
    BuilderState activate(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody Activate form) {
        return builder.activate(owner(authentication), id, form.revision());
    }

    @PutMapping("/{id}/schedule")
    BuilderState schedule(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody Schedule form) {
        return builder.setSchedulePaused(owner(authentication), id, form.paused());
    }

    @PostMapping("/{id}/run")
    ResponseEntity<RunReceipt> run(Authentication authentication, @PathVariable UUID id) {
        return ResponseEntity.accepted().body(new RunReceipt(executions.manual(owner(authentication), id)));
    }

    @PatchMapping("/{id}")
    Workflow update(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody UpdateWorkflow form) {
        UUID owner = owner(authentication);
        return workflows.update(owner, id, form.name(), form.description(), form.revision()).orElseThrow(() -> {
            if (workflows.exists(owner, id)) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "This workflow was updated. Reload it before saving.");
            }
            return unavailable();
        });
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(Authentication authentication, @PathVariable UUID id) {
        if (!workflows.delete(owner(authentication), id)) {
            throw unavailable();
        }
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, Object>> validationError(MethodArgumentNotValidException exception) {
        var fields = new LinkedHashMap<String, String>();
        exception.getBindingResult().getFieldErrors()
                .forEach(error -> fields.putIfAbsent(error.getField(), error.getDefaultMessage()));
        return ResponseEntity.badRequest().body(Map.of("message", "Check the highlighted fields.", "fields", fields));
    }

    @ExceptionHandler(WorkflowBuilder.InvalidDefinition.class)
    ResponseEntity<Map<String, Object>> invalidDefinition(WorkflowBuilder.InvalidDefinition exception) {
        return ResponseEntity.status(422).body(Map.of("message", "Check the workflow definition.", "issues", exception.issues()));
    }

    static UUID owner(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow not found.");
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    record CreateWorkflow(@NotBlank(message = "Enter a workflow name.")
                          @Size(max = 120, message = "Use 120 characters or fewer.") String name,
                          @Size(max = 1000, message = "Use 1,000 characters or fewer.") String description) {
        CreateWorkflow {
            name = clean(name);
            description = clean(description);
        }
    }

    record UpdateWorkflow(@NotBlank(message = "Enter a workflow name.")
                          @Size(max = 120, message = "Use 120 characters or fewer.") String name,
                          @Size(max = 1000, message = "Use 1,000 characters or fewer.") String description,
                          @NotNull @Positive Integer revision) {
        UpdateWorkflow {
            name = clean(name);
            description = clean(description);
        }
    }

    record SaveDraft(@NotNull @PositiveOrZero Integer revision, @NotNull @Valid WorkflowDefinition definition) {}

    record Activate(@NotNull @PositiveOrZero Integer revision) {}
    record Schedule(@NotNull Boolean paused) {}
    record DraftPrompt(@NotBlank @Size(max = 2000) String prompt) {}

    record Validation(boolean valid, List<Issue> issues, Instant nextRunAt) {}
    record RunReceipt(UUID runId) {}
}
