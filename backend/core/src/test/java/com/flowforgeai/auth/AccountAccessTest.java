package com.flowforgeai.auth;

import jakarta.servlet.http.HttpSession;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "FLOWFORGE_TEST_DB_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowforge.workflow.jobs-enabled=false",
        "server.forward-headers-strategy=framework", "flowforge.auth.trusted-client-proxies=",
        "flowforge.auth.secure-cookies=false", "flowforge.auth.policy-version=test-version",
        "flowforge.auth.google-client-id=test-google-client", "flowforge.auth.google-client-secret=test-google-secret",
        "flowforge.auth.public-origin=http://localhost:5173", "flowforge.auth.resend-api-key=test-resend-key",
        "flowforge.auth.reset-from=reset@example.com"
})
class AccountAccessTest {
    private static final String PASSWORD = "A4$pineS";
    private static final String NEW_PASSWORD = "L9!mossQ";
    private static final JsonMapper JSON = new JsonMapper();

    @LocalServerPort int port;
    @Autowired Accounts accounts;
    @Autowired AuthService auth;
    @Autowired GoogleAccess googleAccess;
    @Autowired SessionRepository<? extends Session> sessionRepository;
    @Autowired BlockingQueue<ResetEmail> resetEmails;
    @Autowired JdbcClient jdbc;
    @Autowired RequestLimits limits;

    @BeforeEach
    void clearRateLimits() {
        jdbc.sql("DELETE FROM request_rate_limits").update();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("FLOWFORGE_TEST_DB_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("FLOWFORGE_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("FLOWFORGE_TEST_DB_PASSWORD"));
    }

