package com.flowforgeai.auth;

import java.io.IOException;
import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.server.ResponseStatusException;

@Configuration
class GoogleAccess {
    private static final Duration SIGNUP_WINDOW = Duration.ofMinutes(10);
    private static final String CONSENT = "flowforge.google.policy";
    private static final String CONSENT_TIME = "flowforge.google.policy.time";
    private static final String START_PAGE = "flowforge.google.start-page";
    private static final String PENDING_SIGNUP = "flowforge.google.pending-signup";
    private final AuthProperties properties;
    private final AuthService authService;
    private final HttpSessionSecurityContextRepository sessions;

    GoogleAccess(AuthProperties properties, AuthService authService, HttpSessionSecurityContextRepository sessions) {
        this.properties = properties;
        this.authService = authService;
        this.sessions = sessions;
    }

    @Bean
    @ConditionalOnExpression("not '${flowforge.auth.google-client-id:}'.isEmpty()")
    ClientRegistrationRepository googleRegistration() {
        var registration = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId(properties.googleClientId())
                .clientSecret(properties.googleClientSecret())
                .redirectUri(properties.publicOrigin() + "/login/oauth2/code/google")
                .scope("openid", "profile", "email")
                .build();
        return new InMemoryClientRegistrationRepository(registration);
    }

    String prepare(HttpServletRequest request, String policyVersion, boolean accepted, boolean signup) {
        if (!properties.googleEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Google sign-in is not configured yet.");
        }
        if (signup) {
            authService.checkConsent(policyVersion, accepted);
        }
        HttpSession session = request.getSession();
        session.setAttribute(START_PAGE, signup ? "/signup" : "/login");
        session.removeAttribute(CONSENT);
        session.removeAttribute(CONSENT_TIME);
        session.removeAttribute(PENDING_SIGNUP);
        if (signup) {
            session.setAttribute(CONSENT, policyVersion);
            session.setAttribute(CONSENT_TIME, Instant.now());
        }
        return "/oauth2/authorization/google";
    }

    void completeSignup(HttpServletRequest request, HttpServletResponse response, String policyVersion, boolean accepted) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(PENDING_SIGNUP) instanceof PendingSignup pending)
                || !pending.expiresAt().isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.GONE, "This Google sign-up has expired. Start again to verify your account.");
        }
        authService.checkConsent(policyVersion, accepted);
        var account = authService.finishGoogle(pending.subject(), pending.email(), pending.name(), policyVersion);
        authenticate(request, response, account);
    }

    void onSuccess(HttpServletRequest request, HttpServletResponse response, Authentication providerAuthentication)
            throws IOException {
        HttpSession session = request.getSession(false);
        String origin = startPage(session);
        String consent = policyFrom(session);
        if (!(providerAuthentication.getPrincipal() instanceof OidcUser google)
                || !Boolean.TRUE.equals(google.getEmailVerified()) || google.getEmail() == null
                || google.getEmail().isBlank() || google.getEmail().length() > 254
                || google.getSubject() == null || google.getSubject().isBlank() || google.getSubject().length() > 255) {
            fail(session, response, origin, "google");
            return;
        }
        Accounts.Account account;
        try {
            account = authService.finishGoogle(google.getSubject(), google.getEmail(), google.getFullName(), consent);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode() == HttpStatus.PRECONDITION_REQUIRED) {
                clearSession(session);
                request.getSession().setAttribute(PENDING_SIGNUP, new PendingSignup(google.getSubject(),
                        google.getEmail(), google.getFullName(), Instant.now().plus(SIGNUP_WINDOW)));
                response.sendRedirect(properties.publicOrigin() + "/signup?auth=terms");
            } else if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                fail(session, response, "/login", "existing");
            } else {
                fail(session, response, origin, "google");
            }
            return;
        }
        authenticate(request, response, account);
        response.sendRedirect(properties.publicOrigin() + "/dashboard");
    }

    private void authenticate(HttpServletRequest request, HttpServletResponse response, Accounts.Account account) {
        clearSession(request.getSession(false));
        var localContext = SecurityContextHolder.createEmptyContext();
        localContext.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                account.id().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        SecurityContextHolder.setContext(localContext);
        sessions.saveContext(localContext, request, response);
    }

    void onFailure(HttpServletRequest request, HttpServletResponse response, AuthenticationException ignored)
            throws IOException {
        HttpSession session = request.getSession(false);
        fail(session, response, startPage(session), "google");
    }

    private static String policyFrom(HttpSession session) {
        if (session != null && session.getAttribute(CONSENT_TIME) instanceof Instant time
                && time.isAfter(Instant.now().minus(SIGNUP_WINDOW))) {
            return (String) session.getAttribute(CONSENT);
        }
        return null;
    }

    private static String startPage(HttpSession session) {
        return session != null && "/signup".equals(session.getAttribute(START_PAGE)) ? "/signup" : "/login";
    }

    private void fail(HttpSession session, HttpServletResponse response, String page, String reason)
            throws IOException {
        clearSession(session);
        response.sendRedirect(properties.publicOrigin() + page + "?auth=" + reason);
    }

    private static void clearSession(HttpSession session) {
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
    }

    private record PendingSignup(String subject, String email, String name, Instant expiresAt) implements Serializable {}
}
