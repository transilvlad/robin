package com.mimecast.robin.smtp.extension.client;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.mx.dane.DaneRecord;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.QueueMutationType;
import com.mimecast.robin.queue.RelayDequeue;
import com.mimecast.robin.queue.RelayQueueWorkResult;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.relay.RelayMessage;
import com.mimecast.robin.smtp.EmailDelivery;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.extension.server.ServerRcpt;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.smtp.security.TestCertificate;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.storage.LmtpConnectionPool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TLS towards a server that is configured with it, such as a relay, a proxy or an LMTP server, or that has a policy.
 */
@Isolated
class ConfiguredTlsTest {
    private static TestCertificate certificate;

    @BeforeAll
    static void before(@TempDir Path dir) throws Exception {
        Foundation.init("src/test/resources/cfg/");
        certificate = new TestCertificate(dir);
    }

    @ParameterizedTest
    @CsvSource({
            // STARTTLS offered, certificate trusted, host, self-signed allowed, credentials sent.
            "true, true, localhost, false, true",
            "true, true, 127.0.0.1, false, false",
            "true, false, localhost, false, false",
            "true, false, 127.0.0.1, true, true",
            "false, true, localhost, false, false",
            "false, true, localhost, true, false"
    })
    void credentialsAreOnlySentOverTlsToTheServerConfigured(boolean offered, boolean trusted, String host,
                                                           boolean allowSelfSigned, boolean sent) throws Exception {
        Map<String, Object> server = Config.getServer().getMap();
        Object originalProxy = server.get("proxy");
        Object originalAllowSelfSigned = server.put("allowSelfSigned", allowSelfSigned);
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        List<String> clear = new CopyOnWriteArrayList<>();
        List<String> encrypted = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> serve(listener, offered ? StartTls.OFFERED : StartTls.ABSENT, certificate, clear, encrypted));
            Factories.setTrustManager(trusted ? certificate::trustManager : null);
            server.put("proxy", Map.of("enabled", true, "rules", List.of(Map.of("rcpt", ".*@proxied\\.example",
                    "hosts", List.of(host), "port", listener.getLocalPort(), "tls", true,
                    "authUsername", "proxy", "authPassword", "test-only"))));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com"));

            assertEquals(sent, new ServerRcpt().process(connection, new Verb("RCPT TO:<user@proxied.example>")));