    @Test
    void sharedDatabaseAdmitsExactlyTheBudgetAcrossCompetingLimiters() throws Exception {
        var secondReplica = new RequestLimits(jdbc);
        var policy = RequestLimits.Policy.LOGIN_ACCOUNT;
        String subject = uniqueEmail();
        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            RequestLimits replica = i % 2 == 0 ? limits : secondReplica;
            requests.add(() -> replica.acquire(policy, subject));
        }
        try (var pool = Executors.newFixedThreadPool(16)) {
            var decisions = new ArrayList<Integer>();
            for (var future : pool.invokeAll(requests)) decisions.add(future.get());
            assertThat(decisions.stream().filter(wait -> wait == 0).count()).isEqualTo(policy.maximum);
            assertThat(decisions.stream().filter(wait -> wait != 0).toList())
                    .allSatisfy(wait -> assertThat(wait).isBetween(1, policy.windowSeconds));
        }
        assertThat(jdbc.sql("SELECT used FROM request_rate_limits WHERE policy = 'LOGIN_ACCOUNT'")
                .query(Integer.class).single()).isEqualTo(policy.maximum);
        // Another subject and another policy have independent budgets.
        assertThat(secondReplica.acquire(policy, uniqueEmail())).isZero();
        assertThat(secondReplica.acquire(RequestLimits.Policy.RESET_ACCOUNT, subject)).isZero();
        jdbc.sql("UPDATE request_rate_limits SET expires_at = CURRENT_TIMESTAMP - interval '1 second' WHERE policy = 'LOGIN_ACCOUNT'").update();
        limits.removeExpired();
        assertThat(jdbc.sql("SELECT policy FROM request_rate_limits").query(String.class).list()).containsExactly("RESET_ACCOUNT");
        assertThat(secondReplica.acquire(policy, subject)).isZero();
    }

    @Test
    void sharedGmailBudgetsAreAtomicAcrossAccountsAndLeaveRecoveryCapacity() throws Exception {
        UUID owner = UUID.randomUUID();
        for (int i = 0; i < 20; i++) limits.reserveWorkflowEmail(owner, uniqueEmail());
        assertThatThrownBy(() -> limits.reserveWorkflowEmail(owner, uniqueEmail()))
                .isInstanceOf(RequestLimits.EmailLimitExceeded.class).hasMessageContaining("Your daily");

        String recipient = uniqueEmail();
        List<Callable<Boolean>> attempts = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            attempts.add(() -> {
                try {
                    limits.reserveWorkflowEmail(UUID.randomUUID(), recipient);
                    return true;
                } catch (RequestLimits.EmailLimitExceeded limited) {
                    assertThat(limited.getMessage()).contains("recipient");
                    return false;
                }
            });
        }
        try (var pool = Executors.newFixedThreadPool(12)) {
            int admitted = 0;
            for (var result : pool.invokeAll(attempts)) if (result.get()) admitted++;
            assertThat(admitted).isEqualTo(10);
        }
        assertThat(jdbc.sql("SELECT used FROM request_rate_limits WHERE policy = 'SHARED_EMAIL_WORKFLOW'")
                .query(Integer.class).single()).isEqualTo(30);
        assertThat(jdbc.sql("SELECT sum(used) FROM request_rate_limits WHERE policy = 'SHARED_EMAIL_ACCOUNT'")
                .query(Long.class).single()).isEqualTo(30);

        for (int i = 0; i < 70; i++) limits.reserveWorkflowEmail(UUID.randomUUID(), uniqueEmail());
        assertThatThrownBy(() -> limits.reserveWorkflowEmail(UUID.randomUUID(), uniqueEmail()))
                .isInstanceOf(RequestLimits.EmailLimitExceeded.class).hasMessageContaining("shared email limit");
        assertThat(jdbc.sql("SELECT sum(used) FROM request_rate_limits WHERE policy = 'SHARED_EMAIL_ACCOUNT'")
                .query(Long.class).single()).isEqualTo(100);
        limits.reservePasswordRecoveryEmail();
        assertThat(jdbc.sql("SELECT used FROM request_rate_limits WHERE policy = 'SHARED_EMAIL_RECOVERY'")
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void expiredWindowResetsEvenBeforeCleanup() {
        String subject = uniqueEmail();
        var policy = RequestLimits.Policy.RESET_ACCOUNT;
        for (int i = 0; i < policy.maximum; i++) assertThat(limits.acquire(policy, subject)).isZero();
        assertThat(limits.acquire(policy, subject)).isPositive();
        jdbc.sql("UPDATE request_rate_limits SET expires_at = CURRENT_TIMESTAMP - interval '1 second' WHERE policy = 'RESET_ACCOUNT'").update();
        assertThat(new RequestLimits(jdbc).acquire(policy, subject)).isZero();
        assertThat(jdbc.sql("SELECT used FROM request_rate_limits WHERE policy = 'RESET_ACCOUNT'").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void loginLimitUsesNormalizedAccountAcrossSessionsAndProvidesRetryAfter() throws Exception {
        Browser first = new Browser();
        Browser second = new Browser();
        String email = uniqueEmail();
        assertThat(first.post("/signup", signup(email, PASSWORD, true), true).statusCode()).isEqualTo(201);
        for (int i = 0; i < RequestLimits.Policy.LOGIN_ACCOUNT.maximum; i++) {
            Browser browser = i % 2 == 0 ? first : second;
            String attemptEmail = i % 2 == 0 ? email : " " + email.toUpperCase(java.util.Locale.ROOT) + " ";
            assertThat(browser.login(attemptEmail, "wrong").statusCode()).isEqualTo(401);
        }
        var denied = second.login(email, PASSWORD);
        assertThat(denied.statusCode()).isEqualTo(429);
        assertThat(Integer.parseInt(denied.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 300);
        assertThat(denied.body()).contains("Too many requests");
        assertThat(second.get("/me").statusCode()).isEqualTo(401);
        String anotherEmail = uniqueEmail();
        assertThat(second.post("/signup", signup(anotherEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(second.login(anotherEmail, PASSWORD).statusCode()).isEqualTo(204);
        jdbc.sql("UPDATE request_rate_limits SET expires_at = CURRENT_TIMESTAMP - interval '1 second' WHERE policy = 'LOGIN_ACCOUNT'").update();
        assertThat(first.login(email, PASSWORD).statusCode()).isEqualTo(204);
    }

    @Test
    void forwardedHeadersCannotBypassTheLoginIpBudget() throws Exception {
        var policy = RequestLimits.Policy.LOGIN_IP;
        for (int i = 0; i < policy.maximum; i++) assertThat(limits.acquire(policy, "127.0.0.1")).isZero();
        Browser browser = new Browser();
        for (int i = 1; i <= 3; i++) {
            String spoofed = "198.51.100." + i;
            var denied = browser.login(uniqueEmail(), "wrong", Map.of("Forwarded", "for=" + spoofed,
                    "X-Real-IP", spoofed, "X-Forwarded-For", spoofed));
            assertThat(denied.statusCode()).isEqualTo(429);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM request_rate_limits WHERE policy = 'LOGIN_ACCOUNT'").query(Long.class).single()).isZero();
    }

    @Test
    void expensiveWorkspaceRequestsHaveAccountScopedBudgetsAndNoSideEffectsWhenLimited() throws Exception {
        Browser owner = new Browser();
        Browser other = new Browser();
        String email = uniqueEmail();
        String otherEmail = uniqueEmail();
        assertThat(owner.post("/signup", signup(email, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(other.post("/signup", signup(otherEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(owner.login(email, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(other.login(otherEmail, PASSWORD).statusCode()).isEqualTo(204);
        String subject = accounts.byEmail(email).orElseThrow().id().toString();
        for (var policy : List.of(RequestLimits.Policy.AI_DRAFT, RequestLimits.Policy.WORKFLOW_CREATE, RequestLimits.Policy.EXECUTION_START)) {
            for (int i = 0; i < policy.maximum; i++) assertThat(limits.acquire(policy, subject)).isZero();
        }

        var draft = owner.api("POST", "/api/workflows/ai-draft", Map.of("prompt", "Create a workflow"), true);
        assertThat(draft.statusCode()).isEqualTo(429);
        assertThat(draft.headers().firstValue("Retry-After")).isPresent();
        assertThat(owner.api("POST", "/api/workflows", Map.of("name", "Blocked"), true).statusCode()).isEqualTo(429);
        assertThat(owner.api("POST", "/api/workflows/" + UUID.randomUUID() + "/run", null, true).statusCode()).isEqualTo(429);
        assertThat(owner.api("POST", "/api/executions/" + UUID.randomUUID() + "/resume", Map.of("stepId", UUID.randomUUID()), true).statusCode()).isEqualTo(429);
        assertThat(jdbc.sql("SELECT count(*) FROM workflows WHERE owner_id = :id").param("id", UUID.fromString(subject))
                .query(Long.class).single()).isZero();
        assertThat(owner.api("GET", "/api/workflows", null, false).statusCode()).isEqualTo(200);
        assertThat(other.api("POST", "/api/workflows", Map.of("name", "Allowed"), true).statusCode()).isEqualTo(201);
        assertThat(other.api("POST", "/api/workflows/ai-draft", Map.of("prompt", ""), true).statusCode()).isEqualTo(400);
    }

    @Test
    void throttledRecoveryEmailDoesNotRevealWhetherTheAccountExists() throws Exception {
        Browser browser = new Browser();
        String email = uniqueEmail();
        String unknown = uniqueEmail();
        assertThat(browser.post("/signup", signup(email, PASSWORD, true), true).statusCode()).isEqualTo(201);
        for (String subject : List.of(email, unknown)) {
            for (int i = 0; i < RequestLimits.Policy.RESET_ACCOUNT.maximum; i++) {
                assertThat(limits.acquire(RequestLimits.Policy.RESET_ACCOUNT, subject)).isZero();
            }
        }
        var existing = browser.post("/forgot-password", Map.of("email", email), true);
        var missing = browser.post("/forgot-password", Map.of("email", unknown), true);
        assertThat(existing.statusCode()).isEqualTo(202);
        assertThat(missing.statusCode()).isEqualTo(202);
        assertThat(existing.body()).isEqualTo(missing.body());
        assertThat(existing.headers().firstValue("Retry-After")).isEmpty();
        assertThat(missing.headers().firstValue("Retry-After")).isEmpty();
        assertThat(resetEmails.poll(500, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void signupLoginAndLogoutUseAProtectedDatabaseSession() throws Exception {
        Browser browser = new Browser();
        String email = uniqueEmail();
        assertThat(browser.get("/me").statusCode()).isEqualTo(401);
        assertThat(browser.post("/signup", signup(email, PASSWORD, true), false).statusCode()).isEqualTo(403);
        assertThat(browser.post("/signup", signup(email, PASSWORD, false), true).statusCode()).isEqualTo(400);
        assertThat(browser.post("/signup", signup(email, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(browser.post("/signup", signup(email.toUpperCase(java.util.Locale.ROOT), PASSWORD, true), true).statusCode())
                .isEqualTo(409);
        assertThat(accounts.byEmail(email).orElseThrow().passwordHash()).startsWith("$argon2id$").doesNotContain(PASSWORD);
        assertThat(browser.login(email, "incorrect").statusCode()).isEqualTo(401);
        var loggedIn = browser.login(email, PASSWORD);
        assertThat(loggedIn.statusCode()).isEqualTo(204);
        assertThat(loggedIn.headers().allValues("Set-Cookie"))
                .anySatisfy(cookie -> assertThat(cookie).contains("FLOWFORGE_SESSION=", "HttpOnly", "SameSite=Lax"));
        var me = browser.get("/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(me.body()).path("email").asText()).isEqualTo(email);
        assertThat(me.body()).doesNotContain("passwordHash");
        assertThat(browser.post("/logout", Map.of(), true).statusCode()).isEqualTo(204);
        assertThat(browser.get("/me").statusCode()).isEqualTo(401);

        var accountLogin = browser.login(email, PASSWORD, Map.of(), true);
        assertThat(accountLogin.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(accountLogin.body())).isEqualTo(JSON.readTree(browser.get("/me").body()));
        assertThat(accountLogin.body()).doesNotContain("passwordHash", PASSWORD);
        assertThat(accountLogin.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(browser.post("/logout", Map.of(), true).statusCode()).isEqualTo(204);
        assertThat(browser.get("/me").statusCode()).isEqualTo(401);
    }

    @Test
    void workflowWorkspacePersistsDraftsAndEnforcesAccountOwnership() throws Exception {
        Browser owner = new Browser();
        Browser other = new Browser();
        String ownerEmail = uniqueEmail();
        String otherEmail = uniqueEmail();
        String workflows = "/api/workflows";
        assertThat(owner.api("GET", workflows, null, false).statusCode()).isEqualTo(401);
        assertThat(owner.api("GET", workflows + "/stats", null, false).statusCode()).isEqualTo(401);
        assertThat(owner.post("/signup", signup(ownerEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(other.post("/signup", signup(otherEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(owner.login(ownerEmail, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(other.login(otherEmail, PASSWORD).statusCode()).isEqualTo(204);

        assertThat(owner.api("POST", workflows, Map.of("name", "Blocked"), false).statusCode()).isEqualTo(403);
        var blank = owner.api("POST", workflows, Map.of("name", "   "), true);
        assertThat(blank.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(blank.body()).path("fields").path("name").asText()).isEqualTo("Enter a workflow name.");
        assertThat(owner.api("POST", workflows, Map.of("name", "a".repeat(121)), true).statusCode()).isEqualTo(400);
        assertThat(owner.api("POST", workflows, Map.of("name", "Report", "description", "a".repeat(1001)), true)
                .statusCode()).isEqualTo(400);

        var created = owner.api("POST", workflows, Map.of("name", "  Sales 50% Report  "), true);
        assertThat(created.statusCode()).isEqualTo(201);
        var draft = JSON.readTree(created.body());
        String item = workflows + "/" + UUID.fromString(draft.path("id").asText());
        assertThat(draft.path("name").asText()).isEqualTo("Sales 50% Report");
        assertThat(draft.path("description").asText()).isEmpty();
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("revision").asInt()).isEqualTo(1);
        assertThat(owner.api("POST", workflows, Map.of("name", "Other Report"), true).statusCode()).isEqualTo(201);

        var filtered = JSON.readTree(owner.api("GET", workflows + "?q=sales&status=DRAFT", null, false).body());
        assertThat(filtered.path("total").asInt()).isEqualTo(1);
        assertThat(filtered.path("items").get(0).path("id")).isEqualTo(draft.path("id"));
        assertThat(JSON.readTree(owner.api("GET", workflows + "?q=%25", null, false).body()).path("total").asInt()).isEqualTo(1);
        assertThat(JSON.readTree(owner.api("GET", workflows + "?status=ACTIVE", null, false).body()).path("total").asInt()).isZero();
        assertThat(JSON.readTree(owner.api("GET", workflows + "?status=INACTIVE", null, false).body()).path("total").asInt()).isZero();
        var secondPage = JSON.readTree(owner.api("GET", workflows + "?page=2&size=1", null, false).body());
        assertThat(secondPage.path("total").asInt()).isEqualTo(2);
        assertThat(secondPage.path("items").size()).isEqualTo(1);
        assertThat(secondPage.path("items").get(0).path("id")).isEqualTo(draft.path("id"));
        assertThat(owner.api("GET", workflows + "?size=101", null, false).statusCode()).isEqualTo(400);

        var changes = Map.of("name", "Quarterly Sales", "description", "Updated notes", "revision", 1);
        assertThat(JSON.readTree(other.api("GET", workflows, null, false).body()).path("items").size()).isZero();
        assertThat(JSON.readTree(other.api("GET", workflows + "/stats", null, false).body()).path("total").asInt()).isZero();
        assertThat(other.api("PATCH", item, changes, true).statusCode()).isEqualTo(404);
        assertThat(other.api("DELETE", item, null, true).statusCode()).isEqualTo(404);

        assertThat(owner.post("/logout", Map.of(), true).statusCode()).isEqualTo(204);
        assertThat(owner.api("GET", workflows, null, false).statusCode()).isEqualTo(401);
        assertThat(owner.login(ownerEmail, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(JSON.readTree(owner.api("GET", workflows + "/stats", null, false).body()).path("draft").asInt()).isEqualTo(2);

        var edited = owner.api("PATCH", item, changes, true);
        assertThat(edited.statusCode()).isEqualTo(200);
        var updated = JSON.readTree(edited.body());
        assertThat(updated.path("name").asText()).isEqualTo("Quarterly Sales");
        assertThat(updated.path("description").asText()).isEqualTo("Updated notes");
        assertThat(updated.path("revision").asInt()).isEqualTo(2);
        assertThat(owner.api("PATCH", item, changes, true).statusCode()).isEqualTo(409);
        assertThat(owner.api("DELETE", item, null, true).statusCode()).isEqualTo(204);
        assertThat(owner.api("PATCH", item, Map.of("name", "Deleted", "revision", 2), true).statusCode()).isEqualTo(404);
        assertThat(owner.api("DELETE", item, null, true).statusCode()).isEqualTo(404);
        assertThat(JSON.readTree(owner.api("GET", workflows + "?q=Quarterly", null, false).body()).path("total").asInt()).isZero();
        var stats = JSON.readTree(owner.api("GET", workflows + "/stats", null, false).body());
        assertThat(stats.path("total").asInt()).isEqualTo(1);
        assertThat(stats.path("draft").asInt()).isEqualTo(1);
        assertThat(stats.path("active").asInt()).isZero();
        assertThat(stats.path("inactive").asInt()).isZero();
    }

    @Test
    void builderSavesAndValidatesDraftsWithoutChangingApprovedVersions() throws Exception {
        Browser owner = new Browser();
        Browser other = new Browser();
        String ownerEmail = uniqueEmail();
        String otherEmail = uniqueEmail();
        assertThat(owner.post("/signup", signup(ownerEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(other.post("/signup", signup(otherEmail, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(owner.login(ownerEmail, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(other.login(otherEmail, PASSWORD).statusCode()).isEqualTo(204);
        var created = owner.api("POST", "/api/workflows", Map.of("name", "Versioned workflow"), true);
        assertThat(created.statusCode()).isEqualTo(201);
        UUID workflow = UUID.fromString(JSON.readTree(created.body()).path("id").asText());
        String item = "/api/workflows/" + workflow;
        var initial = owner.api("GET", item + "/builder", null, false);
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(initial.body()).path("draftRevision").asInt()).isZero();
        assertThat(owner.api("POST", item + "/activate", Map.of("revision", 0), true).statusCode()).isEqualTo(422);

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        var input = apiStep(first, "Fetch sales", "https://example.com/sales", 24);
        var incomplete = apiStep(second, "Fetch summary", "", 254);
        var edge = Map.of("from", first, "to", second);
        var workInProgress = Map.of("nodes", List.of(input, incomplete), "edges", List.of(edge));
        var initialSave = Map.of("revision", 0, "definition", workInProgress);
        assertThat(other.api("GET", item + "/builder", null, false).statusCode()).isEqualTo(404);
        assertThat(other.api("POST", item + "/validate", workInProgress, true).statusCode()).isEqualTo(404);
        assertThat(other.api("PUT", item + "/draft", initialSave, true).statusCode()).isEqualTo(404);
        assertThat(other.api("POST", item + "/activate", Map.of("revision", 0), true).statusCode()).isEqualTo(404);
        assertThat(owner.api("PUT", item + "/draft", initialSave, false).statusCode()).isEqualTo(403);
        var saved = owner.api("PUT", item + "/draft", initialSave, true);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(saved.body()).path("draftRevision").asInt()).isEqualTo(1);
        var invalid = owner.api("POST", item + "/validate", workInProgress, true);
        assertThat(invalid.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(invalid.body()).path("issues").get(0).path("nodeId").asText()).isEqualTo(second.toString());
        assertThat(owner.api("POST", item + "/activate", Map.of("revision", 1), true).statusCode()).isEqualTo(422);

        var complete = apiStep(second, "Fetch summary", "https://example.com/summary", 254);
        List<Map<String, Object>> nodes = List.of(input, complete);
        var circular = Map.of("nodes", nodes, "edges", List.of(edge, Map.of("from", second, "to", first)));
        var cycle = owner.api("PUT", item + "/draft", Map.of("revision", 1, "definition", circular), true);
        assertThat(cycle.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(cycle.body()).path("issues").get(0).path("message").asText()).contains("circular");
        var dangling = Map.of("nodes", nodes, "edges", List.of(Map.of("from", first, "to", UUID.randomUUID())));
        assertThat(owner.api("PUT", item + "/draft", Map.of("revision", 1, "definition", dangling), true).statusCode()).isEqualTo(422);
        var malformed = Map.of("nodes", List.of(Map.of("id", first, "type", "API_CALL")), "edges", List.of());
        assertThat(owner.api("PUT", item + "/draft", Map.of("revision", 1, "definition", malformed), true).statusCode()).isEqualTo(400);
        var ready = Map.of("nodes", nodes, "edges", List.of(edge));
        assertThat(owner.api("PUT", item + "/draft", Map.of("revision", 1, "definition", ready), true).statusCode()).isEqualTo(200);
        assertThat(owner.api("PUT", item + "/draft", Map.of("revision", 1, "definition", workInProgress), true).statusCode()).isEqualTo(409);
        assertThat(owner.api("POST", item + "/activate", Map.of("revision", 1), true).statusCode()).isEqualTo(409);

        var firstActivation = owner.api("POST", item + "/activate", Map.of("revision", 2), true);
        assertThat(firstActivation.statusCode()).isEqualTo(200);
        var active = JSON.readTree(firstActivation.body());
        assertThat(active.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(active.path("activeVersion").asInt()).isEqualTo(1);
        var duplicate = owner.api("POST", item + "/activate", Map.of("revision", 2), true);
        assertThat(JSON.readTree(duplicate.body()).path("activeVersion").asInt()).isEqualTo(1);

        var revised = Map.of("nodes", List.of(input, apiStep(second, "Fetch summary", "https://example.com/summary-v2", 270)), "edges", List.of(edge));
        assertThat(owner.api("PUT", item + "/draft", Map.of("revision", 2, "definition", revised), true).statusCode()).isEqualTo(200);
        assertThat(owner.post("/logout", Map.of(), true).statusCode()).isEqualTo(204);
        assertThat(owner.login(ownerEmail, PASSWORD).statusCode()).isEqualTo(204);
        var reloaded = JSON.readTree(owner.api("GET", item + "/builder", null, false).body());
        assertThat(reloaded.path("draftRevision").asInt()).isEqualTo(3);
        assertThat(reloaded.path("activeVersion").asInt()).isEqualTo(1);
        assertThat(reloaded.path("definition").path("edges").size()).isEqualTo(1);
        var newer = owner.api("POST", item + "/activate", Map.of("revision", 3), true);
        assertThat(JSON.readTree(newer.body()).path("activeVersion").asInt()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT definition::text FROM workflow_versions WHERE workflow_id = :id ORDER BY version")
                .param("id", workflow).query(String.class).list())
                .satisfiesExactly(v1 -> assertThat(v1).contains("https://example.com/summary\"").doesNotContain("summary-v2"),
                        v2 -> assertThat(v2).contains("https://example.com/summary-v2"));
        assertThat(owner.api("DELETE", item, null, true).statusCode()).isEqualTo(204);
        assertThat(owner.api("GET", item + "/builder", null, false).statusCode()).isEqualTo(404);
    }

    private static Map<String, Object> apiStep(UUID id, String name, String url, int x) {
        return Map.of("id", id, "type", "API_CALL", "x", x, "y", 27,
                "config", Map.of("name", name, "method", "GET", "url", url));
    }

    @Test
    void signupRequiresEightCharactersAndEveryCharacterType() throws Exception {
        Browser browser = new Browser();
        String email = uniqueEmail();
        for (String password : List.of("Ab1!xyz", "ab3!cdef", "AB3!CDEF", "Abc!defg", "Ab3 cdef")) {
            var result = browser.post("/signup", signup(email, password, true), true);
            assertThat(result.statusCode()).isEqualTo(400);
            assertThat(JSON.readTree(result.body()).path("fields").path("password").asText()).contains("at least 8 characters");
        }
        assertThat(accounts.byEmail(email)).isEmpty();
    }

    @Test
    void emailedResetLinkIsSingleUseAndRevokesExistingSessions() throws Exception {
        Browser signedIn = new Browser();
        String email = uniqueEmail();
        assertThat(signedIn.post("/signup", signup(email, PASSWORD, true), true).statusCode()).isEqualTo(201);
        assertThat(signedIn.login(email, PASSWORD).statusCode()).isEqualTo(204);
        Browser recovery = new Browser();
        var unknown = recovery.post("/forgot-password", Map.of("email", uniqueEmail()), true);
        var requested = recovery.post("/forgot-password", Map.of("email", email), true);
        assertThat(unknown.statusCode()).isEqualTo(202);
        assertThat(requested.statusCode()).isEqualTo(unknown.statusCode());
        assertThat(requested.body()).isEqualTo(unknown.body());

        ResetEmail mail = resetEmails.poll(5, TimeUnit.SECONDS);
        assertThat(mail).isNotNull();
        assertThat(mail.destination()).hasToString("https://api.resend.com/emails");
        assertThat(mail.authorization()).isEqualTo("Bearer test-resend-key");
        assertThat(mail.payload().path("from").asText()).isEqualTo("reset@example.com");
        assertThat(mail.payload().path("to").path(0).asText()).isEqualTo(email);
        String message = mail.payload().path("text").asText();
        assertThat(message).contains("Open this link to choose a new password", "use this link once", "expires in 30 minutes");
        String link = message.lines()
                .filter(line -> line.startsWith("http://localhost:5173/reset-password#token="))
                .findFirst().orElseThrow();
        String token = URI.create(link).getFragment().substring("token=".length());
        var invalid = recovery.post("/reset-password", Map.of("token", token, "password", "Ab123456"), true);
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(invalid.body()).path("fields").path("password").asText()).contains("special character");
        var reset = Map.of("token", token, "password", NEW_PASSWORD);
        assertThat(recovery.post("/reset-password", reset, true).statusCode()).isEqualTo(204);
        assertThat(recovery.post("/reset-password", reset, true).statusCode()).isEqualTo(400);
        assertThat(signedIn.get("/me").statusCode()).isEqualTo(401);
        assertThat(recovery.login(email, PASSWORD).statusCode()).isEqualTo(401);
        assertThat(recovery.login(email, NEW_PASSWORD).statusCode()).isEqualTo(204);
    }

    @Test
    void googleSignInCannotClaimAnExistingPasswordAccountByEmail() throws Exception {
        String email = uniqueEmail();
        var existing = auth.signUp("Local User", email, PASSWORD, "test-version", true);
        var thrown = org.assertj.core.api.Assertions.catchThrowableOfType(
                org.springframework.web.server.ResponseStatusException.class,
                () -> auth.finishGoogle("provider-" + UUID.randomUUID(), email, "Google User", "test-version"));
        assertThat(thrown.getStatusCode().value()).isEqualTo(409);
        assertThat(accounts.byEmail(email).orElseThrow().id()).isEqualTo(existing.id());

        String subject = "provider-" + UUID.randomUUID();
        String googleEmail = uniqueEmail();
        var google = auth.finishGoogle(subject, googleEmail, "Google User", "test-version");
        assertThat(auth.finishGoogle(subject, googleEmail, "Google User", null).id()).isEqualTo(google.id());
    }

    @Test
    void googleCallbackReturnsToFrontendAndRequiresLocalConsentForNewAccounts() throws Exception {
        String email = uniqueEmail();
        String subject = "provider-" + UUID.randomUUID();
        var providerAuthentication = googleIdentity(subject, email);

        var login = new MockHttpServletRequest();
        var loginResponse = new MockHttpServletResponse();
        googleAccess.prepare(login, "test-version", false, false);
        googleAccess.onSuccess(login, loginResponse, providerAuthentication);
        assertThat(loginResponse.getRedirectedUrl()).isEqualTo("http://localhost:5173/signup?auth=terms");
        assertThat(accounts.byGoogleSubject(subject)).isEmpty();

        var pending = new Browser();
        pending.useSession(saveSession(sessionRepository, login.getSession(false)));
        assertThat(pending.get("/me").statusCode()).isEqualTo(401);
        assertThat(pending.post("/google/complete", Map.of("policyVersion", "test-version", "termsAccepted", false), true)
                .statusCode()).isEqualTo(400);
        assertThat(accounts.byGoogleSubject(subject)).isEmpty();
        var consent = Map.of("policyVersion", "test-version", "termsAccepted", true);
        assertThat(pending.post("/google/complete", consent, true).statusCode()).isEqualTo(204);
        var me = pending.get("/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(me.body()).path("email").asText()).isEqualTo(email);
        assertThat(pending.post("/google/complete", consent, true).statusCode()).isEqualTo(410);

        var returning = new MockHttpServletRequest();
        var returningResponse = new MockHttpServletResponse();
        googleAccess.prepare(returning, "test-version", false, false);
        try {
            googleAccess.onSuccess(returning, returningResponse, providerAuthentication);
            assertThat(returningResponse.getRedirectedUrl()).isEqualTo("http://localhost:5173/dashboard");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void googleSignupWithPriorConsentCreatesTheAccountAtCallback() throws Exception {
        String email = uniqueEmail();
        String subject = "provider-" + UUID.randomUUID();
        var signup = new MockHttpServletRequest();
        var signupResponse = new MockHttpServletResponse();
        googleAccess.prepare(signup, "test-version", true, true);
        try {
            googleAccess.onSuccess(signup, signupResponse, googleIdentity(subject, email));
            var account = accounts.byGoogleSubject(subject).orElseThrow();
            assertThat(account.email()).isEqualTo(email);
            assertThat(signupResponse.getRedirectedUrl()).isEqualTo("http://localhost:5173/dashboard");
            assertThat(signup.getSession(false).getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY))
                    .isSameAs(SecurityContextHolder.getContext());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static OAuth2AuthenticationToken googleIdentity(String subject, String email) {
        Instant now = Instant.now();
        var idToken = new OidcIdToken("test-token", now, now.plusSeconds(60),
                Map.of("sub", subject, "email", email, "email_verified", true, "name", "Google User"));
        var user = new DefaultOidcUser(List.of(), idToken);
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "google");
    }

    private static <S extends Session> String saveSession(SessionRepository<S> repository, HttpSession source) {
        S session = repository.createSession();
        source.getAttributeNames().asIterator().forEachRemaining(name -> session.setAttribute(name, source.getAttribute(name)));
        repository.save(session);
        return session.getId();
    }

    private static String uniqueEmail() {
        return UUID.randomUUID() + "@example.com";
    }

    private static Map<String, Object> signup(String email, String password, boolean accepted) {
        return Map.of("fullName", "Test Owner", "email", email, "password", password,
                "termsAccepted", accepted, "policyVersion", "test-version");
    }

    private record ResetEmail(URI destination, String authorization, JsonNode payload) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class CaptureResetEmail {
        @Bean
        BlockingQueue<ResetEmail> resetEmails() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        RestClientCustomizer captureResendRequest(BlockingQueue<ResetEmail> messages) {
            return builder -> builder.requestInterceptor((request, body, execution) -> {
                messages.add(new ResetEmail(request.getURI(), request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION),
                        JSON.readTree(body)));
                return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
            });
        }
    }

    private final class Browser {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(cookies).build();

        void useSession(String sessionId) {
            var sessionCookie = new HttpCookie("FLOWFORGE_SESSION",
                    Base64.getEncoder().encodeToString(sessionId.getBytes(StandardCharsets.UTF_8)));
            sessionCookie.setPath("/");
            sessionCookie.setVersion(0);
            cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + port), sessionCookie);
        }

        HttpResponse<String> get(String path) throws Exception {
            return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Map<String, ?> body, boolean csrf) throws Exception {
            return send(path, JSON.writeValueAsString(body), "application/json", csrf);
        }

        HttpResponse<String> login(String email, String password) throws Exception {
            return login(email, password, Map.of());
        }

        HttpResponse<String> login(String email, String password, Map<String, String> headers) throws Exception {
            return login(email, password, headers, false);
        }

        HttpResponse<String> login(String email, String password, Map<String, String> headers, boolean includeAccount) throws Exception {
            String form = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8)
                    + (includeAccount ? "&includeAccount=true" : "");
            return send("POST", "/api/auth/login", form, "application/x-www-form-urlencoded", true, headers);
        }

        private HttpResponse<String> send(String path, String body, String contentType, boolean csrf) throws Exception {
            return send("POST", "/api/auth" + path, body, contentType, csrf);
        }

        HttpResponse<String> api(String method, String path, Map<String, ?> body, boolean csrf) throws Exception {
            return send(method, path, body == null ? null : JSON.writeValueAsString(body), "application/json", csrf);
        }

        private HttpResponse<String> send(String method, String path, String body, String contentType, boolean csrf) throws Exception {
            return send(method, path, body, contentType, csrf, Map.of());
        }

        private HttpResponse<String> send(String method, String path, String body, String contentType, boolean csrf,
                                          Map<String, String> headers) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
            headers.forEach(builder::header);
            if (body != null) builder.header("Content-Type", contentType);
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (csrf) {
                var token = JSON.readTree(get("/csrf").body());
                builder.header(token.path("headerName").asText(), token.path("token").asText());
            }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth" + path));
        }
    }
}
