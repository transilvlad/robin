package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.SmtpResponses;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import javax.naming.LimitExceededException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmtpFoundationTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void readCommandDoesNotJoinContinuationLines() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("MAIL-FROM:<a@example.com>\r\nQUIT\r\n"));

        assertEquals("MAIL-FROM:<a@example.com>\r\n", connection.readCommand());
        assertEquals("QUIT\r\n", connection.readCommand());
        assertEquals("", connection.readCommand());
    }

    @Test
    void readCommandRefusesALineOverTheLimit() throws Exception {
        String atLimit = "A".repeat(SmtpFoundation.COMMAND_LINE_LIMIT - 2) + "\r\n";
        ConnectionMock connection = new ConnectionMock(new StringBuilder(atLimit
                + "B".repeat(SmtpFoundation.COMMAND_LINE_LIMIT * 10)));

        assertEquals(atLimit, connection.readCommand());
        SmtpProtocolException e = assertThrows(SmtpProtocolException.class, connection::readCommand);
        assertEquals(SmtpResponses.LINE_TOO_LONG_500, e.getResponse());
    }

    @Test
    void readCommandLogsAuthCredentialsMasked() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "AUTH PLAIN AHRvbnkAc3Rhcms=\r\nauth login dG9ueQ== \r\nc3Rhcms=\r\nAUTH LOGIN\r\n"));

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            assertEquals("AUTH PLAIN AHRvbnkAc3Rhcms=\r\n", connection.readCommand());
            assertEquals("auth login dG9ueQ== \r\n", connection.readCommand());
            assertEquals("c3Rhcms=\r\n", connection.readCommand(true));
            assertEquals("AUTH LOGIN\r\n", connection.readCommand());

            String log = capture.getLog();
            assertTrue(log.contains("<< AUTH PLAIN ****"), log);
            assertTrue(log.contains("<< auth login ****"), log);
            assertTrue(log.contains("<< ****"), log);
            assertTrue(log.contains("<< AUTH LOGIN"), log);
            assertFalse(log.contains("AHRvbnkAc3Rhcms="), log);
            assertFalse(log.contains("dG9ueQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @Test
    void writeLogsAuthCredentialsMasked() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            connection.write("AUTH LOGIN dG9ueQ== c3Rhcms=");
            connection.writeSecret("c3Rhcms=");
            connection.write("MAIL FROM:<tony@example.com>");

            assertEquals("AUTH LOGIN dG9ueQ== c3Rhcms=\r\nc3Rhcms=\r\nMAIL FROM:<tony@example.com>\r\n",
                    connection.getOutput());
            String log = capture.getLog();
            assertTrue(log.contains(">> AUTH LOGIN ****"), log);
            assertTrue(log.contains(">> ****"), log);
            assertTrue(log.contains(">> MAIL FROM:<tony@example.com>"), log);
            assertFalse(log.contains("dG9ueQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @Test
    void readMultilineRefusesADataLineOverTheLimit() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Long\r\n\r\n"
                + "x".repeat(SmtpFoundation.DATA_LINE_LIMIT) + "\r\n.\r\n"));

        SmtpProtocolException e = assertThrows(SmtpProtocolException.class,
                () -> connection.readMultiline(new ByteArrayOutputStream(), Integer.MAX_VALUE));
        assertEquals(SmtpResponses.LINE_TOO_LONG_554, e.getResponse());
    }

    @Test
    void readRefusesAReplyWithTooManyLines() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-x\r\n".repeat(SmtpFoundation.REPLY_LINES_LIMIT) + "250 x\r\n"));

        assertThrows(SmtpException.class, () -> connection.read("250"));
    }

    @Test
    void readRefusesAReplyOverTheSizeLimit() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-" + "x".repeat(SmtpFoundation.REPLY_SIZE_LIMIT / 2) + "\r\n"
                        + "250 " + "x".repeat(SmtpFoundation.REPLY_SIZE_LIMIT / 2) + "\r\n"));

        assertThrows(SmtpException.class, () -> connection.read("250"));
    }

    @Test
    void readJoinsAReplyWithinTheLimits() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-x\r\n".repeat(SmtpFoundation.REPLY_LINES_LIMIT - 1) + "250 x\r\n"));

        assertEquals(SmtpFoundation.REPLY_LINES_LIMIT * 7, connection.read("250").length());
    }

    @Test
    void readTakesAReplyShorterThanItsCode() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("25\r\n"));

        assertEquals("25\r\n", connection.read("250"));
    }

    @Test
    void readMultilineTakesAMessageOfExactlyTheSizeLimit() throws Exception {
        // RFC 1870 counts the message as sent less dot stuffing and the terminator.
        String message = "Subject: Size\r\n\r\n.dot\r\nBody\r\n";
        String data = "Subject: Size\r\n\r\n..dot\r\nBody\r\n.\r\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ConnectionMock(new StringBuilder(data)).readMultiline(out, message.length());
        assertEquals("Subject: Size\r\n\r\n.dot\r\nBody", out.toString(StandardCharsets.UTF_8));

        ConnectionMock over = new ConnectionMock(new StringBuilder(data));
        assertThrows(LimitExceededException.class, () -> over.readMultiline(new ByteArrayOutputStream(), message.length() - 1));
    }

    @Test
    void writeSecretKeepsTheWriteBookkeeping() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        connection.writeSecret("235 2.7.0 Authorized");

        assertEquals(235, connection.getLastSmtpStatus());
    }
}
