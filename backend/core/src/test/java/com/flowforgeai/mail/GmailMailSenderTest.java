package com.flowforgeai.mail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class GmailMailSenderTest {
    private static final URI TOKEN = URI.create("https://oauth2.googleapis.com/token");
    private static final URI SEND = URI.create("https://gmail.googleapis.com/gmail/v1/users/me/messages/send");
    private static final JsonMapper JSON = new JsonMapper();

    @Test
    void sendsToDifferentEmailProvidersWithUtf8MimeAndCachedAccessToken() {
        AtomicInteger refreshes = new AtomicInteger();
        AtomicInteger sends = new AtomicInteger();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            if (TOKEN.equals(request.getURI())) {
                refreshes.incrementAndGet();
                assertThat(request.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_FORM_URLENCODED);
                assertThat(new String(body, StandardCharsets.UTF_8))
                        .contains("client_id=test-client", "client_secret=test-secret", "refresh_token=test-refresh", "grant_type=refresh_token");
                return json(HttpStatus.OK, "{\"access_token\":\"test-access\",\"expires_in\":3600}");
            }
            assertThat(request.getURI()).isEqualTo(SEND);
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer test-access");
            int index = sends.getAndIncrement();
            byte[] mime = Base64.getUrlDecoder().decode(JSON.readTree(body).path("raw").asText());
            try {
                var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(mime));
                assertThat(message.getFrom()[0].toString()).isEqualTo("sender@gmail.com");
                assertThat(message.getRecipients(Message.RecipientType.TO)).hasSize(1);
                assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString())
                        .isEqualTo(index == 0 ? "recipient@yahoo.com" : "recipient@outlook.com");
                assertThat(message.getSubject()).isEqualTo("Daily summary — नमस्ते");
                assertThat(message.getContent().toString().replace("\r\n", "\n")).contains("Hello Sam\n\nAI summary: café");
            } catch (MessagingException invalid) {
                throw new AssertionError(invalid);
            }
            return json(HttpStatus.OK, "{\"id\":\"gmail-message-" + index + "\"}");
        });
        var gmail = sender(builder);
        assertThat(gmail.send("recipient@yahoo.com", "Daily summary — नमस्ते", "Hello Sam\n\nAI summary: café").accepted()).isTrue();
        assertThat(gmail.send("recipient@outlook.com", "Daily summary — नमस्ते", "Hello Sam\n\nAI summary: café").messageId())
                .isEqualTo("gmail-message-1");
        assertThat(refreshes.get()).isEqualTo(1);
        assertThat(sends.get()).isEqualTo(2);
    }

    @Test
    void rejectsHeaderInjectionAndMissingConfigurationBeforeCallingGoogle() {
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            throw new AssertionError("Invalid configuration or message must never call Google.");
        });
        var gmail = sender(builder);
        assertThat(gmail.send("one@yahoo.com,other@gmail.com", "Test", "Message").accepted()).isFalse();
        assertThat(gmail.send("one@yahoo.com\r\nBcc:other@gmail.com", "Test", "Message").accepted()).isFalse();
        assertThat(gmail.send("one@yahoo.com", "Test\r\nBcc:other@gmail.com", "Message").accepted()).isFalse();
        assertThat(new GmailMailSender(builder, "", "", "", "").configured()).isFalse();
    }

    @Test
    void reportsAuthorizationFailureWithoutSendingOrExposingRawResponse() {
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(request.getURI()).isEqualTo(TOKEN);
            return json(HttpStatus.BAD_REQUEST, "{\"error\":\"invalid_grant\",\"error_description\":\"private-provider-data\"}");
        });
        var result = sender(builder).send("recipient@example.com", "Test", "Message");
        assertThat(result.accepted()).isFalse();
        assertThat(result.statusCode()).isEqualTo(400);
        assertThat(result.detail()).contains("authorization").doesNotContain("private-provider-data");
    }

    @Test
    void preservesProviderRejectionWithoutRetryingTheSend() {
        AtomicInteger sends = new AtomicInteger();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            if (TOKEN.equals(request.getURI())) return json(HttpStatus.OK, "{\"access_token\":\"test-access\",\"expires_in\":3600}");
            assertThat(request.getURI()).isEqualTo(SEND);
            sends.incrementAndGet();
            return json(HttpStatus.FORBIDDEN, "{\"error\":{\"message\":\"private-provider-data\"}}");
        });
        var result = sender(builder).send("recipient@yahoo.com", "Test", "Message");
        assertThat(result.accepted()).isFalse();
        assertThat(result.statusCode()).isEqualTo(403);
        assertThat(result.detail()).contains("Gmail rejected the request").doesNotContain("private-provider-data");
        assertThat(sends.get()).isEqualTo(1);
    }

    @Test
    void refreshesAfterUnauthorizedResponseAndNeverAutomaticallyReplaysMail() {
        AtomicInteger refreshes = new AtomicInteger();
        AtomicInteger sends = new AtomicInteger();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            if (TOKEN.equals(request.getURI())) {
                return json(HttpStatus.OK, "{\"access_token\":\"access-" + refreshes.incrementAndGet() + "\",\"expires_in\":3600}");
            }
            assertThat(request.getURI()).isEqualTo(SEND);
            int attempt = sends.incrementAndGet();
            if (attempt == 1) return json(HttpStatus.UNAUTHORIZED, "{}");
            if (attempt == 2) throw new IOException("Simulated lost response");
            return json(HttpStatus.OK, "{\"id\":\"confirmed\"}");
        });
        var gmail = sender(builder);
        assertThat(gmail.send("recipient@example.com", "Test", "Message").accepted()).isFalse();
        assertThat(sends.get()).isEqualTo(1);
        var unknown = gmail.send("recipient@example.com", "Test", "Message");
        assertThat(unknown.accepted()).isFalse();
        assertThat(unknown.detail()).contains("Could not confirm");
        assertThat(sends.get()).isEqualTo(2);
        assertThat(refreshes.get()).isEqualTo(2);
        assertThat(gmail.send("recipient@example.com", "Test", "Message").accepted()).isTrue();
        assertThat(refreshes.get()).isEqualTo(2);
    }

    @Test
    void authorizesVerifiedSenderWithoutServerMailboxAndKeepsConnectedTokensSeparate() {
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            if (TOKEN.equals(request.getURI())) {
                String form = new String(body, StandardCharsets.UTF_8);
                if (form.contains("grant_type=authorization_code")) {
                    assertThat(form).contains("code=authorization-code", "code_verifier=verifier", "grant_type=authorization_code");
                    return json(HttpStatus.OK, """
                            {"access_token":"identity-token","refresh_token":"personal-refresh","expires_in":3600,
                             "scope":"openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/gmail.send"}
                            """);
                }
                assertThat(form).contains("refresh_token=personal-refresh").doesNotContain("test-refresh");
                return json(HttpStatus.OK, "{\"access_token\":\"personal-access\",\"expires_in\":3600}");
            }
            if (request.getURI().toString().equals("https://openidconnect.googleapis.com/v1/userinfo")) {
                assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer identity-token");
                return json(HttpStatus.OK, "{\"email\":\"Personal@gmail.com\",\"email_verified\":true}");
            }
            assertThat(request.getURI()).isEqualTo(SEND);
            assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer personal-access");
            byte[] mime = Base64.getUrlDecoder().decode(JSON.readTree(body).path("raw").asText());
            try {
                var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(mime));
                assertThat(message.getFrom()[0].toString()).isEqualTo("personal@gmail.com");
                assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString()).isEqualTo("recipient@yahoo.com");
            } catch (MessagingException invalid) {
                throw new AssertionError(invalid);
            }
            return json(HttpStatus.OK, "{\"id\":\"personal-receipt\"}");
        });
        var gmail = new GmailMailSender(builder, "test-client", "test-secret", "", "");
        assertThat(gmail.authorizationConfigured()).isTrue();
        assertThat(gmail.configured()).isFalse();
        assertThat(gmail.authorizationUrl("https://example.com/api/connections/gmail/callback", "state", "challenge", null))
                .contains("state=state", "code_challenge=challenge", "code_challenge_method=S256", "access_type=offline", "gmail.send");
        var authorization = gmail.authorize("authorization-code", "https://example.com/api/connections/gmail/callback", "verifier");
        assertThat(authorization.email()).isEqualTo("personal@gmail.com");
        assertThat(authorization.toString()).doesNotContain("personal-refresh");
        assertThat(gmail.sendFrom(authorization.email(), authorization.refreshToken(), "recipient@yahoo.com", "Test", "Hello").messageId())
                .isEqualTo("personal-receipt");
    }

    private static GmailMailSender sender(RestClient.Builder builder) {
        return new GmailMailSender(builder, "test-client", "test-secret", "test-refresh", "sender@gmail.com");
    }

    private static MockClientHttpResponse json(HttpStatus status, String body) {
        var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response;
    }
}
