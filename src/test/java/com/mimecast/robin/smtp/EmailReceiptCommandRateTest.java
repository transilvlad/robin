package com.mimecast.robin.smtp;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Command rate limiting in {@link EmailReceipt}.
 */
@Isolated
class EmailReceiptCommandRateTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void commandsFromOtherConnectionsOnTheSameIpDoNotCount() {
        // Three connections from one shared outbound IP send 150 commands in all, over the limit of 100
        // a minute, but each stays well under it.
        for (int i = 0; i < 3; i++) {
            ConnectionMock connection = new ConnectionMock(new StringBuilder(
                    "EHLO example.com\r\n" + "NOOP\r\n".repeat(48) + "QUIT\r\n"));
            connection.getSession().setFriendAddr("127.0.0.1");
            new EmailReceipt(connection).run();

            assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason(), "Connection " + i);
        }
    }

    @Test
    void aConnectionOverTheLimitIsToldToTryAgainLater() {
        // With no tarpit delay a command over the limit closes the connection; a 2xx reply would read as success.
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "EHLO example.com\r\n" + "NOOP\r\n".repeat(5) + "QUIT\r\n"));
        connection.getSession().setFriendAddr("127.0.0.1");
        new EmailReceipt(connection, new ListenerConfig().setMaxCommandsPerMinute(3).setTarpitDelayMillis(0)).run();

        assertTrue(connection.getOutput().endsWith(SmtpResponses.TOO_MANY_COMMANDS_421
                + " [" + connection.getSession().getUID() + "]\r\n"), connection.getOutput());
        assertFalse(connection.getOutput().contains("221 "), connection.getOutput());
        assertEquals("rate_limit", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void aConnectionOverTheLimitIsSlowedDownAndKeptServing() {
        // Five commands over the limit of three each wait the tarpit delay, then are served.
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "EHLO example.com\r\n" + "NOOP\r\n".repeat(6) + "QUIT\r\n"));
        connection.getSession().setFriendAddr("127.0.0.1");
        long start = System.nanoTime();
        new EmailReceipt(connection, new ListenerConfig().setMaxCommandsPerMinute(3).setTarpitDelayMillis(50)).run();

        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(250), "Delayed");
        assertFalse(connection.getOutput().contains("421 "), connection.getOutput());
        assertEquals("quit", connection.getSmtpAuditContext().getTerminationReason());
    }

    @Test
    void aConnectionOverTheLimitIsClosedWhileTheServerIsUnderStress() {
        // One connection is all this node takes, so it is under stress and the worker is not held.
        ConnectionTracker.recordConnection("192.0.2.1");
        try {
            ConnectionMock connection = new ConnectionMock(new StringBuilder(
                    "EHLO example.com\r\n" + "NOOP\r\n".repeat(5) + "QUIT\r\n"));
            connection.getSession().setFriendAddr("127.0.0.1");
            new EmailReceipt(connection, new ListenerConfig().setMaxCommandsPerMinute(3).setTarpitDelayMillis(50)
                    .setMaxTotalConnections(1)).run();

            assertTrue(connection.getOutput().endsWith(SmtpResponses.TOO_MANY_COMMANDS_421
                    + " [" + connection.getSession().getUID() + "]\r\n"), connection.getOutput());
            assertEquals("rate_limit", connection.getSmtpAuditContext().getTerminationReason());
        } finally {
            ConnectionTracker.recordDisconnection("192.0.2.1");
        }
    }
}
