package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.NodeIdentity;
import com.mimecast.robin.main.Config;
import com.zaxxer.hikari.HikariConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Serializable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * PostgreSQL implementation of QueueDatabase.
 * <p>A persistent scheduled work queue backed by PostgreSQL using BYTEA for serialized storage.
 * <p>Configuration is loaded from {@code Config.getServer().getQueue().getMapProperty("queuePgSQL")}.
 *
 * @param <T> Type of items stored in the queue, must be Serializable
 */
public class QueuePgSQL<T extends Serializable> extends SQLQueueDatabase<T> {
    private static final Logger log = LogManager.getLogger(QueuePgSQL.class);

    /**
     * Constructs a new QueuePgSQL instance.
     * <p>Loads configuration including jdbcUrl, username, password, and tableName from queue config.
     */
    public QueuePgSQL() {
        super(getConfig());
    }

    /**
     * Constructs a new QueuePgSQL instance with the given connection details.
     *
     * @param config Connection details.
     */
    QueuePgSQL(DBConfig config) {
        super(config);
    }

    /**
     * Loads PostgreSQL configuration from application config.
     *
     * @return DBConfig with connection details
     */
    private static DBConfig getConfig() {
        BasicConfig queueConfig = Config.getServer().getQueue();
        return DBConfig.of(new BasicConfig(queueConfig.getMapProperty("queuePgSQL")),
                "jdbc:postgresql://localhost:5432/robin",
                NodeIdentity.orEnvironment(queueConfig.getStringProperty("nodeId", "")));
    }

    @Override
    protected String getDatabaseType() {
        return "PostgreSQL";
    }

    @Override
    protected void setSocketTimeout(HikariConfig config, int seconds) {
        // The PostgreSQL driver takes seconds.
        config.addDataSourceProperty("socketTimeout", String.valueOf(seconds));
    }

    @Override
    protected String getSchemaLockTimeoutSQL() {
        return "SET lock_timeout = '" + SCHEMA_LOCK_TIMEOUT_SECONDS + "s'";
    }

    /**
     * Also drops the queue's invalid indexes, left by an index build that failed, so they are built
     * again. One another node is still building is invalid too; dropping it then waits for that
     * build and gives up, leaving it be.
     */
    @Override
    protected void prepareSchemaChanges(Connection connection) throws SQLException {
        super.prepareSchemaChanges(connection);
        List<String> invalid = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT index_class.relname FROM pg_index"
                + " JOIN pg_class index_class ON index_class.oid = pg_index.indexrelid"
                + " WHERE pg_index.indrelid = to_regclass(?) AND NOT pg_index.indisvalid")) {
            statement.setString(1, tableName);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    invalid.add(rs.getString(1));
                }
            }
        }
        Set<String> queueIndexes = getCreateIndexSQL().keySet().stream()
                .map(index -> index.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        for (String index : invalid) {
            if (queueIndexes.contains(index)) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("DROP INDEX CONCURRENTLY IF EXISTS " + index);
                    log.info("Dropped invalid queue index {} to build it again", index);
                } catch (SQLException e) {
                    log.warn("Invalid queue index {} not dropped: {}", index, e.getMessage());
                }
            }
        }
    }

    /**
     * Builds the indexes without blocking writes to the table, as other nodes may be using it.
     * <p>Also orders the due rows no node owns on their own: PostgreSQL does not read rows in an
     * index's order past an {@code IS NULL} condition, as MariaDB does.
     */
    @Override
    protected Map<String, String> getCreateIndexSQL() {
        Map<String, String> indexes = super.getCreateIndexSQL();
        putIndex(indexes, "unowned_due", "(state, next_attempt_at, created_epoch) WHERE owner_node IS NULL");
        indexes.replaceAll((index, sql) -> sql.replace("CREATE INDEX IF NOT EXISTS", "CREATE INDEX CONCURRENTLY IF NOT EXISTS"));
        return indexes;
    }

    /**
     * Finds an index by its name as created, unquoted.
     */
    @Override
    protected boolean hasIndex(Connection connection, String index) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setString(1, index);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    @Override
    protected String getCreateTableSQL() {
        return "CREATE TABLE IF NOT EXISTS " + tableName + " (" +
                "id BIGSERIAL PRIMARY KEY, " +
                "queue_uid VARCHAR(191) NOT NULL UNIQUE, " +
                "state VARCHAR(16) NOT NULL, " +
                "next_attempt_at BIGINT NOT NULL, " +
                "claimed_until BIGINT NOT NULL DEFAULT 0, " +
                "claim_owner VARCHAR(255), " +
                "owner_node VARCHAR(255), " +
                "created_epoch BIGINT NOT NULL, " +
                "updated_epoch BIGINT NOT NULL, " +
                "retry_count INTEGER NOT NULL DEFAULT 0, " +
                "protocol VARCHAR(64), " +
                "session_uid VARCHAR(255), " +
                "last_error TEXT, " +
                "data BYTEA NOT NULL" +
                ")";
    }
}
