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
        DkimSigningMetrics.resetSenderDomains();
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
    void failuresBeforeASigningDomainIsKnownNameABoundedNumberOfSenderDomains() {
        // A sender domain is whatever MAIL FROM gives.
        for (int i = 0; i < DkimSigningMetrics.MAX_SENDER_DOMAINS + 5; i++) {
            DkimSigningMetrics.incrementSenderFailure("Sender" + i + ".example", Reason.LOOKUP_FAILED);
        }
        DkimSigningMetrics.incrementSenderFailure("sender0.example", Reason.KEY_UNAUTHORIZED);

        String scrape = registry.scrape();
        assertTrue(scrape.contains("robin_dkim_signing_failures_total{domain=\"sender0.example\",reason=\"lookup_failed\"} 1.0"),
                "The first domains are named");
        assertTrue(scrape.contains("robin_dkim_signing_failures_total{domain=\"sender0.example\",reason=\"key_unauthorized\"} 1.0"),
                "A domain that is named stays named");
        assertTrue(registry.find(DkimSigningMetrics.FAILURES).tag("reason", "lookup_failed").counters().size()
                <= DkimSigningMetrics.MAX_SENDER_DOMAINS + 1, "The rest share one series");
        assertTrue(registry.find(DkimSigningMetrics.FAILURES).tag("domain", DkimSigningMetrics.OTHER_DOMAINS)
                .tag("reason", "lookup_failed").counter().count() >= 5);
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
