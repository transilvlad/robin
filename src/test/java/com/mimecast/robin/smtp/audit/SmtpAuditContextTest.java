package com.mimecast.robin.smtp.audit;

import com.mimecast.robin.metrics.MetricsRegistry;
import com.google.gson.Gson;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.session.Session;
import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class SmtpAuditContextTest {

    @AfterEach
    void tearDown() {
        MetricsRegistry.register(null, null);
    }

    @Test
    void recordMessageAndConnection_incrementBoundedOutcomeMetrics() {
        PrometheusMeterRegistry testRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(testRegistry, null);

        Session session = new Session();
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .addRcpt("first@example.net");
        SmtpAuditContext context = new SmtpAuditContext("smtp");

        context.recordResponse("250 accepted".getBytes(StandardCharsets.US_ASCII));
        context.recordMessage(session, envelope, "data", "accepted", true, 100, 5);
        context.setTerminationReason("quit");
        context.recordConnection(session);

        Counter messageCounter = testRegistry.find("robin.email.message.outcome")
                .tag("outcome", "accepted")
                .tag("protocol", "data")
                .counter();
        assertNotNull(messageCounter, "Message outcome metric should be recorded");
        assertEquals(1.0, messageCounter.count(), 0.001);

        Counter connectionCounter = testRegistry.find("robin.email.connection.outcome")
                .tag("listener", "smtp")
                .tag("termination_reason", "quit")
                .counter();
        assertNotNull(connectionCounter, "Connection outcome metric should be recorded");
        assertEquals(1.0, connectionCounter.count(), 0.001);
    }

    @Test
    void recordMessage_tracksAcceptedAndRejectedOutcomesWithoutAddresses() {
        Session session = new Session();
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .addRcpt("first@example.net")
                .addRcpt("second@example.net");
        SmtpAuditContext context = new SmtpAuditContext("smtp");

        context.recordResponse("250 2.0.0 accepted".getBytes(StandardCharsets.US_ASCII));
        context.recordMessage(session, envelope, "data", "accepted", true, 123, 4);
        context.recordResponse("451 4.3.2 deferred".getBytes(StandardCharsets.US_ASCII));
        context.recordMessage(session, envelope, "data", "accepted", false, 45, 2);

        assertEquals(1, context.getAcceptedMessages());
        assertEquals(1, context.getRejectedMessages());
        assertEquals(168, context.getMessageBytes());
        assertEquals(451, context.getLastSmtpStatus());
    }

    @Test
    void recordResponse_ignoresNonStatusPayload() {
        SmtpAuditContext context = new SmtpAuditContext("smtp");

        context.recordResponse("not an SMTP response".getBytes(StandardCharsets.US_ASCII));

        assertEquals(0, context.getLastSmtpStatus());
    }

    @Test
    void setException_recordsBoundedTerminationReason() {
        SmtpAuditContext context = new SmtpAuditContext("submission");

        context.recordCommand();
        context.setException(new IllegalStateException("failure"));

        assertEquals(1, context.getCommandCount());
        assertEquals("exception", context.getTerminationReason());
    }

    @Test
    void auditRecords_areStructuredAndExcludeAddressLocalParts() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        CapturingAppender appender = new CapturingAppender();
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            Session session = new Session();
            session.setFriendAddr("192.0.2.1");
            session.setFriendRdns("mail.example.net");
            MessageEnvelope envelope = new MessageEnvelope()
                    .setMail("private-sender@example.com")
                    .addRcpt("private-recipient@example.net");
            session.addEnvelope(envelope);
            SmtpAuditContext context = new SmtpAuditContext("smtp");

            context.recordResponse("250 accepted".getBytes(StandardCharsets.US_ASCII));
            context.recordMessage(session, envelope, "data", "accepted", true, 100, 5);
            context.setTerminationReason("quit");
            context.recordConnection(session);
            context.recordConnection(session);

            assertEquals(2, appender.messages().size());
            String messageRecord = appender.messages().get(0);
            assertTrue(messageRecord.startsWith("event=message_outcome "));
            assertTrue(messageRecord.contains("outcome=accepted"));
            assertTrue(messageRecord.contains("sender_domain=example.com"));
            assertTrue(messageRecord.contains("recipient_domains=example.net"));
            assertFalse(messageRecord.contains("private-sender"));
            assertFalse(messageRecord.contains("private-recipient"));

            String connectionRecord = appender.messages().get(1);
            assertTrue(connectionRecord.startsWith("event=connection_outcome "));
            assertTrue(connectionRecord.contains("remote_ip=192.0.2.1"));
            assertTrue(connectionRecord.contains("termination_reason=quit"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void auditRecords_reportTlsOnceNegotiatedNotWhenEnabled() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        CapturingAppender appender = new CapturingAppender();
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            Session session = new Session().setTls(true);
            new SmtpAuditContext("submission").recordConnection(session);
            assertTrue(appender.messages().get(0).contains(" tls=false "));
            assertTrue(SecurityRecord.pending(session, null, "data").detailsJson().contains("\"tls\":false"));

            // As STARTTLS leaves the session, on a listener that TLS is not enabled for from the start.
            session.setTls(false).setStartTls(true);
            new SmtpAuditContext("submission").recordConnection(session);
            assertTrue(appender.messages().get(1).contains(" tls=true "));
            assertTrue(SecurityRecord.pending(session, null, "data").detailsJson().contains("\"tls\":true"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void messageOutcome_includesBoundedScannerResultAndFinalMailDisposition() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        CapturingAppender appender = new CapturingAppender();
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            MessageEnvelope envelope = new MessageEnvelope()
                    .setMail("sender@example.com")
                    .addRcpt("recipient@example.net")
                    .addScanResult(Map.of(
                            "scanner", "external-check",
                            "request_id", "8ca09f1a-11c1-4f3e-bfc8-34164db1df09",
                            "policy", "local",
                            "mode", "enforce",
                            "state", "failed",
                            "handling", "continued_without_verdict",
                            "error", Map.of("code", "scanner_overloaded", "type", "HttpStatusException",
                                    "http_status", 429),
                            "action", "none"));
            SmtpAuditContext context = new SmtpAuditContext("smtp");

            context.recordResponse("250 accepted".getBytes(StandardCharsets.US_ASCII));
            context.recordMessage(new Session(), envelope, "data", "accepted", true, 100, 5);

            String messageRecord = appender.messages().getFirst();
            assertTrue(messageRecord.contains("outcome=accepted"));
            assertTrue(messageRecord.contains("smtp_status=250"));
            assertTrue(messageRecord.contains("scanner_results=["));
            assertTrue(messageRecord.contains("\"scanner\":\"external-check\""));
            assertTrue(messageRecord.contains("\"state\":\"failed\""));
            assertTrue(messageRecord.contains("\"code\":\"scanner_overloaded\""));
            assertTrue(messageRecord.contains("\"http_status\":429"));
            assertTrue(messageRecord.contains("\"handling\":\"continued_without_verdict\""));
            assertTrue(messageRecord.contains("\"action\":\"none\""));
            assertFalse(messageRecord.contains("sender@example.com"));
            assertFalse(messageRecord.contains("recipient@example.net"));

            context.recordResponse("451 4.7.1 deferred".getBytes(StandardCharsets.US_ASCII));
            context.recordMessage(new Session(), envelope, "data", "accepted", false, 100, 5);
            String deferredRecord = appender.messages().get(1);
            assertTrue(deferredRecord.contains("outcome=temp_rejected"));
            assertTrue(deferredRecord.contains("smtp_status=451"));
            assertTrue(deferredRecord.contains("\"state\":\"failed\""));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void authenticationSuccess_isImmediateSingleLineAndPreservesQuotedIdentity() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        CapturingAppender appender = new CapturingAppender();
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            String username = "Name +\"quoted\"\\=\t\r\n\u0085\u2028\u2029\u00e9@example.com";
            Session session = new Session();
            session.setFriendAddr("fe80::1%4").setUsername(username).setPassword("audit-secret");
            SmtpAuditContext context = new SmtpAuditContext("submission");
            context.recordAuthenticationSuccess(session, username, "PLAIN");
            assertTrue(appender.messages().isEmpty());

            Instant before = Instant.now();
            session.setAuth(true);
            context.recordAuthenticationSuccess(session, username, "PLAIN");
            Instant after = Instant.now();

            assertEquals(1, appender.messages().size());
            String record = appender.messages().getFirst();
            assertTrue(record.startsWith("event=authentication_success protocol=smtp remote_ip=fe80::1%4 "));
            assertEquals(username, new Gson().fromJson(record.substring(
                    record.indexOf("username=") + 9, record.indexOf(" auth_method=")), String.class));
            Instant observed = Instant.parse(record.substring(record.indexOf("observed_at=") + 12,
                    record.indexOf(" session_uid=")));
            assertFalse(observed.isBefore(before));
            assertFalse(observed.isAfter(after));
            assertTrue(record.endsWith("session_uid=" + session.getUID()));
            assertFalse(record.contains("audit-secret"));
            assertFalse(record.contains("username_truncated"));
            assertFalse(record.chars().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029));

            context.recordConnection(session);
            assertEquals(2, appender.messages().size());
            assertTrue(appender.messages().getLast().startsWith("event=connection_outcome "));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void authenticationSuccess_boundsIdentityWithoutSplittingUnicodeAndMarksTruncation() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        CapturingAppender appender = new CapturingAppender();
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            Session session = new Session().setAuth(true);
            session.setFriendAddr("x".repeat(100));
            SmtpAuditContext context = new SmtpAuditContext("submission");
            String atLimit = "a".repeat(255) + "\ud83d\ude00";
            context.recordAuthenticationSuccess(session, atLimit, "PLAIN");
            context.recordAuthenticationSuccess(session, atLimit + "extra", "LOGIN");

            assertEquals(2, appender.messages().size());
            for (String record : appender.messages()) {
                assertEquals(atLimit, new Gson().fromJson(record.substring(
                        record.indexOf("username=") + 9, record.indexOf(" auth_method=")), String.class));
                assertTrue(record.contains("remote_ip=" + "x".repeat(64) + " username="));
                assertTrue(record.length() < 2000);
            }
            assertFalse(appender.messages().getFirst().contains("username_truncated"));
            assertTrue(appender.messages().getLast().endsWith(" username_truncated=true"));

            context.recordAuthenticationSuccess(session, "\u0001".repeat(257), "L".repeat(100) + "\n");
            String escaped = appender.messages().getLast();
            assertEquals("\u0001".repeat(256), new Gson().fromJson(escaped.substring(
                    escaped.indexOf("username=") + 9, escaped.indexOf(" auth_method=")), String.class));
            assertTrue(escaped.contains("auth_method=" + "L".repeat(32) + " observed_at="));
            assertTrue(escaped.endsWith(" username_truncated=true"));
            assertTrue(escaped.length() < 2000);
            assertFalse(escaped.chars().anyMatch(Character::isISOControl));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    private static final class CapturingAppender extends AbstractAppender {
        private final List<String> messages = new ArrayList<>();

        private CapturingAppender() {
            super("smtp-audit-test", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }

        private List<String> messages() {
            return messages;
        }
    }
}
