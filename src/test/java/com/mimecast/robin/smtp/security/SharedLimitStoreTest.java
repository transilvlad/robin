package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import redis.clients.jedis.Jedis;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Shared limits against a real Redis.
 * <p>These tests require a Redis instance running on localhost:6379.
 * <p>Tests are only run if REDIS_TEST_ENABLED environment variable is set.
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
class SharedLimitStoreTest {

    private final String prefix = "robin:test:" + UUID.randomUUID() + ":";
    private SharedLimitStore nodeA;
    private SharedLimitStore nodeB;

    @BeforeEach
    void setUp() {
        nodeA = new SharedLimitStore(config(3));
        nodeB = new SharedLimitStore(config(3));
    }

    @AfterEach
    void tearDown() {
        nodeA.close();
        nodeB.close();
    }

    @Test
    void chargesAreSharedAndAllOrNothing() {
        assertTrue(nodeA.charge(List.of(new SharedLimitStore.Charge("account:a", 3, 5),
                new SharedLimitStore.Charge("domain:d", 3, 10)), 60));
        assertFalse(nodeB.charge(List.of(new SharedLimitStore.Charge("account:a", 3, 5),
                new SharedLimitStore.Charge("domain:d", 3, 10)), 60), "Node B sees node A's charge");
        assertEquals(3, nodeB.count("domain:d"), "A refused charge charges no counter");

        assertTrue(nodeB.charge(List.of(new SharedLimitStore.Charge("account:a", 2, 5)), 60),
                "The exact boundary is allowed");
        assertFalse(nodeA.charge(List.of(new SharedLimitStore.Charge("account:a", 1, 5)), 60));
        assertTrue(nodeA.charge(List.of(new SharedLimitStore.Charge("account:a", 100, 0)), 60),
                "A maximum of 0 is unlimited");
        assertEquals(0, nodeA.count("account:never"));
    }

    @Test
    void aWindowStartsAtItsFirstChargeAndEnds() throws Exception {
        assertTrue(nodeA.charge(List.of(new SharedLimitStore.Charge("account:w", 1, 1)), 1));
        assertFalse(nodeB.charge(List.of(new SharedLimitStore.Charge("account:w", 1, 1)), 1));
        Thread.sleep(2100);
        assertTrue(nodeB.charge(List.of(new SharedLimitStore.Charge("account:w", 1, 1)), 1));
    }

    @Test
    void refundsNeverTakeACounterBelowZeroOrStartAWindow() {
        assertTrue(nodeA.charge(List.of(new SharedLimitStore.Charge("account:r", 5, 10)), 60));
        nodeB.refund(List.of("account:r", "account:unused"), 3);
        assertEquals(2, nodeA.count("account:r"));
        nodeB.refund(List.of("account:r"), 3);
        assertEquals(0, nodeA.count("account:r"));
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            assertFalse(jedis.exists(prefix + "limit:account:unused"), "A refund creates no counter");
            assertTrue(jedis.ttl(prefix + "limit:account:r") > 0, "A refund keeps the window");
        }
    }

    @Test
    void concurrentChargesCannotPassTheMaximum() throws Exception {
        // Each store connects on its first call, which other calls do not wait for.
        assertEquals(0, nodeA.count("account:race"));
        assertEquals(0, nodeB.count("account:race"));
        try (var executor = Executors.newFixedThreadPool(8)) {
            List<Callable<Boolean>> charges = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                SharedLimitStore store = i % 2 == 0 ? nodeA : nodeB;
                charges.add(() -> store.charge(List.of(new SharedLimitStore.Charge("account:race", 1, 25)), 60));
            }
            long charged = executor.invokeAll(charges).stream().filter(future -> {
                try {
                    return future.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).count();
            assertEquals(25, charged);
        }
        assertEquals(25, nodeA.count("account:race"));
    }

    @Test
    void slotsAreSharedAndTakenInEverySetOrNone() {
        String first = nodeA.acquire(Map.of("destination:x", 1, "destination:y", 2));
        assertNotNull(first);
        assertNull(nodeB.acquire(Map.of("destination:y", 2, "destination:x", 1)), "Node B sees node A's slot");
        String second = nodeB.acquire(Map.of("destination:y", 2));
        assertNotNull(second, "A refused lease took no slot in its other sets");
        assertNull(nodeA.acquire(Map.of("destination:y", 2)));

        nodeA.release(first);
        assertNotNull(nodeB.acquire(Map.of("destination:x", 1)), "A released slot is free at once");
    }

    @Test
    void slotsOfAStoppedNodeExpireWhileHeldSlotsAreRenewed() throws Exception {
        assertNotNull(nodeA.acquire(Map.of("destination:held", 1)));
        // A node that stopped left its lease behind, unrenewed.
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            long now = Long.parseLong(jedis.time().getFirst());
            jedis.zadd(prefix + "slot:destination:stopped", now + 3, "stopped-node-lease");
        }
        assertNull(nodeB.acquire(Map.of("destination:stopped", 1)));

        Thread.sleep(4500);

        assertNull(nodeB.acquire(Map.of("destination:held", 1)), "Node A keeps renewing its slot");
        assertNotNull(nodeB.acquire(Map.of("destination:stopped", 1)), "The stopped node's slot expired");
    }

    @Test
    void aHeldLeaseThatExpiredWhileRedisWasUnavailableIsRestoredButAReleasedOneIsNot() {
        String held = nodeA.acquire(Map.of("destination:outage", 1));
        String released = nodeA.acquire(Map.of("destination:gone", 1));
        assertNotNull(held);
        assertNotNull(released);
        // Both leases expired while Redis was unavailable, and their sets with them.
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            jedis.del(prefix + "slot:destination:outage", prefix + "slot:destination:gone");
        }
        nodeA.release(released);

        nodeA.renewLeases();

        assertNull(nodeB.acquire(Map.of("destination:outage", 1)), "The delivery still runs, so its slot is taken");
        assertNotNull(nodeB.acquire(Map.of("destination:gone", 1)), "A released lease is not restored");
    }

    @Test
    void anUnreachableRedisIsReported() {
        SharedLimitStore down = new SharedLimitStore(new DistributedRateConfig(Map.of(
                "enabled", true, "host", "localhost", "port", 1, "keyPrefix", prefix)));
        try {
            assertThrows(DistributedRedis.Unavailable.class,
                    () -> down.charge(List.of(new SharedLimitStore.Charge("account:a", 1, 1)), 60));
            assertThrows(DistributedRedis.Unavailable.class, () -> down.count("account:a"));
            assertThrows(DistributedRedis.Unavailable.class, () -> down.refund(List.of("account:a"), 1));
            assertThrows(DistributedRedis.Unavailable.class, () -> down.acquire(Map.of("destination:x", 1)));
        } finally {
            down.close();
        }
    }

    private DistributedRateConfig config(int leaseSeconds) {
        return new DistributedRateConfig(Map.of("enabled", true, "host", "localhost", "port", 6379,
                "keyPrefix", prefix, "leaseSeconds", leaseSeconds));
    }

    /**
     * Removes the keys a test wrote.
     */
    @AfterEach
    void removeKeys() {
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            var keys = jedis.keys(prefix + "*");
            if (!keys.isEmpty()) {
                jedis.del(keys.toArray(new String[0]));
            }
        }
    }
}
