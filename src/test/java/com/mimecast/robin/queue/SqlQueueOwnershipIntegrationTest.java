package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Nodes sharing one SQL queue table claim only the rows they created, whose message files are
 * on their own disk, plus rows created before node ownership.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueOwnershipIntegrationTest {

    @Test
    void postgresNodesClaimOnlyTheirOwnRows() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertNodesClaimOnlyTheirOwnRows(jdbcUrl, "PostgreSQL", "BIGSERIAL PRIMARY KEY", "BYTEA");
    }

    @Test
    void mariaDbNodesClaimOnlyTheirOwnRows() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertNodesClaimOnlyTheirOwnRows(jdbcUrl, "MariaDB", "BIGINT AUTO_INCREMENT PRIMARY KEY", "LONGBLOB");
    }

    private static void assertNodesClaimOnlyTheirOwnRows(String jdbcUrl, String type, String id, String blob)
            throws Exception {
        String table = "queue_owner_test_" + UUID.randomUUID().toString().replace("-", "");
        // A table created before node ownership, holding one queued row.
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table + " (id " + id + ", queue_uid VARCHAR(191) NOT NULL UNIQUE,"
                    + " state VARCHAR(16) NOT NULL, next_attempt_at BIGINT NOT NULL, claimed_until BIGINT NOT NULL DEFAULT 0,"
                    + " claim_owner VARCHAR(255), created_epoch BIGINT NOT NULL, updated_epoch BIGINT NOT NULL,"
                    + " retry_count INTEGER NOT NULL DEFAULT 0, protocol VARCHAR(64), session_uid VARCHAR(255),"
                    + " last_error TEXT, data " + blob + " NOT NULL)");
        }
        Function<String, OwnedQueue> open = nodeId -> {
            OwnedQueue queue = new OwnedQueue(jdbcUrl, table, type, nodeId);
            queue.initialize();
            return queue;
        };

        List<OwnedQueue> queues = new ArrayList<>();
        try {
            OwnedQueue legacy = open.apply(null);
            queues.add(legacy);
            legacy.enqueue(QueueItem.restore("legacy", 100, "legacy payload").readyAt(1));
            OwnedQueue nodeA = open.apply("node-a");
            queues.add(nodeA);
            OwnedQueue nodeB = open.apply(" node-b ");
            queues.add(nodeB);
            nodeA.enqueue(QueueItem.restore("a", 101, "a payload").readyAt(1));
            nodeB.enqueue(QueueItem.restore("b", 102, "b payload").readyAt(1));

            assertEquals("node-b", owner(jdbcUrl, table, "b"), "The node ID is trimmed");
            assertNull(owner(jdbcUrl, table, "legacy"));

            assertEquals(List.of("legacy", "b"), uids(nodeB.claimReady(10, 5, "worker-b", 10)),
                    "A node claims its own rows and rows created before node ownership");
            assertTrue(legacy.claimReady(10, 5, "worker", 10).isEmpty(),
                    "A node without an ID claims only rows without an owner");
            assertEquals(List.of("a"), uids(nodeA.claimReady(10, 5, "worker-a", 10)));

            assertEquals(2, nodeA.releaseExpiredClaims(20),
                    "A node releases its own expired claims and those on rows without an owner");
            assertEquals(QueueItemState.CLAIMED, nodeA.getByUID("b").getState(), "Another node's claim is kept");
            assertEquals(QueueItemState.READY, nodeA.getByUID("a").getState());
            assertEquals(QueueItemState.READY, nodeA.getByUID("legacy").getState());
            assertEquals(1, nodeB.releaseExpiredClaims(20));

            List<QueueItem<String>> again = nodeA.claimReady(10, 30, "worker-a", 40);
            assertEquals(List.of("legacy", "a"), uids(again));
            QueueItem<String> claimed = again.getLast();
            nodeA.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.acknowledge(claimed).withDerivedItems(List.of("notification"))), List.of()));
            assertEquals(1, count(jdbcUrl, table, "owner_node = 'node-a'"),
                    "Items a node derives are owned by that node");
        } finally {
            queues.forEach(OwnedQueue::close);
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static List<String> uids(List<QueueItem<String>> items) {
        return items.stream().map(QueueItem::getUid).toList();
    }

    private static String owner(String jdbcUrl, String table, String uid) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.prepareStatement("SELECT owner_node FROM " + table + " WHERE queue_uid = ?")) {
            statement.setString(1, uid);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getString(1);
            }
        }
    }

    private static int count(String jdbcUrl, String table, String condition) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT COUNT(*) FROM " + table + " WHERE " + condition)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static class OwnedQueue extends SQLQueueDatabase<String> {
        private final String type;

        OwnedQueue(String jdbcUrl, String table, String type, String nodeId) {
            super(new DBConfig(jdbcUrl, "robin", "robin", table, 1, nodeId));
            this.type = type;
        }

        @Override
        protected String getDatabaseType() { return type; }

        @Override
        protected String getCreateTableSQL() {
            // The test creates the legacy table itself; this only has to be harmless.
            return "SELECT 1";
        }
    }
}
