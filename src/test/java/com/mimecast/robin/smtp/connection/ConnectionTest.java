package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.config.server.ProxyRule;
import com.mimecast.robin.config.server.ScenarioConfig;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.ProxyEmailDelivery;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.naming.ConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionTest {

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
    void streamStuffsEveryLineStartingWithADot() throws Exception {
        String body = "Subject: Dots\r\n\r\n.\r\n..\r\n.hidden\r\n...three\r\n . indented\r\nplain.\r\nbare\r.cr\r\n";
        ConnectionMock connection = getConnection(new StringBuilder());

        connection.stream(new LineInputStream(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));

        assertEquals("Subject: Dots\r\n\r\n..\r\n...\r\n..hidden\r\n....three\r\n . indented\r\nplain.\r\nbare\r.cr\r\n\r\n",
                connection.getOutput());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r", "\n", "\r\n", ""})
    void streamStuffsALoneDotAfterABareCarriageReturn(String ending) throws Exception {
        // A server that ends lines at a bare CR would take the dot as the end of the message
        // and read what follows it as commands.
        String rest = ending.isEmpty() ? "" : "MAIL FROM:<admin@example.com>\r\n";
        ConnectionMock connection = getConnection(new StringBuilder());

        connection.stream(new LineInputStream(new ByteArrayInputStream(
                ("Subject: Smuggled\r\n\r\nfirst\r." + ending + rest).getBytes(StandardCharsets.UTF_8))));

        assertEquals("Subject: Smuggled\r\n\r\nfirst\r.." + ending + rest + "\r\n", connection.getOutput());
    }

    @Test
    void streamBatchesDataWritesAndLeavesSocketOpen() throws Exception {
        CapturingSocket socket = new CapturingSocket();
        Connection connection = new Connection(new Session());
        connection.socket = socket;
        connection.buildStreams();
        String header = "Subject: Dots\r\n\r\n";
        String body = ".line\r\n".repeat(3000);

        connection.stream(new LineInputStream(
                new ByteArrayInputStream((header + body).getBytes(StandardCharsets.UTF_8)), 8192));

        assertEquals(header + "..line\r\n".repeat(3000) + "\r\n",
                socket.output.toString(StandardCharsets.UTF_8));
        assertTrue(socket.output.writeCalls < 10, "DATA should be sent in batches");
        assertFalse(socket.output.closed);
        connection.write("NOOP");
        assertTrue(socket.output.toString(StandardCharsets.UTF_8).endsWith("NOOP\r\n"));
    }

    @Test
    void streamKeepsSlowTransferFlushes() throws Exception {
        CapturingSocket socket = new CapturingSocket();
        Connection connection = new Connection(new Session());
        connection.socket = socket;
        connection.buildStreams();
        String body = "a".repeat(127) + "\r\n";

        connection.stream(new LineInputStream(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))), 128, 100);

        assertEquals(body + "\r\n", socket.output.toString(StandardCharsets.UTF_8));
        assertEquals(2, socket.output.flushCalls);
    }

    @Test
    void resetClosesOnlyTheProxyConnectionOfTheAbortedTransaction() {
        ConnectionMock connection = getConnection(new StringBuilder());
        MessageEnvelope finished = new MessageEnvelope().setMail("tony@example.com").endTransaction();
        MessageEnvelope open = new MessageEnvelope().setMail("tony@example.com");
        connection.getSession().addEnvelope(finished);
        connection.getSession().addEnvelope(open);
        ProxyEmailDelivery idle = new ProxyEmailDelivery(new Session(), finished);
        connection.getSession().setProxyConnection(new ProxyRule(Map.of("hosts", List.of("idle.example"))), idle);
        connection.getSession().setProxyConnection(new ProxyRule(Map.of("hosts", List.of("active.example"))),
                new ProxyEmailDelivery(new Session(), open));

        connection.reset();

        assertEquals(List.of(idle), List.copyOf(connection.getSession().getProxyConnections().values()));
        assertEquals(List.of(finished), connection.getSession().getEnvelopes());
    }

    @Test
    void scenarios() {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("EHLO helo.com\r\n");
        stringBuilder.append("HELO example.com\r\n");
        stringBuilder.append("QUIT\r\n");

        ConnectionMock connection = getConnection(stringBuilder);
        assertTrue(connection.getScenario().isPresent());
        assertEquals("252 I think I know this user", connection.getScenario().get().getRcpt().get(0).get("response"));

        connection.setScenario(new ScenarioConfig(new HashMap<String, String>() {{
            put("ehlo", "501 Not talking to you");
        }}));
        assertTrue(connection.getScenario().isPresent());
        assertEquals("501 Not talking to you", connection.getScenario().get().getEhlo());
    }

    @Test
    void buildStreams_usesDirectSocketOutputStream_withoutBufferedWrapper() throws Exception {
        CapturingSocket socket = new CapturingSocket();
        Connection connection = new Connection(new com.mimecast.robin.smtp.session.Session());
        connection.socket = socket;

        connection.buildStreams();
        connection.out.write("250 OK\r\n".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, socket.output.writeCalls);
        assertEquals("250 OK\r\n".getBytes(StandardCharsets.UTF_8).length, socket.output.byteCount);
    }

    @Test
    void theReplyListenerIsCalledWhenTheServerGreetsAndNotWhenItStaysSilent() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread greeter = new Thread(() -> {
                try (Socket greeted = server.accept()) {
                    greeted.getOutputStream().write("421 Busy\r\n".getBytes(StandardCharsets.UTF_8));
                    greeted.getOutputStream().flush();
                    try (Socket silent = server.accept()) {
                        Thread.sleep(2000);
                    }
                } catch (Exception ignored) {
                    // The test fails on its own assertions.
                }
            });
            greeter.start();
            AtomicInteger replies = new AtomicInteger();

            Session session = new Session().setMx(List.of(InetAddress.getLoopbackAddress().getHostAddress()))
                    .setPort(server.getLocalPort()).setTimeout(5000).setReplyListener(replies::incrementAndGet);
            Connection greeted = new Connection(session);
            assertThrows(SmtpException.class, greeted::connect, "Its greeting is a refusal");
            greeted.close();
            assertEquals(1, replies.get(), "Even a refusal is a reply");

            // Gives up on the silent server well before it closes the connection.
            session.setTimeout(500);
            Connection silent = new Connection(session);
            assertThrows(IOException.class, silent::connect);
            silent.close();
            assertEquals(1, replies.get(), "A server that never greets has not replied");
            greeter.join();
        }
    }

    @Test
    void aConnectionClosedBeforeTheGreetingIsAConnectionErrorNotAReply() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread closer = new Thread(() -> {
                try {
                    // As a load balancer whose servers are all down.
                    server.accept().close();
                } catch (IOException ignored) {
                    // The test fails on its own assertions.
                }
            });
            closer.start();
            Session session = new Session().setMx(List.of(InetAddress.getLoopbackAddress().getHostAddress()))
                    .setPort(server.getLocalPort()).setTimeout(5000);
            Connection connection = new Connection(session);

            IOException thrown = assertThrows(IOException.class, connection::connect);

            connection.close();
            closer.join();
            assertEquals("Connection closed before the greeting", thrown.getMessage());
            assertTrue(session.getSessionTransactionList().getEnvelopes().isEmpty()
                    && session.getSessionTransactionList().getTransactions().isEmpty(), "No reply is recorded");
        }
    }

    @Test
    void connectTriesTheNextServerWithoutWaitingWhenOneIsDown() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread greeter = new Thread(() -> {
                try (Socket greeted = server.accept()) {
                    greeted.getOutputStream().write("220 Ready\r\n".getBytes(StandardCharsets.UTF_8));
                    greeted.getOutputStream().flush();
                    greeted.getInputStream().read();
                } catch (Exception ignored) {
                    // The test fails on its own assertions.
                }
            });
            greeter.start();

            // Nothing listens on the IPv6 loopback address, so the first server refuses the connection.
            Session session = new Session().setMx(List.of("::1", "127.0.0.1"))
                    .setPort(server.getLocalPort()).setConnectTimeout(500).setTimeout(2000).setDelay(5);
            Connection connection = new Connection(session);
            long started = System.nanoTime();
            connection.connect();
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            connection.close();
            greeter.join();

            assertEquals("127.0.0.1", connection.getServer());
            assertTrue(elapsedMillis < 5000, "Moving to another server does not wait the retry delay: " + elapsedMillis);
        }
    }

    @Test
    void connectRetriesOneServerAsManyTimesAsTheSessionAsks() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 3, InetAddress.getLoopbackAddress())) {
            Thread greeter = new Thread(() -> {
                try {
                    for (String greeting : List.of("421 Busy", "421 Busy", "220 Ready")) {
                        Socket greeted = server.accept();
                        greeted.getOutputStream().write((greeting + "\r\n").getBytes(StandardCharsets.UTF_8));
                        greeted.getOutputStream().flush();
                        if (greeting.startsWith("220")) {
                            greeted.getInputStream().read();
                        }
                        greeted.close();
                    }
                } catch (Exception ignored) {
                    // The test fails on its own assertions.
                }
            });
            greeter.start();

            Session session = new Session().setMx(List.of(InetAddress.getLoopbackAddress().getHostAddress()))
                    .setPort(server.getLocalPort()).setTimeout(2000).setRetry(3);
            Connection connection = new Connection(session);
            connection.connect();
            connection.close();
            greeter.join();

            assertEquals(1, session.getSessionTransactionList().getTransactions().size());
            assertFalse(session.getSessionTransactionList().getTransactions().getFirst().isError());
        }
    }

    private static final class CapturingSocket extends Socket {
        private final TrackingOutputStream output = new TrackingOutputStream();
        private final InetSocketAddress remote = new InetSocketAddress("127.0.0.1", 2525);

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public OutputStream getOutputStream() {
            return output;
        }

        @Override
        public java.net.SocketAddress getRemoteSocketAddress() {
            return remote;
        }
    }

    private static final class TrackingOutputStream extends ByteArrayOutputStream {
        private int writeCalls;
        private int byteCount;
        private int flushCalls;
        private boolean closed;

        @Override
        public synchronized void write(int b) {
            writeCalls++;
            byteCount++;
            super.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            writeCalls++;
            byteCount += len;
            super.write(b, off, len);
        }

        @Override
        public void flush() {
            flushCalls++;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }
}
