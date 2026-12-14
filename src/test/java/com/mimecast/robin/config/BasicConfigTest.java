package com.mimecast.robin.config;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BasicConfigTest {

    @Test
    void numbers() {
        Map<String, Object> map = new HashMap<>();
        map.put("integer", 7);
        map.put("double", 7D);
        map.put("short", (short) 7);
        map.put("long", 7L);
        map.put("string", "7");

        BasicConfig config = new BasicConfig(map);
        assertEquals(7, config.getLongProperty("integer"));
        assertEquals(7, config.getLongProperty("double"));
        assertEquals(7, config.getLongProperty("short"));
        assertEquals(7, config.getLongProperty("long"));
        assertEquals(7, config.getLongProperty("string"));
    }

    @Test
    void longsOfNestedObjects() {
        BasicConfig config = new BasicConfig(Map.of("pool", Map.of("size", 4, "limits", Map.of("wait", 9))));
        assertEquals(4, config.getLongProperty("pool.size", 1L));
        assertEquals(9, config.getLongProperty("pool.limits.wait", 1L));
        assertEquals(1, config.getLongProperty("pool.missing", 1L));
        assertEquals(1, config.getLongProperty("missing.size", 1L));
    }

    @Test
    void boundedLongs() {
        BasicConfig config = new BasicConfig(Map.of("pool", Map.of("size", 4)));
        assertEquals(4, config.getLongProperty("pool.size", 8, 1, 4));
        assertEquals(8, config.getLongProperty("pool.missing", 8, 1, 16), "The default when unset");
        var error = assertThrows(IllegalArgumentException.class, () -> config.getLongProperty("pool.size", 8, 5, 16));
        assertEquals("pool.size must be between 5 and 16", error.getMessage());
        assertThrows(IllegalArgumentException.class, () -> config.getLongProperty("pool.size", 8, 1, 3));
    }
}
