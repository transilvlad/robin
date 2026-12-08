package com.mimecast.robin.smtp.audit;

import com.google.gson.Gson;
import com.mimecast.robin.config.server.SecurityRecordConfig.PgsqlConfig;
import com.mimecast.robin.db.SharedDataSource;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PostgreSQL sink with Robin-owned, monthly-partitioned table management.
 * <p>Schema and partition DDL run once per process (and again after a failure) under a
 * transaction-scoped advisory lock, so several Robin instances can share one database.
 */
public final class PostgresSecurityRecordSink implements SecurityRecordSink {
    private static final Gson GSON = new Gson();
    private static final DateTimeFormatter PARTITION_FORMAT = DateTimeFormatter.ofPattern("uuuuMM");
    private static final int MAX_LOCK_WAIT_MILLIS = 2000;
    private static final String COLUMNS = "recorded_at, record_id, session_uid, message_id, protocol, direction, "
            + "policy, outcome, smtp_status, request_ids, message_bytes, duration_ms, record_version, details";

    private final String tableName;
    private final int retentionMonths;
    private final int timeoutMillis;
    private final HikariDataSource dataSource;
    private final Set<YearMonth> partitions = ConcurrentHashMap.newKeySet();
    private volatile boolean schemaReady;

    public PostgresSecurityRecordSink(PgsqlConfig config) {
        config.validate();
        tableName = config.getTableName();
        retentionMonths = config.getRetentionMonths();
        timeoutMillis = config.getWriteTimeoutMillis();
        dataSource = SharedDataSource.getDataSource("RobinSecurityRecordPool",
                config.getJdbcUrl(), config.getUsername(), config.getPassword(), config.getMaxPoolSize(),
                timeoutMillis, -1);
    }

    @Override
    public void persist(List<SecurityRecordOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        Set<YearMonth> months = new TreeSet<>();
        for (SecurityRecordOperation operation : operations) months.add(month(operation.record()));

        try (Connection connection = open()) {
            ensureSchema(connection, months);
            inTransaction(connection, () -> {
                write(connection, operations, SecurityRecordOperation.Type.INSERT, insertSql(tableName));
                write(connection, operations, SecurityRecordOperation.Type.COMPLETE, upsertSql(tableName));
            });
        } catch (SQLException | RuntimeException failure) {
            // The table or a partition may have been dropped externally; re-check on the next write.
            schemaReady = false;
            partitions.clear();
            throw failure;
        }
    }

    @Override
    public void maintain() throws SQLException {
        YearMonth current = YearMonth.now(ZoneOffset.UTC);
        try (Connection connection = open()) {
            ensureSchema(connection, Set.of(current, current.plusMonths(1)));
            inTransaction(connection, () -> {
                lock(connection);
                prunePartitions(connection, current.minusMonths(retentionMonths));
            });
        }
    }

    private Connection open() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            connection.setNetworkTimeout(Runnable::run, timeoutMillis);
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    private void ensureSchema(Connection connection, Set<YearMonth> months) throws SQLException {
        if (schemaReady && partitions.containsAll(months)) return;
        inTransaction(connection, () -> {
            lock(connection);
            if (!schemaReady) {
                execute(connection, createTableSql(tableName));
                validateSchema(connection);
                execute(connection, "CREATE INDEX IF NOT EXISTS " + tableName + "_session_idx ON "
                        + tableName + " (session_uid, recorded_at)");
                execute(connection, "CREATE INDEX IF NOT EXISTS " + tableName + "_message_idx ON "
                        + tableName + " (message_id, recorded_at)");
            }
            for (YearMonth month : months) {
                if (!partitions.contains(month)) execute(connection, createPartitionSql(tableName, month));
            }
        });
        schemaReady = true;
        partitions.addAll(months);
    }

