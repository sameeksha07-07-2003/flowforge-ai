package com.flowforgeai.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import com.flowforgeai.auth.Accounts.Account;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class AuthService {
    static final Duration RESET_LIFETIME = Duration.ofMinutes(30);
    private final Accounts accounts;
    private final AuthProperties properties;
    private final PasswordEncoder passwords;
    private final SecureRandom random = new SecureRandom();

    AuthService(Accounts accounts, AuthProperties properties, PasswordEncoder passwords) {
        this.accounts = accounts;
        this.properties = properties;
        this.passwords = passwords;
    }

    Account signUp(String name, String address, String password, String policyVersion, boolean accepted) {
        checkConsent(policyVersion, accepted);
        String email = normalizeEmail(address);
        return accounts.insert(name.strip(), email, passwords.encode(password), null, policyVersion)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "An account already uses this email address. Try logging in."));
    }

    Account finishGoogle(String subject, String email, String displayName, String consentVersion) {
        var existing = accounts.byGoogleSubject(subject);
        if (existing.isPresent()) {
            return existing.orElseThrow();
        }
        if (!Objects.equals(properties.policyVersion(), consentVersion)) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED, "Accept the policies to create an account.");
        }
        String name = displayName == null || displayName.isBlank() ? normalizeEmail(email) : displayName.strip();
        if (name.codePointCount(0, name.length()) > 120) {
            name = name.substring(0, name.offsetByCodePoints(0, 120));
        }
        return accounts.insert(name, normalizeEmail(email), null, subject, consentVersion)
                .or(() -> accounts.byGoogleSubject(subject))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "Sign in using the method you already use for this account."));
    }

    Account account(String principal) {
        UUID id;
        try {
            id = UUID.fromString(principal);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Log in to continue.");
        }
        return accounts.byId(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Log in to continue."));
    }

    void checkConsent(String version, boolean accepted) {
        if (!accepted || !Objects.equals(properties.policyVersion(), version)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Accept the current Terms of Service and Privacy Policy to continue.");
        }
    }

    String issueReset(Account account) {
        var bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        accounts.insertReset(account.id(), hash(token), Instant.now().plus(RESET_LIFETIME));
        return token;
    }

    @Transactional
    public void resetPassword(String token, String newPassword) {
        String tokenHash = hash(token);
        // Serialize resets for the account, including resets started with different links.
        UUID account = accounts.lockAccountForReset(tokenHash).orElseThrow(AuthService::invalidReset);
        if (!accounts.consumeReset(tokenHash)) {
            throw invalidReset();
        }
        accounts.replacePassword(account, passwords.encode(newPassword));
    }

    static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private static ResponseStatusException invalidReset() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "This link has expired or was already used.");
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
        }
    }
}
