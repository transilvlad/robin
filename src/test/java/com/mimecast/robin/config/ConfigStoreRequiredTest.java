package com.mimecast.robin.config;

import com.mimecast.robin.config.store.ConfigStoreSyncManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ConfigStoreRequiredTest {
    @TempDir
    Path dir;

    @Test
    void requiredStoreFailsRatherThanUsingStaleConfiguration() throws Exception {
        Files.writeString(dir.resolve("config.json5"),
                "{enabled: true, required: true, tableName: 'invalid-table'}");
        ConfigStoreSyncManager.setConfigDir(dir.toString());
        try {
            assertThrows(IllegalStateException.class, ConfigStoreSyncManager::syncIfEnabled);
            assertNotNull(ConfigStoreSyncManager.getStatus().toMap().get("lastError"));
        } finally {
            ConfigStoreSyncManager.setConfigDir(null);
            ConfigStoreSyncManager.syncIfEnabled();
        }
    }

    @Test
    void requiredStoreStartsFromItsLastRecordedSynchronization() throws Exception {
        Files.writeString(dir.resolve("config.json5"),
                "{enabled: true, required: true, serverId: 'robin2', tableName: 'invalid-table'}");
        Files.writeString(dir.resolve(".robin-config-sync.json"), "{\"jdbcUrl\": \"jdbc:postgresql://localhost:5432/robin\", "
                + "\"tableName\": \"invalid-table\", \"serverId\": \"robin2\", \"syncedAtEpochMillis\": 1700000000000}");
        ConfigStoreSyncManager.setConfigDir(dir.toString());
        try {
            assertDoesNotThrow(ConfigStoreSyncManager::syncIfEnabled);
            assertNotNull(ConfigStoreSyncManager.getStatus().toMap().get("lastError"));
            assertEquals(1700000000000L, ConfigStoreSyncManager.getStatus().toMap().get("lastSuccessEpochMillis"));
        } finally {
            ConfigStoreSyncManager.setConfigDir(null);
            ConfigStoreSyncManager.syncIfEnabled();
        }
    }

    @Test
    void requiredStoreFailsWhenItsFilesWereSynchronizedFromAnotherStore() throws Exception {
        Files.writeString(dir.resolve("config.json5"),
                "{enabled: true, required: true, serverId: 'robin2', tableName: 'invalid-table'}");
        ConfigStoreSyncManager.setConfigDir(dir.toString());
        try {
            for (String record : new String[]{
                    "{\"jdbcUrl\": \"jdbc:postgresql://localhost:5432/robin\", \"tableName\": \"invalid-table\", "
                            + "\"serverId\": \"robin1\", \"syncedAtEpochMillis\": 1700000000000}",
                    "{\"jdbcUrl\": \"jdbc:postgresql://other:5432/robin\", \"tableName\": \"invalid-table\", "
                            + "\"serverId\": \"robin2\", \"syncedAtEpochMillis\": 1700000000000}",
                    "{\"jdbcUrl\": \"jdbc:postgresql://localhost:5432/robin\", \"tableName\": \"other_table\", "
                            + "\"serverId\": \"robin2\", \"syncedAtEpochMillis\": 1700000000000}",
                    "not json"}) {
                Files.writeString(dir.resolve(".robin-config-sync.json"), record);
                assertThrows(IllegalStateException.class, ConfigStoreSyncManager::syncIfEnabled, record);
                assertEquals(0L, ConfigStoreSyncManager.getStatus().toMap().get("lastSuccessEpochMillis"));
            }
        } finally {
            ConfigStoreSyncManager.setConfigDir(null);
            ConfigStoreSyncManager.syncIfEnabled();
        }
    }

    @Test
    void optionalStorePreservesFailOpenBehavior() throws Exception {
        Files.writeString(dir.resolve("config.json5"), "{enabled: true, tableName: 'invalid-table'}");
        ConfigStoreSyncManager.setConfigDir(dir.toString());
        try {
            assertDoesNotThrow(ConfigStoreSyncManager::syncIfEnabled);
        } finally {
            ConfigStoreSyncManager.setConfigDir(null);
            ConfigStoreSyncManager.syncIfEnabled();
        }
    }
}
