package com.flowforgeai.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.flowforgeai.auth.RequestLimits.Policy;

/** Applies shared request budgets before authentication work or controller side effects. */
final class RequestRateLimitFilter extends OncePerRequestFilter {
    private final RequestLimits limits;
    private final ClientAddress addresses;

    RequestRateLimitFilter(RequestLimits limits, ClientAddress addresses) {
        this.limits = limits;
        this.addresses = addresses;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean admitted;
        try {
            admitted = check(request, response);
        } catch (DataAccessException unavailable) {
            respond(response, 503, 5, "Request limits are temporarily unavailable.");
            return;
        }
        if (admitted) chain.doFilter(request, response);
    }

    private boolean check(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getServletPath();
        String method = request.getMethod();
        if ("POST".equals(method) && "/api/auth/login".equals(path)) {
            // Check the IP first, before parsing or creating a bucket for an arbitrary email address.
            if (!allow(response, Policy.LOGIN_IP, addresses.identity(request))) return false;
            String email = request.getParameter("email");
            String password = request.getParameter("password");
            if (email == null || email.isBlank() || email.length() > 254 || password == null || password.length() > 128) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
            return allow(response, Policy.LOGIN_ACCOUNT, AuthService.normalizeEmail(email));
        }

        Policy anonymous = anonymousPolicy(method, path);
        if (anonymous != null) return allow(response, anonymous, addresses.identity(request));

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean signedIn = authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
        if (("GET".equals(method) || "HEAD".equals(method)) && "/api/auth/csrf".equals(path)) {
            return signedIn ? allow(response, Policy.CSRF_ACCOUNT, authentication.getName())
                    : allow(response, Policy.CSRF_IP, addresses.identity(request));
        }
        if (signedIn && workspacePath(path)) return allow(response, workspacePolicy(method, path), authentication.getName());
        return true;
    }

    private static Policy anonymousPolicy(String method, String path) {
        if ("POST".equals(method)) {
            return switch (path) {
                case "/api/auth/signup" -> Policy.SIGNUP_IP;
                case "/api/auth/google/start", "/api/auth/google/complete" -> Policy.GOOGLE_IP;
                case "/api/auth/forgot-password" -> Policy.FORGOT_IP;
                case "/api/auth/reset-password" -> Policy.RESET_IP;
                default -> null;
            };
        }
        if (("GET".equals(method) || "HEAD".equals(method))
                && ("/oauth2/authorization/google".equals(path) || "/login/oauth2/code/google".equals(path))) {
            return Policy.GOOGLE_REDIRECT_IP;
        }
        return null;
    }

    private static boolean workspacePath(String path) {
        return "/api/auth/me".equals(path) || path.equals("/api/workflows") || path.startsWith("/api/workflows/")
                || path.equals("/api/executions") || path.startsWith("/api/executions/")
                || path.equals("/api/connections") || path.startsWith("/api/connections/");
    }

    private static Policy workspacePolicy(String method, String path) {
        if ("GET".equals(method) || "HEAD".equals(method)) return Policy.WORKSPACE_READ;
        if ("POST".equals(method)) {
            if ("/api/workflows/ai-draft".equals(path)) return Policy.AI_DRAFT;
            if ("/api/workflows".equals(path)) return Policy.WORKFLOW_CREATE;
            if ((path.startsWith("/api/workflows/") && path.endsWith("/run"))
                    || (path.startsWith("/api/executions/") && path.endsWith("/resume"))) return Policy.EXECUTION_START;
        }
        return Policy.WORKSPACE_WRITE;
    }

    private boolean allow(HttpServletResponse response, Policy policy, String subject) throws IOException {
        int retryAfter = limits.acquire(policy, subject);
        if (retryAfter == 0) return true;
        respond(response, 429, retryAfter, "Too many requests.");
        return false;
    }

    private static void respond(HttpServletResponse response, int status, int retryAfter, String message) throws IOException {
        response.setStatus(status);
        response.setHeader(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfter));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }
}
