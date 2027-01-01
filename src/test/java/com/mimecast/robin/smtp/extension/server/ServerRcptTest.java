package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.verb.Verb;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import javax.mail.internet.InternetAddress;
import javax.naming.ConfigurationException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class ServerRcptTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void processWithScenario() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().addEnvelope(new MessageEnvelope());

        Verb verb = new Verb("RCPT TO: <friday-123@example.com>");

        ServerRcpt rcpt = new ServerRcpt();
        boolean process = rcpt.process(connection, verb);

        assertTrue(process);
        assertEquals("friday-123@example.com", rcpt.getAddress().getAddress());
        assertEquals("friday-123@example.com", connection.getSession().getEnvelopes().getLast().getRcpts().get(0));
    }

    @Test
    void processWithTempFailScenario() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().addEnvelope(new MessageEnvelope());

        Verb verb = new Verb("RCPT TO: <tempfail@mirobinbot.com>");

        ServerRcpt rcpt = new ServerRcpt();
        boolean process = rcpt.process(connection, verb);

        // Temp failure returns false (4xx response).
        assertFalse(process);
        // Recipient should NOT be added to envelope on failure.
        assertTrue(connection.getSession().getEnvelopes().getLast().getRcpts().isEmpty());
    }

    @Test
    void processWithPermFailScenario() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().addEnvelope(new MessageEnvelope());

        Verb verb = new Verb("RCPT TO: <permfail-reject@mirobinbot.com>");

        ServerRcpt rcpt = new ServerRcpt();
        boolean process = rcpt.process(connection, verb);

        // Perm failure returns false (5xx response).
        assertFalse(process);
        // Recipient should NOT be added to envelope on failure.
        assertTrue(connection.getSession().getEnvelopes().getLast().getRcpts().isEmpty());
    }

    @Test
    void aProxyServerThatCannotBeReachedRefusesItsRecipientsForARetry() throws IOException {
        int port;
        try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = closed.getLocalPort();
        }
        Map<String, Object> server = Config.getServer().getMap();
        Object originalProxy = server.get("proxy");
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        try {
            server.put("proxy", Map.of("enabled", true, "rules", List.of(Map.of(
                    "rcpt", ".*@proxied\\.example", "hosts", List.of("127.0.0.1"), "port", port))));
            connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com"));

            assertFalse(new ServerRcpt().process(connection, new Verb("RCPT TO:<user@proxied.example>")));
            assertFalse(new ServerRcpt().process(connection, new Verb("RCPT TO:<other@proxied.example>")));

            assertEquals(2, connection.getOutput().lines().filter(line -> line.startsWith("451 ")).count());
            assertTrue(connection.getSession().getEnvelopes().getLast().getRcpts().isEmpty());
        } finally {
            if (originalProxy != null) {
                server.put("proxy", originalProxy);
            } else {
                server.remove("proxy");
            }
            connection.getSession().closeProxyConnections();
        }
    }

    @Test
    void aRecipientLocalStorageHasNoMailboxForIsRefusedAlone() throws IOException {
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Object originalLocalMailbox = storage.get("localMailbox");
        List<String> unplaceable = List.of("postmaster", "Postmaster", "user@..", "..@example.com",
                "x".repeat(256) + "@example.com", "bad\u0000name@example.com");
        try {
            for (boolean localMailbox : new boolean[]{true, false}) {
                storage.put("localMailbox", localMailbox);
                ConnectionMock connection = new ConnectionMock(new StringBuilder());
                connection.getSession().setDirection(EmailDirection.INBOUND)
                        .addEnvelope(new MessageEnvelope().setMail("sender@example.com"));

                assertTrue(new ServerRcpt().process(connection, new Verb("RCPT TO:<user@example.com>")));
                for (String recipient : unplaceable) {
                    ServerRcpt rcpt = new ServerRcpt();
                    rcpt.address = new InternetAddress();
                    rcpt.address.setAddress(recipient);
                    assertEquals(!localMailbox, rcpt.process(connection, new Verb("RCPT TO:<" + recipient + ">")), recipient);
                }

                assertEquals(localMailbox ? List.of("user@example.com") : 1 + unplaceable.size(),
                        localMailbox ? connection.getSession().getEnvelopes().getLast().getRcpts()
                                : connection.getSession().getEnvelopes().getLast().getRcpts().size());
                assertEquals(localMailbox ? unplaceable.size() : 0,
                        connection.getOutput().lines().filter(line -> line.startsWith("550 5.1.1 ")).count());
            }

            // The sender's outbox has the only copy of a submitted message.
            storage.put("localMailbox", true);
            ConnectionMock submission = new ConnectionMock(new StringBuilder());
            submission.getSession().setDirection(EmailDirection.OUTBOUND)
                    .addEnvelope(new MessageEnvelope().setMail("sender@example.com"));
            assertTrue(new ServerRcpt().process(submission, new Verb("RCPT TO:<postmaster>")));
        } finally {
            if (originalLocalMailbox != null) {
                storage.put("localMailbox", originalLocalMailbox);
            } else {
                storage.remove("localMailbox");
            }
        }
    }

    @Test
    void processWithEqualsInLocalPart() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().addEnvelope(new MessageEnvelope());

        Verb verb = new Verb("RCPT TO:<SRS0=HHH=TT=example.org=alice@example.com> NOTIFY=FAILURE");

        ServerRcpt rcpt = new ServerRcpt();
        boolean process = rcpt.process(connection, verb);

        assertTrue(process);
        assertEquals("SRS0=HHH=TT=example.org=alice@example.com", rcpt.getAddress().getAddress());
        assertEquals("SRS0=HHH=TT=example.org=alice@example.com",
                connection.getSession().getEnvelopes().getLast().getRcpts().get(0));
    }

    @Test
    void aReportingAddressIsABotForAnAuthenticatedSenderOnly() throws IOException {
        Verb verb = new Verb("RCPT TO:<reportSpam@example.com>");

        ConnectionMock anonymous = new ConnectionMock(new StringBuilder());
        anonymous.getSession().addEnvelope(new MessageEnvelope());
        new ServerRcpt().process(anonymous, verb);
        assertFalse(anonymous.getSession().getEnvelopes().getLast().isBotAddress("reportSpam@example.com"));

        ConnectionMock authenticated = new ConnectionMock(new StringBuilder());
        authenticated.getSession().setAuth(true).addEnvelope(new MessageEnvelope());
        assertTrue(new ServerRcpt().process(authenticated, verb));
        assertTrue(authenticated.getSession().getEnvelopes().getLast().isBotAddress("reportSpam@example.com"));
    }

    @Test
    void theSignInABotAsksForIsItsSettingAndOnlyByDefaultThatOfReporting() throws IOException {
        Map<String, Object> server = Config.getServer().getMap();
        Object original = server.put("bots", Map.of("bots", List.of(
                Map.of("addressPattern", "^open@example\\.com$", "botName", "learnham", "requireAuth", false),
                Map.of("addressPattern", "^closed@example\\.com$", "botName", "session", "requireAuth", true),
                Map.of("addressPattern", "^ham@example\\.com$", "botName", "learnham"),
                Map.of("addressPattern", "^session@example\\.com$", "botName", "session"))));
        try {
            // Address, signed in, taken as a bot address.
            for (Object[] expected : new Object[][]{
                    {"open@example.com", false, true}, {"open@example.com", true, true},
                    {"closed@example.com", false, false}, {"closed@example.com", true, true},
                    {"ham@example.com", false, false}, {"ham@example.com", true, true},
                    {"session@example.com", false, true}, {"session@example.com", true, true}}) {
                String address = (String) expected[0];
                ConnectionMock connection = new ConnectionMock(new StringBuilder());
                connection.getSession().setAuth((boolean) expected[1]).addEnvelope(new MessageEnvelope());

                assertTrue(new ServerRcpt().process(connection, new Verb("RCPT TO:<" + address + ">")));

                MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
                assertEquals(expected[2], envelope.isBotAddress(address), address + " signed in: " + expected[1]);
                // Mail for the address of a bot that did not take it is mail like any other.
                assertEquals(List.of(address), envelope.getRcpts());
            }
        } finally {
            if (original != null) {
                server.put("bots", original);
            } else {
                server.remove("bots");
            }
        }
    }
}
