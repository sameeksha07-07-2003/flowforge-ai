package com.flowforgeai.auth;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("flowforge.auth")
public record AuthProperties(
        String publicOrigin, boolean secureCookies, String policyVersion, String termsUrl, String privacyUrl,
        String googleClientId, String googleClientSecret, String resendApiKey, String resetFrom, String resetProvider) {

    public AuthProperties {
        URI origin = URI.create(publicOrigin);
        boolean loopback = "localhost".equalsIgnoreCase(origin.getHost()) || "127.0.0.1".equals(origin.getHost());
        if (origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null || !Objects.equals(origin.getRawPath(), "")
                || !("https".equalsIgnoreCase(origin.getScheme()) || (loopback && "http".equalsIgnoreCase(origin.getScheme())))) {
            throw new IllegalArgumentException("FLOWFORGE_PUBLIC_ORIGIN must be an HTTPS origin or a local HTTP origin, without a path.");
        }
        if (!loopback && (!secureCookies || !present(termsUrl) || !present(privacyUrl)
                || "local-preview".equals(policyVersion))) {
            throw new IllegalArgumentException("Hosted authentication requires secure cookies and published Terms and Privacy URLs and version.");
        }
        if (!present(policyVersion) || policyVersion.length() > 80) {
            throw new IllegalArgumentException("Set a policy version of at most 80 characters.");
        }
        validatePolicyUrl(termsUrl);
        validatePolicyUrl(privacyUrl);
        if (present(googleClientId) != present(googleClientSecret)) {
            throw new IllegalArgumentException("Set both Google OAuth client settings together.");
        }
        resetProvider = Objects.requireNonNullElse(resetProvider, "resend").strip().toLowerCase(Locale.ROOT);
        if (!"resend".equals(resetProvider) && !"gmail".equals(resetProvider)) {
            throw new IllegalArgumentException("Set FLOWFORGE_PASSWORD_RESET_EMAIL_PROVIDER to resend or gmail.");
        }
        if ("resend".equals(resetProvider) && present(resendApiKey) != present(resetFrom)) {
            throw new IllegalArgumentException("Set both the Resend key and password recovery sender together.");
        }
    }

    public boolean googleEnabled() {
        return present(googleClientId) && present(googleClientSecret);
    }

    public boolean resendResetConfigured() {
        return present(resendApiKey) && present(resetFrom);
    }

    private static void validatePolicyUrl(String value) {
        if (present(value)) {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("Published policy links must use absolute HTTPS URLs.");
            }
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
