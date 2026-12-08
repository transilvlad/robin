package com.mimecast.robin.smtp.audit;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SecurityRecordWriterTest {
    @TempDir
    Path directory;

    private RecordingSink sink;
    private ConnectionMock connection;
    private MessageEnvelope envelope;

    @BeforeEach
    void start() {
        connection = new ConnectionMock(new StringBuilder());
        envelope = new MessageEnvelope().setMail("private-local-part@example.net")
                .setRcpts(List.of("recipient-local-part@example.org"));
        connection.getSession().addEnvelope(envelope);
        sink = new RecordingSink();
    }

    @AfterEach
    void stop() throws Exception {
        SecurityRecordWriter.setSinkForTests(null);
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void disabledByDefault() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        SecurityRecordWriter.start();

        assertTrue(SecurityRecordWriter.begin(connection, envelope, "data"));
        assertNull(connection.getPendingSecurityRecord());
    }

    @Test
    void deferAndRejectRefuseBeforeProcessingWhenDatabaseWriteFails() throws Exception {
        for (String action : List.of("defer", "reject")) {
            configure(action);
            sink.fail.set(true);
            SecurityRecordWriter.setSinkForTests(sink);

            assertFalse(SecurityRecordWriter.begin(connection, envelope, "data"));
            assertTrue(connection.isSmtpResponseSent());
            assertTrue(connection.getOutput().contains(action.equals("defer") ? "451 4.3.0" : "550 5.3.0"));
            assertNull(connection.getPendingSecurityRecord());
            connection.resetSmtpResponseSent();
        }
    }

    @Test
    void strictModeRefusesAfterShutdown() throws Exception {
        configure("defer");
        SecurityRecordWriter.setSinkForTests(sink);
        SecurityRecordWriter.close();

        assertFalse(SecurityRecordWriter.begin(connection, envelope, "data"));
        assertTrue(connection.getOutput().contains("451 4.3.0"));
    }

    @Test
    void continueWritesOnlyTheFinalOutcomeAndRetriesOnce() throws Exception {
        configure("continue");
        sink.failuresRemaining.set(1);
        SecurityRecordWriter.setSinkForTests(sink);

        assertTrue(SecurityRecordWriter.begin(connection, envelope, "data"));
        assertFalse(connection.isSmtpResponseSent());
        assertTrue(sink.operations.isEmpty());

        connection.recordMessageOutcome(envelope, "data", "accepted", true, 120, 9);

        assertTrue(sink.completed.await(5, TimeUnit.SECONDS));
        assertEquals(1, sink.operations.size());
        assertEquals(SecurityRecordOperation.Type.COMPLETE, sink.operations.get(0).type());
    }

    @Test
    void continueKeepsMailFlowingWhenDatabaseIsDown() throws Exception {
        configure("continue");
        sink.fail.set(true);
        SecurityRecordWriter.setSinkForTests(sink);

        assertTrue(SecurityRecordWriter.begin(connection, envelope, "data"));
        connection.recordMessageOutcome(envelope, "data", "accepted", true, 120, 9);

        assertFalse(connection.isSmtpResponseSent());
        assertTrue(sink.called.await(2, TimeUnit.SECONDS));
    }

    @Test
    void strictRecordIsCompletedWithFinalOutcomeWithoutAddressLocalParts() throws Exception {
        configure("defer");
        SecurityRecordWriter.setSinkForTests(sink);

        assertTrue(SecurityRecordWriter.begin(connection, envelope, "data"));
        assertEquals(1, sink.operations.size());
        connection.recordMessageOutcome(envelope, "data", "accepted", true, 120, 9);

        assertTrue(sink.completed.await(2, TimeUnit.SECONDS));
        assertEquals(2, sink.operations.size());
        assertEquals(SecurityRecordOperation.Type.INSERT, sink.operations.get(0).type());
        assertEquals(SecurityRecordOperation.Type.COMPLETE, sink.operations.get(1).type());
        SecurityRecord complete = sink.operations.get(1).record();
        assertEquals(sink.operations.get(0).record().recordId(), complete.recordId());
        assertEquals("accepted", complete.outcome());
        assertTrue(complete.detailsJson().contains("example.net"));
        assertFalse(complete.detailsJson().contains("private-local-part"));
        assertFalse(complete.detailsJson().contains("recipient-local-part"));
    }

    @Test
    void completionToleratesHostileScannerValues() throws Exception {
        configure("continue");
        SecurityRecordWriter.setSinkForTests(sink);
        Map<String, Object> symbols = new LinkedHashMap<>();
        for (int i = 0; i < 20; i++) symbols.put("SYM_" + i, (double) i);
        symbols.put("BAD", Double.NaN);
        Map<String, Object> scan = new LinkedHashMap<>();
        scan.put("scanner", "rspamd");
        scan.put("score", Double.POSITIVE_INFINITY);
        scan.put("policy", "p".repeat(500) + "\u0000");
        scan.put("symbols", symbols);
        envelope.addScanResult(scan);
        connection.getSession().setUID("u".repeat(600));

        assertTrue(SecurityRecordWriter.begin(connection, envelope, "data"));
        connection.recordMessageOutcome(envelope, "data", "accepted", true, 120, 9);

        assertTrue(sink.completed.await(2, TimeUnit.SECONDS));
        SecurityRecord record = sink.operations.get(0).record();
        assertEquals(255, record.sessionUid().length());
        assertEquals(128, record.policy().length());
        assertFalse(record.detailsJson().contains("NaN"));
        assertFalse(record.detailsJson().contains("Infinity"));
        assertFalse(record.detailsJson().contains("\\u0000"));
        assertTrue(record.detailsJson().contains("SYM_19"));
        assertFalse(record.detailsJson().contains("\"SYM_9\""));
    }

    private void configure(String onFailure) throws Exception {
        Path server = directory.resolve("server.json5");
        Files.writeString(server, """
                {
                  securityRecord: {
                    onFailure: "%s",
                    pgsql: {
                      enabled: true,
                      jdbcUrl: "jdbc:postgresql://localhost:5432/robin",
                      username: "robin",
                      password: "test",
                      tableName: "security_record_test",
                      retentionMonths: 12,
                      writeTimeoutMillis: 1000
                    }
                  }
                }
                """.formatted(onFailure));
        Config.initServer(server.toString());
    }

    private static final class RecordingSink implements SecurityRecordSink {
        private final List<SecurityRecordOperation> operations = new ArrayList<>();
        private final AtomicBoolean fail = new AtomicBoolean();
        private final AtomicInteger failuresRemaining = new AtomicInteger();
        private final CountDownLatch called = new CountDownLatch(1);
        private final CountDownLatch completed = new CountDownLatch(1);

        @Override
        public synchronized void persist(List<SecurityRecordOperation> batch) throws SQLException {
            called.countDown();
            if (fail.get() || failuresRemaining.getAndDecrement() > 0) {
                throw new SQLException("database unavailable");
            }
            operations.addAll(batch);
            if (batch.stream().anyMatch(operation ->
                    operation.type() == SecurityRecordOperation.Type.COMPLETE)) {
                completed.countDown();
            }
        }
    }
}