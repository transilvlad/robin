package com.mimecast.robin.smtp;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
