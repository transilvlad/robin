package com.mimecast.robin.smtp.audit;

import com.mimecast.robin.config.server.SecurityRecordConfig;
import com.mimecast.robin.config.server.SecurityRecordConfig.PgsqlConfig;
import com.mimecast.robin.db.SharedDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs against a disposable PostgreSQL database.
 * <p>Set POSTGRES_TEST_ENABLED=true and POSTGRES_TEST_URL, POSTGRES_TEST_USER, POSTGRES_TEST_PASSWORD.
 */
@EnabledIfEnvironmentVariable(named = "POSTGRES_TEST_ENABLED", matches = "true")
class PostgresSecurityRecordSinkDatabaseTest {
    private static final String TABLE = "security_record_it";

    @BeforeAll
    static void clean() throws SQLException {
        execute("DROP TABLE IF EXISTS " + TABLE + " CASCADE", "DROP TABLE IF EXISTS security_record_plain");
    }

    @AfterAll
    static void close() throws SQLException {
        SharedDataSource.close();
        clean();
    }

    @Test
    void createsSchemaUpsertsAndPrunes() throws Exception {
        PostgresSecurityRecordSink sink = new PostgresSecurityRecordSink(config(TABLE));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Callable<Void>> first = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            first.add(() -> {
                new PostgresSecurityRecordSink(config(TABLE)).persist(
                        List.of(new SecurityRecordOperation(SecurityRecordOperation.Type.COMPLETE, record("accepted"))));
                return null;
            });
        }
        for (Future<Void> future : pool.invokeAll(first)) future.get();
        pool.shutdown();
        assertEquals(4, count("SELECT count(*) FROM " + TABLE));

        SecurityRecord pending = record("processing");
        sink.persist(List.of(new SecurityRecordOperation(SecurityRecordOperation.Type.INSERT, pending)));
        SecurityRecord done = new SecurityRecord(pending.recordId(), pending.recordedAt(), pending.sessionUid(),
                pending.messageId(), "smtp", pending.direction(), "default", "perm_rejected", 550, List.of("r1"),
                10, 20, "{\"record_version\":1}");
        sink.persist(List.of(new SecurityRecordOperation(SecurityRecordOperation.Type.COMPLETE, done)));
        assertEquals(1, count("SELECT count(*) FROM " + TABLE + " WHERE record_id = '" + pending.recordId()
                + "' AND outcome = 'perm_rejected' AND smtp_status = 550 AND request_ids ? 'r1'"));
        assertEquals(5, count("SELECT count(*) FROM " + TABLE));

        YearMonth old = YearMonth.now(ZoneOffset.UTC).minusMonths(24);
        execute(PostgresSecurityRecordSink.createPartitionSql(TABLE, old));
        sink.maintain();
        assertEquals(0, count("SELECT count(*) FROM pg_class WHERE relname = '" + TABLE + "_p_"
                + String.format("%d%02d", old.getYear(), old.getMonthValue()) + "'"));
        YearMonth next = YearMonth.now(ZoneOffset.UTC).plusMonths(1);
        assertEquals(1, count("SELECT count(*) FROM pg_class WHERE relname = '" + TABLE + "_p_"
                + String.format("%d%02d", next.getYear(), next.getMonthValue()) + "'"));
    }

    @Test
    void refusesToUseUnpartitionedTable() throws Exception {
        execute("CREATE TABLE security_record_plain (id INTEGER)");
        PostgresSecurityRecordSink sink = new PostgresSecurityRecordSink(config("security_record_plain"));

        SQLException failure = assertThrows(SQLException.class, () -> sink.persist(
                List.of(new SecurityRecordOperation(SecurityRecordOperation.Type.COMPLETE, record("accepted")))));
        assertTrue(failure.getMessage().contains("not range-partitioned"));
        assertEquals(1, count("SELECT count(*) FROM pg_class WHERE relname = 'security_record_plain'"));
    }

    private static SecurityRecord record(String outcome) {
        return new SecurityRecord(UUID.randomUUID(), Instant.now().truncatedTo(ChronoUnit.MICROS), "session",
                "<id@example.net>", "esmtp", "inbound", "", outcome, null, List.of(), 0, 0, "{}");
    }

    private static PgsqlConfig config(String table) {
        return new SecurityRecordConfig(Map.of("pgsql", Map.of(
                "enabled", true,
                "jdbcUrl", System.getenv("POSTGRES_TEST_URL"),
                "username", System.getenv("POSTGRES_TEST_USER"),
                "password", System.getenv("POSTGRES_TEST_PASSWORD"),
                "tableName", table,
                "maxPoolSize", 4,
                "writeTimeoutMillis", 5000))).getPgsql();
    }

    private static long count(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static void execute(String... sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String each : sql) statement.execute(each);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(System.getenv("POSTGRES_TEST_URL"),
                System.getenv("POSTGRES_TEST_USER"), System.getenv("POSTGRES_TEST_PASSWORD"));
    }
}