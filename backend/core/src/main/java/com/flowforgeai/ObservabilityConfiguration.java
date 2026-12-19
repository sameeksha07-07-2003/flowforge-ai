package com.flowforgeai;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.client.observation.ClientRequestObservationConvention;
import org.springframework.http.client.observation.DefaultClientRequestObservationConvention;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationConvention;

@Configuration(proxyBeanMethods = false)
class ObservabilityConfiguration {
    @Bean
    ServerRequestObservationConvention safeServerObservations() {
        return new DefaultServerRequestObservationConvention() {
            @Override
            public KeyValues getHighCardinalityKeyValues(ServerRequestObservationContext context) {
                // OAuth callbacks can include authorization codes in the URL.
                return KeyValues.empty();
            }
        };
    }

    @Bean
    ClientRequestObservationConvention safeClientObservations() {
        return new DefaultClientRequestObservationConvention() {
            @Override
            public KeyValues getHighCardinalityKeyValues(ClientRequestObservationContext context) {
                return KeyValues.empty();
            }

            @Override
            protected KeyValue uri(ClientRequestObservationContext context) {
                // User-configured URLs can contain identifiers and secrets.
                return KeyValue.of("uri", "external");
            }
        };
    }
}
