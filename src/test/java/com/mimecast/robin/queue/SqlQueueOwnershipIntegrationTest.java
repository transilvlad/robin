package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.session.Session;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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

    @Test
    void postgresClaimsReadNoDueRowsOfOtherNodes() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        // Plans the claim for any node, as PostgreSQL does once a connection has run it a few times.
        String generic = jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "options=-c%20plan_cache_mode%3Dforce_generic_plan";
        String table = "queue_due_test_" + UUID.randomUUID().toString().replace("-", "");
        QueuePgSQL<String> queue = new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(generic, "robin", "robin", table, 1, "node-a"));
        try {
            assertClaimsReadNoDueRowsOfOtherNodes(jdbcUrl, table, queue, () -> {
                queue.close(); // Its connection reports the rows it read as it closes.
                return postgresRowsRead(jdbcUrl, table);
            });
        } finally {
            queue.close();
        }
    }

    /**
     * Gets the rows PostgreSQL read from a table once a write to it is reported.
     */
    private static long postgresRowsRead(String jdbcUrl, String table) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.prepareStatement("SELECT seq_tup_read + COALESCE(idx_tup_fetch, 0)"
                     + " FROM pg_stat_user_tables WHERE relname = ? AND n_tup_upd > 0")) {
            statement.setString(1, table);
            connection.setAutoCommit(false); // Each transaction reads the statistics anew.
            long until = System.currentTimeMillis() + 10_000;
            while (true) {
                try (var result = statement.executeQuery()) {
                    if (result.next()) {
                        return result.getLong(1);
                    }
                } finally {
                    connection.commit();
                }
                assertTrue(System.currentTimeMillis() < until, "The rows read were not reported");
                Thread.sleep(100);
            }
        }
    }

    @Test
    void mariaDbClaimsReadNoDueRowsOfOtherNodes() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = "queue_due_test_" + UUID.randomUUID().toString().replace("-", "");
        AtomicLong rowsRead = new AtomicLong();
        QueueMariaDB<String> queue = new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, "node-a")) {
            @Override
            protected QueueItem<String> readItem(ResultSet rs) throws SQLException {
                // Read on the claim's own connection, which has run nothing else.
                try (var statement = rs.getStatement().getConnection().createStatement();
                     var result = statement.executeQuery("SHOW SESSION STATUS LIKE 'Handler_read_next'")) {
                    result.next();
                    rowsRead.accumulateAndGet(result.getLong(2), Math::max);
                }
                return super.readItem(rs);
            }
        };
        try {
            assertClaimsReadNoDueRowsOfOtherNodes(jdbcUrl, table, queue, rowsRead::get);
        } finally {
            queue.close();
        }
    }

    @Test
    void postgresAdoptionReadsEachRowOnce() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = "queue_adopt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        QueuePgSQL<RelaySession> queue = new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, "node-a"));
        try {
            assertAdoptionReadsEachRowOnce(jdbcUrl, table, queue, () -> {
                queue.close(); // Its connection reports the rows it read as it closes.
                return postgresRowsRead(jdbcUrl, table);
            });
        } finally {
            queue.close();
        }
    }

    @Test
    void mariaDbAdoptionReadsEachRowOnce() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = "queue_adopt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AtomicLong rowsRead = new AtomicLong();
        QueueMariaDB<RelaySession> queue = new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, "node-a")) {
            @Override
            protected QueueItem<RelaySession> readItem(ResultSet rs) throws SQLException {
                // Read on the queue's one connection: rows read in index order and in table order.
                try (var statement = rs.getStatement().getConnection().createStatement();
                     var result = statement.executeQuery("SHOW SESSION STATUS"
                             + " WHERE Variable_name IN ('Handler_read_next', 'Handler_read_rnd_next')")) {
                    long read = 0;
                    while (result.next()) {
                        read += result.getLong(2);
                    }
                    rowsRead.accumulateAndGet(read, Math::max);
                }
                return super.readItem(rs);
            }
        };
        try {
            assertAdoptionReadsEachRowOnce(jdbcUrl, table, queue, rowsRead::get);
        } finally {
            queue.close();
        }
    }

    /**
     * Adopts, a few rows a page, the rows of a node that is gone, spread among those of a busy node.
     *
     * @param rowsRead Gets the rows the adoption read.
     */
    private static void assertAdoptionReadsEachRowOnce(String jdbcUrl, String table, SQLQueueDatabase<RelaySession> queue,
                                                      Callable<Long> rowsRead) throws Exception {
        int rows = 20_000;
        int every = 10;
        try {
            queue.initialize();
            byte[] payload = QueuePayloadCodec.serialize(new RelaySession(new Session()));
            try (var connection = connect(queue);
                 var statement = connection.prepareStatement("INSERT INTO " + table + " (queue_uid, state, next_attempt_at,"
                         + " owner_node, created_epoch, updated_epoch, data) VALUES (?, 'READY', ?, ?, ?, 0, ?)")) {
                connection.setAutoCommit(false);
                for (int row = 0; row < rows; row++) {
                    boolean gone = row % every == 0;
                    statement.setString(1, (gone ? "gone-" : "busy-") + row);
                    statement.setLong(2, row + 1);
                    statement.setString(3, gone ? "node-gone" : "node-busy");
                    statement.setLong(4, row + 1);
                    statement.setBytes(5, payload);
                    statement.addBatch();
                }
                statement.executeBatch();
                connection.commit();
            }
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                // As the database does once a table fills.
                statement.execute((jdbcUrl.startsWith("jdbc:mariadb:") ? "ANALYZE TABLE " : "ANALYZE ") + table);
            }

            QueueAdoption.Result result = QueueAdoption.adopt(new PersistentQueue<>(queue), "node-gone", false, rows, 20);

            assertEquals(rows / every, result.adopted().size());
            long read = rowsRead.call();
            assertTrue(read < 3L * rows, "Read " + read + " rows, each page from the last row listed and none counted");
        } finally {
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    /**
     * Claims as a node whose one due row comes after many due rows of a node that is gone.
     *
     * @param rowsRead Gets the rows the claim read.
     */
    private static void assertClaimsReadNoDueRowsOfOtherNodes(String jdbcUrl, String table, SQLQueueDatabase<String> queue,
                                                             Callable<Long> rowsRead) throws Exception {
        int otherRows = 20_000;
        try {
            queue.initialize();
            try (var connection = connect(queue);
                 var statement = connection.prepareStatement("INSERT INTO " + table + " (queue_uid, state, next_attempt_at,"
                         + " owner_node, created_epoch, updated_epoch, data) VALUES (?, 'READY', ?, ?, ?, 0, ?)")) {
                connection.setAutoCommit(false);
                for (int row = 0; row <= otherRows; row++) {
                    boolean own = row == otherRows;
                    statement.setString(1, own ? "own" : "gone-" + row);
                    statement.setLong(2, row + 1);
                    statement.setString(3, own ? "node-a" : "node-gone");
                    statement.setLong(4, row + 1);
                    statement.setBytes(5, QueuePayloadCodec.serialize("payload"));
                    statement.addBatch();
                }
                statement.executeBatch();
                connection.commit();
            }

            assertEquals(List.of("own"), uids(queue.claimReady(10, otherRows + 10, "worker-a", otherRows + 100)));
            long read = rowsRead.call();
            assertTrue(read < 1000, "Read " + read + " rows, not the due rows of the node that is gone");
        } finally {
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    /**
     * Connects with the queue's driver settings, so a batch inserts as the queue's own do.
     */
    private static Connection connect(SQLQueueDatabase<?> queue) throws SQLException {
        HikariConfig config = queue.poolConfig();
        Properties properties = new Properties();
        properties.putAll(config.getDataSourceProperties());
        properties.setProperty("user", config.getUsername());
        properties.setProperty("password", config.getPassword());
        return DriverManager.getConnection(config.getJdbcUrl(), properties);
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
            // Nodes starting together on the old table all try to add the owner column.
            openTogether(open, queues, null, "node-a", " node-b ");
            OwnedQueue legacy = queues.get(0);
            OwnedQueue nodeA = queues.get(1);
            OwnedQueue nodeB = queues.get(2);
            legacy.enqueue(QueueItem.restore("legacy", 100, "legacy payload").readyAt(1));
            nodeA.enqueue(QueueItem.restore("a", 101, "a payload").readyAt(1));
            nodeB.enqueue(QueueItem.restore("b", 102, "b payload").readyAt(1));

            assertEquals("node-b", owner(jdbcUrl, table, "b"), "The node ID is trimmed");
            assertNull(owner(jdbcUrl, table, "legacy"));

            assertEquals("node-b", nodeB.getNodeId());
            assertNull(legacy.getNodeId());
            assertEquals(type, nodeB.getBackendName());
            assertEquals("node-a", nodeB.getByUID("a").getOwnerNode(), "Any node reports a row's owner");
            assertNull(nodeB.getByUID("legacy").getOwnerNode());
            List<String> asked = new ArrayList<>(List.of("a", "b", "legacy"));
            for (int i = 0; i < 1200; i++) {
                asked.add(UUID.randomUUID().toString());
            }
            assertEquals(List.of("legacy"), uids(nodeB.list(0, 10,
                    QueueListFilter.activeOnly().setSearch("EGAC")).items()), "Part of a queue UID, in any case");
            assertEquals(List.of(), uids(nodeB.list(0, 10, QueueListFilter.activeOnly().setSearch("%")).items()),
                    "A wildcard is matched literally");
            assertEquals(List.of(), uids(nodeB.list(0, 10, QueueListFilter.activeOnly().setSearch("l_gacy")).items()),
                    "A single-character wildcard is matched literally");
            assertEquals(Set.of("a", "b", "legacy"), nodeA.existingUIDs(asked),
                    "Rows of every node and rows no node owns exist, looked up in batches");
            assertEquals(List.of("a"), uids(nodeB.list(0, 10,
                    QueueListFilter.activeOnly().setOwnerNode("node-a")).items()), "Rows can be listed by owner");
            assertEquals(List.of("legacy"), uids(nodeB.list(0, 10,
                    QueueListFilter.activeOnly().setUnowned(true)).items()), "Rows no node owns can be listed");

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
            assertEquals(Set.of(new QueueOwnerCount(null, QueueItemState.CLAIMED, 1),
                            new QueueOwnerCount("node-a", QueueItemState.READY, 1),
                            new QueueOwnerCount("node-b", QueueItemState.READY, 1)),
                    Set.copyOf(legacy.countByOwner()), "Any node counts every node's rows");

            // Retiring a node: another node takes rows it owned, once their files are there.
            OwnedQueue nodeC = open.apply("node-c");
            queues.add(nodeC);
            assertThrows(UnsupportedOperationException.class, () -> legacy.adopt("b", "node-b", 50),
                    "A node without an ID cannot own rows");
            assertFalse(nodeC.adopt("b", "node-a", 50), "Only the named node's rows are taken");
            assertEquals(List.of("b"), uids(nodeB.claimReady(10, 50, "worker-b", 100)));
            assertFalse(nodeC.adopt("b", "node-b", 60), "A row under a live claim is left to its node");
            assertTrue(nodeC.adopt("b", "node-b", 100), "An expired claim is released and the row taken");
            QueueItem<String> adopted = nodeC.getByUID("b");
            assertEquals("node-c", adopted.getOwnerNode());
            assertEquals(QueueItemState.READY, adopted.getState());
            assertNull(adopted.getClaimOwner());
            assertEquals(0, adopted.getClaimedUntilEpochSeconds());
            assertEquals(100, adopted.getNextAttemptAtEpochSeconds());

            String notification = nodeC.list(0, 10, QueueListFilter.activeOnly().setOwnerNode("node-a"))
                    .items().getFirst().getUid();
            assertTrue(nodeC.adopt(notification, "node-a", 60));
            assertEquals(QueueItemState.READY, nodeC.getByUID(notification).getState(), "A ready row stays ready");

            // Rows created before node ownership go to the node that holds their files.
            assertFalse(nodeC.adopt("legacy", null, 35), "A row with no owner under a live claim is left alone");
            assertTrue(nodeC.adopt("legacy", null, 41));
            assertEquals("node-c", owner(jdbcUrl, table, "legacy"));
            assertFalse(nodeC.adopt("b", null, 200), "Only rows with no owner are taken");

            long now = System.currentTimeMillis() / 1000 + 1;
            assertEquals(List.of("legacy", "b", notification), uids(nodeC.claimReady(10, now, "worker-c", now + 60)),
                    "The node delivers the rows it took");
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

    /**
     * Opens one queue per node ID at the same moment, adding each that opened to {@code queues}.
     */
    private static void openTogether(Function<String, OwnedQueue> open, List<OwnedQueue> queues, String... nodeIds)
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(nodeIds.length);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<OwnedQueue>> opening = new ArrayList<>();
            for (String nodeId : nodeIds) {
                opening.add(executor.submit(() -> {
                    start.await();
                    return open.apply(nodeId);
                }));
            }
            start.countDown();
            ExecutionException failure = null;
            for (Future<OwnedQueue> queue : opening) {
                try {
                    queues.add(queue.get(60, TimeUnit.SECONDS));
                } catch (ExecutionException e) {
                    failure = e;
                }
            }
            if (failure != null) {
                throw failure;
            }
        } finally {
            executor.shutdownNow();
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
