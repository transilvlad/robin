package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A row whose payload cannot be read, as when it is corrupt, is still listed, can be deleted, and
 * is left out of adoption, instead of failing every listing it falls in. Claims set it aside
 * instead of failing on it.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueUnreadableIntegrationTest {

    @Test
    void postgresListsAndAdoptsAroundAnUnreadableRow() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertUnreadableRowIsHandled(jdbcUrl, "PostgreSQL", "BIGSERIAL PRIMARY KEY", "BYTEA");
    }

    @Test
    void mariaDbListsAndAdoptsAroundAnUnreadableRow() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertUnreadableRowIsHandled(jdbcUrl, "MariaDB", "BIGINT AUTO_INCREMENT PRIMARY KEY", "LONGBLOB");
    }

    @Test
    void postgresClaimSetsAsideAnUnreadableRow() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertClaimSetsAsideUnreadableRow(jdbcUrl, "PostgreSQL", "BIGSERIAL PRIMARY KEY", "BYTEA");
    }

    @Test
    void mariaDbClaimSetsAsideAnUnreadableRow() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertClaimSetsAsideUnreadableRow(jdbcUrl, "MariaDB", "BIGINT AUTO_INCREMENT PRIMARY KEY", "LONGBLOB");
    }

    private static void assertClaimSetsAsideUnreadableRow(String jdbcUrl, String type, String id, String blob)
            throws Exception {
        String table = createTable(jdbcUrl, id, blob);
        NodeQueue node = new NodeQueue(jdbcUrl, table, type, "node-a");
        node.initialize();
        try {
            node.enqueue(QueueItem.restore("corrupt", 100, new RelaySession(new Session().setUID("corrupt"))));
            node.enqueue(QueueItem.restore("readable", 101, new RelaySession(new Session().setUID("readable"))));
            corrupt(jdbcUrl, table);
            long now = Instant.now().getEpochSecond();

            List<QueueItem<RelaySession>> claimed = node.claimReady(10, now, "worker", now + 60);

            assertEquals(List.of("readable"), claimed.stream().map(QueueItem::getUid).toList(),
                    "The rows due with it are still claimed");
            QueueItem<RelaySession> setAside = node.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                    .filter(item -> item.getUid().equals("corrupt")).findFirst().orElseThrow();
            assertTrue(setAside.isUnreadable());
            assertEquals(QueueItemState.READY, setAside.getState(), "Its claim is handed back");
            assertNull(setAside.getClaimOwner());
            assertEquals(now + QueueDatabase.UNREADABLE_RETRY_SECONDS, setAside.getNextAttemptAtEpochSeconds(),
                    "Set aside, so it is not claimed again at once");
            assertTrue(setAside.getLastError().contains("cannot be read"), setAside.getLastError());
            assertEquals(List.of(), node.claimReady(10, now, "worker", now + 60));
        } finally {
            node.close();
            dropTable(jdbcUrl, table);
        }
    }

    private static String createTable(String jdbcUrl, String id, String blob) throws Exception {
        String table = "queue_unreadable_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table + " (id " + id + ", queue_uid VARCHAR(191) NOT NULL UNIQUE,"
                    + " state VARCHAR(16) NOT NULL, next_attempt_at BIGINT NOT NULL, claimed_until BIGINT NOT NULL DEFAULT 0,"
                    + " claim_owner VARCHAR(255), owner_node VARCHAR(255), created_epoch BIGINT NOT NULL,"
                    + " updated_epoch BIGINT NOT NULL, retry_count INTEGER NOT NULL DEFAULT 0, protocol VARCHAR(64),"
                    + " session_uid VARCHAR(255), last_error TEXT, data " + blob + " NOT NULL)");
        }
        return table;
    }

    private static void corrupt(String jdbcUrl, String table) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.prepareStatement("UPDATE " + table + " SET data = ? WHERE queue_uid = ?")) {
            statement.setBytes(1, new byte[]{9});
            statement.setString(2, "corrupt");
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static void dropTable(String jdbcUrl, String table) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + table);
        }
    }

    private static void assertUnreadableRowIsHandled(String jdbcUrl, String type, String id, String blob)
            throws Exception {
        String table = createTable(jdbcUrl, id, blob);
        NodeQueue nodeA = new NodeQueue(jdbcUrl, table, type, "node-a");
        NodeQueue nodeB = new NodeQueue(jdbcUrl, table, type, "node-b");
        nodeA.initialize();
        nodeB.initialize();
        try {
            nodeA.enqueue(QueueItem.restore("corrupt", 100, new RelaySession(new Session().setUID("corrupt"))));
            nodeA.enqueue(QueueItem.restore("readable", 101, new RelaySession(new Session().setUID("readable"))));
            corrupt(jdbcUrl, table);

            assertThrows(QueuePayloadException.class, () -> nodeB.getByUID("corrupt"));
            List<QueueItem<RelaySession>> listed = nodeB.list(0, 10, QueueListFilter.activeOnly()).items();
            assertEquals(List.of("corrupt", "readable"), listed.stream().map(QueueItem::getUid).toList(),
                    "One unreadable row does not fail the listing");
            assertTrue(listed.getFirst().isUnreadable());
            assertEquals("node-a", listed.getFirst().getOwnerNode());

            QueueAdoption.Result result = QueueAdoption.adopt(new PersistentQueue<>(nodeB), "node-a", false, 200);
            assertEquals(List.of("corrupt"), result.unreadable());
            assertEquals(List.of("readable"), result.adopted(), "The other rows are still taken");

            assertTrue(nodeB.deleteByUID("corrupt"), "It can be deleted all the same");
            assertEquals(List.of("readable"), nodeB.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                    .map(QueueItem::getUid).toList());
        } finally {
            nodeA.close();
            nodeB.close();
            dropTable(jdbcUrl, table);
        }
    }

    private static class NodeQueue extends SQLQueueDatabase<RelaySession> {
        private final String type;

        NodeQueue(String jdbcUrl, String table, String type, String nodeId) {
            super(new DBConfig(jdbcUrl, "robin", "robin", table, 2, nodeId));
            this.type = type;
        }

        @Override
        protected String getDatabaseType() {
            return type;
        }

        @Override
        protected String getCreateTableSQL() {
            // The test creates the table itself.
            return "SELECT 1";
        }
    }
}