            assertTrue(clear.stream().noneMatch(line -> line.startsWith("AUTH") || line.startsWith("MAIL")), clear.toString());
            assertEquals(sent, encrypted.stream().anyMatch(line -> line.startsWith("AUTH")), encrypted.toString());
        } finally {
            connection.getSession().closeProxyConnections();
            Factories.setTrustManager(null);
            server.put("allowSelfSigned", originalAllowSelfSigned);
            if (originalProxy != null) {
                server.put("proxy", originalProxy);
            } else {
                server.remove("proxy");
            }
        }
    }

    /**
     * How the server of a test answers when TLS is wanted.
     */
    private enum StartTls {
        ABSENT(""), OFFERED("220 2.0.0 Ready"), BROKEN("220 2.0.0 Ready"), REFUSED("454 4.7.0 TLS not available"),
        UNKNOWN("502 5.5.1 Unrecognized command"), REJECTED("554 5.7.3 Unable to initialize security subsystem"),
        DROPPED(null);

        private final String reply;

        StartTls(String reply) {
            this.reply = reply;
        }
    }

    @ParameterizedTest
    @CsvSource({
            // Server, STARTTLS, certificate trusted, host, self-signed allowed, delivered.
            "relay, OFFERED, true, localhost, false, true",
            "relay, OFFERED, true, 127.0.0.1, false, false",
            "relay, OFFERED, false, localhost, false, false",
            "relay, OFFERED, false, 127.0.0.1, true, true",
            "relay, ABSENT, true, localhost, true, false",
            "relay, REFUSED, true, localhost, true, false",
            "relay, UNKNOWN, true, localhost, true, false",
            "relay, REJECTED, true, localhost, true, false",
            "relay, DROPPED, true, localhost, true, false",
            "relay, BROKEN, true, localhost, true, false",
            "proxy, OFFERED, true, localhost, false, true",
            "proxy, OFFERED, false, localhost, false, false",
            "proxy, ABSENT, true, localhost, true, false",
            "proxy, REFUSED, true, localhost, true, false",
            "proxy, UNKNOWN, true, localhost, true, false",
            "proxy, REJECTED, true, localhost, true, false",
            "proxy, DROPPED, true, localhost, true, false",
            "proxy, BROKEN, true, localhost, true, false",
            "lmtp, OFFERED, true, localhost, false, true",
            "lmtp, OFFERED, true, 127.0.0.1, false, false",
            "lmtp, OFFERED, false, localhost, false, false",
            "lmtp, OFFERED, false, 127.0.0.1, true, true",
            "lmtp, ABSENT, true, localhost, true, false",
            "lmtp, REFUSED, true, localhost, true, false",
            "lmtp, UNKNOWN, true, localhost, true, false",
            "lmtp, REJECTED, true, localhost, true, false",
            "lmtp, DROPPED, true, localhost, true, false",
            "lmtp, BROKEN, true, localhost, true, false"
    })
    void aServerConfiguredWithTlsGetsNoMailInClearText(String kind, StartTls startTls, boolean trusted, String host,
                                                       boolean allowSelfSigned, boolean delivered) throws Exception {
        Map<String, Object> server = Config.getServer().getMap();
        Object originalAllowSelfSigned = server.put("allowSelfSigned", allowSelfSigned);
        List<String> clear = new CopyOnWriteArrayList<>();
        List<String> encrypted = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> serve(listener, startTls, certificate, clear, encrypted));
            Factories.setTrustManager(trusted ? certificate::trustManager : null);
            MessageEnvelope envelope = new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com")
                    .addRcpt("other@example.com").setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8));

            boolean success = switch (kind) {
                case "relay" -> relay(envelope, host, listener.getLocalPort());
                case "proxy" -> proxy(envelope, host, listener.getLocalPort());
                default -> lmtp(envelope, host, listener.getLocalPort());
            };

            assertEquals(delivered, success, clear + " " + encrypted);
            assertTrue(clear.stream().noneMatch(line -> line.startsWith("MAIL") || line.startsWith("RCPT")), clear.toString());
            assertEquals(delivered, encrypted.stream().anyMatch(line -> line.startsWith("MAIL")), encrypted.toString());
            if (delivered) {
                assertTrue(encrypted.getFirst().startsWith("lmtp".equals(kind) ? "LHLO" : "EHLO"), encrypted.toString());
            }
        } finally {
            Factories.setTrustManager(null);
            server.put("allowSelfSigned", originalAllowSelfSigned);
        }
    }

    @ParameterizedTest
    @CsvSource({
            // Host name the session has for the address, self-signed allowed, delivered.
            "localhost, false, true",
            "mx.example, false, false",
            ", false, false",
            "mx.example, true, true",
            ", true, true"
    })
    void aServerFoundByNameAndConnectedToByAddressIsCheckedForItsName(String hostname, boolean allowSelfSigned,
                                                                      boolean delivered) throws Exception {
        Map<String, Object> server = Config.getServer().getMap();
        Object originalAllowSelfSigned = server.put("allowSelfSigned", allowSelfSigned);
        List<String> clear = new CopyOnWriteArrayList<>();
        List<String> encrypted = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> serve(listener, StartTls.OFFERED, certificate, clear, encrypted));
            // The certificate is trusted either way: only the name it is checked for differs.
            Factories.setTrustManager(certificate::trustManager);
            // As the reply of a bot is routed: to the address of the sender's MX host, with no policy.
            Session session = new Session().setMx(List.of("127.0.0.1")).setPort(listener.getLocalPort())
                    .setMxHostnames(hostname == null ? Map.of() : Map.of("127.0.0.1", hostname))
                    .setEhlo("client.example").setTls(true)
                    .addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com")
                            .setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8)));

            new EmailDelivery(session).send();

            assertTrue(clear.stream().noneMatch(line -> line.startsWith("MAIL")), clear.toString());
            assertEquals(delivered, encrypted.stream().anyMatch(line -> line.startsWith("MAIL")), encrypted.toString());
        } finally {
            Factories.setTrustManager(null);
            server.put("allowSelfSigned", originalAllowSelfSigned);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCaseOrAnMxHostWithoutTlsStillGetsItsMail(boolean mx) throws Exception {
        List<String> clear = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> serve(listener, StartTls.ABSENT, null, clear, clear));
            Session session = new Session().setMx(List.of("localhost")).setPort(listener.getLocalPort())
                    .setEhlo("client.example").setTls(true)
                    .setSecurityPolicy(mx ? SecurityPolicy.opportunistic("localhost") : null)
                    .addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com")
                            .setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8)));

            new EmailDelivery(session).send();

            assertTrue(clear.stream().anyMatch(line -> line.startsWith("MAIL")), clear.toString());
        }
    }

    @ParameterizedTest
    @CsvSource({
            // Policy of the MX host, STARTTLS, certificate as the policy has it, what becomes of the queued message.
            "DANE, OFFERED, true, ACK", "DANE, OFFERED, false, RESCHEDULE",
            "DANE, ABSENT, true, RESCHEDULE", "DANE, REFUSED, true, RESCHEDULE", "DANE, UNKNOWN, true, RESCHEDULE",
            "DANE, REJECTED, true, RESCHEDULE", "DANE, DROPPED, true, RESCHEDULE", "DANE, BROKEN, true, RESCHEDULE",
            "MTA_STS, OFFERED, true, ACK", "MTA_STS, OFFERED, false, RESCHEDULE",
            "MTA_STS, ABSENT, true, RESCHEDULE", "MTA_STS, REFUSED, true, RESCHEDULE", "MTA_STS, UNKNOWN, true, RESCHEDULE",
            "MTA_STS, REJECTED, true, RESCHEDULE", "MTA_STS, DROPPED, true, RESCHEDULE", "MTA_STS, BROKEN, true, RESCHEDULE",
            // Nothing requires TLS: any certificate will do, a host without STARTTLS gets the mail in clear text,
            // and one that offers it and refuses it is tried again, as when the negotiation fails.
            "OPPORTUNISTIC, OFFERED, false, ACK", "OPPORTUNISTIC, ABSENT, false, ACK",
            "OPPORTUNISTIC, REFUSED, false, RESCHEDULE", "OPPORTUNISTIC, UNKNOWN, false, RESCHEDULE",
            "OPPORTUNISTIC, REJECTED, false, RESCHEDULE", "OPPORTUNISTIC, DROPPED, false, RESCHEDULE",
            "OPPORTUNISTIC, BROKEN, false, RESCHEDULE"
    })
    void anMxHostThatFailsTheTlsItsPolicyRequiresOnlyDefersTheMail(SecurityPolicy.PolicyType type, StartTls startTls,
                                                                   boolean matching, QueueMutationType outcome) throws Exception {
        List<String> clear = new CopyOnWriteArrayList<>();
        List<String> encrypted = new CopyOnWriteArrayList<>();
        Map<String, Object> server = Config.getServer().getMap();
        Map<String, Object> original = new HashMap<>(server);
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            server.putAll(certificate.trustStore());
            Thread.ofVirtual().start(() -> serve(listener, startTls, certificate, clear, encrypted));
            // As MX delivery makes it for each host.
            Session session = new Session().setMx(List.of("localhost")).setPort(listener.getLocalPort())
                    .setEhlo("client.example").setTls(true).setSecurityPolicy(switch (type) {
                        case DANE -> SecurityPolicy.dane("localhost", List.of(new DaneRecord("localhost", 3, 0, 1,
                                matching ? certificate.sha256() : "00".repeat(32), "")));
                        case MTA_STS -> SecurityPolicy.mtaSts(matching ? "localhost" : "mx.example", "enforce");
                        case OPPORTUNISTIC -> SecurityPolicy.opportunistic("localhost");
                    }).addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com")
                            .addRcpt("other@example.com").setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8)));

            RelayQueueWorkResult result = work(queue -> queue.enqueue(new RelaySession(session).setProtocol("esmtp")));

            assertEquals(outcome, result.mutation().type(), result.mutation().lastError());
            assertEquals(List.of(), result.newItems(), "No sender is notified of a server without TLS");
            assertEquals(startTls == StartTls.ABSENT && outcome == QueueMutationType.ACK,
                    clear.stream().anyMatch(line -> line.startsWith("MAIL")), clear.toString());
            if (type != SecurityPolicy.PolicyType.OPPORTUNISTIC && outcome == QueueMutationType.RESCHEDULE) {
                assertTrue(result.mutation().lastError().startsWith("451 4.7.4 Security policy " + type),
                        result.mutation().lastError());
            }
        } finally {
            server.keySet().removeAll(certificate.trustStore().keySet());
            certificate.trustStore().keySet().stream().filter(original::containsKey)
                    .forEach(name -> server.put(name, original.get(name)));
        }
    }

    /**
     * Relays a received message by way of the queue, as the relay does.
     */
    private static boolean relay(MessageEnvelope envelope, String host, int port) throws IOException {
        return dequeue(queue -> {
            Connection received = new Connection(new Session().setDirection(EmailDirection.INBOUND).addEnvelope(envelope));
            new RelayMessage(received).setRelayConfig(new BasicConfig(Map.of("inboundEnabled", true, "host", host,
                    "port", port, "protocol", "ESMTP", "tls", true, "disableRelayHeader", true))).relay();
        });
    }

    private interface Enqueue {
        void to(PersistentQueue<RelaySession> queue) throws IOException;
    }

    /**
     * Delivers what is queued once, as a worker does.
     *
     * @return True if delivered, false if every recipient is left for a retry without a notification.
     */
    private static boolean dequeue(Enqueue enqueue) throws IOException {
        RelayQueueWorkResult result = work(enqueue);
        assertEquals(List.of(), result.newItems(), "No sender is notified of a server without TLS");
        if (result.mutation().type() == QueueMutationType.ACK) {
            return true;
        }
        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type(), result.mutation().lastError());
        assertEquals(List.of("user@example.com", "other@example.com"),
                result.mutation().item().getPayload().getSession().getEnvelopes().getFirst().getRcpts());
        return false;
    }

    private static RelayQueueWorkResult work(Enqueue enqueue) throws IOException {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        try {
            enqueue.to(queue);
            var item = queue.list(0, 1, QueueListFilter.activeOnly()).items().getFirst();
            List<MessageEnvelope> envelopes = new ArrayList<>(item.getPayload().getSession().getEnvelopes());

            var result = new RelayDequeue(queue).processClaimedItem(item, item.getCreatedAtEpochSeconds());

            result.newItems().forEach(notification -> envelopes.addAll(notification.getSession().getEnvelopes()));
            for (MessageEnvelope envelope : envelopes) {
                if (envelope.getFile() != null) {
                    Files.deleteIfExists(Path.of(envelope.getFile()));
                }
            }
            return result;
        } finally {
            queue.clear();
            queue.close();
            Factories.setQueueDatabase(null);
        }
    }

    private static boolean proxy(MessageEnvelope envelope, String host, int port) throws Exception {
        Map<String, Object> server = Config.getServer().getMap();
        Object originalProxy = server.get("proxy");
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        try {
            server.put("proxy", Map.of("enabled", true, "rules", List.of(Map.of("rcpt", "user@example\\.com",
                    "hosts", List.of(host), "port", port, "tls", true))));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(envelope);
            boolean accepted = new ServerRcpt().process(connection, new Verb("RCPT TO:<user@example.com>"));
            assertTrue(connection.getOutput().startsWith(accepted ? "250 " : "451 "), connection.getOutput());
            return accepted;
        } finally {
            connection.getSession().closeProxyConnections();
            if (originalProxy != null) {
                server.put("proxy", originalProxy);
            } else {
                server.remove("proxy");
            }
        }
    }

    private static boolean lmtp(MessageEnvelope envelope, String host, int port) throws IOException {
        LmtpConnectionPool previous = LmtpPool.use(new LmtpConnectionPool(1, 5, 60, 60, 10, List.of(host), port, true));
        try {
            return dequeue(queue -> queue.enqueue(new RelaySession(new Session().addEnvelope(envelope)).setProtocol("lmtp")));
        } finally {
            LmtpPool.use(previous).close();
        }
    }

    /**
     * Stands in for the server, which has the pool that queued mail is delivered with.
     */
    private static final class LmtpPool extends Server {
        private static LmtpConnectionPool use(LmtpConnectionPool pool) {
            LmtpConnectionPool previous = lmtpPool;
            lmtpPool = pool;
            return previous;
        }
    }

    /**
     * Serves SMTP, keeping the commands that came in clear text apart from those that came over TLS.
     */
    private static void serve(ServerSocket listener, StartTls startTls, TestCertificate certificate,
                              List<String> clear, List<String> encrypted) {
        while (!listener.isClosed()) {
            try (Socket socket = listener.accept()) {
                reply(socket, "220 mock.example ESMTP");
                if (converse(socket, startTls, clear)) {
                    try (SSLSocket tls = (SSLSocket) certificate.serverContext().getSocketFactory()
                            .createSocket(socket, null, socket.getPort(), true)) {
                        tls.setUseClientMode(false);
                        converse(tls, StartTls.ABSENT, encrypted);
                    }
                }
            } catch (Exception e) {
                // Closed, or the client left.
            }
        }
    }

    /**
     * Answers commands until the client leaves.
     *
     * @return True once the client may start TLS.
     */
    private static boolean converse(Socket socket, StartTls startTls, List<String> commands) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        boolean lmtp = false;
        int recipients = 0;
        String line;
        while ((line = in.readLine()) != null) {
            commands.add(line);
            lmtp |= line.startsWith("LHLO");
            recipients += line.startsWith("RCPT") ? 1 : 0;
            if (line.equals("STARTTLS")) {
                if (startTls.reply != null) {
                    reply(socket, startTls.reply);
                }
                if (startTls == StartTls.OFFERED) {
                    return true;
                } else if (startTls == StartTls.BROKEN || startTls == StartTls.DROPPED) {
                    return false;
                }
                continue;
            }
            if (line.equals("DATA")) {
                reply(socket, "354 Go ahead");
                while ((line = in.readLine()) != null && !line.equals(".")) {
                    // Content is not kept.
                }
                // LMTP answers for each recipient; the last of these replies is the one below.
                for (int i = 1; lmtp && i < recipients; i++) {
                    reply(socket, "250 2.0.0 OK");
                }
                line = "";
            }
            reply(socket, line.startsWith("EHLO") || line.startsWith("LHLO")
                    ? "250-mock.example\r\n" + (startTls == StartTls.ABSENT ? "" : "250-STARTTLS\r\n") + "250 AUTH PLAIN"
                    : line.startsWith("AUTH") ? "235 2.7.0 Accepted"
                    : line.startsWith("QUIT") ? "221 2.0.0 Closing" : "250 2.0.0 OK");
        }
        return false;
    }

    private static void reply(Socket socket, String line) throws IOException {
        socket.getOutputStream().write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
    }
}
