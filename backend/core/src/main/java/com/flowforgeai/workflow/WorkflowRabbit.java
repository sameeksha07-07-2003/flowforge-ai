package com.flowforgeai.workflow;

import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "flowforge.workflow.rabbit-enabled", havingValue = "true")
class WorkflowRabbit {
    static final String READY_QUEUE = "flowforge.workflow.ready";
    private final ObjectProvider<ExecutionJobs> worker;

    WorkflowRabbit(ObjectProvider<ExecutionJobs> worker) {
        this.worker = worker;
    }

    @Bean
    Queue workflowReadyQueue() {
        return QueueBuilder.durable(READY_QUEUE).ttl(60_000).maxLength(1000).build();
    }

    @Bean
    @ConditionalOnProperty(name = "flowforge.workflow.outbox-publisher-enabled", havingValue = "true", matchIfMissing = true)
    WorkflowDispatchRelay workflowDispatchRelay(WorkflowDispatchOutbox outbox, RabbitTemplate rabbit) {
        return new WorkflowDispatchRelay(outbox, rabbit);
    }

    @RabbitListener(queues = READY_QUEUE, autoStartup = "${flowforge.workflow.jobs-enabled:true}")
    void process(String notification) throws InterruptedException {
        ExecutionJobs jobs = worker.getIfAvailable();
        if (jobs != null) jobs.wake();
    }
}
