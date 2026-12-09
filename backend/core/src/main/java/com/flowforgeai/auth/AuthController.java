package com.flowforgeai.auth;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private static final String NEW_PASSWORD_PATTERN =
            "(?s)(?=.*\\p{Lu})(?=.*\\p{Ll})(?=.*\\p{Nd})(?=.*[\\p{P}\\p{S}]).{8,}";
    private static final String NEW_PASSWORD_REQUIREMENTS =
            "Use at least 8 characters with an uppercase letter, a lowercase letter, a number, and a special character.";

    private final AuthService auth;
    private final AuthProperties properties;
    private final AuthLimits limits;
    private final PasswordRecovery recovery;
    private final GoogleAccess google;

    AuthController(AuthService auth, AuthProperties properties, AuthLimits limits,
                   PasswordRecovery recovery, GoogleAccess google) {
        this.auth = auth;
        this.properties = properties;
        this.limits = limits;
        this.recovery = recovery;
        this.google = google;
    }

    @GetMapping("/csrf")
    Map<String, String> csrf(CsrfToken csrf) {
        return Map.of("headerName", csrf.getHeaderName(), "token", csrf.getToken());
    }

    @GetMapping("/options")
    AuthOptions options() {
        return new AuthOptions(properties.googleEnabled(), properties.passwordResetEnabled(), properties.policyVersion(),
                properties.termsUrl().isBlank() ? "/terms" : properties.termsUrl(),
                properties.privacyUrl().isBlank() ? "/privacy" : properties.privacyUrl());
    }

    @GetMapping("/me")
    UserView me(Authentication authentication) {
        Accounts.Account account = auth.account(authentication.getName());
        return new UserView(account.id(), account.fullName(), account.email());
    }

    @PostMapping("/signup")
    ResponseEntity<Void> signUp(@Valid @RequestBody SignUp form, HttpServletRequest request) {
        rateLimit("signup", request, 15);
        auth.signUp(form.fullName(), form.email(), form.password(), form.policyVersion(), form.termsAccepted());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @PostMapping("/google/start")
    Map<String, String> google(@Valid @RequestBody GoogleStart form, HttpServletRequest request) {
        rateLimit("google", request, 30);
        return Map.of("redirectTo", google.prepare(request, form.policyVersion(), form.termsAccepted(), form.signup()));
    }

    @PostMapping("/google/complete")
    ResponseEntity<Void> completeGoogleSignup(@Valid @RequestBody GoogleConsent form, HttpServletRequest request,
                                              HttpServletResponse response) {
        rateLimit("google", request, 30);
        google.completeSignup(request, response, form.policyVersion(), form.termsAccepted());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/forgot-password")
    ResponseEntity<Void> forgotPassword(@Valid @RequestBody ForgotPassword form, HttpServletRequest request) {
        if (!properties.passwordResetEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Password recovery is not configured yet.");
        }
        rateLimit("forgot", request, 20);
        if (limits.allow("reset-account:" + AuthService.normalizeEmail(form.email()), 3, Duration.ofMinutes(15))) {
            recovery.request(form.email());
        }
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/reset-password")
    ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetPassword form, HttpServletRequest request) {
        rateLimit("reset", request, 20);
        auth.resetPassword(form.token(), form.password());
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> handleStatus(ResponseStatusException ex) {
        String message = ex.getReason() != null ? ex.getReason() : "The request could not be completed.";
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", message));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        var fields = new LinkedHashMap<String, String>();
        ex.getBindingResult().getFieldErrors().forEach(error -> fields.putIfAbsent(error.getField(), error.getDefaultMessage()));
        return ResponseEntity.badRequest().body(Map.of("message", "Check the highlighted fields.", "fields", fields));
    }

    private void rateLimit(String action, HttpServletRequest request, int maximum) {
        if (!limits.allow(action + "-ip:" + request.getRemoteAddr(), maximum, Duration.ofMinutes(5))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Try again in a few minutes.");
        }
    }

    record AuthOptions(boolean googleEnabled, boolean passwordResetEnabled, String policyVersion,
                       String termsUrl, String privacyUrl) {}
    record UserView(UUID id, String fullName, String email) {}

    record SignUp(
            @NotBlank(message = "Enter your full name.")
            @Size(max = 120, message = "Use 120 characters or fewer.") String fullName,
            @NotBlank(message = "Enter your email address.") @Email(message = "Enter a valid email address.")
            @Size(max = 254, message = "Use a shorter email address.") String email,
            @NotBlank(message = "Create a password.")
            @Size(max = 128, message = "Use 128 characters or fewer.")
            @Pattern(regexp = NEW_PASSWORD_PATTERN, message = NEW_PASSWORD_REQUIREMENTS) String password,
            @Size(max = 80) String policyVersion,
            boolean termsAccepted) {}

    record GoogleStart(@Size(max = 80) String policyVersion, boolean termsAccepted, boolean signup) {}
    record GoogleConsent(@Size(max = 80) String policyVersion, boolean termsAccepted) {}

    record ForgotPassword(@NotBlank(message = "Enter your email address.")
                          @Email(message = "Enter a valid email address.") @Size(max = 254) String email) {}

    record ResetPassword(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}", message = "This reset link is invalid.") String token,
            @NotBlank(message = "Enter a new password.")
            @Size(max = 128, message = "Use 128 characters or fewer.")
            @Pattern(regexp = NEW_PASSWORD_PATTERN, message = NEW_PASSWORD_REQUIREMENTS) String password) {}
}
