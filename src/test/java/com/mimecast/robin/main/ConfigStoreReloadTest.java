package com.mimecast.robin.main;

import com.google.gson.JsonParser;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.store.ConfigStoreSyncManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Reload of a configuration that comes from the configuration store.
 */
@Isolated
class ConfigStoreReloadTest {
    @TempDir
    Path directory;

    private final StoreDriver store = new StoreDriver();

    @BeforeEach
    void setUp() throws Exception {
        DriverManager.registerDriver(store);
        write("properties.json5", "{propertiesAutoReload:{enabled:false},serverAutoReload:{enabled:false}}");
        write("server.json5", "{hostname:'before.test'}");
        ConfigStoreSyncManager.setConfigDir(directory.toString());
        Config.initProperties(directory.resolve("properties.json5").toString());
        Config.initServer(directory.resolve("server.json5").toString());
        write("config.json5", "{enabled:true,serverId:'robin2',jdbcUrl:'" + StoreDriver.URL + "',username:'robin',password:'test-only'}");
    }

    @AfterEach
    void restore() throws Exception {
        DriverManager.deregisterDriver(store);
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void aRefusedConfigurationIsNotLeftForTheNextStart() throws Exception {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        assertEquals(true, Config.triggerReload().get("applied"));
        assertEquals("stored.test", Config.getServer().getHostname());
        Map<String, String> good = files();

        store.put("default", "server.json5", "{hostname:'refused.test'}");
        store.put("default", "queue.json5", "{nodeId:3}");
        assertThrows(IllegalStateException.class, Config::triggerReload);

        assertEquals("stored.test", Config.getServer().getHostname());
        // The new file is gone too, and the record says the files are those of the synchronization before.
        assertEquals(good, files());
        assertTrue(sync().get("lastError").toString().contains("restored"), sync().toString());
        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()));

