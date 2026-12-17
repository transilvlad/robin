package com.mimecast.robin.db;

import com.mimecast.robin.config.server.RedisConfig;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPoolConfig;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisPoolsTest {

    @Test
    void aRedisIsReachedDirectlyOrThroughItsSentinels() {
        assertEquals("queue.example:6380", RedisPools.target("queueRedis",
                new RedisConfig(Map.of("host", "queue.example", "port", 6380)), new JedisPoolConfig()).address());
        assertEquals("robin-queue through Sentinel [s1:26379, s2:26379]", RedisPools.target("queueRedis",
                new RedisConfig(Map.of("sentinel", Map.of("master", "robin-queue", "nodes", List.of("s1:26379", "s2:26379")))),
                new JedisPoolConfig()).address());
    }

    @Test
    void aSentinelMasterNeedsSentinels() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RedisPools.target("queueRedis",
                new RedisConfig(Map.of("sentinel", Map.of("master", "robin-queue"))), new JedisPoolConfig()));
        assertEquals("queueRedis sentinel.master needs sentinel.nodes", e.getMessage());
    }

    @Test
    void connectionsCarryTheAclUserAndCheckTheServerNameOverTls() {
        var client = RedisPools.clientConfig(300, "robin", "secret", true);
        assertEquals("robin", client.getUser());
        assertEquals("secret", client.getPassword());
        assertTrue(client.isSsl());
        assertEquals("HTTPS", client.getSslParameters().getEndpointIdentificationAlgorithm());
        assertEquals(300, client.getSocketTimeoutMillis());
        assertEquals(300, client.getConnectionTimeoutMillis());
        assertFalse(client.isAutoNegotiateProtocol(), "Speaks RESP2 without negotiating, and warning, on each connection");

        var plain = RedisPools.clientConfig(300, "", "", false);
        assertNull(plain.getUser());
        assertNull(plain.getPassword());
        assertFalse(plain.isSsl());
    }

    @Test
    void poolsKeepTheirConnectionsIdleRatherThanReopenThemAndWaitNoLongerThanAReply() {
        JedisPoolConfig pool = RedisPools.poolConfig(new RedisConfig(Map.of("poolMaxTotal", 20, "timeoutMillis", 300)));
        assertEquals(20, pool.getMaxTotal());
        assertEquals(20, pool.getMaxIdle());
        assertEquals(Duration.ofMillis(300), pool.getMaxWaitDuration());
    }
}
