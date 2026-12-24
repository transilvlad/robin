package com.mimecast.robin.config.server;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisConfigTest {

    @Test
    void defaults() {
        RedisConfig config = new RedisConfig(null);
        assertEquals("localhost", config.getHost());
        assertEquals(6379, config.getPort());
        assertEquals("", config.getUser());
        assertEquals("", config.getPassword());
        assertFalse(config.isTls());
        assertEquals("", config.getSentinelMaster());
        assertEquals(List.of(), config.getSentinelNodes());
        assertEquals(10, config.getPoolMaxTotal());
        assertEquals(2000, config.getTimeoutMillis());
        assertEquals(500, new DistributedRateConfig(null).getTimeoutMillis(), "Shared limits keep their own default");
    }

    @Test
    void settingsAreRead() {
        RedisConfig config = new RedisConfig(Map.of("host", "queue.example", "port", "6380", "user", "robin",
                "password", "secret", "tls", true, "poolMaxTotal", 20, "timeoutMillis", 300,
                "sentinel", Map.of("master", " robin-queue ", "nodes", List.of("s1:26379", " ", "s2:26379"))));
        assertEquals("queue.example", config.getHost());
        assertEquals(6380, config.getPort(), "A port given as text, as an environment variable gives it, is read");
        assertEquals("robin", config.getUser());
        assertEquals("secret", config.getPassword());
        assertTrue(config.isTls());
        assertEquals(20, config.getPoolMaxTotal());
        assertEquals(300, config.getTimeoutMillis());
        assertEquals("robin-queue", config.getSentinelMaster());
        assertEquals(List.of("s1:26379", "s2:26379"), config.getSentinelNodes());
    }

    @Test
    void settingsOutOfBoundsAreRefused() {
        for (Map<String, Object> map : List.<Map<String, Object>>of(Map.of("poolMaxTotal", 0), Map.of("poolMaxTotal", -1),
                Map.of("poolMaxTotal", 1001), Map.of("timeoutMillis", 49), Map.of("timeoutMillis", 30001),
                Map.of("port", 0), Map.of("port", 65536))) {
            assertThrows(IllegalArgumentException.class, () -> new RedisConfig(map).validate(), map.toString());
        }
        assertDoesNotThrow(() -> new RedisConfig(Map.of("poolMaxTotal", 1000, "timeoutMillis", 50)).validate());
    }

    @Test
    void settingsOfTheWrongTypeAreRefused() {
        for (Map<String, Object> map : List.<Map<String, Object>>of(Map.of("host", 6379), Map.of("password", 123),
                Map.of("user", true), Map.of("tls", "yes"), Map.of("sentinel", "mymaster"),
                Map.of("sentinel", Map.of("master", 1)), Map.of("sentinel", Map.of("nodes", "sentinel:26379")),
                Map.of("sentinel", Map.of("user", 1)), Map.of("sentinel", Map.of("password", 1)))) {
            assertThrows(IllegalArgumentException.class, () -> new RedisConfig(map).validate(), map.toString());
        }
    }

    @Test
    void aSettingLeftWithoutAValueTakesItsDefault() {
        Map<String, Object> sentinel = new HashMap<>();
        sentinel.put("master", null);
        sentinel.put("password", null);
        Map<String, Object> map = new HashMap<>(Map.of("sentinel", sentinel));
        map.put("host", null);
        map.put("password", null);
        RedisConfig config = new RedisConfig(map);

        assertDoesNotThrow(config::validate);
        assertEquals("localhost", config.getHost());
        assertEquals("", config.getPassword());
        assertEquals("", config.getSentinelMaster());
        assertEquals("", config.getSentinelPassword());
    }
}
