package com.mimecast.robin.queue.metrics;

import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueItemState;
import com.mimecast.robin.queue.QueueOwnerCount;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for QueueMetrics.
 */
@Isolated
class QueueMetricsTest {

    private PrometheusMeterRegistry testRegistry;

    @BeforeEach
    void setUp() {
        testRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(testRegistry, null);
        QueueMetrics.resetRows();
    }

    @AfterEach
    void tearDown() {
        QueueMetrics.resetRows();
        MetricsRegistry.register(null, null);
    }

    @Test
    void initializeRegistersEveryCounterAtZero() {
        QueueMetrics.initialize();

        for (String name : List.of("robin.queue.outcome.discarded", "robin.queue.claim.lost",
                "robin.queue.delivery.overdue", "robin.queue.claim.renewal.error", "robin.queue.claim.released")) {
            assertEquals(0.0, testRegistry.get(name).counter().count(), name);
        }
    }

    @Test
    void countersAddWhatTheyAreGiven() {
        QueueMetrics.incrementDiscardedOutcomes(3);
        QueueMetrics.incrementLostClaim();
        QueueMetrics.incrementLostClaim();
        QueueMetrics.incrementOverdueDelivery();
        QueueMetrics.incrementClaimRenewalError();
        QueueMetrics.incrementReleasedClaims(5);

        assertEquals(3.0, testRegistry.get("robin.queue.outcome.discarded").counter().count());
        assertEquals(2.0, testRegistry.get("robin.queue.claim.lost").counter().count());
        assertEquals(1.0, testRegistry.get("robin.queue.delivery.overdue").counter().count());
        assertEquals(1.0, testRegistry.get("robin.queue.claim.renewal.error").counter().count());
        assertEquals(5.0, testRegistry.get("robin.queue.claim.released").counter().count());
    }

    @Test
    void rowsAreGaugedByNodeAndStateWithMissingOnesAtZero() {
        QueueMetrics.recordRows(List.of(
                new QueueOwnerCount("node-a", QueueItemState.READY, 4),
                new QueueOwnerCount("node-a", QueueItemState.DEAD, 1),
                new QueueOwnerCount("node-b", QueueItemState.CLAIMED, 2),
                new QueueOwnerCount(null, QueueItemState.READY, 7)));

        assertEquals(4.0, rows("node-a", "ready"));
        assertEquals(0.0, rows("node-a", "claimed"));
        assertEquals(1.0, rows("node-a", "dead"));
        assertEquals(2.0, rows("node-b", "claimed"));
        assertEquals(7.0, rows(QueueMetrics.UNOWNED_NODE, "ready"));

        // node-b retired and its rows were adopted.
        QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-a", QueueItemState.READY, 6)));

        assertEquals(6.0, rows("node-a", "ready"));
        assertEquals(0.0, rows("node-a", "dead"));
        assertEquals(0.0, rows("node-b", "claimed"), "A node with no rows left is gauged at zero");
        assertEquals(0.0, rows(QueueMetrics.UNOWNED_NODE, "ready"));

        QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-a", QueueItemState.READY, 6)));

        assertNull(testRegistry.find("robin.queue.rows").tag("node", "node-b").gauge(),
                "A node gauged at zero and still gone is removed");
        assertNull(testRegistry.find("robin.queue.rows").tag("node", QueueMetrics.UNOWNED_NODE).gauge());
        assertEquals(6.0, rows("node-a", "ready"));
        assertEquals(0.0, rows("node-a", "dead"), "A node still owning rows keeps its zero states");

        QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-b", QueueItemState.CLAIMED, 1)));

        assertEquals(1.0, rows("node-b", "claimed"), "A node that comes back is gauged again");
    }

    @Test
    void rowsFollowARegistryRegisteredLater() {
        QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-a", QueueItemState.READY, 4)));

        testRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(testRegistry, null);
        QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-a", QueueItemState.READY, 5)));

        assertEquals(5.0, rows("node-a", "ready"));
    }

    @Test
    void nothingIsRecordedWithoutARegistry() {
        MetricsRegistry.register(null, null);

        assertDoesNotThrow(() -> {
            QueueMetrics.incrementLostClaim();
            QueueMetrics.recordRows(List.of(new QueueOwnerCount("node-a", QueueItemState.READY, 4)));
            QueueMetrics.recordQueueId("queue-1");
        });
        assertNull(testRegistry.find("robin.queue.claim.lost").counter());
        assertNull(testRegistry.find("robin.queue.rows").gauge());
        assertNull(testRegistry.find("robin.queue.info").gauge());
    }

    @Test
    void theQueueIdIsGaugedAsOneTaggedWithIt() {
        QueueMetrics.recordQueueId("5f0c2a3e-9b1d-4c7e-8a2f-3d6b9e1c4a70");

        assertEquals(1.0, testRegistry.get("robin.queue.info")
                .tag("queue", "5f0c2a3e-9b1d-4c7e-8a2f-3d6b9e1c4a70").gauge().value());
        assertTrue(testRegistry.scrape().contains("robin_queue_info{queue=\"5f0c2a3e-9b1d-4c7e-8a2f-3d6b9e1c4a70\"} 1"),
                testRegistry.scrape());
    }

    @Test
    void aNewQueueIdReplacesTheLastOneAndAnUnreadOneKeepsIt() {
        QueueMetrics.recordQueueId("queue-1");
        QueueMetrics.recordQueueId(null);

        assertEquals(1.0, testRegistry.get("robin.queue.info").tag("queue", "queue-1").gauge().value(),
                "A queue that could not be read keeps the ID last read");

        QueueMetrics.recordQueueId("queue-2");

        assertNull(testRegistry.find("robin.queue.info").tag("queue", "queue-1").gauge());
        assertEquals(1, testRegistry.find("robin.queue.info").gauges().size());
        assertEquals(1.0, testRegistry.get("robin.queue.info").tag("queue", "queue-2").gauge().value());
    }

    @Test
    void theQueueIdFollowsARegistryRegisteredLater() {
        QueueMetrics.recordQueueId("queue-1");

        testRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(testRegistry, null);
        QueueMetrics.recordQueueId("queue-1");

        assertEquals(1.0, testRegistry.get("robin.queue.info").tag("queue", "queue-1").gauge().value());
    }

    @Test
    void backendsWithoutOwnersCountEveryRowAsUnowned() {
        InMemoryQueueDatabase<String> database = new InMemoryQueueDatabase<>();
        database.enqueue(QueueItem.ready("one"));
        database.enqueue(QueueItem.ready("two"));

        assertEquals(List.of(
                new QueueOwnerCount(null, QueueItemState.READY, 2),
                new QueueOwnerCount(null, QueueItemState.CLAIMED, 0),
                new QueueOwnerCount(null, QueueItemState.DEAD, 0)), database.countByOwner());
    }

    private double rows(String node, String state) {
        return testRegistry.get("robin.queue.rows").tag("node", node).tag("state", state).gauge().value();
    }
}
