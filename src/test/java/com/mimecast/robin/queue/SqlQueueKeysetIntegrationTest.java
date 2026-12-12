package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Listings page by key: each page starts after the last item listed, whatever left the listing.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueKeysetIntegrationTest {

    @Test
    void postgresPagesByKey() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertPagesByKey(jdbcUrl, "PostgreSQL");
    }

    @Test
    void mariaDbPagesByKey() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertPagesByKey(jdbcUrl, "MariaDB");
    }

    private static void assertPagesByKey(String jdbcUrl, String type) throws Exception {
        String table = "queue_keyset_test_" + UUID.randomUUID().toString().replace("-", "");
        createTable(jdbcUrl, table, type);
        TestQueue queue = new TestQueue(jdbcUrl, table, type, null);
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("a", 100, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("c", 101, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("b", 101, "payload").readyAt(1));
            queue.enqueue(QueueItem.restore("d", 102, "payload").readyAt(1));
            QueueListFilter filter = QueueListFilter.activeOnly().setStates(EnumSet.allOf(QueueItemState.class));

            List<QueueItem<String>> first = queue.list(0, 2, filter).items();
            assertEquals(List.of("a", "b"), uids(first));
            queue.deleteByUID("a");

            assertEquals(List.of("c", "d"), uids(queue.list(0, 2, filter.setAfter(first.getLast())).items()),
                    "The next page follows the last item listed, ties broken by UID");
        } finally {
            queue.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static List<String> uids(List<QueueItem<String>> items) {
        return items.stream().map(QueueItem::getUid).toList();
    }

    /**
     * Creates the queue table as the backend would, so the queue only has to open it.
     */
    private static void createTable(String jdbcUrl, String table, String type) throws Exception {
        boolean mariaDb = "MariaDB".equals(type);
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table + " (id " + (mariaDb ? "BIGINT AUTO_INCREMENT PRIMARY KEY" : "BIGSERIAL PRIMARY KEY")
                    + ", queue_uid VARCHAR(191) NOT NULL UNIQUE, state VARCHAR(16) NOT NULL, next_attempt_at BIGINT NOT NULL,"
                    + " claimed_until BIGINT NOT NULL DEFAULT 0, claim_owner VARCHAR(255), owner_node VARCHAR(255),"
                    + " created_epoch BIGINT NOT NULL, updated_epoch BIGINT NOT NULL, retry_count INTEGER NOT NULL DEFAULT 0,"
                    + " protocol VARCHAR(64), session_uid VARCHAR(255), last_error TEXT, data "
                    + (mariaDb ? "LONGBLOB" : "BYTEA") + " NOT NULL)");
        }
    }

    private static class TestQueue extends SQLQueueDatabase<String> {
        private final String type;

        TestQueue(String jdbcUrl, String table, String type, String nodeId) {
            super(new DBConfig(jdbcUrl, "robin", "robin", table, 1, nodeId));
            this.type = type;
        }

        @Override
        protected String getDatabaseType() { return type; }

        @Override
        protected String getCreateTableSQL() {
            // The test creates the table itself; this only has to be harmless.
            return "SELECT 1";
        }
    }
}
