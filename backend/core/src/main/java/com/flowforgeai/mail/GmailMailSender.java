package com.flowforgeai.mail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Supplier;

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
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

/** Authorizes Gmail connections and sends plain-text mail with the gmail.send scope. */
@Component
public class GmailMailSender {
    private static final String SEND_SCOPE = "https://www.googleapis.com/auth/gmail.send";
    private final RestClient oauth;
    private final RestClient gmail;
    private final RestClient identity;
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
        identity = builder.clone().baseUrl("https://openidconnect.googleapis.com").requestFactory(factory).build();
    }

    public boolean authorizationConfigured() {
        return !clientId.isBlank() && !clientSecret.isBlank();
    }

    public boolean configured() {
        if (!authorizationConfigured() || refreshToken.isBlank()) return false;
        try {
            mailbox(sender);
            return true;
        } catch (AddressException invalid) {
            return false;
        }
    }

    public Delivery send(String recipient, String subject, String message) {
        if (!configured()) return failure(null, "Configure the Gmail sender and OAuth credentials on the backend.");
        return deliver(sender, recipient, subject, message, this::accessToken);
    }

    public Delivery sendFrom(String from, String refresh, String recipient, String subject, String message) {
        if (!authorizationConfigured() || refresh.isBlank()) {
            return failure(null, "Reconnect Gmail in Connections to authorize email delivery.");
        }
        return deliver(from, recipient, subject, message, () -> {
            AccessToken token = refreshAccessToken(refresh);
            return token == null ? null : token.value();
        });
    }

    public String authorizationUrl(String redirect, String state, String challenge, String loginHint) {
        return UriComponentsBuilder.fromUriString("https://accounts.google.com/o/oauth2/v2/auth")
                .queryParam("client_id", clientId).queryParam("redirect_uri", redirect)
                .queryParam("response_type", "code").queryParam("scope", "openid email " + SEND_SCOPE)
                .queryParam("access_type", "offline").queryParam("prompt", "consent select_account")
                .queryParam("state", state).queryParam("code_challenge", challenge)
                .queryParamIfPresent("login_hint", Optional.ofNullable(loginHint))
                .queryParam("code_challenge_method", "S256").build().encode().toUriString();
    }

    public Authorization authorize(String code, String redirect, String verifier) {
        var form = clientForm();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", redirect);
        form.add("code_verifier", verifier);
        JsonNode response = oauth.post().uri("/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(JsonNode.class);
        if (response == null || !Arrays.asList(response.path("scope").asText("").split("\\s+")).contains(SEND_SCOPE)) {
            throw new IllegalArgumentException("Google did not grant Gmail sending permission.");
        }
        String access = response.path("access_token").asText("");
        String refresh = response.path("refresh_token").asText("");
        if (access.isBlank() || refresh.isBlank() || refresh.length() > 8192) {
            throw new IllegalArgumentException("Google did not grant offline Gmail access.");
        }
        JsonNode profile = identity.get().uri("/v1/userinfo").headers(headers -> headers.setBearerAuth(access))
                .retrieve().body(JsonNode.class);
        if (profile == null || !profile.path("email_verified").asBoolean(false)) {
            throw new IllegalArgumentException("Google did not confirm the sender address.");
        }
        String email = profile.path("email").asText("");
        try {
            mailbox(email);
            if (email.length() > 254) throw new AddressException("Invalid sender address.");
        } catch (AddressException invalid) {
            throw new IllegalArgumentException("Google did not return a valid sender address.");
        }
        return new Authorization(email.toLowerCase(Locale.ROOT), refresh);
    }

    private Delivery deliver(String from, String recipient, String subject, String message, Supplier<String> authorization) {

        final String raw;
        try {
            raw = encodeMessage(from, recipient, subject, message);
        } catch (MessagingException | IOException invalid) {
            return failure(null, "Gmail requires a valid single recipient and a single-line subject.");
        }

        final String token;
        try {
            token = authorization.get();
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
        cachedToken = refreshAccessToken(refreshToken);
        return cachedToken == null ? null : cachedToken.value();
    }

    private LinkedMultiValueMap<String, String> clientForm() {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        return form;
    }

    private AccessToken refreshAccessToken(String refresh) {
        var form = clientForm();
        form.add("refresh_token", refresh);
        form.add("grant_type", "refresh_token");
        JsonNode response = oauth.post().uri("/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(JsonNode.class);
        if (response == null || !response.path("access_token").isTextual()
                || response.path("access_token").asText().isBlank()) return null;
        int lifetime = response.path("expires_in").asInt(0);
        if (lifetime <= 0) return null;
        return new AccessToken(response.path("access_token").asText(), Instant.now().plusSeconds(Math.max(0, lifetime - 60L)));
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

    public record Authorization(String email, String refreshToken) {
        @Override public String toString() { return "Gmail sender authorization"; }
    }

    private record AccessToken(String value, Instant refreshAt) {
        @Override public String toString() { return "Gmail access token"; }
    }
}
