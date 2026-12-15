package com.flowforgeai.auth;

import java.io.IOException;
import java.time.Duration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SecurityConfiguration {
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
            HttpSecurity http, AuthLimits limits, HttpSessionSecurityContextRepository sessions,
            ObjectProvider<ClientRegistrationRepository> googleClients, GoogleAccess googleAccess) {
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
                        .successHandler((request, response, authentication) -> response.setStatus(204))
                        .failureHandler((request, response, ex) -> response.setStatus(401)))
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .addFilterBefore(new LoginRateLimit(limits), UsernamePasswordAuthenticationFilter.class);

        ClientRegistrationRepository clients = googleClients.getIfAvailable();
        if (clients != null) {
            http.oauth2Login(oauth -> oauth.loginPage("/login")
                    .clientRegistrationRepository(clients)
                    .successHandler(googleAccess::onSuccess)
                    .failureHandler(googleAccess::onFailure));
        }
        return http.build();
    }

    private static class LoginRateLimit extends OncePerRequestFilter {
        private final AuthLimits limits;

        LoginRateLimit(AuthLimits limits) {
            this.limits = limits;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if ("POST".equals(request.getMethod()) && "/api/auth/login".equals(request.getServletPath())) {
                String email = request.getParameter("email");
                if (email == null || email.length() > 254 || !limits.allow(
                        "login-account:" + AuthService.normalizeEmail(email), 10, Duration.ofMinutes(5))
                        || !limits.allow("login-ip:" + request.getRemoteAddr(), 80, Duration.ofMinutes(5))) {
                    response.setStatus(email == null || email.length() > 254 ? 401 : 429);
                    return;
                }
                String password = request.getParameter("password");
                if (password == null || password.length() > 128) {
                    response.setStatus(401);
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }
}
