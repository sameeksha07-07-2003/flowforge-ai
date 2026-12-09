package com.flowforgeai.auth;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
class PasswordRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(PasswordRecovery.class);
    private final TaskExecutor executor;
    private final Accounts accounts;
    private final AuthService authService;
    private final AuthProperties properties;
    private final RestClient resend;

    PasswordRecovery(@Qualifier("passwordRecoveryExecutor") TaskExecutor executor, Accounts accounts,
                     AuthService authService, AuthProperties properties, RestClient.Builder resendBuilder) {
        this.executor = executor;
        this.accounts = accounts;
        this.authService = authService;
        this.properties = properties;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.resend = resendBuilder.baseUrl("https://api.resend.com").requestFactory(factory).build();
    }

    void request(String address) {
        try {
            executor.execute(() -> sendIfEligible(AuthService.normalizeEmail(address)));
        } catch (TaskRejectedException ex) {
            LOG.warn("Password recovery queue is busy.");
        }
    }

    private void sendIfEligible(String email) {
        try {
            accounts.byEmail(email).filter(account -> account.passwordHash() != null).ifPresent(account -> {
                String token = authService.issueReset(account);
                // A URL fragment keeps the token out of proxy request logs and Referer headers.
                String link = properties.publicOrigin() + "/reset-password#token=" + token;
                String message = """
                        We received a request to reset your FlowForge AI password.

                        Open this link to choose a new password:
                        %s

                        You can use this link once. It expires in %d minutes.

                        If you didn't request a reset, you can ignore this email.
                        """.formatted(link, AuthService.RESET_LIFETIME.toMinutes());
                resend.post().uri("/emails").headers(headers -> headers.setBearerAuth(properties.resendApiKey()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("from", properties.resetFrom(), "to", new String[]{account.email()},
                                "subject", "Reset your FlowForge AI password",
                                "text", message))
                        .retrieve().toBodilessEntity();
            });
        } catch (RestClientException ex) {
            LOG.warn("Password recovery email delivery failed.");
        } catch (RuntimeException ex) {
            LOG.warn("Password recovery request could not be processed.");
        }
    }
}
