package com.flowforgeai.workflow;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.flowforgeai.auth.RequestLimits;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowforge.workflow.email-provider=gmail", "flowforge.workflow.poll-ms=100",
        "flowforge.mail.gmail-client-id=test-client", "flowforge.mail.gmail-client-secret=test-secret",
        "flowforge.mail.gmail-refresh-token=platform-refresh", "flowforge.mail.gmail-from=flowforge-sender@gmail.com"
})
class SharedGmailWorkflowTest {
    private static final String FROM = "flowforge-sender@gmail.com";
    @Autowired JdbcClient jdbc;
    @Autowired Workflows workflows;
    @Autowired WorkflowBuilder builder;
    @Autowired ExecutionStore store;
    @Autowired RequestLimits limits;
    @Autowired SentMessages messages;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        ExecutionAccessTest.database(registry);
    }

    @BeforeEach
    void clearBudgets() {
        jdbc.sql("DELETE FROM request_rate_limits").update();
    }

    @Test
    void defaultSenderWorksForTwoAccountsForManualAndScheduledRunsAndEnforcesBudget() throws Exception {
        UUID first = owner("yahoo.com");
        UUID second = owner("outlook.com");
        String firstRecipient = UUID.randomUUID() + "@outlook.com";
        String secondRecipient = UUID.randomUUID() + "@gmail.com";
        UUID manual = workflow(first, firstRecipient, WorkflowTrigger.MANUAL);
        UUID scheduled = workflow(second, secondRecipient, new WorkflowTrigger(WorkflowTrigger.Mode.SCHEDULED,
                WorkflowTrigger.Frequency.DAILY, "09:00", "Asia/Kolkata", null));

        UUID manualRun = store.manual(first, manual);
        awaitStatus(manualRun, "SUCCEEDED");
        jdbc.sql("UPDATE workflow_schedules SET next_run_at = CURRENT_TIMESTAMP - interval '1 second' WHERE workflow_id = :id")
                .param("id", scheduled).update();
        UUID scheduledRun = awaitScheduledRun(scheduled);
        awaitStatus(scheduledRun, "SUCCEEDED");
        assertThat(messages.sent).contains(new SentMessage(FROM, firstRecipient), new SentMessage(FROM, secondRecipient));
        assertThat(store.progress(manualRun).getFirst().output()).contains("Accepted by Gmail");
        assertThat(store.progress(scheduledRun).getFirst().output()).contains("Accepted by Gmail");

        for (int i = 0; i < 19; i++) limits.reserveWorkflowEmail(first, UUID.randomUUID() + "@example.com");
        UUID limitedRun = store.manual(first, manual);
        awaitStatus(limitedRun, "FAILED");
        assertThat(store.progress(limitedRun).getFirst().detail()).contains("daily FlowForge email limit");
        assertThat(messages.sent.stream().filter(message -> firstRecipient.equals(message.recipient()))).hasSize(1);
    }

    private UUID owner(String domain) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_users (id, full_name, email, password_hash, policy_version)
                VALUES (:id, 'Shared mail test', :email, 'test-only', 'test')
                """).param("id", id).param("email", id + "@" + domain).update();
        return id;
    }

    private UUID workflow(UUID owner, String recipient, WorkflowTrigger trigger) {
        UUID id = workflows.create(owner, "Shared FlowForge email", "").id();
        var config = new WorkflowDefinition.ActivityConfig("Send", null, null, null, null,
                recipient, "FlowForge workflow test", "Workflow message", false, List.of(), null, null, List.of(), List.of());
        var definition = new WorkflowDefinition(List.of(new WorkflowDefinition.Node(UUID.randomUUID(), "SEND_EMAIL", 24, 24, config)), List.of(), trigger);
        assertThat(builder.activationIssues(owner, definition)).isEmpty();
        builder.save(owner, id, 0, definition);
        builder.activate(owner, id, 1);
        return id;
    }

    private UUID awaitScheduledRun(UUID workflow) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            var run = jdbc.sql("SELECT id FROM workflow_runs WHERE workflow_id = :id AND invocation = 'SCHEDULED'")
                    .param("id", workflow).query(UUID.class).optional();
            if (run.isPresent()) return run.get();
            Thread.sleep(75);
        }
        throw new AssertionError("The scheduled email workflow did not start.");
    }

    private void awaitStatus(UUID run, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            String status = jdbc.sql("SELECT status FROM workflow_runs WHERE id = :id").param("id", run).query(String.class).single();
            if (expected.equals(status)) return;
            Thread.sleep(75);
        }
        throw new AssertionError("The email workflow did not reach " + expected + ".");
    }

    record SentMessage(String sender, String recipient) {}

    static class SentMessages {
        final List<SentMessage> sent = new CopyOnWriteArrayList<>();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SimulatedGmail {
        @Bean SentMessages sentMessages() { return new SentMessages(); }

        @Bean RestClientCustomizer gmailProvider(SentMessages messages) {
            return builder -> builder.requestInterceptor((request, body, execution) -> {
                String uri = request.getURI().toString();
                if ("https://oauth2.googleapis.com/token".equals(uri)) {
                    assertThat(new String(body, StandardCharsets.UTF_8)).contains("refresh_token=platform-refresh");
                    return response("{\"access_token\":\"platform-access\",\"expires_in\":3600}");
                }
                assertThat(uri).isEqualTo("https://gmail.googleapis.com/gmail/v1/users/me/messages/send");
                assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer platform-access");
                byte[] mime = Base64.getUrlDecoder().decode(new JsonMapper().readTree(body).path("raw").asText());
                try {
                    var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(mime));
                    messages.sent.add(new SentMessage(message.getFrom()[0].toString(), message.getRecipients(Message.RecipientType.TO)[0].toString()));
                } catch (MessagingException invalid) {
                    throw new IOException("Invalid simulated message", invalid);
                }
                return response("{\"id\":\"shared-gmail-receipt\"}");
            });
        }

        private static MockClientHttpResponse response(String body) {
            var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        }
    }
}
