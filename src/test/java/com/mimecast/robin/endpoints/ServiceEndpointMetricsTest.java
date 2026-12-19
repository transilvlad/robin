package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.metrics.MetricsRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Isolated
class ServiceEndpointMetricsTest {

    @Test
    void metricsAreKeptWhenTheEndpointIsRefused() {
        MetricsRegistry.register(null, null);
        try {
            assertThrows(IOException.class, () -> new ServiceEndpoint().start(new EndpointConfig(
                    Map.of("port", 0, "authType", "basic", "authValue", ""))));

            assertNotNull(MetricsRegistry.getPrometheusRegistry());
        } finally {
            MetricsRegistry.register(null, null);
        }
    }
}
