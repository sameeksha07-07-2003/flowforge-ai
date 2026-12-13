package com.flowforgeai.workflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.flowforgeai.workflow.ExecutionStore.Job;
import com.flowforgeai.workflow.ExecutionStore.LeaseLost;
import com.flowforgeai.workflow.ExecutionStore.Progress;
import com.flowforgeai.workflow.ExecutionStore.RunStatus;
import com.flowforgeai.workflow.ExecutionStore.StepStatus;
import com.flowforgeai.workflow.HttpActivity.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowforge.workflow.jobs-enabled", havingValue = "true", matchIfMissing = true)
class ExecutionJobs {
    private final ExecutionStore store;
    private final HttpActivity http;
    private final WorkflowActivityProviders providers;
    private final WorkflowDataActivities data;
    private final WorkflowConnections connections;
    private final long retrySeconds;
    private volatile LeaseRenewal activeLease;

    ExecutionJobs(ExecutionStore store, HttpActivity http, WorkflowActivityProviders providers, WorkflowDataActivities data,
                  WorkflowConnections connections,
                  @Value("${flowforge.workflow.retry-delay-seconds:5}") long retrySeconds) {
        this.store = store;
        this.http = http;
        this.providers = providers;
        this.data = data;
        this.connections = connections;
        this.retrySeconds = Math.max(1, retrySeconds);
    }

    @Scheduled(fixedDelayString = "${flowforge.workflow.poll-ms:1000}")
    void schedules() { store.enqueueDue(Instant.now()); }

    @Scheduled(fixedDelayString = "${flowforge.workflow.poll-ms:1000}")
    void runs() { store.claim(Instant.now()).ifPresent(this::execute); }

    @Scheduled(fixedDelay = 5_000)
    void renewActiveLease() {
        var active = activeLease;
        Instant now = Instant.now();
        if (active != null && now.isBefore(active.deadline())) store.renewLease(active.job(), now);
    }

    private void execute(Job job) {
        activeLease = new LeaseRenewal(job, Instant.now().plusSeconds(90));
        try {
            run(job);
        } catch (LeaseLost ignored) {
            // An expired worker must leave all further updates to the new lease holder.
        } catch (RuntimeException failure) {
            try {
                store.fail(job, "An internal error stopped the execution.", Instant.now());
            } catch (LeaseLost ignored) {
                // The lease expired before the error could be recorded.
            }
        } finally {
            activeLease = null;
        }
    }

    private void run(Job job) {
        var progress = new HashMap<UUID, Progress>();
        store.progress(job.id()).forEach(step -> progress.put(step.id(), step));
        var routes = new WorkflowRoutes(job.definition());
        var remaining = new ArrayList<>(job.definition().nodes());
        remaining.removeIf(step -> terminal(progress.get(step.id())));

        while (!remaining.isEmpty()) {
            if (cancelIfRequested(job)) return;
            var next = remaining.stream().filter(step -> routes.incoming(step.id())
                    .keySet().stream().allMatch(parent -> terminal(progress.get(parent)))).findFirst();
            if (next.isEmpty()) {
                store.finish(job, RunStatus.FAILED, "The workflow graph could not be resolved.", Instant.now());
                return;
            }
            var step = next.get();
            var incoming = routes.incoming(step.id());
            var selectedParents = incoming.entrySet().stream().filter(parent -> routes.selected(parent.getKey(), parent.getValue(), progress))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            boolean runStep = routes.selected(step.id(), progress) && (incoming.isEmpty() || !selectedParents.isEmpty())
                    && selectedParents.stream().allMatch(parent -> incoming.get(parent).stream()
                    .anyMatch(edge -> WorkflowRoutes.matches(progress.get(parent), edge.outcome())));
            if (runStep) {
                int retries = progress.containsKey(step.id()) ? progress.get(step.id()).retries() : 0;
                Instant started = Instant.now();
                int attempt = store.beginStep(job, step.id(), started);
                activeLease = new LeaseRenewal(job, started.plusSeconds(90));
                if (cancelIfRequested(job)) return;
                var result = activity(job, step, selectedParents, progress);
                Instant now = Instant.now();
                boolean waiting = !result.succeeded() && result.retryable() && retries < ExecutionStore.MAX_STEP_RETRIES
                        && "API_CALL".equals(step.type()) && HttpActivity.replayable(step.config().method()) && !store.shouldStop(job, now);
                StepStatus status = result.succeeded() ? StepStatus.SUCCEEDED : waiting ? StepStatus.WAITING_RETRY : StepStatus.FAILED;
                store.finishStep(job, step.id(), attempt, status, result, now,
                        waiting ? now.plusSeconds(retrySeconds * (retries + 1)) : null);
                if (waiting) return;
                progress.put(step.id(), new Progress(step.id(), status, attempt, retries, result.output(), result.detail()));
            } else {
                store.skipStep(job, step.id(), Instant.now());
                progress.put(step.id(), new Progress(step.id(), StepStatus.SKIPPED, 0, 0, null, null));
            }
            remaining.remove(step);
        }
        if (cancelIfRequested(job)) return;
        boolean failed = progress.values().stream().anyMatch(step -> step.status() == StepStatus.FAILED);
        store.finish(job, failed ? RunStatus.FAILED : RunStatus.SUCCEEDED,
                failed ? "At least one activity failed." : null, Instant.now());
    }

