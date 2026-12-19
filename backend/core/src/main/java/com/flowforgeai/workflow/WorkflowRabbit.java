package com.flowforgeai.workflow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "flowforge.workflow.rabbit-enabled", havingValue = "true")
class WorkflowRabbit {
    // A new queue name allows existing classic queues to stay intact during upgrades.
    static final String READY_QUEUE = "flowforge.workflow.ready.v2";
    static final String DEAD_EXCHANGE = "flowforge.workflow.dlx";
    static final String DEAD_QUEUE = "flowforge.workflow.dead";
    static final int DELIVERY_LIMIT = 3;
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowRabbit.class);
    private final ObjectProvider<ExecutionJobs> worker;

    WorkflowRabbit(ObjectProvider<ExecutionJobs> worker) {
        this.worker = worker;
    }

    @Bean
    Declarables workflowQueues() {
        var deadExchange = new DirectExchange(DEAD_EXCHANGE);
        var deadQueue = QueueBuilder.durable(DEAD_QUEUE).quorum()
                .ttl(7 * 24 * 60 * 60 * 1000).maxLength(10_000).maxLengthBytes(16 * 1024 * 1024).build();
        var readyQueue = QueueBuilder.durable(READY_QUEUE).quorum()
                .ttl(60_000).maxLength(1000).maxLengthBytes(1024 * 1024)
                .overflow(QueueBuilder.Overflow.rejectPublish)
                .deadLetterExchange(DEAD_EXCHANGE).deadLetterRoutingKey(DEAD_QUEUE)
                .withArgument("x-dead-letter-strategy", "at-least-once")
                .deliveryLimit(DELIVERY_LIMIT)
                .withArgument("x-delayed-retry-type", "failed")
                .withArgument("x-delayed-retry-min", 1000)
                .withArgument("x-delayed-retry-max", 3000)
                .build();
        return new Declarables(deadExchange, deadQueue, readyQueue,
                BindingBuilder.bind(deadQueue).to(deadExchange).with(DEAD_QUEUE));
    }

    @Bean
    @ConditionalOnProperty(name = "flowforge.workflow.outbox-publisher-enabled", havingValue = "true", matchIfMissing = true)
    WorkflowDispatchRelay workflowDispatchRelay(WorkflowDispatchOutbox outbox, RabbitTemplate rabbit, WorkflowTelemetry telemetry) {
        return new WorkflowDispatchRelay(outbox, rabbit, telemetry);
    }

    @Bean(autowireCandidate = false)
    static SimpleMessageConverter workflowNotificationConverter() {
        return new SimpleMessageConverter() {
            @Override
            public Object fromMessage(Message message) {
                // Validate the bytes in the listener without invoking Java deserialization.
                return message.getBody();
            }
        };
    }

    @RabbitListener(queues = READY_QUEUE, ackMode = "MANUAL", messageConverter = "workflowNotificationConverter",
            autoStartup = "${flowforge.workflow.jobs-enabled:true}")
    void process(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        UUID run = notificationRun(message);
        if (run == null) {
            LOG.warn("Rejected an invalid workflow notification.");
            channel.basicReject(deliveryTag, false);
            return;
        }

        try {
            worker.getObject().wake(run);
        } catch (InterruptedException stopped) {
            try {
                channel.basicReject(deliveryTag, true);
            } finally {
                Thread.currentThread().interrupt();
            }
            return;
        } catch (RuntimeException failure) {
            LOG.warn("Workflow notification processing failed ({}). RabbitMQ will apply its retry limit.",
                    failure.getClass().getSimpleName());
            // With RabbitMQ 4.3, basicReject counts toward the quorum queue's delivery limit.
            channel.basicReject(deliveryTag, true);
            return;
        }
        channel.basicAck(deliveryTag, false);
    }

    private static UUID notificationRun(Message message) {
        var properties = message.getMessageProperties();
        if (message.getBody().length != 36 || !MessageProperties.CONTENT_TYPE_TEXT_PLAIN.equals(properties.getContentType())
                || canonicalUuid(properties.getMessageId()) == null) return null;
        return canonicalUuid(new String(message.getBody(), StandardCharsets.US_ASCII));
    }

    private static UUID canonicalUuid(String value) {
        if (value == null || value.length() != 36) return null;
        try {
            UUID uuid = UUID.fromString(value);
            return uuid.toString().equals(value) ? uuid : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
