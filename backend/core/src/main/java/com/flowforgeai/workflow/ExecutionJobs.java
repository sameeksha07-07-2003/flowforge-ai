package com.flowforgeai.workflow;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import com.flowforgeai.workflow.ExecutionStore.Job;
import com.flowforgeai.workflow.ExecutionStore.LeaseLost;
import com.flowforgeai.workflow.ExecutionStore.Progress;
import com.flowforgeai.workflow.ExecutionStore.RunStatus;
import com.flowforgeai.workflow.ExecutionStore.StepStatus;
import com.flowforgeai.workflow.HttpActivity.Result;
import io.opentelemetry.context.Context;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowforge.workflow.jobs-enabled", havingValue = "true", matchIfMissing = true)
class ExecutionJobs {
    private static final int MAX_PARALLEL_STEPS = 3;
    static final int MAX_POLL_BATCH = 16;
    private final ExecutionStore store;
    private final HttpActivity http;
    private final WorkflowActivityProviders providers;
    private final WorkflowAiActivities ai;
    private final WorkflowDataActivities data;
    private final WorkflowConnections connections;
    private final WorkflowTelemetry telemetry;
    private final long retrySeconds;
    private final ReentrantLock runSlot = new ReentrantLock(true);
    private volatile LeaseRenewal activeLease;

    ExecutionJobs(ExecutionStore store, HttpActivity http, WorkflowActivityProviders providers, WorkflowAiActivities ai, WorkflowDataActivities data,
                  WorkflowConnections connections, WorkflowTelemetry telemetry,
                  @Value("${flowforge.workflow.retry-delay-seconds:5}") long retrySeconds) {
        this.store = store;
        this.http = http;
        this.providers = providers;
        this.ai = ai;
        this.data = data;
        this.connections = connections;
        this.telemetry = telemetry;
        this.retrySeconds = Math.max(1, retrySeconds);
    }

    @Scheduled(fixedDelayString = "${flowforge.workflow.run-poll-ms:${flowforge.workflow.poll-ms:1000}}")
    void runs() {
        // Drain an available backlog without sleeping between runs. Reacquire the fair
        // lock for each claim so a waiting RabbitMQ delivery can also make progress.
        for (int claimed = 0; claimed < MAX_POLL_BATCH; claimed++) {
            try {
                runSlot.lockInterruptibly();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!claimAndRun(null)) return;
        }
    }

    void wake(UUID runId) throws InterruptedException {
        runSlot.lockInterruptibly();
        claimAndRun(runId);
    }

    private boolean claimAndRun(UUID runId) {
        try {
            Instant now = Instant.now();
            var job = runId == null ? store.claim(now) : store.claim(now, runId);
            if (job.isEmpty()) return false;
            execute(job.orElseThrow(), runId == null ? "DATABASE" : "RABBITMQ");
            return true;
        } finally {
            runSlot.unlock();
        }
    }

    @Scheduled(fixedDelay = 5_000)
    void renewActiveLease() {
        var active = activeLease;
        Instant now = Instant.now();
        if (active != null && now.isBefore(active.deadline())) store.renewLease(active.job(), now);
    }

