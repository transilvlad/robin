package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.SmtpResponses;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
