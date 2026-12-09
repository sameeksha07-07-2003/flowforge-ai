package com.flowforgeai.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.flowforgeai.FlowForgeApplication;
import org.springframework.boot.SpringApplication;

/** Local browser test entry point using simulated HTTP, OpenAI, and Resend responses. */
public class ExecutionUiTestApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(FlowForgeApplication.class, ExecutionAccessTest.StubApi.class);
        app.setDefaultProperties(Map.of("flowforge.workflow.poll-ms", "100", "flowforge.workflow.retry-delay-seconds", "1"));
        var options = new ArrayList<>(List.of(args));
        options.addAll(List.of("--flowforge.workflow.ai-summary-provider=openai", "--flowforge.workflow.openai-key=test-openai", "--flowforge.workflow.resend-key=test-resend",
                "--flowforge.workflow.email-from=workflow@example.com"));
        app.run(options.toArray(String[]::new));
    }
}
