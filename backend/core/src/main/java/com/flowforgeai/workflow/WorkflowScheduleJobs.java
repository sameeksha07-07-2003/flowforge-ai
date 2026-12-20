package com.flowforgeai.workflow;

import java.time.Instant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowforge.workflow.scheduler-enabled", havingValue = "true", matchIfMissing = true)
class WorkflowScheduleJobs {
    private final ExecutionStore store;

    WorkflowScheduleJobs(ExecutionStore store) {
        this.store = store;
    }

    @Scheduled(fixedDelayString = "${flowforge.workflow.poll-ms:1000}")
    void schedules() {
        store.enqueueDue(Instant.now());
    }
}
