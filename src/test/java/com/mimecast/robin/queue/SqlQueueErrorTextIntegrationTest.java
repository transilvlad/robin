package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A remote reply carrying a NUL character, characters its column's character set does not hold, or
 * longer than a TEXT column holds, does not fail the commit of its outcome.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueErrorTextIntegrationTest {

    @Test
    void postgresStoresAnyReply() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = table();
        assertAnyReplyIsStored(jdbcUrl, table, new QueuePgSQL<>(config(jdbcUrl, table)));
    }

    @Test
    void mariaDbStoresAnyReply() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        assertAnyReplyIsStored(jdbcUrl, table, new QueueMariaDB<>(config(jdbcUrl, table)));
    }

    @Test
    void mariaDbCreatesUnicodeTables() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        SQLQueueDatabase<String> queue = new QueueMariaDB<>(config(jdbcUrl, table));
        queue.initialize();
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            try (var result = statement.executeQuery("SELECT CHARACTER_SET_NAME FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + table + "' AND COLUMN_NAME = 'last_error'")) {
                assertTrue(result.next());
                assertEquals("utf8mb4", result.getString(1), "Whatever the database's default");
            }
        } finally {
            queue.close();
            drop(jdbcUrl, table);
        }
    }

    @Test
    void anExistingLatin1MariaDbTableStoresAnyReply() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            // As created before Robin declared utf8mb4, in a database whose default is latin1.
            statement.execute(new QueueMariaDB<>(config(jdbcUrl, table)).getCreateTableSQL()
                    .replace("DEFAULT CHARSET=utf8mb4", "DEFAULT CHARSET=latin1"));
        }
        SQLQueueDatabase<String> queue = new QueueMariaDB<>(config(jdbcUrl, table));
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("accented", 100, "payload").readyAt(1));
            QueueItem<String> claimed = queue.claimReady(1, 5, "worker", 60).getFirst();

            assertEquals(Set.of(), queue.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.reschedule(claimed, 100, "451 Bo\u00eete pleine \u2713 \uD83D\uDE00")), List.of())));
            assertEquals("451 Bo?te pleine ? ?", queue.getByUID("accented").getLastError());
        } finally {
            queue.close();
            drop(jdbcUrl, table);
        }
    }

    private static void drop(String jdbcUrl, String table) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + table);
        }
    }

    private static void assertAnyReplyIsStored(String jdbcUrl, String table, SQLQueueDatabase<String> queue)
            throws Exception {
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("nul", 100, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("long", 101, "payload").readyAt(1));
            List<QueueItem<String>> claimed = queue.claimReady(2, 5, "worker", 60);
            assertEquals(2, claimed.size());

            Set<String> stale = queue.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.reschedule(claimed.get(0), 100, "451 Try\0 later"),
                    QueueMutation.dead(claimed.get(1), "550 " + "x".repeat(70_000))), List.of()));

            assertEquals(Set.of(), stale);
            assertEquals("451 Try later", queue.getByUID("nul").getLastError());
            assertEquals(QueueItemState.DEAD, queue.getByUID("long").getState());
            assertEquals(16_000, queue.getByUID("long").getLastError().length());
        } finally {
            queue.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static String table() {
        return "queue_error_test_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static SQLQueueDatabase.DBConfig config(String jdbcUrl, String table) {
        return new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 2, null);
    }
}
