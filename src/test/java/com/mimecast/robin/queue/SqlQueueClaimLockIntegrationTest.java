package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A MariaDB node claiming its due rows leaves the rows it skips unlocked, so another node can
 * claim its own rows and new rows can be queued at the same time.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueClaimLockIntegrationTest {

    @Test
    void mariaDbClaimsLockOnlyTheRowsTaken() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        Assumptions.assumeFalse(logsStatements(jdbcUrl), "A MariaDB logging statements refuses claims at READ COMMITTED");
        String table = "queue_lock_test_" + UUID.randomUUID().toString().replace("-", "");
        List<String> whileClaiming = new ArrayList<>();
        try (Connection other = DriverManager.getConnection(jdbcUrl, "robin", "robin")) {
            QueueMariaDB<String> nodeA = new QueueMariaDB<>(config(jdbcUrl, table, "node-a", 2));
            // One pooled connection, so the lookup after the claim uses the claim's connection.
            QueueMariaDB<String> nodeB = new QueueMariaDB<>(config(jdbcUrl, table, "node-b", 1)) {
                @Override
                protected QueueItem<String> readItem(ResultSet rs) throws SQLException {
                    whileClaiming.add("isolation " + rs.getStatement().getConnection().getTransactionIsolation());
                    if (rs.getStatement().getConnection().getAutoCommit()) {
                        return super.readItem(rs);
                    }
                    // Inside the claim's transaction, while its locks are held.
                    whileClaiming.add(tryLock(other, table));
                    return super.readItem(rs);
                }
            };
            nodeA.initialize();
            nodeB.initialize();
            try {
                nodeA.enqueue(QueueItem.restore("a", 100, "a payload").readyAt(1));
                nodeB.enqueue(QueueItem.restore("b", 101, "b payload").readyAt(1));

                List<QueueItem<String>> claimed = nodeB.claimReady(10, 5, "worker-b", 60);

                assertEquals(List.of("b"), claimed.stream().map(QueueItem::getUid).toList());
                assertEquals(List.of("isolation " + Connection.TRANSACTION_READ_COMMITTED, "locked a, queued c"),
                        whileClaiming, "Node A's row is not locked by node B's claim, nor is a new row held back");
                whileClaiming.clear();
                nodeB.getByUID("b");
                assertEquals(List.of("isolation " + defaultIsolation(jdbcUrl)), whileClaiming,
                        "The pooled connection is back to its own isolation level");
                assertEquals(List.of("a"), nodeA.claimReady(10, 5, "worker-a", 60).stream()
                        .map(QueueItem::getUid).toList());
            } finally {
                nodeA.close();
                nodeB.close();
                try (var statement = other.createStatement()) {
                    statement.execute("DROP TABLE IF EXISTS " + table);
                }
            }
        }
    }

    @Test
    void mariaDbQueuesAndClaimsWhileItLogsStatements() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        Assumptions.assumeTrue(logsStatements(jdbcUrl), "Needs a MariaDB with log_bin on and binlog_format=STATEMENT");
        String table = "queue_binlog_test_" + UUID.randomUUID().toString().replace("-", "");
        QueueMariaDB<String> queue = new QueueMariaDB<>(config(jdbcUrl, table, "node-a", 2));
        queue.initialize();
        try {
            queue.enqueue(QueueItem.restore("a", 100, "a payload").readyAt(1));
            queue.enqueue(QueueItem.restore("b", 101, "b payload").readyAt(1));
            queue.applyMutations(QueueMutationBatch.<String>builder().addNewItems(List.of("c payload", "d payload")).build());
            assertEquals(4, queue.stats().totalCount(), "A batch of new rows is inserted row by row");

            assertEquals(List.of("a"), queue.claimReady(1, 5, "worker", 60).stream().map(QueueItem::getUid).toList(),
                    "Refused at READ COMMITTED, the claim runs at the connection's own level");
            assertEquals(List.of("b"), queue.claimReady(1, 5, "worker", 60).stream().map(QueueItem::getUid).toList());
        } finally {
            queue.close();
            try (Connection connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static boolean logsStatements(String jdbcUrl) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT @@log_bin, @@binlog_format")) {
            return result.next() && result.getBoolean(1) && "STATEMENT".equalsIgnoreCase(result.getString(2));
        }
    }

    /**
     * Locks node A's row from another connection without waiting, as node A claiming it would,
     * and queues a row next to the one being claimed.
     */
    private static String tryLock(Connection other, String table) {
        try {
            other.setAutoCommit(false);
            try (var statement = other.createStatement()) {
                statement.execute("SET SESSION innodb_lock_wait_timeout = 1");
                String locked;
                try (var result = statement.executeQuery("SELECT queue_uid FROM " + table
                        + " WHERE queue_uid = 'a' FOR UPDATE NOWAIT")) {
                    locked = result.next() ? "locked " + result.getString(1) : "missing";
                }
                statement.execute("INSERT INTO " + table + " (queue_uid, state, next_attempt_at, owner_node,"
                        + " created_epoch, updated_epoch, data) VALUES ('c', 'READY', 2, 'node-b', 102, 0, 'c')");
                return locked + ", queued c";
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        } catch (SQLException e) {
            return "blocked: " + e.getMessage();
        }
    }

    private static int defaultIsolation(String jdbcUrl) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "robin", "robin")) {
            return connection.getTransactionIsolation();
        }
    }

    private static SQLQueueDatabase.DBConfig config(String jdbcUrl, String table, String nodeId, int poolSize) {
        return new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, poolSize, nodeId);
    }
}
