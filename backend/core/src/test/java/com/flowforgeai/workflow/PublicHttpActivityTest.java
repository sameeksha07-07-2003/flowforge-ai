package com.flowforgeai.workflow;

import java.net.URI;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PublicHttpActivityTest {
    @Test
    void requiresAnApprovedHttpsOriginBeforeSendingRequests() {
        var activity = new PublicHttpActivity("example.com");
        assertThat(activity.approved(URI.create("https://example.com/data"))).isTrue();
        for (String destination : new String[] {
                "http://example.com/data", "https://example.com.evil.test/data", "https://evil.test/data",
                "https://user:password@example.com/data", "https://example.com:8443/data",
                "https://169.254.169.254/latest/meta-data/"}) {
            assertThat(activity.approved(URI.create(destination))).as(destination).isFalse();
            var result = activity.execute(new WorkflowDefinition.ApiCall("Rejected request", "GET", destination), null);
            assertThat(result.succeeded()).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(result.output()).isNull();
        }
    }

    @Test
    void rejectsLoopbackAndLinkLocalAddressesEvenIfConfigured() {
        var activity = new PublicHttpActivity("127.0.0.1,169.254.169.254,10.0.0.1,192.168.0.1,[::1]");
        for (String host : new String[] {"127.0.0.1", "169.254.169.254", "10.0.0.1", "192.168.0.1", "[::1]"}) {
            var result = activity.execute(new WorkflowDefinition.ApiCall("Restricted request", "GET", "https://" + host + "/"), null);
            assertThat(result.succeeded()).as(host).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(result.detail()).contains("restricted network address");
        }
    }
}
