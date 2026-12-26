package com.mimecast.robin.smtp;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.config.server.RblConfig;
import com.mimecast.robin.config.server.WebhookConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.scanners.rbl.RblResult;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.connection.SmtpException;
import com.mimecast.robin.smtp.connection.SmtpFoundation;
import com.mimecast.robin.smtp.extension.server.ServerStartTls;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.trust.PermissiveTrustManager;
import com.mimecast.robin.smtp.webhook.WebhookCallerInterface;
import com.mimecast.robin.smtp.webhook.WebhookResponse;
import com.mimecast.robin.util.Sleep;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.naming.ConfigurationException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class EmailReceiptTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    private ConnectionMock getConnection(StringBuilder stringBuilder) {
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setRdns("example.com");
        connection.getSession().setFriendRdns("example.net");
        connection.getSession().setFriendAddr("127.0.0.1");

        return connection;
    }

    @Test
    void receiptAuditsAcceptedAuthBeforeItsSeparateDisconnectSummary() {
        Logger logger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
        List<String> records = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("receipt-auth-audit-test", null, null,
                true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                records.add(event.getMessage().getFormattedMessage());
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            ConnectionMock connection = getConnection(new StringBuilder(
                    "EHLO example.com\r\n" +
                    "AUTH PLAIN AHRvbnlAZXhhbXBsZS5jb20Ac3Rhcms=\r\n" +
                    "QUIT\r\n"));
            connection.getSession().setSecurePort(true).setStartTls(true);

            new EmailReceipt(connection).run();

            assertTrue(connection.getOutput().contains(SmtpResponses.AUTH_SUCCESS_235));
            assertEquals(2, records.size());
            assertTrue(records.getFirst().startsWith(
                    "event=authentication_success protocol=smtp remote_ip=127.0.0.1 username=\"tony@example.com\""));
            assertTrue(records.getLast().startsWith("event=connection_outcome "));
            assertTrue(records.getLast().contains("authenticated=true"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void connectionClosedDuringSetupIsNeitherLookedUpNorGreeted() throws IOException {
        ConnectionMock connection = getConnection(new StringBuilder("EHLO example.com\r\n"));
        Socket socket = new Socket();
        socket.close();
        connection.setSocket(socket);

        new EmailReceipt(connection).run();

        assertEquals("", connection.getOutput());
        assertEquals("setup_failure", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void helo() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO helo.com\r\n");
        stringBuilder.append("HELO example.com\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        new EmailReceipt(connection).run();

        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
        connection.parseLines();
        assertEquals("500 ESMTP Error (Try again using SMTP)\r\n", connection.getLine(2));
        assertEquals("250 Welcome [example.net (127.0.0.1)]\r\n", connection.getLine(3));
        assertEquals("221 2.0.0 Closing connection\r\n", connection.getLine(4));
    }

    @Test
    void receive() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO example.com\r\n");
        stringBuilder.append("MAIL FROM: <john@example.com>\r\n");
        stringBuilder.append("RCPT TO: <jane@example.com>\r\n");
        stringBuilder.append("DATA\r\n");
        stringBuilder.append("MIME-Version: 1.0\r\n" +
                "From: <tony@example.com>\r\n" +
                "To: <pepper@example.com>\r\n" +
                "Subject: Lost in space\r\n" +
                "Message-ID: <23szwa4xd5ec6rf7tgyh8j9um0kiol-tony@example.com>\r\n" +
                "\r\n" +
                "Rescue me!\r\n" +
                ".\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);
        new EmailReceipt(connection).run();

        assertEquals(5, connection.getSmtpAuditContext().getCommandCount());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
        assertTrue(connection.getSmtpAuditContext().getMessageBytes() > 0);
        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
        connection.parseLines();
        assertEquals("250-Welcome [example.net (127.0.0.1)]\r\n", connection.getLine(2));
        assertEquals("250-PIPELINING\r\n", connection.getLine(3));
        assertEquals("250-8BITMIME\r\n", connection.getLine(4));
        assertEquals("250-SIZE 10242400\r\n", connection.getLine(5));
        // No STARTTLS: TLS is already up (RFC 3207 4.2).
        assertEquals("250-AUTH PLAIN LOGIN\r\n", connection.getLine(6));
        assertEquals("250-SMTPUTF8\r\n", connection.getLine(7));
        assertEquals("250-CHUNKING\r\n", connection.getLine(8));
        assertEquals("250 HELP\r\n", connection.getLine(9));
        assertTrue(connection.getLine(10).startsWith("250 2.1.0 Sender OK"), "startsWith(\"250 2.1.0 Sender OK\")");
        assertTrue(connection.getLine(11).startsWith("250 2.1.5 Recipient OK"), "startsWith(\"250 2.1.5 Recipient OK\")");
        assertEquals("354 Ready and willing\r\n", connection.getLine(12));
        assertTrue(connection.getLine(13).startsWith("250 2.0.0 Received OK"), "startsWith(\"250 2.0.0 Received OK\")");
        assertEquals("221 2.0.0 Closing connection\r\n", connection.getLine(14));
    }

    @Test
    void receiveBounceAfterRejectingUnparseableSender() {
        ConnectionMock connection = getConnection(new StringBuilder(
                "EHLO example.com\r\n" +
                "MAIL FROM:<bad@@example.com>\r\n" +
                "MAIL FROM:<>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" +
                "From: <mailer-daemon@example.com>\r\n" +
                "Subject: Delivery failure\r\n\r\n" +
                "Delivery failed.\r\n.\r\n" +
                "QUIT\r\n"));

        new EmailReceipt(connection).run();

        assertTrue(connection.getOutput().contains("501 5.1.3 Invalid address format"), connection.getOutput());
        assertTrue(connection.getOutput().contains("250 2.0.0 Received OK"), connection.getOutput());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appliesValidationOverrideDuringReceipt(boolean skipValidation) {
        String previousOverride = System.getProperty("mta.skipfromvalidation");
        try {
            System.setProperty("mta.skipfromvalidation", Boolean.toString(skipValidation));
            ConnectionMock connection = getConnection(new StringBuilder(
                    "EHLO example.com\r\nMAIL FROM:<not-an-address>\r\nQUIT\r\n"));

            new EmailReceipt(connection).run();

            String expected = skipValidation ? "250 2.1.0 Sender OK" : "501 5.1.3 Invalid address format";
            assertTrue(connection.getOutput().contains(expected), connection.getOutput());
            assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
        } finally {
            if (previousOverride == null) {
                System.clearProperty("mta.skipfromvalidation");
            } else {
                System.setProperty("mta.skipfromvalidation", previousOverride);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void listedClientIsRefusedOnlyWhenRblRejectIsEnabled(boolean rejectEnabled) {
        ConnectionMock connection = getConnection(new StringBuilder());
        RblConfig rbl = new RblConfig(Map.of(
                "enabled", true, "rejectEnabled", rejectEnabled, "providers", List.of("rbl.test")));

        boolean reputable = new EmailReceipt(connection).isReputableIp(rbl,
                (ip, providers, timeout) -> List.of(new RblResult(ip, "rbl.test", true, List.of("127.0.0.2"))));

        assertEquals(!rejectEnabled, reputable);
        assertTrue(connection.getSession().isFriendInRbl());
        assertEquals("rbl.test", connection.getSession().getFriendRbl());
    }

    @Test
    void reject() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO rejectmail.com\r\n");
        stringBuilder.append("MAIL FROM: <john@example.com>\r\n");
        stringBuilder.append("RCPT TO: <jane@example.com>\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        new EmailReceipt(connection).run();

        connection.parseLines();
        assertEquals("250-Welcome [example.net (127.0.0.1)]\r\n", connection.getLine(2));
        assertEquals("250-PIPELINING\r\n", connection.getLine(3));
        assertEquals("250-8BITMIME\r\n", connection.getLine(4));
        assertEquals("250-SIZE 10242400\r\n", connection.getLine(5));
        // No STARTTLS: TLS is already up (RFC 3207 4.2).
        assertEquals("250-AUTH PLAIN LOGIN\r\n", connection.getLine(6));
        assertEquals("250-SMTPUTF8\r\n", connection.getLine(7));
        assertEquals("250-CHUNKING\r\n", connection.getLine(8));
        assertEquals("250 HELP\r\n", connection.getLine(9));
        assertTrue(connection.getLine(10).startsWith("250 2.1.0 Sender OK"), "startsWith(\"250 2.1.0 Sender OK\")");
        assertEquals("501 Invalid address\r\n", connection.getLine(11));
        assertEquals("221 2.0.0 Closing connection\r\n", connection.getLine(12));
    }

    @Test
    void rejectPipelining() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO rejectmail.com\r\n");
        stringBuilder.append("MAIL FROM: <john@example.com>\r\n");
        stringBuilder.append("RCPT TO: <jane@example.com>\r\n");
        stringBuilder.append("DATA\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);
        new EmailReceipt(connection).run();

        connection.parseLines();
        assertEquals("250-Welcome [example.net (127.0.0.1)]\r\n", connection.getLine(2));
        assertEquals("250-PIPELINING\r\n", connection.getLine(3));
        assertEquals("250-8BITMIME\r\n", connection.getLine(4));
        assertEquals("250-SIZE 10242400\r\n", connection.getLine(5));
        // No STARTTLS: TLS is already up (RFC 3207 4.2).
        assertEquals("250-AUTH PLAIN LOGIN\r\n", connection.getLine(6));
        assertEquals("250-SMTPUTF8\r\n", connection.getLine(7));
        assertEquals("250-CHUNKING\r\n", connection.getLine(8));
        assertEquals("250 HELP\r\n", connection.getLine(9));
        assertTrue(connection.getLine(10).startsWith("250 2.1.0 Sender OK"), "startsWith(\"250 2.1.0 Sender OK\")");
        assertEquals("501 Invalid address\r\n", connection.getLine(11));
        assertTrue(connection.getLine(12).startsWith("554 5.5.1 No valid recipients"), "startsWith(\"554 5.5.1 No valid recipients\")");
        assertEquals("221 2.0.0 Closing connection\r\n", connection.getLine(13));
    }

    private ConnectionMock runSecure(String commands) throws IOException {
        ConnectionMock connection = getConnection(new StringBuilder(commands));
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);
        new EmailReceipt(connection).run();
        connection.parseLines();
        return connection;
    }

    private static final String MESSAGE = "Subject: Sequence\r\n\r\nBody\r\n.\r\n";

    @Test
    void rsetAbortsTheTransactionSoItsRecipientsAreNotDelivered() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "RSET\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" +
                "QUIT\r\n");

        assertTrue(connection.getLine(12).startsWith("250 2.0.0 All clear"), connection.getOutput());
        assertTrue(connection.getLine(13).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertTrue(connection.getLine(14).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertEquals(0, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @Test
    void anotherMessageCanFollowRset() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "RSET\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "QUIT\r\n");

        assertTrue(connection.getOutput().contains("250 2.0.0 Received OK"), connection.getOutput());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @Test
    void nestedMailIsRefusedAndTheOpenTransactionKept() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "MAIL FROM:<other@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "QUIT\r\n");

        assertTrue(connection.getLine(12).startsWith("503 5.5.1 Nested MAIL command"), connection.getOutput());
        assertTrue(connection.getOutput().contains("250 2.0.0 Received OK"), connection.getOutput());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @Test
    void refusedStartTlsKeepsTheOpenTransaction() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "STARTTLS\r\n" +
                "DATA\r\n" + MESSAGE +
                "QUIT\r\n");

        assertTrue(connection.getOutput().contains(SmtpResponses.TLS_ALREADY_ACTIVE_503), connection.getOutput());
        assertTrue(connection.getOutput().contains("250 2.0.0 Received OK"), connection.getOutput());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @Test
    void recipientsAndDataNeedMail() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" +
                "QUIT\r\n");

        assertTrue(connection.getLine(10).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertTrue(connection.getLine(11).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertEquals(0, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @Test
    void eachMessageNeedsItsOwnMail() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "QUIT\r\n");

        assertTrue(connection.getLine(13).startsWith("250 2.0.0 Received OK"), connection.getOutput());
        assertTrue(connection.getLine(14).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertTrue(connection.getLine(15).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertTrue(connection.getLine(16).startsWith("250 2.1.0 Sender OK"), connection.getOutput());
    }

    @Test
    void bdatAfterACompletedMessageIsConsumedAndRefused() throws IOException {
        String chunk = "Subject: Stray\r\n\r\nQUIT\r\n";
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "BDAT " + chunk.length() + " LAST\r\n" + chunk +
                "QUIT\r\n");

        assertTrue(connection.getLine(14).startsWith("503 5.5.1 Need MAIL command"), connection.getOutput());
        assertEquals("221 2.0.0 Closing connection\r\n", connection.getLine(15), "The chunk is not read as commands");
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    private static final String REFUSED_CHUNK = "MAIL FROM:<mallory@example.com>\r\nRCPT TO:<jane@example.com>\r\n";

    private ConnectionMock runWithARefusedChunk() throws IOException {
        ConnectionMock connection = getConnection(new StringBuilder("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "BDAT " + REFUSED_CHUNK.length() + "\r\n" + REFUSED_CHUNK +
                "QUIT\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);
        new EmailReceipt(connection).run();
        connection.parseLines();
        return connection;
    }

    @Test
    void aBdatChunkRefusedForLowDiskSpaceIsNotReadAsCommands() throws IOException {
        Map<String, Object> queue = Config.getServer().getQueue().getMap();
        Object originalDiskSafety = queue.get("diskSafety");
        queue.put("diskSafety", Map.of("enabled", true, "minUsableBytes", Long.MAX_VALUE));
        try {
            ConnectionMock connection = runWithARefusedChunk();

            String[] replies = connection.getOutput().split("\r\n");
            assertTrue(replies[replies.length - 1].startsWith("451 4.3.2 Internal server error"), connection.getOutput());
            assertTrue(connection.getSocket().isClosed(), "The chunk is not read, so no command can follow it");
        } finally {
            if (originalDiskSafety == null) {
                queue.remove("diskSafety");
            } else {
                queue.put("diskSafety", originalDiskSafety);
            }
        }
    }

    @Test
    void aBdatChunkRefusedByItsWebhookIsNotReadAsCommands() throws Throwable {
        withWebhook("bdat", "451 4.7.1 Try again later", () -> {
            ConnectionMock connection = runWithARefusedChunk();

            String[] replies = connection.getOutput().split("\r\n");
            assertTrue(replies[replies.length - 1].startsWith("451 4.7.1 Try again later"), connection.getOutput());
            assertTrue(connection.getSocket().isClosed(), "The chunk is not read, so no command can follow it");
        });
    }

    @Test
    void authenticationsRefusedByAWebhookCountTowardsTheErrorLimit() throws Throwable {
        withWebhook("auth", "535 5.7.8 Refused", () -> {
            ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                    "AUTH PLAIN AHRvbnlAZXhhbXBsZS5jb20Ac3Rhcms=\r\n".repeat(4) +
                    "QUIT\r\n");

            assertEquals(3, connection.getOutput().split("535 5.7.8 Refused", -1).length - 1, connection.getOutput());
            assertFalse(connection.getOutput().contains("221 "), connection.getOutput());
            assertEquals("error_limit", connection.getSmtpAuditContext().getTerminationReason());
        });
    }

    @ParameterizedTest
    @CsvSource({"ehlo, 250 Hello", "mail, 250 2.1.0 Sender verified", "rcpt, 250 2.1.5 Recipient verified",
            "data, 250 2.0.0 Taken", "rset, 250 2.0.0 Flushed", "quit, 221 2.0.0 Goodbye"})
    void aWebhookSuccessReplyTakesThePlaceOfTheCommandsOwn(String verb, String reply) throws Throwable {
        String commands = "EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "RSET\r\n" +
                "QUIT\r\n";
        List<String> codes = replyCodes(runSecure(commands));

        withWebhook(verb, reply, () -> {
            ConnectionMock connection = runSecure(commands);

            assertEquals(codes, replyCodes(connection), connection.getOutput());
            // The lines of EHLO tell the client what the server can do, so they are never replaced.
            assertEquals(verb.equals("ehlo") ? 0 : 1, connection.getOutput().split(reply, -1).length - 1, connection.getOutput());
        });
    }

    /**
     * Gets the code of each reply line with the character after it, which tells the last line of a reply.
     */
    private static List<String> replyCodes(ConnectionMock connection) {
        return connection.getOutput().lines().map(line -> line.substring(0, Math.min(4, line.length()))).toList();
    }

    @Test
    void aWebhookSuccessReplyDoesNotHideARefusal() throws Throwable {
        withWebhook("rcpt", "250 2.1.5 Recipient verified", () -> {
            ConnectionMock connection = runSecure("EHLO rejectmail.com\r\n" +
                    "MAIL FROM:<john@example.com>\r\n" +
                    "RCPT TO:<jane@example.com>\r\n" +
                    "RSET\r\n" +
                    "QUIT\r\n");

            assertTrue(connection.getOutput().contains("501 Invalid address"), connection.getOutput());
            assertFalse(connection.getOutput().contains("Recipient verified"), connection.getOutput());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"354 Go on", "250-First\r\n250 Second", "Fine", "550 5.7.1 No\r\n250 2.0.0 Fake", "550-5.7.1 No",
            "451 4.7.1 Later\u0007", "550 5.7.1 No\n", "550", "5505.7.1 No", "\u0665\u0665\u0660 No"})
    void aWebhookReplyThatIsNotOneIsIgnored(String reply) throws Throwable {
        withWebhook("rcpt", reply, () -> {
            ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                    "MAIL FROM:<john@example.com>\r\n" +
                    "RCPT TO:<jane@example.com>\r\n" +
                    "QUIT\r\n");

            assertTrue(connection.getOutput().contains("250 2.1.5 "), connection.getOutput());
            assertFalse(connection.getOutput().contains(reply + " ["), connection.getOutput());
        });
    }

    @ParameterizedTest
    @CsvSource({"ehlo, false", "mail, false", "rcpt, false", "data, false", "rcpt, true"})
    void aFailedWebhookIsAFailureWhateverReplyItAskedFor(String verb, boolean ignoreErrors) throws Throwable {
        for (String reply : List.of("354 Go on", "550 5.7.1 No\r\n250 2.0.0 Fake", "250-Fine")) {
            withWebhook(verb, reply, 500, ignoreErrors, () -> {
                ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                        "MAIL FROM:<john@example.com>\r\n" +
                        "RCPT TO:<jane@example.com>\r\n" +
                        (verb.equals("data") ? "DATA\r\n" : "") +
                        "QUIT\r\n");

                assertEquals(!ignoreErrors, connection.getOutput().contains("451 4.3.2 "), connection.getOutput());
                assertFalse(connection.getOutput().contains(reply), connection.getOutput());
            });
        }
    }

    /**
     * Runs code while the webhook of one verb answers every call with the given SMTP reply.
     */
    private static void withWebhook(String verb, String reply, Executable code) throws Throwable {
        withWebhook(verb, reply, 200, false, code);
    }

    private static void withWebhook(String verb, String reply, int status, boolean ignoreErrors, Executable code) throws Throwable {
        Map<String, Object> server = Config.getServer().getMap();
        Object originalWebhooks = server.get("webhooks");
        server.put("webhooks", Map.of(verb, Map.of("enabled", true, "ignoreErrors", ignoreErrors,
                "url", "http://webhook.test/" + verb)));
        Factories.setWebhookCaller(() -> new WebhookCallerInterface() {
            @Override
            public WebhookResponse call(WebhookConfig config, Connection connection, Verb verb) {
                return new WebhookResponse(status, reply, status == 200);
            }

            @Override
            public WebhookResponse callRaw(WebhookConfig config, Connection connection) {
                return new WebhookResponse(200, "", true);
            }

            @Override
            public String extractSmtpResponse(String body) {
                return body;
            }
        });
        try {
            code.execute();
        } finally {
            Factories.setWebhookCaller(null);
            if (originalWebhooks == null) {
                server.remove("webhooks");
            } else {
                server.put("webhooks", originalWebhooks);
            }
        }
    }

    @Test
    void messageSmuggledAfterABareLineFeedDotIsNotAccepted() throws IOException {
        ConnectionMock connection = getConnection(new StringBuilder("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" +
                "Subject: First\r\n\r\nFirst\n.\n" +
                "MAIL FROM:<admin@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "DATA\r\n" + MESSAGE +
                "QUIT\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        new EmailReceipt(connection).run();

        assertTrue(connection.getOutput().contains(SmtpResponses.BARE_LINE_ENDING_DOT_554), connection.getOutput());
        assertFalse(connection.getOutput().contains("250 2.0.0 Received OK"), connection.getOutput());
        assertFalse(connection.getOutput().contains("221 "), "Nothing after the refused message is read");
        assertEquals(0, connection.getSmtpAuditContext().getAcceptedMessages());
        assertEquals("protocol_error", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void quitClosingTheSocketIsRecordedAsQuit() throws IOException {
        ConnectionMock connection = getConnection(new StringBuilder("EHLO example.com\r\nQUIT\r\n"));
        connection.setSocket(new Socket());
        new EmailReceipt(connection).run();

        assertTrue(connection.getSocket().isClosed());
        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void commandLineOverTheLimitIsRefusedAndTheConnectionClosed() {
        ConnectionMock connection = getConnection(new StringBuilder("EHLO example.com\r\n" +
                "NOOP " + "x".repeat(SmtpFoundation.COMMAND_LINE_LIMIT) + "\r\n" +
                "QUIT\r\n"));

        new EmailReceipt(connection).run();

        assertTrue(connection.getOutput().endsWith(SmtpResponses.LINE_TOO_LONG_500 + "\r\n"), connection.getOutput());
        assertEquals("protocol_error", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void refusedRecipientsDoNotCountTowardsTheErrorLimit() throws IOException {
        ConnectionMock connection = runSecure("EHLO rejectmail.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "RCPT TO:<jane@example.com>\r\n".repeat(4) +
                "QUIT\r\n");

        assertEquals(4, connection.getOutput().split("501 Invalid address", -1).length - 1, connection.getOutput());
        assertTrue(connection.getOutput().contains("221 "), connection.getOutput());
        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void failedAuthenticationsCountTowardsTheErrorLimit() throws IOException {
        String wrong = java.util.Base64.getEncoder().encodeToString("\0tony@example.com\0wrong".getBytes());
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                ("AUTH PLAIN " + wrong + "\r\n").repeat(4) +
                "QUIT\r\n");

        assertEquals(3, connection.getOutput().split(SmtpResponses.AUTH_FAILED_535, -1).length - 1, connection.getOutput());
        assertFalse(connection.getOutput().contains("221 "), connection.getOutput());
        assertEquals("error_limit", connection.getSmtpAuditContext().getTerminationReason());
    }

    /**
     * Client input delivered one byte at a time, each after the given delay.
     */
    private static InputStream trickle(String input, int delayMillis) {
        return new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] bytes, int offset, int length) {
                Sleep.nap(delayMillis);
                return super.read(bytes, offset, Math.min(1, length));
            }
        };
    }

    private ConnectionMock runTrickled(InputStream input, ListenerConfig config) {
        ConnectionMock connection = new ConnectionMock(input);
        connection.getSession().setRdns("example.com").setFriendRdns("example.net").setFriendAddr("127.0.0.1");
        connection.getSession().setSecurePort(true).setStartTls(true);
        new EmailReceipt(connection, config).run();
        return connection;
    }

    @Test
    void commandTrickledPastTheCommandTimeoutIsRefused() {
        ConnectionMock connection = runTrickled(trickle("NOOP " + "x".repeat(100) + "\r\n", 20),
                new ListenerConfig().setCommandTimeoutSeconds(1));

        assertTrue(connection.getOutput().endsWith(SmtpResponses.TIMEOUT_421 + "\r\n"), connection.getOutput());
        assertEquals("timeout", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void sessionPastTheSessionTimeoutIsClosed() {
        ConnectionMock connection = runTrickled(trickle("RSET\r\n".repeat(50), 20),
                new ListenerConfig().setSessionTimeoutSeconds(1));

        assertTrue(connection.getOutput().contains("250 2.0.0 All clear"), connection.getOutput());
        assertTrue(connection.getOutput().endsWith(SmtpResponses.TIMEOUT_421 + "\r\n"), connection.getOutput());
        assertEquals("timeout", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void dataTrickledPastTheDataTimeoutIsRefused() {
        ConnectionMock connection = runTrickled(trickle("EHLO example.com\r\n" +
                        "MAIL FROM:<john@example.com>\r\n" +
                        "RCPT TO:<jane@example.com>\r\n" +
                        "DATA\r\n" +
                        "Subject: Slow\r\n\r\n" + "x".repeat(200), 10),
                new ListenerConfig().setMaxDataTimeoutSeconds(1).setMinDataRateBytesPerSecond(0));

        assertTrue(connection.getOutput().contains(SmtpResponses.READY_WILLING_354), connection.getOutput());
        assertTrue(connection.getOutput().endsWith(SmtpResponses.TIMEOUT_421 + "\r\n"), connection.getOutput());
        assertEquals(0, connection.getSmtpAuditContext().getAcceptedMessages());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DATA", "BDAT 500 LAST"})
    void aMessageReadPastTheDataTimeoutIsAuditedAsTheRefusalItsClientGets(String command) {
        try (LogCapture audit = new LogCapture("com.mimecast.robin.audit")) {
            runTrickled(trickle("EHLO example.com\r\n" +
                            "MAIL FROM:<john@example.com>\r\n" +
                            "RCPT TO:<jane@example.com>\r\n" +
                            command + "\r\n" +
                            "Subject: Slow\r\n\r\n" + "x".repeat(200), 10),
                    new ListenerConfig().setMaxDataTimeoutSeconds(1).setMinDataRateBytesPerSecond(0));

            String outcome = audit.getLog().lines()
                    .filter(line -> line.startsWith("event=message_outcome ")).findFirst().orElse("");
            assertTrue(outcome.contains(" outcome=temp_rejected smtp_status=421 "), audit.getLog());
        }
    }

    @Test
    void commandTrickledPastTheStressTimeoutIsRefusedUnderStress() {
        // One connection is all this node takes, so it is under stress.
        ConnectionTracker.recordConnection("192.0.2.1");
        try {
            ConnectionMock connection = runTrickled(trickle("NOOP " + "x".repeat(100) + "\r\n", 20),
                    new ListenerConfig().setMaxTotalConnections(1).setStressCommandTimeoutSeconds(1));

            assertFalse(connection.getOutput().contains("250 "), connection.getOutput());
            assertTrue(connection.getOutput().endsWith(SmtpResponses.TIMEOUT_421 + "\r\n"), connection.getOutput());
            assertEquals("timeout", connection.getSmtpAuditContext().getTerminationReason());
        } finally {
            ConnectionTracker.recordDisconnection("192.0.2.1");
        }
    }

    @Test
    void dataLineTrickledPastTheStressTimeoutIsRefusedUnderStress() {
        ConnectionTracker.recordConnection("192.0.2.1");
        try {
            ConnectionMock connection = runTrickled(trickle("EHLO example.com\r\n" +
                            "MAIL FROM:<john@example.com>\r\n" +
                            "RCPT TO:<jane@example.com>\r\n" +
                            "DATA\r\n" +
                            "Subject: Slow\r\n\r\n" + "x".repeat(200) + "\r\n.\r\n", 10),
                    new ListenerConfig().setMaxTotalConnections(1).setStressCommandTimeoutSeconds(1)
                            .setMinDataRateBytesPerSecond(0));

            assertTrue(connection.getOutput().contains(SmtpResponses.READY_WILLING_354), connection.getOutput());
            assertTrue(connection.getOutput().endsWith(SmtpResponses.TIMEOUT_421 + "\r\n"), connection.getOutput());
            assertEquals(0, connection.getSmtpAuditContext().getAcceptedMessages());
        } finally {
            ConnectionTracker.recordDisconnection("192.0.2.1");
        }
    }

    @Test
    void clientSendingNothingIsCutOffAtTheStressTimeoutUnderStress() throws IOException {
        ConnectionTracker.recordConnection("192.0.2.1");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket ignored = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
             Socket accepted = listener.accept()) {
            Connection connection = new Connection(accepted);
            connection.getSession().setRdns("example.com").setFriendRdns("example.net").setFriendAddr("127.0.0.1");
            connection.getSession().setSecurePort(true).setStartTls(true);

            // No byte arrives, so the read does not return before the 30 second socket timeout.
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> new EmailReceipt(connection,
                    new ListenerConfig().setMaxTotalConnections(1).setStressCommandTimeoutSeconds(1)).run());
            assertEquals("timeout", connection.getSmtpAuditContext().getTerminationReason());
        } finally {
            ConnectionTracker.recordDisconnection("192.0.2.1");
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void implicitTlsHandshakeEndsAtTheCommandTimeout() throws Throwable {
        withTestKeystore(() -> {
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 Socket ignored = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                 Socket accepted = listener.accept()) {
                // The client never sends its hello, so only the deadline ends the handshake.
                long started = System.currentTimeMillis();
                new EmailReceipt(accepted, new ListenerConfig().setCommandTimeoutSeconds(1), true, false).run();

                assertHandshakeEndedAtTheDeadline(started);
                assertTrue(accepted.isClosed());
            }
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void startTlsHandshakeEndsAtTheReadDeadline() throws Throwable {
        withTestKeystore(() -> {
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 Socket silent = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                 Socket accepted = listener.accept();
                 LogCapture logs = new LogCapture(SmtpFoundation.class).anyThread()) {
                Connection connection = new Connection(accepted);
                long started = System.currentTimeMillis();
                connection.setReadDeadline(started + 1000);

                assertThrows(SmtpException.class, () -> new ServerStartTls().process(connection, new Verb("STARTTLS")));
                assertHandshakeEndedAtTheDeadline(started);
                assertTrue(connection.isClosed());
                // Logged on the deadline thread, which has none of the session's log context.
                assertTrue(logs.getLog().contains("TLS handshake reached its read deadline, closing its connection"
                        + " (peer=" + silent.getLocalSocketAddress() + " session=" + connection.getSession().getUID() + ")"),
                        logs.getLog());
            }
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void tlsRecordTrickledPastTheCommandTimeoutIsCutOff() throws Throwable {
        withTestKeystore(() -> {
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                 Socket accepted = listener.accept()) {
                Thread.ofVirtual().start(() -> {
                    try {
                        SSLContext context = SSLContext.getInstance("TLS");
                        context.init(null, new TrustManager[]{new PermissiveTrustManager()}, null);
                        ((SSLSocket) context.getSocketFactory().createSocket(client, "localhost", client.getPort(), false))
                                .startHandshake();
                        // A record of 16 KB follows a byte at a time: each byte renews the socket timeout,
                        // and the server's read returns only once it has the whole record.
                        OutputStream out = client.getOutputStream();
                        out.write(new byte[]{0x17, 0x03, 0x03, 0x40, 0x00});
                        for (int i = 0; i < 300; i++) {
                            out.write(0);
                            out.flush();
                            Sleep.nap(100);
                        }
                    } catch (Exception e) {
                        // The server closed the connection.
                    }
                });
                Connection connection = new Connection(accepted);
                connection.startTLS(false);
                connection.buildStreams();
                connection.getSession().setSecurePort(true).setStartTls(true).setTls(true);

                assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> new EmailReceipt(connection, new ListenerConfig().setCommandTimeoutSeconds(1)).run());
                assertEquals("timeout", connection.getSmtpAuditContext().getTerminationReason());
            }
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void tlsWriteThePeerDoesNotTakeEndsOnceItsConnectionIsClosedAtTheDeadline() throws Throwable {
        withTestKeystore(() -> {
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                 Socket accepted = listener.accept()) {
                // The peer completes the handshake and reads nothing after.
                Thread.ofVirtual().start(() -> {
                    try {
                        SSLContext context = SSLContext.getInstance("TLS");
                        context.init(null, new TrustManager[]{new PermissiveTrustManager()}, null);
                        ((SSLSocket) context.getSocketFactory().createSocket(client, "localhost", client.getPort(), false))
                                .startHandshake();
                    } catch (Exception e) {
                        // The server closed the connection.
                    }
                });
                Connection connection = new Connection(accepted);
                connection.startTLS(false);
                connection.buildStreams();
                ScheduledFuture<?> deadline = connection.closeAt(System.currentTimeMillis() + 1000, () -> "Deadline reached");
                try {
                    byte[] payload = new byte[65536];
                    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IOException.class, () -> {
                        while (true) {
                            connection.write(payload, false, 0, 0);
                        }
                    }));
                } finally {
                    deadline.cancel(false);
                }
            }
        });
    }

    /**
     * Asserts a handshake that started at the given time waited for its one second deadline, not the 30 second socket timeout.
     */
    private static void assertHandshakeEndedAtTheDeadline(long started) {
        long elapsed = System.currentTimeMillis() - started;
        assertTrue(elapsed >= 900 && elapsed < 10_000, "Handshake ended after " + elapsed + " ms");
    }

    /**
     * Runs a test with the test keystore serving TLS, restoring the keystore properties after.
     */
    private static void withTestKeystore(Executable test) throws Throwable {
        Map<String, String> previous = new HashMap<>();
        for (String name : List.of("javax.net.ssl.keyStore", "javax.net.ssl.keyStorePassword", "javax.net.ssl.keyStoreType")) {
            previous.put(name, System.getProperty(name));
        }
        DefaultTLSSocket.setServerKeyStore("src/test/resources/keystore.jks", "avengers", "JKS");
        try {
            test.execute();
        } finally {
            DefaultTLSSocket.setServerKeyStore(null, null, null);
            DefaultTLSSocket.resetContextCache();
            previous.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
    }

    @Test
    void ehloAbortsAnOpenTransaction() throws IOException {
        ConnectionMock connection = runSecure("EHLO example.com\r\n" +
                "MAIL FROM:<john@example.com>\r\n" +
                "EHLO example.com\r\n" +
                "RCPT TO:<jane@example.com>\r\n" +
                "QUIT\r\n");

        assertTrue(connection.getOutput().contains("503 5.5.1 Need MAIL command"), connection.getOutput());
    }

    @Test
    void xclientEnabled() throws IOException {
        // Test that XCLIENT is accepted when enabled (test config has xclientEnabled: true)
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO example.com\r\n");
        stringBuilder.append("XCLIENT helo=test.com name=test.com addr=192.0.2.1\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        new EmailReceipt(connection).run();

        connection.parseLines();
        String output = connection.getOutput();
        // XCLIENT should be accepted with 220 response when enabled
        assertTrue(output.contains("220"), "XCLIENT should be accepted with 220 response");
        // Verify the session was updated by XCLIENT
        assertEquals("test.com", connection.getSession().getEhlo(), "EHLO should be updated to test.com");
        assertEquals("test.com", connection.getSession().getFriendRdns(), "Reverse DNS should be updated to test.com");
        assertEquals("192.0.2.1", connection.getSession().getFriendAddr(), "Address should be updated to 192.0.2.1");
    }
}
