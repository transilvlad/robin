package com.mimecast.robin.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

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

    @Test
    void aValueOfAnotherTypeIsRefusedNamingItsProperty() {
        BasicConfig config = new BasicConfig(Map.of("nodeId", 3.0, "enabled", "true", "entries", "10.0.0.1",
                "pool", 4.0, "size", true, "wait", "soon", "factor", "2"));

        assertEquals("nodeId must be text: 3.0", refused(() -> config.getStringProperty("nodeId", "")));
        assertEquals("nodeId must be text: 3.0", refused(() -> config.getStringProperty("nodeId")));
        assertEquals("enabled must be true or false: true", refused(() -> config.getBooleanProperty("enabled", false)));
        assertEquals("entries must be a list: 10.0.0.1", refused(() -> config.getListProperty("entries")));
        assertEquals("pool must be an object: 4.0", refused(() -> config.getMapProperty("pool")));
        assertEquals("pool must be an object: 4.0", refused(() -> config.getLongProperty("pool.size", 1L)));
        assertEquals("size must be a number: true", refused(() -> config.getLongProperty("size", 1L)));
        assertEquals("wait must be a number: soon", refused(() -> config.getLongProperty("wait", 1L)));
        assertEquals("factor must be a number: 2", refused(() -> config.getDoubleProperty("factor", 1.0)));
    }

    private static String refused(Executable read) {
        return assertThrows(IllegalArgumentException.class, read).getMessage();
    }
}
