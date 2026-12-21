package com.flowforgeai.auth;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.session.web.http.DefaultCookieSerializer;
import tools.jackson.databind.json.JsonMapper;

@Configuration
class SecurityConfiguration {
    @Bean
    @Order(1)
    SecurityFilterChain monitoringSecurity(HttpSecurity http, @Value("${management.server.port:-1}") int managementPort,
                                           @Value("${server.port:8080}") int applicationPort, Environment environment) {
        http.securityMatcher(EndpointRequest.to("health", "prometheus"))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().access((authentication, request) -> {
                    int monitoring = environment.getProperty("local.management.port", Integer.class, managementPort);
                    int application = environment.getProperty("local.server.port", Integer.class, applicationPort);
                    return new AuthorizationDecision(monitoring > 0 && monitoring != application
                            && request.getRequest().getLocalPort() == monitoring);
                }))
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2);
    }

    @Bean
    UserDetailsService userDetailsService(Accounts accounts) {
        return email -> accounts.byEmail(AuthService.normalizeEmail(email))
                .filter(account -> account.passwordHash() != null)
                .map(account -> User.withUsername(account.id().toString())
                        .password(account.passwordHash()).roles("USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("The login details did not match."));
    }

    @Bean
    HttpSessionSecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    DefaultCookieSerializer cookieSerializer(AuthProperties properties) {
        var serializer = new DefaultCookieSerializer();
        serializer.setCookieName("FLOWFORGE_SESSION");
        serializer.setCookiePath("/");
        serializer.setSameSite("Lax");
        serializer.setUseHttpOnlyCookie(true);
        serializer.setUseSecureCookie(properties.secureCookies());
        return serializer;
    }

    @Bean
    ThreadPoolTaskExecutor passwordRecoveryExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("password-recovery-");
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(32);
        return executor;
    }

    @Bean
    SecurityFilterChain authSecurity(
            HttpSecurity http, RequestLimits limits, ClientAddress addresses, HttpSessionSecurityContextRepository sessions,
            ObjectProvider<ClientRegistrationRepository> googleClients, GoogleAccess googleAccess, AuthService auth, JsonMapper json) {
        http.securityContext(context -> context.securityContextRepository(sessions))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/api/health", "/api/auth/csrf", "/api/auth/options", "/api/auth/signup", "/api/auth/login",
                                "/api/auth/forgot-password", "/api/auth/reset-password", "/api/auth/google/start", "/api/auth/google/complete",
                                "/oauth2/authorization/google", "/login/oauth2/code/google", "/error").permitAll()
                        .requestMatchers("/api/auth/me", "/api/workflows", "/api/workflows/**", "/api/executions", "/api/executions/**",
                                "/api/connections", "/api/connections/**").authenticated()
                        .anyRequest().denyAll())
                .requestCache(cache -> cache.disable())
                .headers(headers -> headers.referrerPolicy(policy -> policy.policy(ReferrerPolicy.NO_REFERRER)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) -> response.setStatus(401)))
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/api/auth/login")
                        .usernameParameter("email")
                        .successHandler((request, response, authentication) -> {
                            if (!"true".equals(request.getParameter("includeAccount"))) {
                                response.setStatus(204);
                                return;
                            }
                            var account = auth.account(authentication.getName());
                            response.setContentType("application/json");
                            response.setHeader("Cache-Control", "no-store");
                            json.writeValue(response.getOutputStream(), new AuthController.UserView(account.id(), account.fullName(), account.email()));
                        })
                        .failureHandler((request, response, ex) -> response.setStatus(401)))
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .addFilterAfter(new RequestRateLimitFilter(limits, addresses), CsrfFilter.class);

        ClientRegistrationRepository clients = googleClients.getIfAvailable();
        if (clients != null) {
            http.oauth2Login(oauth -> oauth.loginPage("/login")
                    .clientRegistrationRepository(clients)
                    .successHandler(googleAccess::onSuccess)
                    .failureHandler(googleAccess::onFailure));
        }
        return http.build();
    }

}
