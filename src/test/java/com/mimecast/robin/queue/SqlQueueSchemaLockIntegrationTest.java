package com.mimecast.robin.queue;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A node starting while other nodes use the queue table waits only so long for the locks its
 * schema changes take, and on PostgreSQL builds missing indexes without holding back writes. It logs
 * the build of each missing index, which holds up its start.
 * <p>Run alone: a PostgreSQL index build also waits for other tests' open transactions.
 */
@Tag("integration")
@Tag("suite")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class SqlQueueSchemaLockIntegrationTest {

    @Test
    void postgresGivesUpAddingTheOwnerColumnWhileTheTableIsInUse() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertAddingTheOwnerColumnGivesUp(jdbcUrl, "BIGSERIAL PRIMARY KEY", "BYTEA",
                config -> new QueuePgSQL<>(config));
    }

    @Test
    void mariaDbGivesUpAddingTheOwnerColumnWhileTheTableIsInUse() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertAddingTheOwnerColumnGivesUp(jdbcUrl, "BIGINT AUTO_INCREMENT PRIMARY KEY", "LONGBLOB",
                config -> new QueueMariaDB<>(config));
    }

    @Test
    void postgresBuildsMissingIndexesWithoutHoldingBackWrites() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        // Short enough for PostgreSQL to keep its index names whole.
        String table = "queue_lock_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String index = table + "_owner_due_idx";
        List<String> lockTimeouts = new ArrayList<>();
        Function<Integer, QueuePgSQL<String>> open = poolSize -> new QueuePgSQL<>(
                new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, poolSize, "node-a")) {
            @Override
            protected QueueItem<String> readItem(ResultSet rs) throws SQLException {
                try (var statement = rs.getStatement().getConnection().createStatement();
                     var result = statement.executeQuery("SHOW lock_timeout")) {
                    result.next();
                    lockTimeouts.add(result.getString(1));
                }
                return super.readItem(rs);
            }
        };
        QueuePgSQL<String> first = open.apply(1);
        first.initialize();
        first.close();
        ExecutorService starting = Executors.newSingleThreadExecutor();
        try (Connection other = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             Connection writer = DriverManager.getConnection(jdbcUrl, "robin", "robin")) {
            try (var statement = other.createStatement()) {
                statement.execute("DROP INDEX " + index);
            }
            // A node writing in a transaction it has not committed yet.
            other.setAutoCommit(false);
            insert(other, table, "open");

            QueuePgSQL<String> second = open.apply(1);
            long started = System.nanoTime();
            Future<?> initialized = starting.submit(second::initialize);
            Thread.sleep(1500);
            try (var statement = writer.createStatement()) {
                statement.execute("SET lock_timeout = '3s'");
            }
            insert(writer, table, "while-starting");
            initialized.get(40, TimeUnit.SECONDS);
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(30),
                    "The index build gave up waiting for the open transaction");
            second.close();
            other.rollback();
            assertEquals("false", indexValid(writer, index), "The build that gave up leaves an invalid index");

            QueuePgSQL<String> third = open.apply(1);
            third.initialize();
            try {
                assertEquals("true", indexValid(writer, index), "Built again at the next start");
                third.enqueue(QueueItem.restore("queued", 1, "payload"));
                assertNotNull(third.getByUID("queued"));
                assertEquals(List.of("0"), lockTimeouts, "The queue's own queries wait for locks as before");
            } finally {
                third.close();
            }
        } finally {
            starting.shutdownNow();
            drop(jdbcUrl, table);
        }
    }

    @Test
    void postgresLogsTheBuildOfEachMissingIndex() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertLogsTheBuildOfEachMissingIndex(jdbcUrl, table -> new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl,
                "robin", "robin", table, 1)));
    }

    @Test
    void mariaDbLogsTheBuildOfEachMissingIndex() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertLogsTheBuildOfEachMissingIndex(jdbcUrl, table -> new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl,
                "robin", "robin", table, 1)));
    }

    @Test
    void postgresKeepsEveryIndexOfATableWithALongName() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        assertEveryIndexOfATableWithALongNameIsKept(jdbcUrl, 63,
                "SELECT indexname FROM pg_indexes WHERE tablename = ?",
                table -> new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1)));
    }

    @Test
    void mariaDbKeepsEveryIndexOfATableWithALongName() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        assertEveryIndexOfATableWithALongNameIsKept(jdbcUrl, 64,
                "SELECT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                table -> new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1)));
    }

    /**
     * A table name too long to name its indexes and info table after it in full still gets each of
     * them: MariaDB refuses such names, and PostgreSQL cuts them short, giving two indexes one name.
     */
    private static void assertEveryIndexOfATableWithALongNameIsKept(String jdbcUrl, int maxLength, String indexNamesSql,
                                                                    Function<String, SQLQueueDatabase<String>> open)
            throws Exception {
        String table = ("queue_long_" + UUID.randomUUID().toString().replace("-", "") + "_" + "x".repeat(60))
                .substring(0, 60);
        SQLQueueDatabase<String> queue = open.apply(table);
        try {
            queue.initialize();
            Set<String> indexes = queue.getCreateIndexSQL().keySet();
            assertEquals(queue instanceof QueuePgSQL ? 6 : 5, indexes.size(), "Each index has its own name");
            indexes.forEach(index -> assertTrue(index.length() <= maxLength, index));

            Set<String> built = new HashSet<>();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.prepareStatement(indexNamesSql)) {
                statement.setString(1, table);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        built.add(result.getString(1));
                    }
                }
            }
            assertTrue(built.containsAll(indexes), "Built " + built + ", not all of " + indexes);
            assertNotNull(queue.getQueueId(), "Its info table is created");

            long now = System.currentTimeMillis() / 1000;
            queue.enqueue(QueueItem.restore("queued", 1, "payload").readyAt(1));
            assertEquals(1, queue.claimReady(10, now, "node-a", now + 60).size());
        } finally {
            queue.close();
            drop(jdbcUrl, table);
            drop(jdbcUrl, queue.tableObjectName("_info"));
        }
    }

    /**
     * An upgrade adding an index to a large table holds up startup while it is built, so each build is
     * logged as it starts and once it is done.
     */
    private static void assertLogsTheBuildOfEachMissingIndex(String jdbcUrl,
                                                             Function<String, SQLQueueDatabase<String>> open)
            throws Exception {
        String table = "queue_index_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String index = table + "_owner_due_idx";
        try {
            List<String> logged = infoLogged(table, () -> start(open.apply(table)));
            assertTrue(logged.contains("Building queue index " + index
                    + "; the node starts once it is built, which takes a while on a large table"), logged.toString());
            assertTrue(logged.stream().anyMatch(line -> line.matches("Built queue index " + index + " in \\d+ ms")),
                    logged.toString());

            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute(jdbcUrl.startsWith("jdbc:mariadb:") ? "DROP INDEX " + index + " ON " + table
                        : "DROP INDEX " + index);
            }
            logged = infoLogged(table, () -> start(open.apply(table)));
            assertEquals(2, logged.size(), "Only the missing index is built: " + logged);
            assertTrue(logged.getFirst().startsWith("Building queue index " + index + ";"), logged.toString());
        } finally {
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static void start(SQLQueueDatabase<String> queue) {
        queue.initialize();
        queue.close();
    }

    /**
     * Gets the queue's messages about indexes of the given table logged while the action runs.
     */
    private static List<String> infoLogged(String table, Runnable action) {
        Logger logger = (Logger) LogManager.getLogger(SQLQueueDatabase.class);
        List<String> logged = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("sql-queue-startup-test-" + table, null, null, true,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                String message = event.getMessage().getFormattedMessage();
                if (message.contains("queue index " + table + "_")) {
                    logged.add(message);
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
        return logged;
    }

    private static void assertAddingTheOwnerColumnGivesUp(String jdbcUrl, String id, String blob,
            Function<SQLQueueDatabase.DBConfig, SQLQueueDatabase<String>> backend) throws Exception {
        String table = "queue_schema_lock_test_" + UUID.randomUUID().toString().replace("-", "");
        ExecutorService starting = Executors.newSingleThreadExecutor();
        try (Connection other = DriverManager.getConnection(jdbcUrl, "robin", "robin")) {
            // A table created before node ownership.
            try (var statement = other.createStatement()) {
                statement.execute("CREATE TABLE " + table + " (id " + id + ", queue_uid VARCHAR(191) NOT NULL UNIQUE,"
                        + " state VARCHAR(16) NOT NULL, next_attempt_at BIGINT NOT NULL, claimed_until BIGINT NOT NULL DEFAULT 0,"
                        + " claim_owner VARCHAR(255), created_epoch BIGINT NOT NULL, updated_epoch BIGINT NOT NULL,"
                        + " retry_count INTEGER NOT NULL DEFAULT 0, protocol VARCHAR(64), session_uid VARCHAR(255),"
                        + " last_error TEXT, data " + blob + " NOT NULL)");
            }
            // A node still running the older release, in a transaction reading the table.
            other.setAutoCommit(false);
            try (var statement = other.createStatement()) {
                statement.executeQuery("SELECT COUNT(*) FROM " + table).close();
            }

            SQLQueueDatabase<String> queue = backend.apply(
                    new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1, "node-a"));
            long started = System.nanoTime();
            Future<?> initialized = starting.submit(queue::initialize);
            ExecutionException failed = assertThrows(ExecutionException.class, () -> initialized.get(40, TimeUnit.SECONDS),
                    "Startup fails, to be tried again, instead of holding back the table's queries");
            assertInstanceOf(IllegalStateException.class, failed.getCause());
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(30));
            other.rollback();

            queue.initialize();
            try {
                queue.enqueue(QueueItem.restore("queued", 1, "payload"));
                assertEquals("node-a", queue.getByUID("queued").getOwnerNode());
            } finally {
                queue.close();
            }
        } finally {
            starting.shutdownNow();
            drop(jdbcUrl, table);
        }
    }

    private static void insert(Connection connection, String table, String uid) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO " + table
                + " (queue_uid, state, next_attempt_at, created_epoch, updated_epoch, data) VALUES (?, 'READY', 1, 1, 1, ?)")) {
            statement.setString(1, uid);
            statement.setBytes(2, new byte[]{1});
            statement.executeUpdate();
        }
    }

    private static String indexValid(Connection connection, String index) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass(?)")) {
            statement.setString(1, index);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? String.valueOf(result.getBoolean(1)) : "missing";
            }
        }
    }

    private static void drop(String jdbcUrl, String table) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + table);
        }
    }
}
