package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An administrator delete leaves an item a worker is delivering.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueDeleteIntegrationTest {

    @Test
    void postgresLeavesItemsBeingDelivered() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = table();
        assertItemsBeingDeliveredAreLeft(jdbcUrl, table, new QueuePgSQL<>(config(jdbcUrl, table)));
    }

    @Test
    void mariaDbLeavesItemsBeingDelivered() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        assertItemsBeingDeliveredAreLeft(jdbcUrl, table, new QueueMariaDB<>(config(jdbcUrl, table)));
    }

    private static void assertItemsBeingDeliveredAreLeft(String jdbcUrl, String table, SQLQueueDatabase<String> queue)
            throws Exception {
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("delivering", 100, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("expired", 101, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("dead", 102, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("ready", 103, "payload").readyAt(50));
            assertEquals(List.of("delivering"), queue.claimReady(1, 5, "worker", 60).stream()
                    .map(QueueItem::getUid).toList());
            assertEquals(List.of("expired"), queue.claimReady(1, 5, "worker", 10).stream()
                    .map(QueueItem::getUid).toList());
            assertTrue(queue.markDead("dead", "550 Rejected"));

            assertFalse(queue.deleteUnlessClaimed("delivering", 20), "A worker is delivering it");
            assertNotNull(queue.getByUID("delivering"));
            assertTrue(queue.deleteUnlessClaimed("expired", 20), "Its claim expired");
            assertTrue(queue.deleteUnlessClaimed("dead", 20));
            assertTrue(queue.deleteUnlessClaimed("ready", 20));
            assertFalse(queue.deleteUnlessClaimed("missing", 20));
            assertNull(queue.getByUID("expired"));
            assertEquals(1, queue.stats().totalCount());
        } finally {
            queue.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static String table() {
        return "queue_delete_test_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static SQLQueueDatabase.DBConfig config(String jdbcUrl, String table) {
        return new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, null);
    }
}
