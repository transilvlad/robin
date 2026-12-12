package com.mimecast.robin.queue;

import com.mimecast.robin.config.server.DistributedRateConfig;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Destination concurrency shared by two nodes through a real Redis.
 * <p>These tests require a Redis instance running on localhost:6379.
 * <p>Tests are only run if REDIS_TEST_ENABLED environment variable is set.
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
class SharedDestinationConcurrencyTest {
    private final DistributedRateConfig config = new DistributedRateConfig(Map.of("enabled", true,
            "host", "localhost", "port", 6379, "keyPrefix", "robin:test:" + UUID.randomUUID() + ":",
            // Not about timeouts: a reply slowed by other tests must not make a node fall back to its own limits.
            "timeoutMillis", 5000));
    private final SharedLimitStore storeA = new SharedLimitStore(config);
    private final SharedLimitStore storeB = new SharedLimitStore(config);

    @AfterEach
    void tearDown() {
        storeA.close();
        storeB.close();
    }

    @Test
    void nodesShareEachDestinationsLimit() {
        var nodeA = new DestinationConcurrency(1, 5, storeA);
        var nodeB = new DestinationConcurrency(1, 5, storeB);

        var lease = nodeA.tryAcquire(item("hot.example"), 1000, 0).orElseThrow();
        assertTrue(nodeB.tryAcquire(item("hot.example"), 1000, 0).isEmpty(), "Node A's delivery counts on node B");
        nodeB.tryAcquire(item("other.example"), 1000, 0).orElseThrow().close();
        assertEquals(1, nodeA.activeDestinations(), "Shared leases are counted locally too");

        lease.close();
        lease.close();
        assertEquals(0, nodeA.activeDestinations());
        nodeB.tryAcquire(item("other.example"), 1000, 0).orElseThrow().close();
        nodeB.tryAcquire(item("hot.example"), 1000, 0).orElseThrow().close();
    }

    @Test
    void aNodeKeepsItsOwnLimitForItsSharedDeliveriesWhileRedisCannotBeReached() {
        var node = new DestinationConcurrency(1, 5, storeA);
        try (var lease = node.tryAcquire(item("hot.example"), 1000, 0).orElseThrow()) {
            storeA.close();
            assertTrue(node.tryAcquire(item("hot.example"), 1000, 0).isEmpty(),
                    "The delivery admitted through Redis counts on its node");
            node.tryAcquire(item("other.example"), 1000, 0).orElseThrow().close();
        }
        node.tryAcquire(item("hot.example"), 1000, 0).orElseThrow().close();
    }

    private QueueItem<RelaySession> item(String host) {
        return QueueItem.ready(new RelaySession(new Session().setMx(List.of(host)).setPort(25)).setProtocol("mx"));
    }
}
