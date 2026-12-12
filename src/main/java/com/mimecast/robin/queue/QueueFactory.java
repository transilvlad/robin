package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Factory for creating QueueDatabase instances based on configuration.
 * <p>Selects the appropriate queue backend based on enabled flag in priority order:
 * <ol>
 *   <li>MapDB - if {@code queueMapDB.enabled} is true (default for production)</li>
 *   <li>Redis - if {@code queueRedis.enabled} is true</li>
 *   <li>MariaDB - if {@code queueMariaDB.enabled} is true</li>
 *   <li>PostgreSQL - if {@code queuePgSQL.enabled} is true</li>
 *   <li>InMemory - fallback when all backends are disabled (default for tests)</li>
 * </ol>
 * <p>All production code should use {@link PersistentQueue#getInstance()} which delegates
 * to this factory for backend selection. The InMemory backend provides no persistence and
 * is automatically used when all other backends are disabled, making it ideal for unit tests.
 */
public class QueueFactory {

    private static final Logger log = LogManager.getLogger(QueueFactory.class);

    /**
     * Private constructor to prevent instantiation.
     */
    private QueueFactory() {
        throw new IllegalStateException("Factory class");
    }

    /**
     * Creates and initializes a QueueDatabase instance based on configuration.
     * <p>Backend selection is determined by the enabled flags in the queue configuration:
     * <ul>
     *   <li>If {@code queueMapDB.enabled} is true, returns MapDB implementation</li>
     *   <li>Else if {@code queueRedis.enabled} is true, returns Redis implementation</li>
     *   <li>Else if {@code queueMariaDB.enabled} is true, returns MariaDB implementation</li>
     *   <li>Else if {@code queuePgSQL.enabled} is true, returns PostgreSQL implementation</li>
     *   <li>Else returns InMemory implementation (no persistence)</li>
     * </ul>
     *
     * @param <T> Type of items stored in the queue
     * @return Initialized QueueDatabase instance
     */
    public static <T extends java.io.Serializable> QueueDatabase<T> createQueueDatabase() {
        BasicConfig queueConfig = Config.getServer().getQueue();
        QueueDatabase<T> database;

        // Check for MapDB configuration and enabled flag
        if (queueConfig.getMap().containsKey("queueMapDB")) {
            BasicConfig mapDBConfig = new BasicConfig(queueConfig.getMapProperty("queueMapDB"));
            if (mapDBConfig.getBooleanProperty("enabled", true)) {
                String queueFile = mapDBConfig.getStringProperty("queueFile", "/usr/local/robin/relayQueue.db");
                int concurrencyScale = Math.toIntExact(mapDBConfig.getLongProperty("concurrencyScale", 32L));
                boolean validateOnStartup = mapDBConfig.getBooleanProperty("validateOnStartup", true);
                int maxValidationEntries = Math.toIntExact(mapDBConfig.getLongProperty("maxValidationEntries", 100L));
                try {
                    QueueDiskSpaceGuard.requireWritableQueueSpace(java.nio.file.Path.of(queueFile));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("MapDB queue startup aborted: " + e.getMessage(), e);
                }
                log.info("Using MapDB queue backend with config file: {}", queueFile);
                database = new MapDBQueueDatabase<>(new java.io.File(queueFile), concurrencyScale,
                        validateOnStartup, maxValidationEntries);
                return initialize(database, queueConfig);
            }
        }

        // Check for Redis configuration and enabled flag
        if (queueConfig.getMap().containsKey("queueRedis")) {
            BasicConfig redisConfig = new BasicConfig(queueConfig.getMapProperty("queueRedis"));
            if (redisConfig.getBooleanProperty("enabled", false)) {
                log.info("Using Redis queue backend");
                database = new RedisQueueDatabase<>();
                return initialize(database, queueConfig);
            }
        }

        // Check for MariaDB configuration and enabled flag
        if (queueConfig.getMap().containsKey("queueMariaDB")) {
            BasicConfig mariaDBConfig = new BasicConfig(queueConfig.getMapProperty("queueMariaDB"));
            if (mariaDBConfig.getBooleanProperty("enabled", false)) {
                log.info("Using MariaDB queue backend");
                database = new QueueMariaDB<>();
                return initialize(database, queueConfig);
            }
        }

        // Check for PostgreSQL configuration and enabled flag
        if (queueConfig.getMap().containsKey("queuePgSQL")) {
            BasicConfig pgSQLConfig = new BasicConfig(queueConfig.getMapProperty("queuePgSQL"));
            if (pgSQLConfig.getBooleanProperty("enabled", false)) {
                log.info("Using PostgreSQL queue backend");
                database = new QueuePgSQL<>();
                return initialize(database, queueConfig);
            }
        }

        // Fall back to in-memory database when all backends are disabled (typically for tests)
        log.info("All queue backends disabled, using in-memory queue database");
        database = new InMemoryQueueDatabase<>();
        return initialize(database, queueConfig);
    }

    /**
     * Initializes the selected queue and warns when its configuration asks for what it ignores.
     */
    private static <T extends java.io.Serializable> QueueDatabase<T> initialize(QueueDatabase<T> database,
                                                                               BasicConfig queueConfig) {
        database.initialize();
        String warning = ignoredNodeId(queueConfig.getStringProperty("nodeId", ""), database);
        if (warning == null) {
            warning = missingNodeId(database);
        }
        if (warning != null) {
            log.warn(warning);
        }
        return database;
    }

    /**
     * Explains a missing {@code queue.nodeId} on a MariaDB or PostgreSQL queue table other nodes
     * own rows in: the rows this node queues have no owner, so any node may claim them, though
     * their message files are only on this node.
     *
     * @return The warning, or null when the node ID is set or no node owns a row.
     */
    static String missingNodeId(QueueDatabase<?> database) {
        if (database.getNodeId() != null || !(database instanceof SQLQueueDatabase<?> sql)) {
            return null;
        }
        try {
            if (!sql.hasNodeOwnedRows()) {
                return null;
            }
        } catch (RuntimeException e) {
            log.warn("Queue row owners not checked: {}", e.getMessage());
            return null;
        }
        return "queue.nodeId is not set, but other nodes own rows of this " + database.getBackendName()
                + " queue: the rows this node queues have no owner, so other nodes may claim them though their"
                + " message files are only here; give every node sharing the queue its own queue.nodeId";
    }

    /**
     * Explains a {@code queue.nodeId} the queue ignores, as only MariaDB and PostgreSQL queues
     * scope their rows to a node.
     *
     * @return The warning, or null when the node ID is unset or used.
     */
    static String ignoredNodeId(String nodeId, QueueDatabase<?> database) {
        if (nodeId == null || nodeId.isBlank() || database.getNodeId() != null) {
            return null;
        }
        String hint = database instanceof RedisQueueDatabase
                ? "give each node its own queueRedis.queueKey instead"
                : "this queue belongs to one node; only MariaDB and PostgreSQL queues are shared between nodes";
        return "queue.nodeId " + nodeId.trim() + " is ignored by the " + database.getBackendName() + " queue: " + hint;
    }
}
