package com.mimecast.robin.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DovecotConfigTest {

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
}
