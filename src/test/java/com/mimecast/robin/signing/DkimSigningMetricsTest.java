package com.mimecast.robin.signing;

import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.signing.DkimSigningMetrics.Reason;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for DkimSigningMetrics.
 */
@Isolated // Replaces the metrics registry.
class DkimSigningMetricsTest {

    private PrometheusMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(registry, null);
    }

    @AfterEach
    void tearDown() {
        MetricsRegistry.register(null, null);
    }

    @Test
    void prometheusExportsTheNamesRobinAdminReads() {
        DkimSigningMetrics.incrementSigned("Example.COM");
        DkimSigningMetrics.incrementSigned("example.com");
        for (Reason reason : Reason.values()) {
            DkimSigningMetrics.incrementFailure("example.net", reason);
        }

        String scrape = registry.scrape();

        assertTrue(scrape.contains("robin_dkim_signed_total{domain=\"example.com\"} 2.0"), scrape);
        for (String reason : List.of("key_missing", "key_unauthorized", "signer_declined", "signer_failed",
                "lookup_failed")) {
            assertTrue(scrape.contains("robin_dkim_signing_failures_total{domain=\"example.net\",reason=\""
                    + reason + "\"} 1.0"), scrape);
        }
        assertEquals(List.of("key_missing", "key_unauthorized", "signer_declined", "signer_failed", "lookup_failed"),
                List.of(Reason.values()).stream().map(Reason::getTag).toList(), "Only these reasons are reported");
    }

    @Test
    void nothingIsRecordedWithoutARegistry() {
        MetricsRegistry.register(null, null);

        assertDoesNotThrow(() -> {
            DkimSigningMetrics.incrementSigned("example.com");
            DkimSigningMetrics.incrementFailure("example.com", Reason.KEY_MISSING);
        });
    }
}
