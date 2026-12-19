package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Serializable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SQL-backed scheduled work queue.
 *
 * @param <T> payload type
 */
public abstract class SQLQueueDatabase<T extends Serializable> implements QueueDatabase<T> {
    private static final Logger log = LogManager.getLogger(SQLQueueDatabase.class);

    protected final String tableName;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final int maxPoolSize;
    private final int connectionTimeoutMillis;
    private final int socketTimeoutSeconds;
    // Node whose rows this queue claims; null for a single node that owns only unowned rows.
    private final String nodeId;
    private HikariDataSource dataSource;
    // Characters the table's last_error column holds.
    private volatile TextRange errorTextRange = TextRange.UNICODE;
    // Cleared once the database refuses claims at READ COMMITTED, which then run at its own level.
    private volatile boolean readCommittedClaims = true;

    /**
     * Stats cache TTL.
     * <p>Stats are polled by monitoring endpoints; a short cache avoids repeated aggregation
     * queries, which read the whole table. Deliveries change the queue many times a second, so
     * they leave the cache to expire; only an administrator's deletes invalidate it.
     */
    private static final long STATS_CACHE_TTL_MILLIS = 5000;
    // MariaDB error refusing a write it cannot log, as at READ COMMITTED with binlog_format=STATEMENT.
    private static final int BINLOG_STATEMENT_REFUSED = 1665;
    private static final int UID_LOOKUP_BATCH = 500;
    // Characters of error text stored; a MariaDB TEXT column holds 65,535 bytes, up to 4 per character.
    private static final int MAX_ERROR_LENGTH = 16_000;
    // Row of the queue's info table holding its ID.
    private static final String QUEUE_ID = "queue_id";

    /**
     * Matches a row only while it is still claimed under the claim a worker holds.
     */
    private static final String CLAIM_FENCE = " AND state = ? AND claim_owner = ? AND claimed_until = ?";

    private record CachedStats(QueueStats stats, long expiresAtMillis) {
    }

    private volatile CachedStats cachedStats;
    // Set while reading the queue ID fails, so the failure is logged once.
    private final AtomicBoolean queueIdFailing = new AtomicBoolean();

    protected SQLQueueDatabase(DBConfig config) {
        this.jdbcUrl = config.jdbcUrl;
        this.username = config.username;
        this.password = config.password;
        this.tableName = validateTableName(config.tableName);
        this.maxPoolSize = config.maxPoolSize;
        this.connectionTimeoutMillis = config.connectionTimeoutMillis;
        this.socketTimeoutSeconds = config.socketTimeoutSeconds;
        this.nodeId = config.nodeId == null || config.nodeId.isBlank() ? null : config.nodeId.trim();
    }

    protected abstract String getDatabaseType();

    /**
     * Sets the driver's socket timeout, so a query to a database that stops answering fails
     * instead of waiting for the operating system to give up on the connection.
     * <p>Each driver names and scales it differently; backends whose driver has one override this.
     *
     * @param config  Pool configuration.
     * @param seconds Socket timeout in seconds, greater than zero.
     */
    protected void setSocketTimeout(HikariConfig config, int seconds) {
    }

    /**
     * Seconds the startup schema changes wait for each table lock they take.
     */
    protected static final int SCHEMA_LOCK_TIMEOUT_SECONDS = 10;

    /**
     * Gets the statement limiting each lock wait of the startup schema changes to
     * {@link #SCHEMA_LOCK_TIMEOUT_SECONDS}, or null for a backend without one.
     * <p>A schema change waiting for a lock on a table other nodes are using holds back every query
     * queued behind it; with the limit, startup fails instead, to be retried, rather than stalling
     * every node's queue.
     */
    protected String getSchemaLockTimeoutSQL() {
        return null;
    }

