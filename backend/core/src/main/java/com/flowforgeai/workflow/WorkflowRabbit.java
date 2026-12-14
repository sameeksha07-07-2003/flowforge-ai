package com.flowforgeai.workflow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.event.TransactionalEventListener;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "flowforge.workflow.rabbit-enabled", havingValue = "true")
class WorkflowRabbit {
    static final String READY_QUEUE = "flowforge.workflow.ready";
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowRabbit.class);
    private final RabbitTemplate rabbit;
    private final ObjectProvider<ExecutionJobs> worker;

    WorkflowRabbit(RabbitTemplate rabbit, ObjectProvider<ExecutionJobs> worker) {
        this.rabbit = rabbit;
        this.worker = worker;
    }

    @Bean
    Queue workflowReadyQueue() {
        return QueueBuilder.durable(READY_QUEUE).ttl(60_000).maxLength(1000).build();
    }

    @TransactionalEventListener
    void signal(ExecutionStore.RunReady event) {
        try {
            rabbit.convertAndSend("", READY_QUEUE, "ready");
        } catch (AmqpException unavailable) {
            LOG.warn("Workflow notification could not reach RabbitMQ. The database poll will pick it up.");
        }
    }

    @RabbitListener(queues = READY_QUEUE, autoStartup = "${flowforge.workflow.jobs-enabled:true}")
    void process(String notification) {
        worker.ifAvailable(ExecutionJobs::runs);
    }
}
