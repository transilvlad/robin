package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.NodeIdentity;
import com.mimecast.robin.main.Config;
import com.zaxxer.hikari.HikariConfig;

import java.io.Serializable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * MariaDB implementation of QueueDatabase.
 * <p>A persistent scheduled work queue backed by MariaDB using LONGBLOB for serialized storage.
 * <p>Configuration is loaded from {@code Config.getServer().getQueue().getMapProperty("queueMariaDB")}.
 *
 * @param <T> Type of items stored in the queue, must be Serializable
 */
public class QueueMariaDB<T extends Serializable> extends SQLQueueDatabase<T> {

    /**
     * Constructs a new QueueMariaDB instance.
     * <p>Loads configuration including jdbcUrl, username, password, and tableName from queue config.
     */
    public QueueMariaDB() {
        super(getConfig());
    }

    /**
     * Constructs a new QueueMariaDB instance with the given connection details.
     *
     * @param config Connection details.
     */
    QueueMariaDB(DBConfig config) {
        super(config);
    }

    /**
     * Loads MariaDB configuration from application config.
     *
     * @return DBConfig with connection details
     */
    private static DBConfig getConfig() {
        BasicConfig queueConfig = Config.getServer().getQueue();
        return DBConfig.of(new BasicConfig(queueConfig.getMapProperty("queueMariaDB")),
                "jdbc:mariadb://localhost:3306/robin",
                NodeIdentity.orEnvironment(queueConfig.getStringProperty("nodeId", "")));
    }

    @Override
    protected String getDatabaseType() {
        return "MariaDB";
    }

    @Override
    HikariConfig poolConfig() {
        HikariConfig config = super.poolConfig();
        // A server logging statements (binlog_format=STATEMENT) refuses bulk inserts, so a batch inserts row by row.
        config.addDataSourceProperty("useBulkStmtsForInserts", "false");
        return config;
    }

    @Override
    protected void setSocketTimeout(HikariConfig config, int seconds) {
        // The MariaDB driver takes milliseconds.
        config.addDataSourceProperty("socketTimeout", String.valueOf(seconds * 1000L));
    }

    @Override
    protected String getSchemaLockTimeoutSQL() {
        return "SET SESSION lock_wait_timeout = " + SCHEMA_LOCK_TIMEOUT_SECONDS;
    }

    @Override
    protected String getCreateTableSQL() {
        return "CREATE TABLE IF NOT EXISTS " + tableName + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "queue_uid VARCHAR(191) NOT NULL UNIQUE, " +
                "state VARCHAR(16) NOT NULL, " +
                "next_attempt_at BIGINT NOT NULL, " +
                "claimed_until BIGINT NOT NULL DEFAULT 0, " +
                "claim_owner VARCHAR(255) NULL, " +
                "owner_node VARCHAR(255) NULL, " +
                "created_epoch BIGINT NOT NULL, " +
                "updated_epoch BIGINT NOT NULL, " +
                "retry_count INT NOT NULL DEFAULT 0, " +
                "protocol VARCHAR(64) NULL, " +
                "session_uid VARCHAR(255) NULL, " +
                "last_error TEXT NULL, " +
                "data LONGBLOB NOT NULL" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    }

    @Override
    protected int maxIdentifierLength() {
        return 64;
    }

    @Override
    protected boolean hasIndex(Connection connection, String index) throws SQLException {
        String sql = "SELECT 1 FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ? LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, index);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Reads the character set of the {@code last_error} column, as a table created before Robin
     * declared utf8mb4 has its database's default, such as latin1.
     */
    @Override
    protected TextRange errorTextRange(Connection connection) throws SQLException {
        String sql = "SELECT CHARACTER_SET_NAME FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'last_error'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            try (ResultSet rs = statement.executeQuery()) {
                return textRange(rs.next() ? rs.getString(1) : null);
            }
        }
    }

    /**
     * @param charset MariaDB character set, or null when not known.
     * @return Characters it holds, all of them when not known.
     */
    static TextRange textRange(String charset) {
        if (charset == null || charset.equalsIgnoreCase("utf8mb4")) {
            return TextRange.UNICODE;
        }
        return charset.equalsIgnoreCase("utf8") || charset.equalsIgnoreCase("utf8mb3") ? TextRange.BMP : TextRange.ASCII;
    }
}
