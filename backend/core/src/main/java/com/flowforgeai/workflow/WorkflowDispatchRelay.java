package com.flowforgeai.workflow;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/** Publishes ready notifications outside the request transaction. */
class WorkflowDispatchRelay {
    private static final int BATCH_SIZE = 16;
    private final WorkflowDispatchOutbox outbox;
    private final RabbitTemplate rabbit;
    private final WorkflowTelemetry telemetry;

    WorkflowDispatchRelay(WorkflowDispatchOutbox outbox, RabbitTemplate rabbit, WorkflowTelemetry telemetry) {
        this.outbox = outbox;
        this.rabbit = rabbit;
        this.telemetry = telemetry;
    }

    @Scheduled(fixedDelayString = "${flowforge.workflow.outbox-poll-ms:250}")
    void publishPending() {
        for (int sent = 0; sent < BATCH_SIZE; sent++) {
            var claim = outbox.claim(Instant.now());
            if (claim.isEmpty()) return;
            var notification = claim.orElseThrow();
            long started = System.nanoTime();
            try (var trace = telemetry.start("workflow.dispatch", WorkflowTelemetry.restored(notification.traceparent()), notification.runId())) {
                if (!notification.queued()) {
                    // The database worker already advanced this run.
                    outbox.complete(notification);
                    trace.outcome("OBSOLETE", false);
                    telemetry.dispatch("OBSOLETE", Duration.ofNanos(System.nanoTime() - started));
                    continue;
                }
                try {
                    var correlation = new CorrelationData(notification.id().toString());
                    var message = MessageBuilder.withBody(notification.runId().toString().getBytes(StandardCharsets.US_ASCII))
                            .setMessageId(notification.id().toString())
                            .setContentType(MessageProperties.CONTENT_TYPE_TEXT_PLAIN)
                            .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build();
                    rabbit.send("", WorkflowRabbit.READY_QUEUE, message, correlation);
                    var confirmation = correlation.getFuture().get(3, TimeUnit.SECONDS);
                    if (confirmation.ack() && correlation.getReturned() == null) {
                        outbox.complete(notification);
                        trace.outcome("CONFIRMED", false);
                        telemetry.dispatch("CONFIRMED", Duration.ofNanos(System.nanoTime() - started));
                        continue;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    trace.outcome("INTERRUPTED", true);
                    return;
                } catch (AmqpException | ExecutionException | TimeoutException unavailable) {
                    // The durable row will be retried. A late broker confirm can cause a duplicate hint.
                }
                outbox.retry(notification, Instant.now());
                trace.outcome("RETRY", true);
                telemetry.dispatch("RETRY", Duration.ofNanos(System.nanoTime() - started));
                return;
            }
        }
    }
}
