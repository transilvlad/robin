package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Nodes sharing a MariaDB or PostgreSQL queue table report one queue ID, kept in its info table.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueIdIntegrationTest {

    @Test
    void postgresNodesSharingATableReportOneQueueId() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertNodesReportOneQueueId(jdbcUrl, table -> new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin",
                "robin", table, 1)));
    }

    @Test
    void mariaDbNodesSharingATableReportOneQueueId() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertNodesReportOneQueueId(jdbcUrl, table -> new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin",
                "robin", table, 1)));
    }

    @Test
    void postgresQueueWhoseInfoTableCannotBeReadReportsNoQueueId() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertUnreadableQueueIdIsNull(jdbcUrl, table -> new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin",
                "robin", table, 1)));
    }

    @Test
    void mariaDbQueueWhoseInfoTableCannotBeReadReportsNoQueueId() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertUnreadableQueueIdIsNull(jdbcUrl, table -> new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin",
                "robin", table, 1)));
    }

    /**
     * Nodes starting together on a new table store one ID between them, a node on another table
     * reports another, and a deleted ID is replaced by one every node then reads.
     */
    private static void assertNodesReportOneQueueId(String jdbcUrl, Function<String, SQLQueueDatabase<String>> open)
            throws Exception {
        for (int round = 0; round < 5; round++) {
            String table = "queue_id_test_" + UUID.randomUUID().toString().replace("-", "");
            String otherTable = table + "_other";
            List<SQLQueueDatabase<String>> queues = new ArrayList<>();
            for (int node = 0; node < 6; node++) {
                queues.add(open.apply(table));
            }
            SQLQueueDatabase<String> other = open.apply(otherTable);
            try {
                Set<String> ids = together(queues, queue -> () -> {
                    queue.initialize();
                    return queue.getQueueId();
                });
                assertEquals(1, ids.size(), "Nodes sharing a table report one queue ID: " + ids);
                String id = ids.iterator().next();
                assertNotNull(id);

                other.initialize();
                assertNotEquals(id, other.getQueueId(), "Another table is another queue");

                try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                     var statement = connection.createStatement()) {
                    statement.execute("DELETE FROM " + table + "_info");
                }
                Set<String> renewed = together(queues, queue -> queue::getQueueId);
                assertEquals(1, renewed.size(), "Every node follows the new queue ID: " + renewed);
                assertNotEquals(id, renewed.iterator().next());
            } finally {
                queues.forEach(SQLQueueDatabase::close);
                other.close();
                drop(jdbcUrl, table, otherTable);
            }
        }
    }

    /**
     * A queue whose info table cannot be used reports no ID, and keeps queuing mail.
     */
    private static void assertUnreadableQueueIdIsNull(String jdbcUrl, Function<String, SQLQueueDatabase<String>> open)
            throws Exception {
        String table = "queue_id_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table + "_info (unrelated INT)");
        }
        SQLQueueDatabase<String> queue = open.apply(table);
        try {
            queue.initialize();
            assertNull(queue.getQueueId());
            assertNull(queue.getQueueId(), "Asking again fails the same way");

            queue.enqueue(QueueItem.ready("queued"));
            assertEquals(1, queue.size());
        } finally {
            queue.close();
            drop(jdbcUrl, table);
        }
    }

    private static Set<String> together(List<SQLQueueDatabase<String>> queues,
                                        Function<SQLQueueDatabase<String>, Callable<String>> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(queues.size())) {
            List<Future<String>> results = new ArrayList<>();
            for (SQLQueueDatabase<String> queue : queues) {
                Callable<String> call = task.apply(queue);
                results.add(executor.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            Set<String> ids = new HashSet<>();
            for (Future<String> result : results) {
                ids.add(result.get(60, TimeUnit.SECONDS));
            }
            return ids;
        }
    }

    private static void drop(String jdbcUrl, String... tables) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            for (String table : tables) {
                statement.execute("DROP TABLE IF EXISTS " + table + "_info");
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }
}
