package com.flowforgeai.workflow;

import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/** Publishes ready notifications outside the request transaction. */
class WorkflowDispatchRelay {
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowDispatchRelay.class);
    private static final int BATCH_SIZE = 16;
    private final WorkflowDispatchOutbox outbox;
    private final RabbitTemplate rabbit;

    WorkflowDispatchRelay(WorkflowDispatchOutbox outbox, RabbitTemplate rabbit) {
        this.outbox = outbox;
        this.rabbit = rabbit;
    }

    @Scheduled(fixedDelayString = "${flowforge.workflow.outbox-poll-ms:250}")
    void publishPending() {
        for (int sent = 0; sent < BATCH_SIZE; sent++) {
            var claim = outbox.claim(Instant.now());
            if (claim.isEmpty()) return;
            var notification = claim.orElseThrow();
            if (!notification.queued()) {
                // The database worker already advanced this run.
                outbox.complete(notification);
                continue;
            }
            try {
                var correlation = new CorrelationData(notification.id().toString());
                rabbit.convertAndSend("", WorkflowRabbit.READY_QUEUE, notification.runId().toString(), message -> {
                    message.getMessageProperties().setMessageId(notification.id().toString());
                    message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                    return message;
                }, correlation);
                var confirmation = correlation.getFuture().get(3, TimeUnit.SECONDS);
                if (confirmation.ack() && correlation.getReturned() == null) {
                    outbox.complete(notification);
                    continue;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (AmqpException | ExecutionException | TimeoutException unavailable) {
                // The durable row will be retried. A late broker confirm can cause a duplicate hint.
            }
            outbox.retry(notification, Instant.now());
            LOG.warn("Workflow notification was not confirmed. The relay will retry; database polling remains available.");
            return;
        }
    }
}