    private Result activity(Job job, WorkflowDefinition.Node step, Set<UUID> incoming, Map<UUID, Progress> progress) {
        var config = step.config();
        WorkflowConnections.Access access = config.connectionId() == null ? null : connections.forStep(job.owner(), step).orElse(null);
        if (config.connectionId() != null && access == null) return new Result(null, null, WorkflowConnections.UNAVAILABLE, false);
        if ("API_CALL".equals(step.type())) {
            if (access == null) return http.execute(config.apiCall());
            var result = http.execute(config.apiCall(), access.key());
            String preview = result.output();
            return preview == null ? result : new Result(result.statusCode(), preview.replace(access.key(), "[redacted]")
                    .replace(access.key().replace("/", "\\/"), "[redacted]"), result.detail(), result.retryable(), result.succeeded());
        }

        String input = null;
        if (config.sourceStepId() != null) {
            var source = progress.get(config.sourceStepId());
            if (source == null || source.status() != StepStatus.SUCCEEDED || source.output() == null || source.output().isBlank()) {
                return new Result(null, null, "The selected source step did not produce output text.", false);
            }
            input = source.output();
        }
        if ("AI_SUMMARY".equals(step.type())) {
            return input == null ? new Result(null, null, "Select a successful source step for AI Summary.", false)
                    : providers.summarize(input, config.instructions());
        }
        if ("DATA_PROCESS".equals(step.type())) return data.process(input, config.mappings());
        if ("CONDITION".equals(step.type())) return data.condition(input, config.rule());
        if ("SEND_EMAIL".equals(step.type())) {
            var parts = new ArrayList<String>();
            if (!config.message().isBlank()) parts.add(config.message());
            if (input != null) parts.add(input);
            if (config.includeFailureDetails()) {
                var failures = job.definition().nodes().stream().filter(parent -> incoming.contains(parent.id()))
                        .filter(parent -> progress.get(parent.id()).status() == StepStatus.FAILED)
                        .map(parent -> parent.config().name() + " — "
                                + Objects.requireNonNullElse(progress.get(parent.id()).detail(), "Activity failed.")).toList();
                if (!failures.isEmpty()) parts.add("Failed activities:\n" + String.join("\n", failures));
            }
            if (parts.isEmpty()) return new Result(null, null, "No message content was available for this email.", false);
            String key = "flowforge/" + job.id() + "/" + step.id();
            String message = String.join("\n\n", parts);
            return access == null ? providers.send(config.recipient(), config.subject(), message, key)
                    : providers.send(config.recipient(), config.subject(), message, key, access);
        }
        return new Result(null, null, "This activity type is unavailable.", false);
    }

    private boolean cancelIfRequested(Job job) {
        Instant now = Instant.now();
        if (!store.shouldStop(job, now)) return false;
        store.finish(job, RunStatus.CANCELED, "Execution canceled.", now);
        return true;
    }

    private static boolean terminal(Progress progress) { return progress != null && progress.status().terminal(); }

    private record LeaseRenewal(Job job, Instant deadline) {}

}
