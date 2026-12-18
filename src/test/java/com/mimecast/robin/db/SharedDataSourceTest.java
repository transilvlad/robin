package com.mimecast.robin.db;

import com.mimecast.robin.main.Config;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.ServerSocket;
import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated // Replaces the authSql configuration and the shared pools.
class SharedDataSourceTest {

    @Test
    void theSharedPoolStartsWhileItsDatabaseIsDownAndEachCallerWaitsOnItsOwn() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Map<String, Object> server = Config.getServer().getMap();
        Object dovecot = server.get("dovecot");
        server.put("dovecot", Map.of("authSql", Map.of(
                "jdbcUrl", "jdbc:postgresql://127.0.0.1:" + closedPort + "/robin", "connectionTimeoutMillis", 500)));
        SharedDataSource.close();
        try {
            // Created without connecting, and kept, so the next caller does not try to create it again.
            HikariDataSource pool = SharedDataSource.getDataSource();
            assertSame(pool, SharedDataSource.getDataSource());
            // Its settings are read to create it only, so a caller never fails on them once it is made.
            server.put("dovecot", Map.of("authSql", Map.of("connectionTimeoutMillis", 0)));
            assertSame(pool, SharedDataSource.getDataSource());

            long started = System.nanoTime();
            assertThrows(SQLException.class, () -> pool.getConnection().close());
            assertTrue(System.nanoTime() - started < 5_000_000_000L, "Bounded by the connection timeout");
        } finally {
            SharedDataSource.close();
            if (dovecot == null) {
                server.remove("dovecot");
            } else {
                server.put("dovecot", dovecot);
            }
        }
    }

    private static HikariConfig config(String jdbcUrl, long connectionTimeoutMillis, int socketTimeoutSeconds) {
        return SharedDataSource.poolConfig("test", jdbcUrl, "robin", "", 8, connectionTimeoutMillis, 1,
                socketTimeoutSeconds);
    }

    @Test
    void socketTimeoutFollowsTheDriverUnit() {
        assertEquals("60", config("jdbc:postgresql://db:5432/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("60000", config("jdbc:mariadb://db:3306/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("60000", config("jdbc:mysql://db:3306/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
    }

    @Test
    void noSocketTimeoutWhenOffOrForAnUnknownDriver() {
        assertFalse(config("jdbc:postgresql://db:5432/robin", 5000, 0)
                .getDataSourceProperties().containsKey("socketTimeout"));
        assertFalse(config("jdbc:sqlite:robin.db", 5000, 60)
                .getDataSourceProperties().containsKey("socketTimeout"));
    }

    @Test
    void poolsKeepOneIdleConnectionAndGrowToTheirSize() {
        var config = SharedDataSource.poolConfig("Pool", "jdbc:postgresql://db:5432/robin", "robin", "robin",
                12, 5000, 1, 60);
        assertEquals(12, config.getMaximumPoolSize());
        assertEquals(1, config.getMinimumIdle());
    }

    @Test
    void connectionWaitFollowsTheSettingWithAFloor() {
        assertEquals(5000, config("jdbc:postgresql://db:5432/robin", 5000, 60).getConnectionTimeout());
        assertEquals(250, config("jdbc:postgresql://db:5432/robin", 0, 60).getConnectionTimeout(),
                "Hikari refuses less than 250 ms");
    }
}