    /**
     * Prepares the connection making the startup schema changes, which is closed instead of
     * returned to the pool afterwards.
     *
     * @param connection Database connection.
     * @throws SQLException If the connection cannot be prepared.
     */
    protected void prepareSchemaChanges(Connection connection) throws SQLException {
        String sql = getSchemaLockTimeoutSQL();
        if (sql != null) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }
    }

    protected abstract String getCreateTableSQL();

    /**
     * Characters a text column holds.
     */
    protected enum TextRange {
        /** Every character. */
        UNICODE,
        /** Those of the Basic Multilingual Plane, as in MariaDB's three-byte {@code utf8}. */
        BMP,
        /** ASCII, which every other character set holds. */
        ASCII
    }

    /**
     * Gets the characters the table's {@code last_error} column holds.
     * <p>Backends whose existing tables may use a character set short of Unicode override this.
     *
     * @param connection Database connection.
     * @return Characters held.
     * @throws SQLException If the column cannot be inspected.
     */
    protected TextRange errorTextRange(Connection connection) throws SQLException {
        return TextRange.UNICODE;
    }

    /**
     * Gets the statements creating the table's indexes, by index name.
     */
    protected Map<String, String> getCreateIndexSQL() {
        Map<String, String> indexes = new LinkedHashMap<>();
        putIndex(indexes, "state_attempt", "(state, next_attempt_at, created_epoch)");
        putIndex(indexes, "claim", "(state, claimed_until)");
        putIndex(indexes, "created", "(created_epoch)");
        // Orders each node's due rows, and those of no node, on their own; see dueRowQueries.
        putIndex(indexes, "owner_due", "(owner_node, state, next_attempt_at, created_epoch)");
        // Lists a node's rows in order, so each page of an adoption reads only its own rows.
        putIndex(indexes, "owner_created", "(owner_node, created_epoch, queue_uid)");
        return indexes;
    }

    /**
     * Adds the statement creating an index named for the table, when missing.
     *
     * @param name       Index name, after the table's.
     * @param definition Indexed columns, and any condition.
     */
    protected void putIndex(Map<String, String> indexes, String name, String definition) {
        String index = tableObjectName("_" + name + "_idx");
        indexes.put(index, "CREATE INDEX IF NOT EXISTS " + index + " ON " + tableName + " " + definition);
    }

    /**
     * Gets the longest identifier, such as an index name, the database takes. PostgreSQL takes 63
     * characters, cutting longer ones short; backends taking more, as MariaDB does, override this.
     */
    protected int maxIdentifierLength() {
        return 63;
    }

    /**
     * Names a database object for the table, {@code <tableName><suffix>}, so that it fits the
     * database's identifier length; see {@link #objectName(String, String, int)}.
     *
     * @param suffix Text after the table name, such as {@code _info}.
     */
    protected String tableObjectName(String suffix) {
        return objectName(tableName, suffix, maxIdentifierLength());
    }

    /**
     * Names a database object {@code <prefix><suffix>}, unchanged when it fits. A longer name, which
     * MariaDB refuses and PostgreSQL cuts short, possibly to the name of another object, instead keeps
     * as much of the prefix as fits, then a hash of the whole name, then the suffix: it stays distinct,
     * and the same at every start.
     *
     * @param prefix    Name to shorten as needed, such as the table name.
     * @param suffix    Text kept whole after it, such as {@code _info}.
     * @param maxLength Longest identifier the database takes.
     */
    static String objectName(String prefix, String suffix, int maxLength) {
        String name = prefix + suffix;
        if (name.length() <= maxLength) {
            return name;
        }
        // String.hashCode is specified, so it is the same on every node and release.
        String hash = "_" + HexFormat.of().toHexDigits(name.hashCode());
        return prefix.substring(0, maxLength - hash.length() - suffix.length()) + hash + suffix;
    }

    /**
     * Checks whether the table has the named index.
     * <p>Backends override this; without it, startup logs each index as built.
     *
     * @param connection Database connection.
     * @param index      Index name.
     * @return True when it exists.
     * @throws SQLException If the database's catalog cannot be read.
     */
    protected boolean hasIndex(Connection connection, String index) throws SQLException {
        return false;
    }

    /**
     * Builds the connection pool configuration.
     *
     * @return HikariConfig.
     */
    HikariConfig poolConfig() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(1);
        // Hikari refuses less than 250 ms, and would read 0 as waiting forever.
        config.setConnectionTimeout(Math.max(250, connectionTimeoutMillis));
        if (socketTimeoutSeconds > 0) {
            setSocketTimeout(config, socketTimeoutSeconds);
        }
        config.setPoolName("robin-queue-" + getDatabaseType());
        return config;
    }

    @Override
    public void initialize() {
        try {
            this.dataSource = new HikariDataSource(poolConfig());

            try (Connection connection = schemaConnection();
                 Statement statement = connection.createStatement()) {
                // Schema changes on a large table may outlast the socket timeout; the pool restores it.
                connection.setNetworkTimeout(Runnable::run, 0);
                createTable(connection, statement);
                validateQueueSchema(connection);
                ensureOwnerColumn(connection);
                errorTextRange = errorTextRange(connection);
                if (errorTextRange != TextRange.UNICODE) {
                    log.warn("Queue table {} stores error text in a character set that does not hold every character, "
                            + "so those it does not hold are stored as '?'; convert it to utf8mb4 to keep them", tableName);
                }
                getCreateIndexSQL().forEach((index, sql) -> createIndex(connection, statement, index, sql));
            }
            log.info("{} queue database initialized: table={}, nodeId={}, maxPoolSize={}, connectionTimeoutMillis={}, "
                            + "socketTimeoutSeconds={}", getDatabaseType(), tableName, nodeId != null ? nodeId : "(unset)",
                    maxPoolSize, connectionTimeoutMillis, socketTimeoutSeconds);
        } catch (SQLException | RuntimeException e) {
            if (dataSource != null) {
                dataSource.close();
                dataSource = null;
            }
            log.error("{} queue startup failed: {}", getDatabaseType(), e.getMessage());
            throw new IllegalStateException("Failed to initialize " + getDatabaseType() + " queue database", e);
        }
    }

    /**
     * Creates an index the table is missing, logging when its build starts and how long it took, as
     * on a large table, such as one an upgrade adds an index to, the build holds up startup a while.
     * <p>A failure is logged, and the index created at the next start.
     */
    private void createIndex(Connection connection, Statement statement, String index, String sql) {
        try {
            if (hasIndex(connection, index)) {
                return;
            }
            log.info("Building queue index {}; the node starts once it is built, which takes a while on a large table",
                    index);
            long started = System.nanoTime();
            statement.execute(sql);
            log.info("Built queue index {} in {} ms", index, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (SQLException e) {
            log.warn("Queue index not created, to be tried again at the next start: {}: {}", sql, e.getMessage());
        }
    }

    /**
     * Gets a connection prepared for the startup schema changes, to be closed, not pooled, after.
     */
    private Connection schemaConnection() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            // Marks the pool's connections, this one included, to be closed rather than returned, so the
            // queue's own queries keep their settings.
            dataSource.getHikariPoolMXBean().softEvictConnections();
            prepareSchemaChanges(connection);
            return connection;
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    /**
     * Creates the queue table when missing.
     * <p>Nodes starting together on a new database may all try; PostgreSQL can then fail the later
     * ones even with {@code IF NOT EXISTS}, so a failure is ignored once the table exists.
     */
    private void createTable(Connection connection, Statement statement) throws SQLException {
        try {
            statement.execute(getCreateTableSQL());
        } catch (SQLException e) {
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM " + tableName + " LIMIT 0");
                 ResultSet ignored = ps.executeQuery()) {
                log.info("Queue table {} already exists, so its creation failure is ignored: {}", tableName,
                        e.getMessage());
            } catch (SQLException missing) {
                e.addSuppressed(missing);
                throw e;
            }
        }
    }

    /**
     * Validates that the configured table matches Robin's expected schema.
     *
     * <p>The queue schema has evolved over time. If an older schema is present, queries that
     * reference modern columns (for example, {@code state}) will fail at runtime.
     *
     * @param connection Database connection.
     * @throws SQLException If the schema is incompatible or cannot be inspected.
     */
    void validateQueueSchema(Connection connection) throws SQLException {
        String sql = "SELECT id, queue_uid, state, next_attempt_at, claimed_until, claim_owner, created_epoch, updated_epoch, "
                + "retry_count, protocol, session_uid, last_error, data FROM " + tableName + " LIMIT 0";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            try (ResultSet result = ps.executeQuery()) {
                result.getMetaData();
            }
        } catch (SQLException e) {
            if (isMissingColumn(e)) {
                throw new SQLException("Queue table " + tableName
                        + " has an incompatible schema; back up and explicitly migrate pending mail before restarting. "
                        + "The existing table has not been replaced.", e.getSQLState(), e);
            }
            throw e;
        }
    }

    private static boolean isMissingColumn(SQLException e) {
        return "42703".equals(e.getSQLState()) || "42S22".equals(e.getSQLState());
    }

    private static boolean isMissingTable(SQLException e) {
        return "42P01".equals(e.getSQLState()) || "42S02".equals(e.getSQLState());
    }

    /**
     * Adds the {@code owner_node} column to a queue table created before node ownership.
     *
     * <p>Existing rows keep a null owner, so any node may still claim them. The column is added only
     * when missing, so a database user without ALTER rights can start on an upgraded table.
     *
     * @param connection Database connection.
     * @throws SQLException If the column is missing and cannot be added.
     */
    void ensureOwnerColumn(Connection connection) throws SQLException {
        if (hasOwnerColumn(connection)) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + tableName + " ADD COLUMN owner_node VARCHAR(255) NULL");
            log.info("Added owner_node column to queue table {}", tableName);
        } catch (SQLException e) {
            // Another node starting at the same time may have added it first.
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            if (hasOwnerColumn(connection)) {
                return;
            }
            throw new SQLException("Queue table " + tableName + " needs an owner_node VARCHAR(255) NULL column: "
                    + e.getMessage(), e.getSQLState(), e);
        }
    }

    private boolean hasOwnerColumn(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT owner_node FROM " + tableName + " LIMIT 0");
             ResultSet ignored = ps.executeQuery()) {
            return true;
        } catch (SQLException e) {
            if (!isMissingColumn(e)) {
                throw e;
            }
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            return false;
        }
    }

    @Override
    public QueueItem<T> enqueue(QueueItem<T> item) {
        String sql = insertSql();
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException e) {
            log.error("Failed to enqueue item, no database connection: {}", e.getMessage());
            throw new QueueUnavailableException("Failed to enqueue item", e);
        }
        try (connection; PreparedStatement statement = connection.prepareStatement(sql)) {
            bindItem(statement, item.readyAt(item.getNextAttemptAtEpochSeconds()).syncFromPayload());
            statement.executeUpdate();
            return item;
        } catch (SQLException e) {
            log.error("Failed to enqueue item: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to enqueue item", e);
        }
    }

    @Override
    public Set<String> applyMutations(QueueMutationBatch<T> batch) {
        if (batch == null || batch.isEmpty()) {
            return Set.of();
        }

        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException e) {
            log.error("Failed to apply queue mutations, no database connection: {}", e.getMessage());
            throw new QueueUnavailableException("Failed to apply queue mutations", e);
        }
        try (connection) {
            connection.setAutoCommit(false);

            List<String> ackUids = new ArrayList<>();
            List<QueueItem<T>> heldAcks = new ArrayList<>();
            List<QueueMutation<T>> reschedules = new ArrayList<>();
            List<QueueMutation<T>> postpones = new ArrayList<>();
            List<QueueMutation<T>> deadItems = new ArrayList<>();
            for (QueueMutation<T> mutation : batch.mutations()) {
                if (mutation == null || mutation.item() == null) {
                    continue;
                }
                switch (mutation.type()) {
                    case ACK -> {
                        if (mutation.item().hasHeldClaim()) {
                            heldAcks.add(mutation.item());
                        } else {
                            ackUids.add(mutation.item().getUid());
                        }
                    }
                    case RESCHEDULE -> reschedules.add(mutation);
                    case POSTPONE -> postpones.add(mutation);
                    case DEAD -> deadItems.add(mutation);
                }
            }

            Set<String> unapplied = new LinkedHashSet<>();
            deleteBatch(connection, ackUids);
            deleteHeld(connection, heldAcks, unapplied);
            updateReschedules(connection, reschedules, unapplied);
            updatePostpones(connection, postpones, unapplied);
            updateDead(connection, deadItems, unapplied);
            insertNewItems(connection, batch.itemsToEnqueue(unapplied));

            connection.commit();
            return unapplied;
        } catch (Exception e) {
            log.error("Failed to apply queue mutations: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to apply queue mutations", e);
        }
    }

    @Override
    public List<QueueItem<T>> claimReady(int limit, long nowEpochSeconds, String consumerId, long claimUntilEpochSeconds) {
        if (limit <= 0) {
            return List.of();
        }

        if (!"PostgreSQL".equals(getDatabaseType())) {
            return claimReadyLegacy(limit, nowEpochSeconds, consumerId, claimUntilEpochSeconds);
        }

        // Each group's rows are locked in a query of its own, as PostgreSQL locks none in a union.
        List<String> groups = dueRowQueries(" FOR UPDATE SKIP LOCKED");
        StringBuilder sql = new StringBuilder("WITH ");
        List<String> locked = new ArrayList<>();
        for (int group = 0; group < groups.size(); group++) {
            sql.append("due").append(group).append(" AS (").append(groups.get(group)).append("), ");
            locked.add("SELECT * FROM due" + group);
        }
        sql.append("claimed AS (").append(firstDueRows(locked)).append("), updated AS (")
                .append(" UPDATE ").append(tableName).append(" q SET state = ?, claim_owner = ?, claimed_until = ?, updated_epoch = ?")
                .append(" FROM claimed WHERE q.queue_uid = claimed.queue_uid")
                .append(" RETURNING q.*")
                .append(") SELECT * FROM updated ORDER BY next_attempt_at, created_epoch");
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = bindDueRows(statement, 1, nowEpochSeconds, limit);
            statement.setString(index++, QueueItemState.CLAIMED.name());
            statement.setString(index++, consumerId);
            statement.setLong(index++, claimUntilEpochSeconds);
            statement.setLong(index, nowEpochSeconds);
            List<QueueItem<T>> items = new ArrayList<>();
            Map<String, String> unreadable = new LinkedHashMap<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    try {
                        items.add(readItem(rs).holdClaim());
                    } catch (QueuePayloadException e) {
                        unreadable.put(rs.getString("queue_uid"), e.getMessage());
                    }
                }
            }
            setAsideUnreadable(connection, unreadable, nowEpochSeconds, consumerId, claimUntilEpochSeconds);
            return items;
        } catch (SQLException e) {
            log.error("Failed to claim ready items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to claim ready items", e);
        }
    }

    @Override
    public QueueItem<T> claimByUID(String uid, String consumerId, long claimUntilEpochSeconds) {
        // The state condition makes the UPDATE the claim: a worker's claim or a dead row matches nothing.
        String sql = "UPDATE " + tableName + " SET state = ?, claim_owner = ?, claimed_until = ?, updated_epoch = ?"
                + " WHERE queue_uid = ? AND state = ?";
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int claimed;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, QueueItemState.CLAIMED.name());
                statement.setString(2, consumerId);
                statement.setLong(3, claimUntilEpochSeconds);
                statement.setLong(4, System.currentTimeMillis() / 1000);
                statement.setString(5, uid);
                statement.setString(6, QueueItemState.READY.name());
                claimed = statement.executeUpdate();
            }
            List<QueueItem<T>> items = claimed > 0 ? fetchByUIDs(connection, List.of(uid)) : List.of();
            connection.commit();
            return items.isEmpty() ? null : items.getFirst().holdClaim();
        } catch (SQLException e) {
            log.error("Failed to claim queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to claim queue item", e);
        }
    }

    @Override
    public boolean acknowledge(String uid) {
        return deleteByUID(uid);
    }

    @Override
    public boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        // Existence is derived from the UPDATE's affected row count, avoiding a SELECT
        // and full payload deserialization before the update.
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int affected = updateReschedules(connection,
                    List.of(QueueMutation.reschedule(item, nextAttemptAtEpochSeconds, lastError)), new LinkedHashSet<>());
            connection.commit();
            return affected > 0;
        } catch (SQLException e) {
            log.error("Failed to reschedule queue item {}: {}", item.getUid(), e.getMessage(), e);
            throw new RuntimeException("Failed to reschedule queue item", e);
        }
    }

    @Override
    public int releaseExpiredClaims(long nowEpochSeconds) {
        String sql = "UPDATE " + tableName
                + " SET state = ?, claim_owner = NULL, claimed_until = 0, next_attempt_at = ?, updated_epoch = ?"
                + " WHERE state = ? AND claimed_until <= ?" + ownerCondition();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, QueueItemState.READY.name());
            statement.setLong(2, nowEpochSeconds);
            statement.setLong(3, nowEpochSeconds);
            statement.setString(4, QueueItemState.CLAIMED.name());
            statement.setLong(5, nowEpochSeconds);
            bindOwner(statement, 6);
            int released = statement.executeUpdate();
            return released;
        } catch (SQLException e) {
            log.error("Failed to release expired claims: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to release expired claims", e);
        }
    }

    @Override
    public boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        if (!item.hasHeldClaim()) {
            return false;
        }
        String sql = "UPDATE " + tableName + " SET claimed_until = ?, updated_epoch = ? WHERE queue_uid = ?" + CLAIM_FENCE;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, claimUntilEpochSeconds);
            statement.setLong(2, System.currentTimeMillis() / 1000);
            statement.setString(3, item.getUid());
            bindClaimFence(statement, 4, item);
            if (statement.executeUpdate() == 0) {
                return false;
            }
            item.renewHeldClaim(claimUntilEpochSeconds);
            return true;
        } catch (SQLException e) {
            log.error("Failed to extend queue claim: uid={}, error={}", item.getUid(), e.getMessage(), e);
            throw new RuntimeException("Failed to extend queue claim", e);
        }
    }

    @Override
    public boolean adopt(String uid, String fromNode, long nowEpochSeconds) {
        if (nodeId == null) {
            throw new UnsupportedOperationException("Neither ROBIN_NODE_ID nor queue.nodeId is set, so this node cannot own queue rows");
        }
        // The claim columns come before state: MariaDB evaluates SET assignments in order,
        // so they must still see the old state.
        String sql = "UPDATE " + tableName + " SET"
                + " claim_owner = CASE WHEN state = ? THEN NULL ELSE claim_owner END,"
                + " claimed_until = CASE WHEN state = ? THEN 0 ELSE claimed_until END,"
                + " next_attempt_at = CASE WHEN state = ? THEN ? ELSE next_attempt_at END,"
                + " state = CASE WHEN state = ? THEN ? ELSE state END,"
                + " owner_node = ?, updated_epoch = ?"
                + " WHERE queue_uid = ? AND " + (fromNode == null ? "owner_node IS NULL" : "owner_node = ?")
                + " AND (state <> ? OR claimed_until <= ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            String claimed = QueueItemState.CLAIMED.name();
            statement.setString(1, claimed);
            statement.setString(2, claimed);
            statement.setString(3, claimed);
            statement.setLong(4, nowEpochSeconds);
            statement.setString(5, claimed);
            statement.setString(6, QueueItemState.READY.name());
            statement.setString(7, nodeId);
            statement.setLong(8, nowEpochSeconds);
            statement.setString(9, uid);
            int index = 10;
            if (fromNode != null) {
                statement.setString(index++, fromNode);
            }
            statement.setString(index++, claimed);
            statement.setLong(index, nowEpochSeconds);
            boolean adopted = statement.executeUpdate() > 0;
            return adopted;
        } catch (SQLException e) {
            log.error("Failed to adopt queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to adopt queue item", e);
        }
    }

    @Override
    public boolean markDead(String uid, String lastError) {
        // Direct UPDATE avoids fetching and re-serializing the payload just to change state.
        String sql = "UPDATE " + tableName + " SET state = ?, claim_owner = NULL, claimed_until = 0,"
                + " updated_epoch = ?, last_error = ? WHERE queue_uid = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, QueueItemState.DEAD.name());
            statement.setLong(2, System.currentTimeMillis() / 1000);
            setErrorText(statement, 3, lastError);
            statement.setString(4, uid);
            boolean updated = statement.executeUpdate() > 0;
            cachedStats = null;
            return updated;
        } catch (SQLException e) {
            log.error("Failed to mark queue item dead {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to mark queue item dead", e);
        }
    }

    @Override
    public long size() {
        String sql = "SELECT COUNT(*) FROM " + tableName + " WHERE state IN (?, ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, QueueItemState.READY.name());
            statement.setString(2, QueueItemState.CLAIMED.name());
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            log.error("Failed to get queue size: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to get queue size", e);
        }
    }

    @Override
    public QueueStats stats() {
        CachedStats cached = cachedStats;
        if (cached != null && cached.expiresAtMillis() > System.currentTimeMillis()) {
            return cached.stats();
        }

        // Single aggregated query instead of five separate COUNT/MIN queries.
        String sql = "SELECT"
                + " SUM(CASE WHEN state = ? THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN state = ? THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN state = ? THEN 1 ELSE 0 END),"
                + " MIN(CASE WHEN state = ? THEN next_attempt_at END),"
                + " MIN(CASE WHEN state = ? THEN claimed_until END)"
                + " FROM " + tableName;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, QueueItemState.READY.name());
            statement.setString(2, QueueItemState.CLAIMED.name());
            statement.setString(3, QueueItemState.DEAD.name());
            statement.setString(4, QueueItemState.READY.name());
            statement.setString(5, QueueItemState.CLAIMED.name());
            try (ResultSet rs = statement.executeQuery()) {
                QueueStats stats;
                if (rs.next()) {
                    long ready = rs.getLong(1);
                    long claimed = rs.getLong(2);
                    long dead = rs.getLong(3);
                    stats = new QueueStats(ready, claimed, dead, ready + claimed, rs.getLong(4), rs.getLong(5));
                } else {
                    stats = new QueueStats(0, 0, 0, 0, 0, 0);
                }
                cachedStats = new CachedStats(stats, System.currentTimeMillis() + STATS_CACHE_TTL_MILLIS);
                return stats;
            }
        } catch (SQLException e) {
            log.error("Failed to query queue stats: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to query queue stats", e);
        }
    }

    @Override
    public List<QueueOwnerCount> countByOwner() {
        String sql = "SELECT owner_node, state, COUNT(*) FROM " + tableName + " GROUP BY owner_node, state";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            List<QueueOwnerCount> counts = new ArrayList<>();
            while (rs.next()) {
                counts.add(new QueueOwnerCount(rs.getString(1), QueueItemState.valueOf(rs.getString(2)), rs.getLong(3)));
            }
            return counts;
        } catch (SQLException e) {
            log.error("Failed to count queue items by owner: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to count queue items by owner", e);
        }
    }

    @Override
    public Map<String, Long> waitingRowsOfIdleOwners(long nowEpochSeconds, long dueBeforeEpochSeconds) {
        String sql = "SELECT owner_node, COUNT(*) FROM " + tableName + " waiting"
                + " WHERE owner_node IS NOT NULL" + (nodeId == null ? "" : " AND owner_node <> ?")
                + " AND (state = ? AND next_attempt_at <= ? OR state = ? AND claimed_until <= ?)"
                + " AND NOT EXISTS (SELECT 1 FROM " + tableName + " live WHERE live.owner_node = waiting.owner_node"
                + " AND live.state = ? AND live.claimed_until > ?)"
                + " GROUP BY owner_node ORDER BY owner_node";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            if (nodeId != null) {
                statement.setString(index++, nodeId);
            }
            statement.setString(index++, QueueItemState.READY.name());
            statement.setLong(index++, dueBeforeEpochSeconds);
            statement.setString(index++, QueueItemState.CLAIMED.name());
            statement.setLong(index++, dueBeforeEpochSeconds);
            statement.setString(index++, QueueItemState.CLAIMED.name());
            statement.setLong(index, nowEpochSeconds);
            Map<String, Long> waiting = new LinkedHashMap<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    waiting.put(rs.getString(1), rs.getLong(2));
                }
            }
            return waiting;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count waiting queue rows by owner", e);
        }
    }

    @Override
    public boolean hasNodeOwnedRows() {
        String sql = "SELECT 1 FROM " + tableName + " WHERE owner_node IS NOT NULL LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return rs.next();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to look up queue row owners", e);
        }
    }

    @Override
    public QueuePage<T> list(int offset, int limit, QueueListFilter filter) {
        QueueListFilter effectiveFilter = filter != null ? filter : QueueListFilter.activeOnly();
        String countSql = "SELECT COUNT(*) FROM " + tableName + buildWhereClause(effectiveFilter);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement count = connection.prepareStatement(countSql)) {
            bindFilter(count, effectiveFilter, 1);
            long total;
            try (ResultSet rs = count.executeQuery()) {
                total = rs.next() ? rs.getLong(1) : 0L;
            }
            return new QueuePage<>(total, listItems(connection, offset, limit, effectiveFilter));
        } catch (SQLException e) {
            log.error("Failed to list queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to list queue items", e);
        }
    }

    @Override
    public List<QueueItem<T>> listItems(int limit, QueueListFilter filter) {
        try (Connection connection = dataSource.getConnection()) {
            return listItems(connection, 0, limit, filter != null ? filter : QueueListFilter.activeOnly());
        } catch (SQLException e) {
            log.error("Failed to list queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to list queue items", e);
        }
    }

    private List<QueueItem<T>> listItems(Connection connection, int offset, int limit, QueueListFilter filter)
            throws SQLException {
        String sql = "SELECT * FROM " + tableName + buildWhereClause(filter)
                + " ORDER BY created_epoch, queue_uid LIMIT ? OFFSET ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int nextIndex = bindFilter(statement, filter, 1);
            statement.setInt(nextIndex++, Math.max(0, limit));
            statement.setInt(nextIndex, Math.max(0, offset));
            try (ResultSet rs = statement.executeQuery()) {
                List<QueueItem<T>> items = new ArrayList<>();
                while (rs.next()) {
                    items.add(readListedItem(rs));
                }
                return items;
            }
        }
    }

    @Override
    public QueueItem<T> getByUID(String uid) {
        String sql = "SELECT * FROM " + tableName + " WHERE queue_uid = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uid);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? readItem(rs) : null;
            }
        } catch (SQLException e) {
            log.error("Failed to fetch queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to fetch queue item", e);
        }
    }

    @Override
    public Set<String> existingUIDs(Collection<String> uids) {
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(uids));
        Set<String> existing = new HashSet<>();
        try (Connection connection = dataSource.getConnection()) {
            for (int from = 0; from < distinct.size(); from += UID_LOOKUP_BATCH) {
                List<String> batch = distinct.subList(from, Math.min(distinct.size(), from + UID_LOOKUP_BATCH));
                String sql = "SELECT queue_uid FROM " + tableName + " WHERE queue_uid IN (" + placeholders(batch.size()) + ")";
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    for (int i = 0; i < batch.size(); i++) {
                        statement.setString(i + 1, batch.get(i));
                    }
                    try (ResultSet rs = statement.executeQuery()) {
                        while (rs.next()) {
                            existing.add(rs.getString(1));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            log.error("Failed to look up queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to look up queue items", e);
        }
        return existing;
    }

    @Override
    public boolean deleteByUID(String uid) {
        String sql = "DELETE FROM " + tableName + " WHERE queue_uid = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uid);
            boolean deleted = statement.executeUpdate() > 0;
            if (deleted) {
                cachedStats = null;
            }
            return deleted;
        } catch (SQLException e) {
            log.error("Failed to delete queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to delete queue item", e);
        }
    }

    @Override
    public boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
        String sql = "DELETE FROM " + tableName + " WHERE queue_uid = ? AND (state <> ? OR claimed_until <= ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uid);
            statement.setString(2, QueueItemState.CLAIMED.name());
            statement.setLong(3, nowEpochSeconds);
            boolean deleted = statement.executeUpdate() > 0;
            if (deleted) {
                cachedStats = null;
            }
            return deleted;
        } catch (SQLException e) {
            log.error("Failed to delete queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to delete queue item", e);
        }
    }

    @Override
    public List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        String select = "SELECT * FROM " + tableName + " WHERE state = ? AND updated_epoch < ?" + ownerCondition()
                + " LIMIT ?";
        // Checked again, so a row an administrator retried meanwhile is kept.
        String delete = "DELETE FROM " + tableName + " WHERE queue_uid = ? AND state = ? AND updated_epoch < ?";
        try (Connection connection = dataSource.getConnection()) {
            List<QueueItem<T>> dead = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(select)) {
                statement.setString(1, QueueItemState.DEAD.name());
                statement.setLong(2, deadBeforeEpochSeconds);
                int index = bindOwner(statement, 3);
                statement.setInt(index, limit);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        dead.add(readListedItem(rs));
                    }
                }
            }
            if (dead.isEmpty()) {
                return List.of();
            }
            List<QueueItem<T>> purged = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(delete)) {
                for (QueueItem<T> item : dead) {
                    statement.setString(1, item.getUid());
                    statement.setString(2, QueueItemState.DEAD.name());
                    statement.setLong(3, deadBeforeEpochSeconds);
                    statement.addBatch();
                }
                int[] counts = statement.executeBatch();
                for (int i = 0; i < counts.length; i++) {
                    // SUCCESS_NO_INFO (-2) still means the statement executed.
                    if (counts[i] > 0 || counts[i] == Statement.SUCCESS_NO_INFO) {
                        purged.add(dead.get(i));
                    }
                }
            }
            if (!purged.isEmpty()) {
                cachedStats = null;
            }
            return purged;
        } catch (SQLException e) {
            log.error("Failed to purge dead queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to purge dead queue items", e);
        }
    }

    @Override
    public int deleteByUIDs(List<String> uids) {
        if (uids == null || uids.isEmpty()) {
            return 0;
        }

        try (Connection connection = dataSource.getConnection()) {
            int deleted = deleteBatch(connection, new ArrayList<>(new LinkedHashSet<>(uids)));
            if (deleted > 0) {
                cachedStats = null;
            }
            return deleted;
        } catch (SQLException e) {
            log.error("Failed to delete queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to delete queue items", e);
        }
    }

    @Override
    public void clear() {
        String sql = "DELETE FROM " + tableName;
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
            cachedStats = null;
        } catch (SQLException e) {
            log.error("Failed to clear queue: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to clear queue", e);
        }
    }

    @Override
    public String getBackendName() {
        return getDatabaseType();
    }

    @Override
    public String getNodeId() {
        return nodeId;
    }

    /**
     * Reads the ID kept in the queue's info table, {@code <tableName>_info}, creating the table and
     * the ID when missing. Nodes starting together store only the first ID, and every node reads
     * it again each time, so all follow the table they use.
     */
    @Override
    public String getQueueId() {
        try (Connection connection = dataSource.getConnection()) {
            String id = readQueueId(connection);
            if (id == null) {
                id = storeQueueId(connection);
            }
            queueIdFailing.set(false);
            return id;
        } catch (SQLException | RuntimeException e) {
            if (!queueIdFailing.getAndSet(true)) {
                log.warn("Queue ID not read from {}: {}", infoTable(), e.getMessage());
            }
            return null;
        }
    }

    private String infoTable() {
        return tableObjectName("_info");
    }

    /**
     * @return The stored ID, or null when the info table or its ID row is missing.
     */
    private String readQueueId(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM " + infoTable() + " WHERE name = ?")) {
            statement.setString(1, QUEUE_ID);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            if (!isMissingTable(e)) {
                throw e;
            }
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            return null;
        }
    }

    /**
     * Creates the info table if missing and stores a new ID, then reads back whichever ID was
     * stored: another node starting at the same time may have stored one first.
     */
    private String storeQueueId(Connection connection) throws SQLException {
        SQLException failure = null;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + infoTable()
                    + " (name VARCHAR(64) NOT NULL PRIMARY KEY, value VARCHAR(255) NOT NULL)");
        } catch (SQLException e) {
            failure = e;
        }
        boolean stored = false;
        String id = UUID.randomUUID().toString();
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO " + infoTable() + " (name, value) VALUES (?, ?)")) {
            statement.setString(1, QUEUE_ID);
            statement.setString(2, id);
            stored = statement.executeUpdate() == 1;
        } catch (SQLException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null && !connection.getAutoCommit()) {
            connection.rollback();
        }
        String read = readQueueId(connection);
        if (read == null) {
            throw failure != null ? failure : new SQLException("No queue ID stored in " + infoTable());
        }
        if (stored && read.equals(id)) {
            log.info("Stored queue ID {} in {}", id, infoTable());
        }
        return read;
    }

    @Override
    public void close() {
        if (dataSource != null) {
            try {
                dataSource.close();
            } catch (Exception e) {
                log.warn("Error closing {} queue datasource: {}", getDatabaseType(), e.getMessage());
            }
        }
    }

    /**
     * Claims due rows for databases without PostgreSQL's single-statement claim.
     * <p>The due rows are read without locking, then claimed by key only while still ready and
     * this node's to claim, so a row another node claimed meanwhile is left out. A locking read
     * would lock every row it scans, other nodes' due rows among them, and under InnoDB's default
     * REPEATABLE READ the gaps between them, which blocks new rows. The claim runs at READ
     * COMMITTED, so it takes no gap locks either; the pool restores the connection's own level
     * when it is returned.
     * <p>A server logging statements, with {@code binlog_format=STATEMENT}, refuses writes at READ
     * COMMITTED, so claims then run at the connection's own level, with a warning logged once.
     */
    private List<QueueItem<T>> claimReadyLegacy(int limit, long nowEpochSeconds, String consumerId, long claimUntilEpochSeconds) {
        try {
            try {
                return claimReadyLegacy(limit, nowEpochSeconds, consumerId, claimUntilEpochSeconds, readCommittedClaims);
            } catch (SQLException e) {
                if (!readCommittedClaims || e.getErrorCode() != BINLOG_STATEMENT_REFUSED) {
                    throw e;
                }
                readCommittedClaims = false;
                log.warn("{} refuses queue claims at READ COMMITTED while it logs statements (binlog_format=STATEMENT), "
                        + "so they run at the connection's own isolation level, where they may wait on other nodes' "
                        + "claims. Set binlog_format to MIXED or ROW: {}", getDatabaseType(), e.getMessage());
                return claimReadyLegacy(limit, nowEpochSeconds, consumerId, claimUntilEpochSeconds, false);
            }
        } catch (SQLException e) {
            log.error("Failed to claim ready items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to claim ready items", e);
        }
    }

    private List<QueueItem<T>> claimReadyLegacy(int limit, long nowEpochSeconds, String consumerId,
                                                long claimUntilEpochSeconds, boolean readCommitted)
            throws SQLException {
        String selectSql = firstDueRows(dueRowQueries("").stream().map(group -> "(" + group + ")").toList());

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            if (readCommitted) {
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }

            List<String> dueUids = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(selectSql)) {
                bindDueRows(select, 1, nowEpochSeconds, limit);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        dueUids.add(rs.getString(1));
                    }
                }
            }

            if (dueUids.isEmpty()) {
                connection.commit();
                return List.of();
            }

            String updateSql = "UPDATE " + tableName
                    + " SET state = ?, claim_owner = ?, claimed_until = ?, updated_epoch = ?"
                    + " WHERE queue_uid IN (" + placeholders(dueUids.size()) + ")"
                    + " AND state = ? AND next_attempt_at <= ?" + ownerCondition();
            try (PreparedStatement update = connection.prepareStatement(updateSql)) {
                int index = 1;
                update.setString(index++, QueueItemState.CLAIMED.name());
                update.setString(index++, consumerId);
                update.setLong(index++, claimUntilEpochSeconds);
                update.setLong(index++, nowEpochSeconds);
                for (String uid : dueUids) {
                    update.setString(index++, uid);
                }
                update.setString(index++, QueueItemState.READY.name());
                update.setLong(index++, nowEpochSeconds);
                bindOwner(update, index);
                update.executeUpdate();
            }

            // Only the rows this claim took.
            Map<String, String> unreadable = new LinkedHashMap<>();
            List<QueueItem<T>> items = fetchByUIDs(connection, dueUids, unreadable).stream()
                    .filter(item -> item.getState() == QueueItemState.CLAIMED
                            && consumerId.equals(item.getClaimOwner())
                            && item.getClaimedUntilEpochSeconds() == claimUntilEpochSeconds)
                    .toList();
            setAsideUnreadable(connection, unreadable, nowEpochSeconds, consumerId, claimUntilEpochSeconds);
            connection.commit();
            items.forEach(QueueItem::holdClaim);
            return items;
        }
    }

    /**
     * Hands back the claims of rows whose payload cannot be read and sets them aside for
     * {@link #UNREADABLE_RETRY_SECONDS}, so they do not fail the claims of the rows due with them.
     * Only rows still under this claim change.
     *
     * @param unreadable Reasons, by UID.
     */
    private void setAsideUnreadable(Connection connection, Map<String, String> unreadable, long nowEpochSeconds,
                                    String consumerId, long claimUntilEpochSeconds) throws SQLException {
        if (unreadable.isEmpty()) {
            return;
        }
        String sql = "UPDATE " + tableName + " SET state = ?, claim_owner = NULL, claimed_until = 0,"
                + " next_attempt_at = ?, updated_epoch = ?, last_error = ?"
                + " WHERE queue_uid = ?" + CLAIM_FENCE;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (Map.Entry<String, String> entry : unreadable.entrySet()) {
                statement.setString(1, QueueItemState.READY.name());
                statement.setLong(2, nowEpochSeconds + UNREADABLE_RETRY_SECONDS);
                statement.setLong(3, nowEpochSeconds);
                setErrorText(statement, 4, "Queue payload cannot be read: " + entry.getValue());
                statement.setString(5, entry.getKey());
                bindClaimFence(statement, 6, consumerId, claimUntilEpochSeconds);
                if (statement.executeUpdate() > 0) {
                    log.error("Queue item {} is set aside for {}s, as its payload cannot be read: {}",
                            entry.getKey(), UNREADABLE_RETRY_SECONDS, entry.getValue());
                }
            }
        }
    }

    private String insertSql() {
        return "INSERT INTO " + tableName + " (queue_uid, state, next_attempt_at, claimed_until, claim_owner,"
                + " created_epoch, updated_epoch, retry_count, protocol, session_uid, last_error, data, owner_node)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    /**
     * Restricts claims and claim releases to the rows this node may deliver: its own rows and rows
     * created before node ownership, or only those unowned rows when no node ID is set.
     */
    private String ownerCondition() {
        return nodeId == null ? " AND owner_node IS NULL" : " AND (owner_node = ? OR owner_node IS NULL)";
    }

    /**
     * Selects the due rows of each group of rows this node may claim, at most {@code limit} of each,
     * oldest due first: its own rows and rows with no owner, or only the latter without a node ID.
     * <p>Each group is read in due order from an index of its own, so the claim reads none of the
     * rows of other nodes. One query over both groups would read them in due order from an index of
     * every node's rows, and pass over the due rows of each other node, as of one overloaded, down
     * or retired, at every claim of every node.
     *
     * @param lock Appended to each group's query, such as a row lock.
     * @return The groups' queries.
     * @see #bindDueRows(PreparedStatement, int, long, int)
     */
    private List<String> dueRowQueries(String lock) {
        String select = "SELECT queue_uid, next_attempt_at, created_epoch FROM " + tableName + " WHERE owner_node";
        String due = " AND state = ? AND next_attempt_at <= ? ORDER BY next_attempt_at, created_epoch LIMIT ?" + lock;
        return nodeId == null ? List.of(select + " IS NULL" + due)
                : List.of(select + " = ?" + due, select + " IS NULL" + due);
    }

    /**
     * Selects the UIDs of the first {@code limit} rows the given groups' queries select, oldest due first.
     */
    private static String firstDueRows(List<String> groups) {
        return "SELECT queue_uid FROM (" + String.join(" UNION ALL ", groups) + ") due"
                + " ORDER BY next_attempt_at, created_epoch LIMIT ?";
    }

    /**
     * Binds the values of {@link #firstDueRows} over {@link #dueRowQueries}.
     *
     * @return Next parameter index.
     */
    private int bindDueRows(PreparedStatement statement, int index, long nowEpochSeconds, int limit) throws SQLException {
        int groups = nodeId == null ? 1 : 2;
        index = bindOwner(statement, index);
        for (int group = 0; group < groups; group++) {
            statement.setString(index++, QueueItemState.READY.name());
            statement.setLong(index++, nowEpochSeconds);
            statement.setInt(index++, limit);
        }
        statement.setInt(index, limit);
        return index + 1;
    }

    /**
     * Binds the node ID used by {@link #ownerCondition()}, if any.
     *
     * @return Next parameter index.
     */
    private int bindOwner(PreparedStatement statement, int index) throws SQLException {
        if (nodeId == null) {
            return index;
        }
        statement.setString(index, nodeId);
        return index + 1;
    }

    /**
     * Deletes the items with these UIDs, whatever their state.
     *
     * @return Number of items deleted.
     */
    private int deleteBatch(Connection connection, List<String> uids) throws SQLException {
        if (uids.isEmpty()) {
            return 0;
        }
        String sql = "DELETE FROM " + tableName + " WHERE queue_uid IN (" + placeholders(uids.size()) + ")";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < uids.size(); i++) {
                statement.setString(i + 1, uids.get(i));
            }
            return statement.executeUpdate();
        }
    }

    /**
     * Placeholders for a list of this many values, as in {@code IN (?,?,?)}.
     */
    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    /**
     * Deletes acknowledged items that hold a claim, recording those already gone.
     * Statements run one at a time because batched drivers may not report per-row counts.
     */
    private void deleteHeld(Connection connection, List<QueueItem<T>> items, Set<String> unapplied) throws SQLException {
        if (items.isEmpty()) {
            return;
        }
        // A delivered message is removed whatever its claim; see QueueMutation.isStale.
        String sql = "DELETE FROM " + tableName + " WHERE queue_uid = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (QueueItem<T> item : items) {
                statement.setString(1, item.getUid());
                if (statement.executeUpdate() == 0) {
                    unapplied.add(item.getUid());
                }
            }
        }
    }

    private int updateReschedules(Connection connection, List<QueueMutation<T>> mutations, Set<String> unapplied)
            throws SQLException {
        String sql = "UPDATE " + tableName + " SET state = ?, next_attempt_at = ?, claimed_until = 0,"
                + " claim_owner = NULL, updated_epoch = ?, retry_count = ?, protocol = ?, session_uid = ?,"
                + " last_error = ?, data = ? WHERE queue_uid = ?";
        return executeMutations(connection, sql, mutations, unapplied, (statement, mutation) -> {
            QueueItem<T> item = mutation.item().readyAt(mutation.nextAttemptAtEpochSeconds())
                    .setLastError(mutation.lastError());
            statement.setString(1, QueueItemState.READY.name());
            statement.setLong(2, item.getNextAttemptAtEpochSeconds());
            statement.setLong(3, item.getUpdatedAtEpochSeconds());
            statement.setInt(4, item.getRetryCount());
            setNullableString(statement, 5, item.getProtocol());
            setNullableString(statement, 6, item.getSessionUid());
            setErrorText(statement, 7, item.getLastError());
            statement.setBytes(8, QueuePayloadCodec.serialize(item.getPayload()));
            statement.setString(9, item.getUid());
            return 10;
        });
    }

    /**
     * Postpones items without writing their payload, which is most of the row.
     */
    private void updatePostpones(Connection connection, List<QueueMutation<T>> mutations, Set<String> unapplied)
            throws SQLException {
        String sql = "UPDATE " + tableName + " SET state = ?, next_attempt_at = ?, claimed_until = 0,"
                + " claim_owner = NULL, updated_epoch = ?, last_error = ? WHERE queue_uid = ?";
        executeMutations(connection, sql, mutations, unapplied, (statement, mutation) -> {
            QueueItem<T> item = mutation.item().readyAt(mutation.nextAttemptAtEpochSeconds())
                    .setLastError(mutation.lastError());
            statement.setString(1, QueueItemState.READY.name());
            statement.setLong(2, item.getNextAttemptAtEpochSeconds());
            statement.setLong(3, item.getUpdatedAtEpochSeconds());
            setErrorText(statement, 4, item.getLastError());
            statement.setString(5, item.getUid());
            return 6;
        });
    }

    private void updateDead(Connection connection, List<QueueMutation<T>> mutations, Set<String> unapplied)
            throws SQLException {
        String sql = "UPDATE " + tableName
                + " SET state = ?, claim_owner = NULL, claimed_until = 0, updated_epoch = ?, retry_count = ?,"
                + " protocol = ?, session_uid = ?, last_error = ?, data = ? WHERE queue_uid = ?";
        executeMutations(connection, sql, mutations, unapplied, (statement, mutation) -> {
            QueueItem<T> item = mutation.item().dead(mutation.lastError());
            statement.setString(1, QueueItemState.DEAD.name());
            statement.setLong(2, item.getUpdatedAtEpochSeconds());
            statement.setInt(3, item.getRetryCount());
            setNullableString(statement, 4, item.getProtocol());
            setNullableString(statement, 5, item.getSessionUid());
            setErrorText(statement, 6, item.getLastError());
            statement.setBytes(7, QueuePayloadCodec.serialize(item.getPayload()));
            statement.setString(8, item.getUid());
            return 9;
        });
    }

    /**
     * Runs one update per mutation: batched for items without a held claim, and one at a time
     * with the claim fence for the rest, recording fenced updates that matched no row.
     *
     * @return Rows affected.
     */
    private int executeMutations(Connection connection, String sql, List<QueueMutation<T>> mutations,
                                 Set<String> unapplied, MutationBinder<T> binder) throws SQLException {
        if (mutations.isEmpty()) {
            return 0;
        }
        int affected = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            boolean batched = false;
            for (QueueMutation<T> mutation : mutations) {
                if (!mutation.item().hasHeldClaim()) {
                    binder.bind(statement, mutation);
                    statement.addBatch();
                    batched = true;
                }
            }
            if (batched) {
                for (int count : statement.executeBatch()) {
                    // SUCCESS_NO_INFO (-2) still means the statement executed.
                    affected += count == Statement.SUCCESS_NO_INFO ? 1 : Math.max(count, 0);
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(sql + CLAIM_FENCE)) {
            for (QueueMutation<T> mutation : mutations) {
                if (mutation.item().hasHeldClaim()) {
                    bindClaimFence(statement, binder.bind(statement, mutation), mutation.item());
                    int count = statement.executeUpdate();
                    if (count == 0) {
                        unapplied.add(mutation.item().getUid());
                    }
                    affected += count;
                }
            }
        }
        return affected;
    }

    private void bindClaimFence(PreparedStatement statement, int index, QueueItem<T> item) throws SQLException {
        bindClaimFence(statement, index, item.getHeldClaimOwner(), item.getHeldClaimUntilEpochSeconds());
    }

    private static void bindClaimFence(PreparedStatement statement, int index, String owner, long claimUntilEpochSeconds)
            throws SQLException {
        statement.setString(index, QueueItemState.CLAIMED.name());
        statement.setString(index + 1, owner);
        statement.setLong(index + 2, claimUntilEpochSeconds);
    }

    /**
     * Binds one mutation's SET and WHERE values.
     */
    @FunctionalInterface
    private interface MutationBinder<T extends Serializable> {
        /**
         * @return Next parameter index.
         */
        int bind(PreparedStatement statement, QueueMutation<T> mutation) throws SQLException;
    }

    private void insertNewItems(Connection connection, List<T> newItems) throws SQLException {
        if (newItems.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(insertSql())) {
            for (T newItem : newItems) {
                bindItem(statement, QueueItem.ready(newItem));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void bindItem(PreparedStatement statement, QueueItem<T> item) throws SQLException {
        statement.setString(1, item.getUid());
        statement.setString(2, item.getState().name());
        statement.setLong(3, item.getNextAttemptAtEpochSeconds());
        statement.setLong(4, item.getClaimedUntilEpochSeconds());
        setNullableString(statement, 5, item.getClaimOwner());
        statement.setLong(6, item.getCreatedAtEpochSeconds());
        statement.setLong(7, item.getUpdatedAtEpochSeconds());
        statement.setInt(8, item.getRetryCount());
        setNullableString(statement, 9, item.getProtocol());
        setNullableString(statement, 10, item.getSessionUid());
        setErrorText(statement, 11, item.getLastError());
        statement.setBytes(12, QueuePayloadCodec.serialize(item.getPayload()));
        setNullableString(statement, 13, nodeId);
    }

    protected QueueItem<T> readItem(ResultSet rs) throws SQLException {
        return readFields(rs, QueueItem.restore(
                rs.getString("queue_uid"),
                rs.getLong("created_epoch"),
                QueuePayloadCodec.deserialize(rs.getBytes("data"))
        ));
    }

    /**
     * Reads a listed row, one whose payload cannot be read included, so such a row does not fail
     * every listing it falls in and can be found, and deleted, by its UID.
     */
    private QueueItem<T> readListedItem(ResultSet rs) throws SQLException {
        try {
            return readItem(rs);
        } catch (QueuePayloadException e) {
            String uid = rs.getString("queue_uid");
            log.warn("Queue item {} listed without its payload, which cannot be read: {}", uid, e.getMessage());
            return readFields(rs, QueueItem.unreadable(uid, rs.getLong("created_epoch")));
        }
    }

    private QueueItem<T> readFields(ResultSet rs, QueueItem<T> item) throws SQLException {
        item.setState(QueueItemState.valueOf(rs.getString("state")));
        item.setNextAttemptAtEpochSeconds(rs.getLong("next_attempt_at"));
        item.setClaimedUntilEpochSeconds(rs.getLong("claimed_until"));
        item.setClaimOwner(rs.getString("claim_owner"));
        item.setUpdatedAtEpochSeconds(rs.getLong("updated_epoch"));
        item.setRetryCount(rs.getInt("retry_count"));
        item.setProtocol(rs.getString("protocol"));
        item.setSessionUid(rs.getString("session_uid"));
        item.setLastError(rs.getString("last_error"));
        item.setOwnerNode(rs.getString("owner_node"));
        return item;
    }

    private List<QueueItem<T>> fetchByUIDs(Connection connection, List<String> uids) throws SQLException {
        return fetchByUIDs(connection, uids, null);
    }

    /**
     * Fetches rows by UID, in the order given.
     *
     * @param unreadable Collects the rows whose payload cannot be read, by UID, with the reason,
     *                   leaving them out; null to fail on them instead.
     */
    private List<QueueItem<T>> fetchByUIDs(Connection connection, List<String> uids, Map<String, String> unreadable)
            throws SQLException {
        if (uids.isEmpty()) {
            return List.of();
        }
        String sql = "SELECT * FROM " + tableName + " WHERE queue_uid IN (" + placeholders(uids.size()) + ")";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < uids.size(); i++) {
                statement.setString(i + 1, uids.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                Map<String, QueueItem<T>> items = new LinkedHashMap<>();
                while (rs.next()) {
                    QueueItem<T> item;
                    try {
                        item = readItem(rs);
                    } catch (QueuePayloadException e) {
                        if (unreadable == null) {
                            throw e;
                        }
                        unreadable.put(rs.getString("queue_uid"), e.getMessage());
                        continue;
                    }
                    items.put(item.getUid(), item);
                }
                List<QueueItem<T>> ordered = new ArrayList<>(uids.size());
                for (String uid : uids) {
                    QueueItem<T> item = items.get(uid);
                    if (item != null) {
                        ordered.add(item);
                    }
                }
                return ordered;
            }
        }
    }

    private String buildWhereClause(QueueListFilter filter) {
        List<String> conditions = new ArrayList<>();
        if (filter.getStates() != null && !filter.getStates().isEmpty()) {
            conditions.add("state IN (" + placeholders(filter.getStates().size()) + ")");
        }
        if (filter.getProtocol() != null) {
            conditions.add("LOWER(protocol) = LOWER(?)");
        }
        if (filter.getMinRetryCount() != null) {
            conditions.add("retry_count >= ?");
        }
        if (filter.getMaxRetryCount() != null) {
            conditions.add("retry_count <= ?");
        }
        if (filter.getAfterUid() != null) {
            // The first condition alone lets the creation time index start at the last item listed.
            conditions.add("created_epoch >= ? AND (created_epoch > ? OR queue_uid > ?)");
        }
        if (filter.getOwnerNode() != null) {
            conditions.add("owner_node = ?");
        }
        if (filter.isUnowned()) {
            conditions.add("owner_node IS NULL");
        }
        if (filter.getSearch() != null) {
            conditions.add("(LOWER(queue_uid) LIKE ? ESCAPE '!' OR LOWER(session_uid) LIKE ? ESCAPE '!')");
        }
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    private int bindFilter(PreparedStatement statement, QueueListFilter filter, int startIndex) throws SQLException {
        int index = startIndex;
        if (filter.getStates() != null && !filter.getStates().isEmpty()) {
            for (QueueItemState state : filter.getStates()) {
                statement.setString(index++, state.name());
            }
        }
        if (filter.getProtocol() != null) {
            statement.setString(index++, filter.getProtocol());
        }
        if (filter.getMinRetryCount() != null) {
            statement.setInt(index++, filter.getMinRetryCount());
        }
        if (filter.getMaxRetryCount() != null) {
            statement.setInt(index++, filter.getMaxRetryCount());
        }
        if (filter.getAfterUid() != null) {
            statement.setLong(index++, filter.getAfterCreatedEpochSeconds());
            statement.setLong(index++, filter.getAfterCreatedEpochSeconds());
            statement.setString(index++, filter.getAfterUid());
        }
        if (filter.getOwnerNode() != null) {
            statement.setString(index++, filter.getOwnerNode());
        }
        if (filter.getSearch() != null) {
            // The text is matched literally: the escape character and LIKE wildcards are escaped.
            String pattern = "%" + filter.getSearch().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            statement.setString(index++, pattern);
            statement.setString(index++, pattern);
        }
        return index;
    }

    private static void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    /**
     * Binds error text, such as a remote server's reply, in a form both databases store.
     */
    private void setErrorText(PreparedStatement statement, int index, String text) throws SQLException {
        setNullableString(statement, index, storedErrorText(text, errorTextRange));
    }

    /**
     * Gets error text in a form a Unicode column of either database stores.
     *
     * @see #storedErrorText(String, TextRange)
     */
    static String storedErrorText(String text) {
        return storedErrorText(text, TextRange.UNICODE);
    }

    /**
     * Drops the NUL characters PostgreSQL text cannot hold, replaces with {@code ?} those the
     * column's character set does not hold, and shortens the text to what a MariaDB TEXT column
     * holds, so a reply carrying any of them does not fail the commit of its outcome.
     */
    static String storedErrorText(String text, TextRange range) {
        if (text == null) {
            return null;
        }
        String stored = text.indexOf('\0') < 0 ? text : text.replace("\0", "");
        int limit = range == TextRange.BMP ? Character.MAX_VALUE : range == TextRange.ASCII ? 0x7F : Character.MAX_CODE_POINT;
        if (stored.codePoints().anyMatch(c -> c > limit)) {
            StringBuilder held = new StringBuilder(stored.length());
            stored.codePoints().forEach(c -> held.appendCodePoint(c > limit ? '?' : c));
            stored = held.toString();
        }
        if (stored.length() <= MAX_ERROR_LENGTH) {
            return stored;
        }
        int end = Character.isHighSurrogate(stored.charAt(MAX_ERROR_LENGTH - 1)) ? MAX_ERROR_LENGTH - 1 : MAX_ERROR_LENGTH;
        return stored.substring(0, end);
    }

    private String validateTableName(String tableName) {
        if (tableName == null || tableName.isEmpty()) {
            throw new IllegalArgumentException("Table name cannot be null or empty");
        }
        if (!tableName.matches("^[a-zA-Z0-9_]+$")) {
            throw new IllegalArgumentException("Table name contains invalid characters: " + tableName);
        }
        return tableName;
    }

    protected static class DBConfig {
        /**
         * Default wait for a pooled connection; a database that is down fails fast instead of
         * holding SMTP sessions for Hikari's default of 30 seconds.
         */
        static final int DEFAULT_CONNECTION_TIMEOUT_MILLIS = 5000;

        /**
         * Default socket timeout; queue statements are short, so a minute without an answer means
         * the database has stopped answering.
         */
        static final int DEFAULT_SOCKET_TIMEOUT_SECONDS = 60;

        private final String jdbcUrl;
        private final String username;
        private final String password;
        private final String tableName;
        private final int maxPoolSize;
        private final String nodeId;
        private final int connectionTimeoutMillis;
        private final int socketTimeoutSeconds;

        protected DBConfig(String jdbcUrl, String username, String password, String tableName, int maxPoolSize) {
            this(jdbcUrl, username, password, tableName, maxPoolSize, null);
        }

        protected DBConfig(String jdbcUrl, String username, String password, String tableName, int maxPoolSize,
                           String nodeId) {
            this(jdbcUrl, username, password, tableName, maxPoolSize, nodeId,
                    DEFAULT_CONNECTION_TIMEOUT_MILLIS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
        }

        protected DBConfig(String jdbcUrl, String username, String password, String tableName, int maxPoolSize,
                           String nodeId, int connectionTimeoutMillis, int socketTimeoutSeconds) {
            this.jdbcUrl = jdbcUrl;
            this.username = username;
            this.password = password;
            this.tableName = tableName;
            this.maxPoolSize = maxPoolSize;
            this.nodeId = nodeId;
            this.connectionTimeoutMillis = connectionTimeoutMillis;
            this.socketTimeoutSeconds = socketTimeoutSeconds;
        }

        /**
         * Reads a SQL backend's connection settings.
         *
         * @param backend  Backend configuration, such as {@code queuePgSQL}.
         * @param jdbcUrl  Default JDBC URL.
         * @param nodeId   Node ID from the queue configuration.
         * @return DBConfig.
         */
        static DBConfig of(BasicConfig backend, String jdbcUrl, String nodeId) {
            return new DBConfig(
                    backend.getStringProperty("jdbcUrl", jdbcUrl),
                    backend.getStringProperty("username", "robin"),
                    backend.getStringProperty("password", ""),
                    backend.getStringProperty("tableName", "queue"),
                    Math.toIntExact(backend.getLongProperty("maxPoolSize", 16L)),
                    nodeId,
                    Math.toIntExact(backend.getLongProperty("connectionTimeoutMillis", (long) DEFAULT_CONNECTION_TIMEOUT_MILLIS)),
                    Math.toIntExact(backend.getLongProperty("socketTimeoutSeconds", (long) DEFAULT_SOCKET_TIMEOUT_SECONDS))
            );
        }
    }
}
