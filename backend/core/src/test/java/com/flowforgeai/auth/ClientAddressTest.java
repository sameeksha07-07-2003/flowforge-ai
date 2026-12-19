package com.flowforgeai.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ClientAddressTest {
    @Test
    void untrustedHeadersAndForwardedWrappersCannotChangeTheTransportIdentity() {
        var raw = new MockHttpServletRequest();
        raw.setRemoteAddr("203.0.113.14");
        raw.addHeader("X-Real-IP", "198.51.100.12");
        raw.addHeader("X-Forwarded-For", "198.51.100.13");
        var wrapped = new HttpServletRequestWrapper(raw) {
            @Override public String getRemoteAddr() { return "198.51.100.13"; }
        };

        assertThat(new ClientAddress("172.16.0.0/12").identity(wrapped)).isEqualTo("203.0.113.14");
    }

    @Test
    void trustedProxyAcceptsOnlyOneNumericClientAddressAndGroupsIpv6Subnets() {
        var resolver = new ClientAddress("172.16.0.0/12");
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("172.18.0.4");
        request.addHeader("X-Real-IP", "203.0.113.10");
        assertThat(resolver.identity(request)).isEqualTo("203.0.113.10");
        request.addHeader("X-Real-IP", "203.0.113.11");
        assertThat(resolver.identity(request)).isEqualTo("172.18.0.4");

        var invalid = new MockHttpServletRequest();
        invalid.setRemoteAddr("172.18.0.4");
        invalid.addHeader("X-Real-IP", "spoof.example.com");
        assertThat(resolver.identity(invalid)).isEqualTo("172.18.0.4");
        var first = new MockHttpServletRequest();
        first.setRemoteAddr("2001:db8:abcd:12::1");
        var second = new MockHttpServletRequest();
        second.setRemoteAddr("2001:db8:abcd:0012::ffff");
        assertThat(resolver.identity(first)).isEqualTo(resolver.identity(second)).startsWith("ipv6:");
    }

    @Test
    void unavailableRateStoreStopsSensitiveRequestsWithAServiceUnavailableResponse() throws Exception {
        var limits = mock(RequestLimits.class);
        when(limits.acquire(RequestLimits.Policy.LOGIN_IP, "127.0.0.1"))
                .thenThrow(new DataAccessResourceFailureException("simulated database outage"));
        var filter = new RequestRateLimitFilter(limits, new ClientAddress(""));
        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setServletPath("/api/auth/login");
        request.setRemoteAddr("127.0.0.1");
        var response = new MockHttpServletResponse();
        var downstream = mock(FilterChain.class);

        filter.doFilter(request, response, downstream);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("5");
        assertThat(response.getContentAsString()).contains("temporarily unavailable").doesNotContain("simulated database outage");
        verifyNoInteractions(downstream);
    }

    @Test
    void headRequestsShareTheAnonymousCsrfLimit() throws Exception {
        var limits = mock(RequestLimits.class);
        when(limits.acquire(RequestLimits.Policy.CSRF_IP, "127.0.0.1")).thenReturn(45);
        var filter = new RequestRateLimitFilter(limits, new ClientAddress(""));
        var request = new MockHttpServletRequest("HEAD", "/api/auth/csrf");
        request.setServletPath("/api/auth/csrf");
        request.setRemoteAddr("127.0.0.1");
        var response = new MockHttpServletResponse();
        var downstream = mock(FilterChain.class);

        filter.doFilter(request, response, downstream);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("45");
        verifyNoInteractions(downstream);
    }
}
