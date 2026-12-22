package com.flowforgeai.mail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

/** Sends plain-text mail using a server-authorized Gmail account and the gmail.send scope. */
@Component
public class GmailMailSender {
    private final RestClient oauth;
    private final RestClient gmail;
    private final String clientId;
    private final String clientSecret;
    private final String refreshToken;
    private final String sender;
    private AccessToken cachedToken;

    public GmailMailSender(RestClient.Builder builder,
                           @Value("${flowforge.mail.gmail-client-id:}") String clientId,
                           @Value("${flowforge.mail.gmail-client-secret:}") String clientSecret,
                           @Value("${flowforge.mail.gmail-refresh-token:}") String refreshToken,
                           @Value("${flowforge.mail.gmail-from:}") String sender) {
        this.clientId = clientId.strip();
        this.clientSecret = clientSecret.strip();
        this.refreshToken = refreshToken.strip();
        this.sender = sender.strip();
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(15));
        oauth = builder.clone().baseUrl("https://oauth2.googleapis.com").requestFactory(factory).build();
        gmail = builder.clone().baseUrl("https://gmail.googleapis.com").requestFactory(factory).build();
    }

    public boolean configured() {
        if (clientId.isBlank() || clientSecret.isBlank() || refreshToken.isBlank()) return false;
        try {
            mailbox(sender);
            return true;
        } catch (AddressException invalid) {
            return false;
        }
    }

    public Delivery send(String recipient, String subject, String message) {
        if (!configured()) return failure(null, "Configure the Gmail sender and OAuth credentials on the backend.");

        final String raw;
        try {
            raw = encodeMessage(sender, recipient, subject, message);
        } catch (MessagingException | IOException invalid) {
            return failure(null, "Gmail requires a valid single recipient and a single-line subject.");
        }

        final String token;
        try {
            token = accessToken();
        } catch (RestClientResponseException rejected) {
            return failure(rejected.getStatusCode().value(), "Gmail authorization was rejected. Check or renew the sender authorization.");
        } catch (RestClientException unavailable) {
            return failure(null, "Could not refresh the Gmail access token.");
        }
        if (token == null) return failure(null, "Google returned no usable Gmail access token.");

        try {
            var response = gmail.post().uri("/gmail/v1/users/me/messages/send")
                    .headers(headers -> headers.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("raw", raw)).retrieve().toEntity(JsonNode.class);
            JsonNode document = response.getBody();
            if (document == null || !document.path("id").isTextual() || document.path("id").asText().isBlank()) {
                return failure(null, "Gmail returned no message receipt.");
            }
            return new Delivery(response.getStatusCode().value(), document.path("id").asText(), null);
        } catch (RestClientResponseException rejected) {
            int status = rejected.getStatusCode().value();
            if (status == 401) {
                invalidate(token);
                return failure(status, "Gmail authorization was rejected. Check or renew the sender authorization.");
            }
            return failure(status, "Gmail rejected the request (HTTP " + status + ").");
        } catch (RestClientException unavailable) {
            // The provider may have accepted the email before the response was lost. Do not replay it.
            return failure(null, "Could not confirm the email was accepted by Gmail.");
        }
    }

    private synchronized String accessToken() {
        if (cachedToken != null && Instant.now().isBefore(cachedToken.refreshAt())) return cachedToken.value();
        cachedToken = null;
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        form.add("refresh_token", refreshToken);
        form.add("grant_type", "refresh_token");
        JsonNode response = oauth.post().uri("/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(JsonNode.class);
        if (response == null || !response.path("access_token").isTextual()
                || response.path("access_token").asText().isBlank()) return null;
        int lifetime = response.path("expires_in").asInt(0);
        if (lifetime <= 0) return null;
        String value = response.path("access_token").asText();
        cachedToken = new AccessToken(value, Instant.now().plusSeconds(Math.max(0, lifetime - 60L)));
        return value;
    }

    private synchronized void invalidate(String used) {
        if (cachedToken != null && cachedToken.value().equals(used)) cachedToken = null;
    }

    private static String encodeMessage(String sender, String recipient, String subject, String body)
            throws MessagingException, IOException {
        if (subject == null || subject.isBlank() || subject.chars().anyMatch(Character::isISOControl)) {
            throw new MessagingException("Invalid email subject.");
        }
        var message = new MimeMessage(Session.getInstance(new Properties()));
        message.setFrom(mailbox(sender));
        message.setRecipient(Message.RecipientType.TO, mailbox(recipient));
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setText(body, StandardCharsets.UTF_8.name());
        var buffer = new ByteArrayOutputStream();
        message.writeTo(buffer);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer.toByteArray());
    }

    private static InternetAddress mailbox(String value) throws AddressException {
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl)) {
            throw new AddressException("Invalid email address.");
        }
        var address = new InternetAddress(value, true);
        address.validate();
        if (address.isGroup() || address.getPersonal() != null || !value.equals(address.getAddress())
                || !value.contains("@")) throw new AddressException("Enter one email address.");
        return address;
    }

    private static Delivery failure(Integer status, String detail) {
        return new Delivery(status, null, detail);
    }

    public record Delivery(Integer statusCode, String messageId, String detail) {
        public boolean accepted() { return messageId != null; }
    }

    private record AccessToken(String value, Instant refreshAt) {
        @Override public String toString() { return "Gmail access token"; }
    }
}
