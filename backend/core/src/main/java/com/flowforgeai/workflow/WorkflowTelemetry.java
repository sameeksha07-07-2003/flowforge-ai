package com.flowforgeai.workflow;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Trace context is durable; metric dimensions are limited to known outcomes and activity types. */
@Component
class WorkflowTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowTelemetry.class);
    private static final TextMapGetter<String> TRACE_HEADER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String carrier) { return List.of("traceparent"); }

        @Override
        public String get(String carrier, String key) { return "traceparent".equals(key) ? carrier : null; }
    };

    private final Tracer tracer;
    private final MeterRegistry meters;

    WorkflowTelemetry(OpenTelemetry telemetry, MeterRegistry meters) {
        this.tracer = telemetry.getTracer("com.flowforgeai.workflow");
        this.meters = meters;
    }

    static Context restored(String traceparent) {
        return W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, TRACE_HEADER);
    }

    Trace start(String operation, Context parent, UUID runId) {
        Span span = tracer.spanBuilder(operation).setParent(parent)
                .setAttribute("flowforge.run.id", runId.toString()).startSpan();
        return new Trace(span, runId);
    }

    void transition(UUID run, ExecutionStore.RunStatus status, String traceparent) {
        afterCommit(() -> {
            meters.counter("flowforge.workflow.transitions", "status", status.name()).increment();
            LOG.atInfo().addKeyValue("workflowRunId", run)
                    .addKeyValue("workflowTraceId", Span.fromContext(restored(traceparent)).getSpanContext().getTraceId())
                    .addKeyValue("status", status.name()).log("Workflow state changed");
        });
    }

    void claimed(UUID run, String previousStatus, String traceparent, String source, Duration queueWait) {
        afterCommit(() -> {
            meters.counter("flowforge.workflow.claims", "previous_status", previousStatus, "source", source).increment();
            if (queueWait != null && !queueWait.isNegative()) {
                meters.timer("flowforge.workflow.queue.wait", "source", source).record(queueWait);
            }
            LOG.atInfo().addKeyValue("workflowRunId", run)
                    .addKeyValue("workflowTraceId", Span.fromContext(restored(traceparent)).getSpanContext().getTraceId())
                    .addKeyValue("previousStatus", previousStatus).addKeyValue("source", source).log("Workflow claimed");
        });
    }

    void step(String type, ExecutionStore.StepStatus status, Duration elapsed) {
        meters.timer("flowforge.workflow.activity", "type", type, "status", status.name()).record(elapsed);
        LOG.atInfo().addKeyValue("activityType", type).addKeyValue("status", status.name())
                .addKeyValue("durationMs", elapsed.toMillis()).log("Workflow activity completed");
    }

    void dispatch(String outcome, Duration elapsed) {
        meters.timer("flowforge.workflow.dispatch", "outcome", outcome).record(elapsed);
        LOG.atInfo().addKeyValue("outcome", outcome).addKeyValue("durationMs", elapsed.toMillis())
                .log("Workflow notification processed");
    }

    void worker(String outcome, Duration elapsed) {
        meters.timer("flowforge.workflow.worker", "outcome", outcome).record(elapsed);
        LOG.atInfo().addKeyValue("outcome", outcome).addKeyValue("durationMs", elapsed.toMillis())
                .log("Workflow worker finished");
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() { action.run(); }
        });
    }

    static final class Trace implements AutoCloseable {
        private final Span span;
        private final Scope scope;
        private final Map<String, String> previousMdc;

        Trace(Span span, UUID run) {
            this.span = span;
            this.previousMdc = MDC.getCopyOfContextMap();
            this.scope = span.makeCurrent();
            MDC.put("traceId", span.getSpanContext().getTraceId());
            MDC.put("spanId", span.getSpanContext().getSpanId());
            MDC.put("runId", run.toString());
        }

        String traceparent() {
            var context = span.getSpanContext();
            return context.isValid() ? "00-" + context.getTraceId() + "-" + context.getSpanId()
                    + "-" + context.getTraceFlags().asHex() : null;
        }

        void activity(UUID step, String type) {
            span.setAttribute("flowforge.step.id", step.toString());
            span.setAttribute("flowforge.activity.type", type);
            MDC.put("stepId", step.toString());
        }

        void source(String source) {
            span.setAttribute("flowforge.claim.source", source);
        }

        void outcome(String outcome, boolean failed) {
            span.setAttribute("flowforge.outcome", outcome);
            if (failed) span.setStatus(StatusCode.ERROR);
        }

        @Override
        public void close() {
            scope.close();
            span.end();
            if (previousMdc == null) MDC.clear();
            else MDC.setContextMap(previousMdc);
        }
    }
}
