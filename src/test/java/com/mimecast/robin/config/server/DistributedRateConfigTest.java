package com.mimecast.robin.config.server;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for DistributedRateConfig.
 */
class DistributedRateConfigTest {

    @Test
    void testDefaultConfigDisabled() {
        DistributedRateConfig config = new DistributedRateConfig(null);
        assertFalse(config.isEnabled(), "Default config should be disabled");
        assertEquals("localhost", config.getHost());
        assertEquals(6379, config.getPort());
        assertEquals("", config.getPassword());
        assertEquals("robin:conn:", config.getKeyPrefix());
        assertEquals(10, config.getPoolMaxTotal());
        assertEquals(600, config.getKeyTtlSeconds());
        assertEquals("", config.getUser());
        assertFalse(config.isTls());
        assertEquals("", config.getSentinelMaster(), "Redis is reached directly by default");
        assertEquals(List.of(), config.getSentinelNodes());
    }

    @Test
    void sentinelTlsAndAclUserAreRead() {
        Map<String, Object> map = new HashMap<>();
        map.put("user", "robin");
        map.put("tls", true);
        map.put("sentinel", Map.of("master", " robin-limits ", "nodes", List.of("s1:26379", " ", "s2:26379 "),
                "user", "sentinel-robin", "password", "sentinel-secret"));

        DistributedRateConfig config = new DistributedRateConfig(map);
        assertEquals("robin", config.getUser());
        assertTrue(config.isTls());
        assertEquals("robin-limits", config.getSentinelMaster());
        assertEquals(List.of("s1:26379", "s2:26379"), config.getSentinelNodes());
        assertEquals("sentinel-robin", config.getSentinelUser());
        assertEquals("sentinel-secret", config.getSentinelPassword());
    }

    @Test
    void testEnabledConfig() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("host", "redis.example.com");
        map.put("port", 6380L);
        map.put("password", "secret");
        map.put("keyPrefix", "myapp:conn:");
        map.put("poolMaxTotal", 20L);
        map.put("keyTtlSeconds", 300L);

        DistributedRateConfig config = new DistributedRateConfig(map);
        assertTrue(config.isEnabled());
        assertEquals("redis.example.com", config.getHost());
        assertEquals(6380, config.getPort());
        assertEquals("secret", config.getPassword());
        assertEquals("myapp:conn:", config.getKeyPrefix());
        assertEquals(20, config.getPoolMaxTotal());
        assertEquals(300, config.getKeyTtlSeconds());
    }

    @Test
    void testPartialConfig() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("host", "redis.local");

        DistributedRateConfig config = new DistributedRateConfig(map);
        assertTrue(config.isEnabled());
        assertEquals("redis.local", config.getHost());
        assertEquals(6379, config.getPort(), "Port should default to 6379");
        assertEquals("", config.getPassword(), "Password should default to empty");
        assertEquals("robin:conn:", config.getKeyPrefix(), "Prefix should default");
    }

    @Test
    void leaseRetryAndKeySettingsOutOfBoundsAreRefused() {
        for (Map<String, Object> map : List.<Map<String, Object>>of(Map.of("leaseSeconds", 2), Map.of("retrySeconds", 0),
                Map.of("keyTtlSeconds", 0), Map.of("poolMaxTotal", 0))) {
            assertThrows(IllegalArgumentException.class, () -> new DistributedRateConfig(map).validate(), map.toString());
        }
        assertDoesNotThrow(() -> new DistributedRateConfig(null).validate());
    }
}