    private void lock(Connection connection) throws SQLException {
        // Bound waits on DDL locks so a long reader cannot queue inserts behind a pending ACCESS EXCLUSIVE lock.
        execute(connection, "SET LOCAL lock_timeout = " + Math.min(timeoutMillis, MAX_LOCK_WAIT_MILLIS));
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, "robin.security_record." + tableName);
            statement.executeQuery().close();
        }
    }

    private void validateSchema(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT relkind FROM pg_class WHERE oid = to_regclass(?)")) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, tableName);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !"p".equals(result.getString(1))) {
                    throw new SQLException("Security record table " + tableName
                            + " exists but is not range-partitioned; it was not replaced");
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + tableName + " LIMIT 0")) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.executeQuery().close();
        } catch (SQLException failure) {
            if ("42703".equals(failure.getSQLState())) {
                throw new SQLException("Security record table " + tableName
                        + " has an incompatible schema; it was not replaced", failure.getSQLState(), failure);
            }
            throw failure;
        }
    }

    private void prunePartitions(Connection connection, YearMonth cutoff) throws SQLException {
        String prefix = tableName + "_p_";
        List<String> expired = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT child.relname FROM pg_inherits "
                        + "JOIN pg_class child ON pg_inherits.inhrelid = child.oid "
                        + "WHERE pg_inherits.inhparent = to_regclass(?)")) {
            query.setQueryTimeout(queryTimeoutSeconds());
            query.setString(1, tableName);
            try (ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    String name = result.getString(1);
                    String suffix = name.startsWith(prefix) ? name.substring(prefix.length()) : "";
                    if (suffix.matches("[0-9]{6}") && YearMonth.parse(suffix, PARTITION_FORMAT).isBefore(cutoff)) {
                        expired.add(name);
                    }
                }
            }
        }
        for (String name : expired) execute(connection, "DROP TABLE IF EXISTS " + identifier(name));
    }

    private void write(Connection connection, List<SecurityRecordOperation> operations,
                       SecurityRecordOperation.Type type, String sql) throws SQLException {
        if (operations.stream().noneMatch(operation -> operation.type() == type)) return;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            for (SecurityRecordOperation operation : operations) {
                if (operation.type() != type) continue;
                bind(statement, operation.record());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void bind(PreparedStatement statement, SecurityRecord record) throws SQLException {
        statement.setObject(1, OffsetDateTime.ofInstant(record.recordedAt(), ZoneOffset.UTC));
        statement.setObject(2, record.recordId());
        statement.setString(3, record.sessionUid());
        statement.setString(4, record.messageId());
        statement.setString(5, record.protocol());
        statement.setString(6, record.direction());
        statement.setString(7, record.policy());
        statement.setString(8, record.outcome());
        if (record.smtpStatus() == null) statement.setNull(9, Types.SMALLINT);
        else statement.setInt(9, record.smtpStatus());
        statement.setString(10, GSON.toJson(record.requestIds()));
        statement.setLong(11, record.messageBytes());
        statement.setLong(12, record.durationMillis());
        statement.setString(13, record.detailsJson());
    }

    static String createTableSql(String tableName) {
        return "CREATE TABLE IF NOT EXISTS " + tableName + " ("
                + "recorded_at TIMESTAMPTZ NOT NULL,"
                + "record_id UUID NOT NULL,"
                + "session_uid VARCHAR(255) NOT NULL,"
                + "message_id VARCHAR(255) NOT NULL,"
                + "protocol VARCHAR(16) NOT NULL,"
                + "direction VARCHAR(16) NOT NULL,"
                + "policy VARCHAR(128) NOT NULL,"
                + "outcome VARCHAR(32) NOT NULL,"
                + "smtp_status SMALLINT,"
                + "request_ids JSONB NOT NULL,"
                + "message_bytes BIGINT NOT NULL,"
                + "duration_ms BIGINT NOT NULL,"
                + "record_version INTEGER NOT NULL,"
                + "details JSONB NOT NULL,"
                + "PRIMARY KEY (recorded_at, record_id)"
                + ") PARTITION BY RANGE (recorded_at)";
    }

    static String createPartitionSql(String tableName, YearMonth month) {
        String start = month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        String end = month.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        return "CREATE TABLE IF NOT EXISTS " + tableName + "_p_" + PARTITION_FORMAT.format(month)
                + " PARTITION OF " + tableName + " FOR VALUES FROM ('" + start + "') TO ('" + end + "')";
    }

    static String insertSql(String tableName) {
        return "INSERT INTO " + tableName + " (" + COLUMNS + ") VALUES "
                + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, 1, ?::jsonb) "
                + "ON CONFLICT (recorded_at, record_id) DO NOTHING";
    }

    static String upsertSql(String tableName) {
        return "INSERT INTO " + tableName + " (" + COLUMNS + ") VALUES "
                + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, 1, ?::jsonb) "
                + "ON CONFLICT (recorded_at, record_id) DO UPDATE SET protocol = EXCLUDED.protocol, "
                + "policy = EXCLUDED.policy, outcome = EXCLUDED.outcome, smtp_status = EXCLUDED.smtp_status, "
                + "request_ids = EXCLUDED.request_ids, message_bytes = EXCLUDED.message_bytes, "
                + "duration_ms = EXCLUDED.duration_ms, details = EXCLUDED.details";
    }

    private static YearMonth month(SecurityRecord record) {
        return YearMonth.from(record.recordedAt().atZone(ZoneOffset.UTC));
    }

    private void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.execute(sql);
        }
    }

    private static void inTransaction(Connection connection, SqlWork work) throws SQLException {
        try {
            work.run();
            connection.commit();
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    private int queryTimeoutSeconds() {
        return Math.max(1, (timeoutMillis + 999) / 1000);
    }

    private static String identifier(String name) {
        if (!name.matches("[a-z_][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Invalid PostgreSQL identifier");
        }
        return "\"" + name + "\"";
    }

    @FunctionalInterface
    private interface SqlWork {
        void run() throws SQLException;
    }
}