        store.put("default", "queue.json5", "{nodeId:'mta-3'}");
        assertEquals(true, Config.triggerReload().get("applied"));
        assertEquals("refused.test", Config.getServer().getHostname());
        assertNull(sync().get("lastError"));
    }

    @Test
    void aRefusedConfigurationDoesNotKeepRobinFromStarting() throws Exception {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        ConfigLoader.load(directory.toString());
        assertEquals("stored.test", Config.getServer().getHostname());
        assertNull(sync().get("lastError"));
        Map<String, String> good = files();

        // Refused as an external file, and as the server file itself.
        for (Map<String, String> refused : List.of(Map.of("queue.json5", "{nodeId:3}"),
                Map.of("server.json5", "{hostname:'refused.test',ipv6PrefixLength:999}"))) {
            refused.forEach((file, payload) -> store.put("default", file, payload));

            ConfigLoader.load(directory.toString());

            assertEquals("stored.test", Config.getServer().getHostname());
            assertEquals(good, files());
            assertTrue(sync().get("lastError").toString().contains("restored"), sync().toString());
            assertTrue((long) sync().get("lastSuccessEpochMillis") > 0);
            refused.keySet().forEach(file -> store.remove("default", file));
        }

        store.put("default", "server.json5", "{hostname:'corrected.test'}");
        ConfigLoader.load(directory.toString());
        assertEquals("corrected.test", Config.getServer().getHostname());
        assertNull(sync().get("lastError"));
    }

    @Test
    void aFirstStartWithARefusedConfigurationFails() throws Exception {
        store.put("default", "server.json5", "{hostname:'refused.test'}");
        store.put("default", "queue.json5", "{nodeId:3}");
        Map<String, String> local = files();

        for (int start = 1; start <= 2; start++) {
            assertThrows(IllegalArgumentException.class, () -> ConfigLoader.load(directory.toString()));

            assertEquals(local, files());
            assertNotNull(sync().get("lastError"));
            assertEquals(0L, sync().get("lastSuccessEpochMillis"));
        }
    }

    @Test
    void aConfigurationNeverCheckedBecauseRobinEndedIsUndoneByTheNextStart() throws Exception {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        ConfigLoader.load(directory.toString());
        Map<String, String> good = files();
        store.put("default", "server.json5", "{hostname:'unchecked.test'}");
        store.put("default", "queue.json5", "{nodeId:3}");
        assertThrows(StackOverflowError.class, () -> ConfigStoreSyncManager.syncAndStart(() -> {
            throw new StackOverflowError("Stands in for the end of the process");
        }));
        assertTrue(files().get("server.json5").contains("unchecked.test"));

        store.down = true;
        ConfigLoader.load(directory.toString());

        assertEquals("stored.test", Config.getServer().getHostname());
        assertEquals(good, files());
        assertNotNull(sync().get("lastError"));
        assertTrue((long) sync().get("lastSuccessEpochMillis") > 0);
    }

    @Test
    void filesThatCouldNotBePutBackAreStillKeptForTheNextStart() throws Exception {
        store.put("default", "server.json5", "{hostname:'half.test'}");
        store.put("default", "unused.json5", "{written:'never'}");
        // Can be neither replaced nor deleted, so the synchronization fails and so does its undoing.
        Path blocked = Files.createDirectories(directory.resolve("unused.json5").resolve("blocked"));

        ConfigLoader.load(directory.toString());

        assertEquals("half.test", Config.getServer().getHostname(), "The store is optional, so the files are used as they are");
        assertTrue(ConfigStoreSyncManager.isPending());
        assertTrue(sync().get("lastError").toString().contains("could be restored"), sync().toString());

        Files.delete(blocked);
        Files.delete(blocked.getParent());
        store.down = true;
        ConfigLoader.load(directory.toString());

        assertEquals("before.test", Config.getServer().getHostname());
        assertFalse(ConfigStoreSyncManager.isPending());
    }

    @Test
    void aFileAddedLaterIsAddedToTheStoreAndAStoredOneIsNotReplaced() throws Exception {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        write("scanners.json5", "{enabled:false,stages:[]}");

        Map<?, ?> sync = (Map<?, ?>) Config.triggerReload().get("sync");

        assertEquals("{\"enabled\":false,\"stages\":[]}", store.rows.get("default").get("scanners.json5"));
        assertEquals("{\"hostname\":\"stored.test\"}", store.rows.get("default").get("server.json5"));
        assertEquals("stored.test", Config.getServer().getHostname());
        assertTrue(((List<?>) sync.get("skippedFiles")).contains("scanners.json5 (no change)"), sync.toString());
        assertFalse(store.rows.get("default").containsKey("config.json5"));
    }

    @Test
    void aFileRobinCannotWriteStaysOutOfTheStore() throws Exception {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        write("scanners.json5", "{enabled:false}");
        File mounted = directory.resolve("scanners.json5").toFile();
        assertTrue(mounted.setWritable(false));
        // An administrator, as in a container, can write it all the same.
        assumeFalse(Files.isWritable(mounted.toPath()));
        try {
            Map<?, ?> sync = (Map<?, ?>) Config.triggerReload().get("sync");

            assertFalse(store.rows.get("default").containsKey("scanners.json5"));
            assertTrue(((List<?>) sync.get("skippedFiles")).contains("scanners.json5 (read-only)"), sync.toString());
        } finally {
            mounted.setWritable(true);
        }
    }

    @Test
    void theReloadNamesTheOverridesItIgnored() {
        store.put("default", "server.json5", "{hostname:'stored.test'}");
        store.put("default", "queue.json5", "{workerThreads:8,retry:{totalRetries:168}}");
        store.put("robin2", "queue.json5", "{nodeId:'mta-2',workerThreads:4,retry:{maxAgeSeconds:60}}");
        store.put("robin2", "relay.json5", "{enabled:true}");

        Map<?, ?> sync = (Map<?, ?>) Config.triggerReload().get("sync");

        assertEquals(Map.of("queue.json5", List.of("nodeId", "retry.maxAgeSeconds")), sync.get("ignoredOverrides"));
        assertTrue(((List<?>) sync.get("skippedFiles")).contains("relay.json5 (override has no base)"), sync.toString());
        assertTrue(((List<?>) sync.get("appliedFiles")).contains("queue.json5"), sync.toString());
    }

    private static Map<?, ?> sync() {
        return ConfigStoreSyncManager.getStatus().toMap();
    }

    private void write(String name, String content) throws Exception {
        Files.writeString(directory.resolve(name), content);
    }

    private Map<String, String> files() throws Exception {
        Map<String, String> content = new HashMap<>();
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) {
                content.put(file.getFileName().toString(), Files.readString(file));
            }
        }
        return content;
    }

    /**
     * Answers the queries of the store from rows held in memory.
     */
    private static final class StoreDriver implements Driver {
        private static final String URL = "jdbc:robin-config-store-test:";

        private final Map<String, Map<String, String>> rows = new HashMap<>();

        private boolean down;

        private void remove(String serverId, String fileName) {
            rows.get(serverId).remove(fileName);
        }

        private void put(String serverId, String fileName, String payload) {
            rows.computeIfAbsent(serverId, id -> new LinkedHashMap<>()).put(fileName, JsonParser.parseString(payload).toString());
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            if (down) {
                throw new SQLException("The store is down");
            }
            return proxy(Connection.class, (method, args) -> switch (method) {
                case "isValid", "getAutoCommit" -> true;
                case "createStatement" -> proxy(Statement.class, (m, a) -> null);
                case "getMetaData" -> proxy(DatabaseMetaData.class, (m, a) -> null);
                case "prepareStatement" -> statement((String) args[0]);
                default -> null;
            });
        }

        private PreparedStatement statement(String sql) {
            Map<Integer, Object> bound = new HashMap<>();
            return proxy(PreparedStatement.class, (method, args) -> {
                if (method.equals("setString")) {
                    bound.put((Integer) args[0], args[1]);
                } else if (method.equals("executeQuery")) {
                    // The schema queries find what they look for.
                    return sql.contains("server_id = ?") ? result(rows.getOrDefault((String) bound.get(1), Map.of()))
                            : result(Map.of("server_id", ""));
                } else if (method.equals("executeUpdate") && sql.startsWith("INSERT")) {
                    return rows.computeIfAbsent((String) bound.get(1), id -> new LinkedHashMap<>())
                            .putIfAbsent((String) bound.get(2), (String) bound.get(3)) == null ? 1 : 0;
                }
                return null;
            });
        }

        private static ResultSet result(Map<String, String> files) {
            List<Map.Entry<String, String>> entries = new ArrayList<>(files.entrySet());
            int[] row = {-1};
            return proxy(ResultSet.class, (method, args) -> switch (method) {
                case "next" -> ++row[0] < entries.size();
                case "getString" -> "payload_json".equals(args[0]) ? entries.get(row[0]).getValue() : entries.get(row[0]).getKey();
                default -> null;
            });
        }

        @SuppressWarnings("unchecked")
        private static <T> T proxy(Class<T> type, Handler handler) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (instance, method, args) -> {
                Object value = handler.handle(method.getName(), args);
                Class<?> returned = method.getReturnType();
                return value != null || !returned.isPrimitive() || returned == void.class ? value
                        : returned == boolean.class ? (Object) false : returned == long.class ? (Object) 0L : (Object) 0;
            });
        }

        private interface Handler {
            Object handle(String method, Object[] args);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url.startsWith(URL);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }
}
