package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Queue statistics, which read the whole table, are cached through deliveries' changes, so each
 * poll of them does not read it again while deliveries run.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueStatsIntegrationTest {

    @Test
    void postgresCachesStatsThroughDeliveries() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = table();
        assertStatsAreCachedThroughDeliveries(jdbcUrl, table, new QueuePgSQL<>(config(jdbcUrl, table)));
    }

    @Test
    void mariaDbCachesStatsThroughDeliveries() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        assertStatsAreCachedThroughDeliveries(jdbcUrl, table, new QueueMariaDB<>(config(jdbcUrl, table)));
    }

    private static void assertStatsAreCachedThroughDeliveries(String jdbcUrl, String table,
                                                              SQLQueueDatabase<String> queue) throws Exception {
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("a", 100, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("b", 101, "payload").readyAt(1));
            assertEquals(2, queue.stats().readyCount());

            List<QueueItem<String>> claimed = queue.claimReady(1, 5, "worker", 60);
            queue.applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.acknowledge(claimed.getFirst())),
                    List.of("c payload")));
            queue.enqueue(QueueItem.restore("d", 102, "payload").readyAt(1));
            assertEquals(2, queue.stats().readyCount(), "Deliveries leave the cached stats to expire");

            assertTrue(queue.deleteUnlessClaimed("b", 5));
            assertEquals(2, queue.stats().readyCount(), "An administrator's delete reads them again");
        } finally {
            queue.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static String table() {
        return "queue_stats_test_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static SQLQueueDatabase.DBConfig config(String jdbcUrl, String table) {
        return new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, null);
    }
}
