package com.mimecast.robin.queue;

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

    private static QueuePgSQL<String> queue(String jdbcUrl, String table) {
        return new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1));
    }
}
