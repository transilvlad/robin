package com.mimecast.robin.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DovecotConfigTest {

    @Test
    void sqlLookupTimeoutsOutOfBoundsFailValidation() {
        new DovecotConfig(Map.of()).validate();
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("connectionTimeoutMillis", 0))).validate());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("connectionTimeoutMillis", 60001))).validate());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("socketTimeoutSeconds", -1))).validate());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("socketTimeoutSeconds", 601))).validate());
    }

    @Test
    void sqlLookupsFailFastByDefault() {
        DovecotConfig config = new DovecotConfig(Map.of("authSql", Map.of("enabled", true)));

        assertEquals(5000L, config.getAuthSqlConnectionTimeoutMillis());
        assertEquals(60L, config.getAuthSqlSocketTimeoutSeconds());
    }

    @Test
    void sqlLookupTimeoutsFollowTheConfiguration() {
        DovecotConfig config = new DovecotConfig(Map.of("authSql",
                Map.of("connectionTimeoutMillis", 2000, "socketTimeoutSeconds", 0)));

        assertEquals(2000L, config.getAuthSqlConnectionTimeoutMillis());
        assertEquals(0L, config.getAuthSqlSocketTimeoutSeconds());
    }

    @Test
    void sqlLookupPoolSizeFollowsTheConfigurationWithinItsBounds() {
        assertEquals(8, new DovecotConfig(Map.of("authSql", Map.of())).getAuthSqlMaxPoolSize());
        assertEquals(24, new DovecotConfig(Map.of("authSql", Map.of("maxPoolSize", 24))).getAuthSqlMaxPoolSize());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("maxPoolSize", 0))).getAuthSqlMaxPoolSize());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("maxPoolSize", 65))).getAuthSqlMaxPoolSize());
        assertThrows(IllegalArgumentException.class,
                () -> new DovecotConfig(Map.of("authSql", Map.of("maxPoolSize", 0))).validate());
    }
}