    private void execute(Job job, String source) {
        activeLease = new LeaseRenewal(job, Instant.now().plusSeconds(90));
        long started = System.nanoTime();
        try (var trace = telemetry.start("workflow.execute", WorkflowTelemetry.restored(job.traceparent()), job.id())) {
            trace.source(source);
            String outcome;
            boolean failed;
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                RunStatus status = run(job, workers);
                outcome = status.name();
                failed = status == RunStatus.FAILED;
            } catch (LeaseLost ignored) {
                // An expired worker must leave all further updates to the new lease holder.
                outcome = "LEASE_LOST";
                failed = true;
            } catch (RuntimeException failure) {
                outcome = "INTERNAL_ERROR";
                failed = true;
                try {
                    store.fail(job, "An internal error stopped the execution.", Instant.now());
                } catch (LeaseLost ignored) {
                    outcome = "LEASE_LOST";
                }
            }
            trace.outcome(outcome, failed);
            telemetry.worker(outcome, Duration.ofNanos(System.nanoTime() - started));
        } finally {
            activeLease = null;
        }
    }

    private RunStatus run(Job job, ExecutorService workers) {
        var progress = new HashMap<UUID, Progress>();
        store.progress(job.id()).forEach(step -> progress.put(step.id(), step));
        var routes = new WorkflowRoutes(job.definition());
        var remaining = new ArrayList<>(job.definition().nodes());
        remaining.removeIf(step -> terminal(progress.get(step.id())));

        while (!remaining.isEmpty()) {
            if (cancelIfRequested(job)) return RunStatus.CANCELED;
            Instant now = Instant.now();
            var ready = remaining.stream().filter(step -> routes.incoming(step.id())
                    .keySet().stream().allMatch(parent -> terminal(progress.get(parent))))
                    .filter(step -> !now.isBefore(retryAt(progress.get(step.id())))).toList();
            if (ready.isEmpty()) {
                var nextRetry = progress.values().stream().filter(step -> step.status() == StepStatus.WAITING_RETRY)
                        .map(Progress::retryAt).min(Instant::compareTo);
                if (nextRetry.isPresent()) {
                    store.waitForRetry(job, nextRetry.get(), now);
                    return RunStatus.WAITING_RETRY;
                }
                store.finish(job, RunStatus.FAILED, "The workflow graph could not be resolved.", now);
                return RunStatus.FAILED;
            }
            var first = ready.getFirst();
            var batch = ExecutionStore.safeToRepeat(first)
                    ? ready.stream().takeWhile(ExecutionStore::safeToRepeat).limit(MAX_PARALLEL_STEPS).toList() : List.of(first);
            activeLease = new LeaseRenewal(job, now.plusSeconds(90));
            runBatch(job, batch, routes, progress, workers);
            remaining.removeIf(step -> terminal(progress.get(step.id())));
        }
        if (cancelIfRequested(job)) return RunStatus.CANCELED;
        boolean failed = progress.values().stream().anyMatch(step -> step.status() == StepStatus.FAILED);
        RunStatus status = failed ? RunStatus.FAILED : RunStatus.SUCCEEDED;
        store.finish(job, status,
                failed ? "At least one activity failed." : null, Instant.now());
        return status;
    }

    private void runBatch(Job job, List<WorkflowDefinition.Node> batch, WorkflowRoutes routes,
                          Map<UUID, Progress> progress, ExecutorService workers) {
        var previous = Map.copyOf(progress);
        Context traceParent = Context.current();
        var work = new ArrayList<Callable<Progress>>();
        for (var step : batch) {
            var incoming = routes.incoming(step.id());
            var selectedParents = incoming.entrySet().stream().filter(parent -> routes.selected(parent.getKey(), parent.getValue(), previous))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            boolean runStep = routes.selected(step.id(), previous) && (incoming.isEmpty() || !selectedParents.isEmpty())
                    && selectedParents.stream().allMatch(parent -> incoming.get(parent).stream()
                    .anyMatch(edge -> WorkflowRoutes.matches(previous.get(parent), edge.outcome())));
            if (runStep) {
                work.add(() -> {
                    try (var trace = telemetry.start("workflow.activity", traceParent, job.id())) {
                        trace.activity(step.id(), step.type());
                        long started = System.nanoTime();
                        try {
                            Progress result = runStep(job, step, selectedParents, previous);
                            if (result == null) {
                                trace.outcome("INTERRUPTED", false);
                            } else {
                                trace.outcome(result.status().name(), result.status() != StepStatus.SUCCEEDED);
                                telemetry.step(step.type(), result.status(), Duration.ofNanos(System.nanoTime() - started));
                            }
                            return result;
                        } catch (RuntimeException failure) {
                            trace.outcome("INTERRUPTED", true);
                            throw failure;
                        }
                    }
                });
            } else {
                store.skipStep(job, step.id(), Instant.now());
                progress.put(step.id(), new Progress(step.id(), StepStatus.SKIPPED, 0, 0, null, null, null));
            }
        }
        try {
            for (var completed : workers.invokeAll(work)) {
                Progress result = completed.get();
                if (result != null) progress.put(result.id(), result);
            }
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException("The activity worker stopped.", failure.getCause());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new LeaseLost();
        }
    }

    private Progress runStep(Job job, WorkflowDefinition.Node step, Set<UUID> incoming, Map<UUID, Progress> previous) {
        Instant started = Instant.now();
        if (store.shouldStop(job, started)) return null;
        Progress last = previous.get(step.id());
        int retries = last == null ? 0 : last.retries();
        int attempt = store.beginStep(job, step.id(), started);
        if (store.shouldStop(job, Instant.now())) return null;
        var result = activity(job, step, incoming, previous);
        Instant now = Instant.now();
        boolean waiting = !result.succeeded() && result.retryable() && retries < ExecutionStore.MAX_STEP_RETRIES
                && "API_CALL".equals(step.type()) && HttpActivity.replayable(step.config().method()) && !store.shouldStop(job, now);
        StepStatus status = result.succeeded() ? StepStatus.SUCCEEDED : waiting ? StepStatus.WAITING_RETRY : StepStatus.FAILED;
        Instant retryAt = waiting ? now.plusSeconds(retrySeconds * (retries + 1)) : null;
        store.finishStep(job, step.id(), attempt, status, result, now, retryAt);
        return new Progress(step.id(), status, attempt, waiting ? retries + 1 : retries, result.output(), result.detail(), retryAt);
    }

    private static Instant retryAt(Progress progress) {
        return progress == null || progress.retryAt() == null ? Instant.MIN : progress.retryAt();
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
        if ("AI_EXTRACT".equals(step.type())) return ai.extract(input, config);
        if ("AI_CLASSIFY".equals(step.type())) return ai.classify(input, config);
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
            return access == null ? providers.send(job.owner(), config.recipient(), config.subject(), message, key)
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
