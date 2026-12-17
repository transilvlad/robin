package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Rows of other nodes that have waited past their due time while their node holds no live claim,
 * as a renamed or retired node leaves them, are counted by owner.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueIdleOwnerIntegrationTest {
    private static final long NOW = 100_000;

    @Test
    void postgresCountsRowsNoNodeClaims() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertRowsNoNodeClaimsAreCounted(jdbcUrl, config -> new QueuePgSQL<>(config));
    }

    @Test
    void mariaDbCountsRowsNoNodeClaims() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertRowsNoNodeClaimsAreCounted(jdbcUrl, config -> new QueueMariaDB<>(config));
    }

    private static void assertRowsNoNodeClaimsAreCounted(String jdbcUrl,
            Function<SQLQueueDatabase.DBConfig, SQLQueueDatabase<String>> backend) throws Exception {
        String table = "queue_idle_owner_test_" + UUID.randomUUID().toString().replace("-", "");
        List<SQLQueueDatabase<String>> queues = new ArrayList<>();
        Function<String, SQLQueueDatabase<String>> open = nodeId -> {
            SQLQueueDatabase<String> queue = backend.apply(
                    new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, nodeId));
            queue.initialize();
            queues.add(queue);
            return queue;
        };
        try {
            SQLQueueDatabase<String> self = open.apply("node-b");
            // Left by a node whose ID changed: one row due long ago, one whose claim expired long ago.
            open.apply("old-a").enqueue(QueueItem.restore("old-due", 1, "x").readyAt(NOW - 3600));
            queues.getLast().enqueue(QueueItem.restore("old-claimed", 2, "x").readyAt(NOW - 3600));
            // A live node still claims its rows, though one of them waits.
            open.apply("node-c").enqueue(QueueItem.restore("live-due", 3, "x").readyAt(NOW - 3600));
            queues.getLast().enqueue(QueueItem.restore("live-claimed", 4, "x").readyAt(NOW - 3600));
            // Due only a minute ago, so its node may yet claim it.
            open.apply("node-d").enqueue(QueueItem.restore("recent", 5, "x").readyAt(NOW - 60));
            self.enqueue(QueueItem.restore("own", 6, "x").readyAt(NOW - 3600));
            open.apply(null).enqueue(QueueItem.restore("unowned", 7, "x").readyAt(NOW - 3600));
            claim(jdbcUrl, table, "old-claimed", NOW - 3600);
            claim(jdbcUrl, table, "live-claimed", NOW + 300);

            assertEquals(Map.of("old-a", 2L), self.waitingRowsOfIdleOwners(NOW, NOW - 900),
                    "Only the rows of a node holding no live claim, waiting longer than allowed");
            assertEquals(Map.of("node-b", 1L, "old-a", 2L), queues.getLast().waitingRowsOfIdleOwners(NOW, NOW - 900),
                    "A node without a node ID counts every node's rows");
        } finally {
            queues.forEach(SQLQueueDatabase::close);
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static void claim(String jdbcUrl, String table, String uid, long claimedUntil) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.prepareStatement("UPDATE " + table
                     + " SET state = 'CLAIMED', claim_owner = 'worker', claimed_until = ? WHERE queue_uid = ?")) {
            statement.setLong(1, claimedUntil);
            statement.setString(2, uid);
            assertEquals(1, statement.executeUpdate());
        }
    }
}
