package com.flowforgeai.workflow;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class WorkflowQueueMetrics implements MeterBinder {
    private final JdbcClient jdbc;

    WorkflowQueueMetrics(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (String status : new String[]{"QUEUED", "RUNNING", "WAITING_RETRY"}) {
            Gauge.builder("flowforge.workflow.queue.depth", this, metrics -> metrics.countRuns(status))
                    .tag("status", status).description("Shared PostgreSQL run count").register(registry);
        }
        Gauge.builder("flowforge.workflow.outbox.depth", this, WorkflowQueueMetrics::countOutbox)
                .description("Shared PostgreSQL dispatch outbox count").register(registry);
    }

    private double countRuns(String status) {
        // Keep the query restricted to live rows, using the existing partial index.
        try {
            return jdbc.sql("SELECT count(*) FROM workflow_runs WHERE status IN (" + ExecutionStore.LIVE + ") AND status = :status")
                    .param("status", status).query(Long.class).single();
        } catch (DataAccessException unavailable) {
            return Double.NaN;
        }
    }

    private double countOutbox() {
        try {
            return jdbc.sql("SELECT count(*) FROM workflow_dispatch_outbox").query(Long.class).single();
        } catch (DataAccessException unavailable) {
            return Double.NaN;
        }
    }
}
