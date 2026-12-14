package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
@Tag("suite")
class SqlQueueOutageIntegrationTest {

    @Test
    void enqueueWithoutAConnectionReportsTheQueueUnavailable() {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = "queue_outage_test_" + UUID.randomUUID().toString().replace("-", "");
        QueuePgSQL<String> queue = queue(jdbcUrl, table);
        queue.initialize();
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            queue.close();

            assertThrows(QueueUnavailableException.class, () -> queue.enqueue(QueueItem.ready("payload")));
            statement.execute("DROP TABLE IF EXISTS " + table);
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void enqueueThatTimesOutMayStillBeApplied() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = "queue_outage_test_" + UUID.randomUUID().toString().replace("-", "");
        QueuePgSQL<String> queue = queue(jdbcUrl, table);
        queue.initialize();
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            // Hold the table, so the insert reaches the database and waits past the socket timeout.
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
            QueueItem<String> item = QueueItem.ready("payload");

            RuntimeException failure = assertThrows(RuntimeException.class, () -> queue.enqueue(item));
            assertFalse(failure instanceof QueueUnavailableException, "the insert reached the database");

            connection.commit();
            QueueItem<String> applied = null;
            for (int i = 0; i < 50 && applied == null; i++) {
                try {
                    applied = queue.getByUID(item.getUid());
                } catch (RuntimeException e) {
                    // The pool may still be replacing the connection the timeout closed.
                }
                if (applied == null) {
                    Thread.sleep(100);
                }
            }
            assertNotNull(applied, "the database applied the insert the queue reported as failed");

            connection.setAutoCommit(true);
            statement.execute("DROP TABLE IF EXISTS " + table);
        } finally {
            queue.close();
        }
    }

    @Test
    void mariaDbEnqueueThatTimesOutMayStillBeApplied() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = "queue_outage_test_" + UUID.randomUUID().toString().replace("-", "");
        QueueMariaDB<String> queue = new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1,
                null, 250, 1));
        queue.initialize();
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            // Hold the table, so the insert reaches the database and waits past the socket timeout.
            statement.execute("LOCK TABLES " + table + " WRITE");
            QueueItem<String> item = QueueItem.ready("payload");

            long started = System.currentTimeMillis();
            RuntimeException failure = assertThrows(RuntimeException.class, () -> queue.enqueue(item));
            long waited = System.currentTimeMillis() - started;
            assertFalse(failure instanceof QueueUnavailableException, "the insert reached the database");
            assertTrue(waited >= 900 && waited < 10_000, "the socket timeout is one second: waited " + waited + " ms");

            statement.execute("UNLOCK TABLES");
            QueueItem<String> applied = null;
            for (int i = 0; i < 50 && applied == null; i++) {
                try {
                    applied = queue.getByUID(item.getUid());
                } catch (RuntimeException e) {
                    // The pool may still be replacing the connection the timeout closed.
                }
                if (applied == null) {
                    Thread.sleep(100);
                }
            }
            assertNotNull(applied, "the database applied the insert the queue reported as failed");

            statement.execute("DROP TABLE IF EXISTS " + table);
        } finally {
            queue.close();
        }
    }

    private static QueuePgSQL<String> queue(String jdbcUrl, String table) {
        return new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, null, 250, 1));
    }
}
