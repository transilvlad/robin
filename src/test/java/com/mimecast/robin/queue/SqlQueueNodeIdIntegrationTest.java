package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node without a node ID can tell that other nodes own rows of its table.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueNodeIdIntegrationTest {

    @Test
    void postgresFindsRowsOtherNodesOwn() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertRowsOtherNodesOwnAreFound(jdbcUrl, "PostgreSQL");
    }

    @Test
    void mariaDbFindsRowsOtherNodesOwn() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertRowsOtherNodesOwnAreFound(jdbcUrl, "MariaDB");
    }

    private static void assertRowsOtherNodesOwnAreFound(String jdbcUrl, String type) throws Exception {
        String table = "queue_node_test_" + UUID.randomUUID().toString().replace("-", "");
        createTable(jdbcUrl, table, type);
        TestQueue unnamed = new TestQueue(jdbcUrl, table, type, null);
        TestQueue named = new TestQueue(jdbcUrl, table, type, "node-a");
        unnamed.initialize();
        named.initialize();
        try {
            unnamed.enqueue(QueueItem.restore("unowned", 100, "payload").readyAt(1));
            assertFalse(unnamed.hasNodeOwnedRows(), "Rows no node owns");
            assertNull(QueueFactory.missingNodeId(unnamed));

            named.enqueue(QueueItem.restore("owned", 101, "payload").readyAt(1));
            assertTrue(unnamed.hasNodeOwnedRows());
            assertNotNull(QueueFactory.missingNodeId(unnamed));
            assertNull(QueueFactory.missingNodeId(named), "A node with an ID owns its rows");
        } finally {
            unnamed.close();
            named.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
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
