package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.args.ClientPauseMode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for RedisConnectionStore.
 *
 * <p>These tests require a Redis instance running on localhost:6379.
 * <p>Tests are only run if REDIS_TEST_ENABLED environment variable is set.
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
class RedisConnectionStoreTest {
    private final String prefix = "robin:test:" + UUID.randomUUID() + ":";

    private DistributedRateConfig config() {
        return new DistributedRateConfig(configMap());
    }

    private Map<String, Object> configMap() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("host", "localhost");
        map.put("port", 6379L);
        map.put("keyPrefix", prefix);
        map.put("keyTtlSeconds", 60L);
        map.put("leaseSeconds", 3L);
        return map;
    }

    @AfterEach
    void removeKeys() {
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            var keys = jedis.keys(prefix + "*");
            if (!keys.isEmpty()) {
                jedis.del(keys.toArray(new String[0]));
            }
        }
    }

    @Test
    void testRecordAndGetActiveConnections() {
        try (RedisConnectionStore store = new RedisConnectionStore(config())) {
            store.recordConnection("10.0.0.1");
            store.recordConnection("10.0.0.1");
            store.recordConnection("10.0.0.2");
            assertEquals(2, store.getActiveConnections("10.0.0.1"));
            assertEquals(3, store.getNodeActiveConnections());

            store.recordDisconnection("10.0.0.1");
            assertEquals(1, store.getActiveConnections("10.0.0.1"));
            assertEquals(2, store.getNodeActiveConnections());
        }
    }

    @Test
    void activeConnectionsAreSummedOverNodes() {
        try (RedisConnectionStore nodeA = new RedisConnectionStore(config());
             RedisConnectionStore nodeB = new RedisConnectionStore(config())) {
            nodeA.recordConnection("10.0.0.1");
            nodeB.recordConnection("10.0.0.1");
            nodeB.recordConnection("10.0.0.1");
            assertEquals(3, nodeA.getActiveConnections("10.0.0.1"));
            assertEquals(1, nodeA.getNodeActiveConnections(), "Each node also knows its own");
            assertEquals(2, nodeB.getNodeActiveConnections());

            nodeB.close();
            assertEquals(1, nodeA.getActiveConnections("10.0.0.1"), "A stopped node stops counting at once");
        }
    }

    @Test
    void onlyCountsPerIpAreShared() {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.1");
            store.recordDisconnection("10.0.0.1");
            store.beat();
            assertFalse(jedis.exists(prefix + "connections"), "This node's total is its own, kept in process");
        }
    }

    @Test
    void aCrashedNodeStopsCountingOnceItsHeartbeatExpires() throws Exception {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.1");
            // A node that crashed left its counts and a heartbeat that is no longer renewed.
            jedis.hset(prefix + "connections:10.0.0.1", "crashed-node", "5");
            jedis.setex(prefix + "node:crashed-node", 2, "1");
            assertEquals(6, store.getActiveConnections("10.0.0.1"));

            Thread.sleep(2500);

            assertEquals(1, store.getActiveConnections("10.0.0.1"));
            assertFalse(jedis.hexists(prefix + "connections:10.0.0.1", "crashed-node"), "Its counts are removed");
        }
    }

    @Test
    void aNodesConnectionsCountWhileItsHeartbeatIsMissing() {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.1");
            store.recordConnection("10.0.0.1");
            // As once Redis is back after it restarted empty, or was unreachable for longer than the lease.
            jedis.del(jedis.keys(prefix + "node:*").toArray(new String[0]));

            assertEquals(2, store.getActiveConnections("10.0.0.1"), "Its own connections count without its heartbeat");

            // Its next write brings the heartbeat back, so other nodes count its connections again.
            store.recordConnection("10.0.0.1");
            try (RedisConnectionStore other = new RedisConnectionStore(config())) {
                assertEquals(3, other.getActiveConnections("10.0.0.1"));
            }
        }
    }

    @Test
    void aWriteRedisRefusesIsNotTakenAsStored() {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            String key = prefix + "connections:10.0.0.1";
            store.recordConnection("10.0.0.1");
            String node = jedis.hkeys(key).iterator().next();

            // Redis answers the writes with an error, as it does when it is full or read-only.
            jedis.del(key);
            jedis.set(key, "not a hash");
            store.recordDisconnection("10.0.0.1");
            store.beat();

            // The count the refused writes left.
            jedis.del(key);
            jedis.hset(key, node, "1");
            store.beat();

            assertEquals(0, store.getActiveConnections("10.0.0.1"));
            assertFalse(jedis.exists(key), "An IP with no connections leaves no key");
        }
    }

    @Test
    void theHeartbeatCorrectsCountsWhoseWriteWasLost() {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.1");
            store.recordConnection("10.0.0.1");
            store.recordDisconnection("10.0.0.1");
            // As if the disconnection's write was lost while Redis was unavailable.
            String node = jedis.hkeys(prefix + "connections:10.0.0.1").iterator().next();
            jedis.hset(prefix + "connections:10.0.0.1", node, "2");
            assertEquals(2, store.getActiveConnections("10.0.0.1"));

            store.beat();

            assertEquals(1, store.getActiveConnections("10.0.0.1"));
            store.recordDisconnection("10.0.0.1");
            store.beat();
            assertFalse(jedis.exists(prefix + "connections:10.0.0.1"), "An IP with no connections leaves no key");
        }
    }

    @Test
    void anIpWhoseLastConnectionClosedWhileRedisWasUnavailableIsRemovedOnceItIsBack() throws Exception {
        Map<String, Object> map = configMap();
        map.put("timeoutMillis", 100L);
        map.put("retrySeconds", 1L);
        try (RedisConnectionStore store = new RedisConnectionStore(new DistributedRateConfig(map));
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.1");
            assertEquals(1, store.getActiveConnections("10.0.0.1"));

            // Writes hang, so the disconnection's write and the heartbeat after it are lost.
            jedis.clientPause(3000, ClientPauseMode.WRITE);
            try {
                store.recordDisconnection("10.0.0.1");
                store.beat();
            } finally {
                jedis.clientUnpause();
            }
            assertEquals(List.of("1"), jedis.hvals(prefix + "connections:10.0.0.1"), "The lost write left the count");

            Thread.sleep(1100);
            store.beat();

            assertEquals(0, store.getActiveConnections("10.0.0.1"));
            assertFalse(jedis.exists(prefix + "connections:10.0.0.1"), "An IP with no connections leaves no key");
        }
    }

    @Test
    void countsAreKeptInProcessWhileRedisIsUnreachable() {
        Map<String, Object> map = new HashMap<>(Map.of("enabled", true, "host", "localhost", "port", 1,
                "keyPrefix", prefix));
        try (RedisConnectionStore store = new RedisConnectionStore(new DistributedRateConfig(map))) {
            store.recordConnection("10.0.0.1");
            store.recordConnection("10.0.0.1");
            store.recordCommand("10.0.0.1");
            long started = System.nanoTime();
            assertEquals(2, store.getActiveConnections("10.0.0.1"));
            assertEquals(2, store.getNodeActiveConnections());
            assertEquals(2, store.getRecentConnectionCount("10.0.0.1", 60));
            assertEquals(1, store.getCommandsPerMinute("10.0.0.1"));
            assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 100,
                    "Reads fail over at once");
        }
    }

    @Test
    void testRecentConnectionCount() {
        try (RedisConnectionStore store = new RedisConnectionStore(config())) {
            store.recordConnection("10.0.0.2");
            store.recordConnection("10.0.0.2");
            store.recordConnection("10.0.0.2");
            assertEquals(3, store.getRecentConnectionCount("10.0.0.2", 60));
        }
    }

    @Test
    void aNodesRecentConnectionsCountAfterRedisLostThem() {
        try (RedisConnectionStore store = new RedisConnectionStore(config());
             Jedis jedis = new Jedis("localhost", 6379)) {
            store.recordConnection("10.0.0.2");
            store.recordConnection("10.0.0.2");
            store.recordConnection("10.0.0.2");
            // As once Redis is back after it restarted empty.
            jedis.del(prefix + "history:10.0.0.2");

            assertEquals(3, store.getRecentConnectionCount("10.0.0.2", 60));
        }
    }

    @Test
    void testCommandsPerMinute() {
        try (RedisConnectionStore store = new RedisConnectionStore(config())) {
            store.recordCommand("10.0.0.3");
            store.recordCommand("10.0.0.3");
            assertEquals(2, store.getCommandsPerMinute("10.0.0.3"));
        }
    }

    @Test
    void testReset() {
        try (RedisConnectionStore store = new RedisConnectionStore(config())) {
            store.recordConnection("10.0.0.4");
            store.reset();
            assertEquals(0, store.getNodeActiveConnections());
            assertEquals(0, store.getActiveConnections("10.0.0.4"));
        }
    }

    // AutoCloseable helper so we can use try-with-resources in tests.
    private static class RedisConnectionStore extends com.mimecast.robin.smtp.security.RedisConnectionStore
            implements AutoCloseable {
        private boolean closed;

        RedisConnectionStore(DistributedRateConfig config) {
            super(config);
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                shutdown();
            }
        }
    }
}
