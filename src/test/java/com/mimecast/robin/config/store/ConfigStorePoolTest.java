package com.mimecast.robin.config.store;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A configuration store that does not answer fails the synchronization in bounded time, so startup falls back
 * to the last synchronized configuration instead of waiting for it.
 */
class ConfigStorePoolTest {

    @Test
    void theStoreIsWaitedForInBoundedTime() {
        HikariConfig config = ConfigStoreSyncManager.poolConfig(new ConfigStoreConfig(true, "robin1",
                "jdbc:postgresql://db:5432/robin", "robin", "", "robin_config_store", 4, true));

        assertEquals(5000, config.getConnectionTimeout());
        assertEquals("30", config.getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals(4, config.getMaximumPoolSize());
    }
}
