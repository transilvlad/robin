package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.config.server.ProxyRule;
import com.mimecast.robin.config.server.WebhookConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.ProxyEmailDelivery;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.SmtpMockServer;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.smtp.webhook.WebhookCaller;
import com.mimecast.robin.smtp.webhook.WebhookResponse;
import com.mimecast.robin.storage.LocalStorageClient;
import com.mimecast.robin.storage.StorageProcessor;
import com.mimecast.robin.util.Sleep;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.naming.ConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class ServerDataTest {

    @TempDir
    Path tempDirectory;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @ParameterizedTest
    @CsvSource({
            "false, 1048576, 1, UTC, +0000",
            "true, 1048576, 1, UTC, +0000",
            "false, 0, 1, GMT+05:30, +0530",
            "true, 0, 1, GMT+05:30, +0530",
            "false, 1048576, 2, UTC, +0000",
            "true, 1048576, 2, UTC, +0000",
            "false, 0, 2, GMT+05:30, +0530",
            "true, 0, 2, GMT+05:30, +0530"
    })
    void prependsReceivedHeaderBeforeStorageAndQueueing(boolean bdat, long bufferSize, int recipientCount,
                                                       String timeZone, String expectedOffset) throws Exception {
        TimeZone originalTimeZone = TimeZone.getDefault();
        Locale originalLocale = Locale.getDefault();
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        ByteArrayOutputStream savedMessage = new ByteArrayOutputStream();
        String message = "Received: from previous.example.com by sender.example.com; Mon, 26 Oct 2026 18:00:00 +0000\r\n"
                + "From: sender@example.com\r\nSubject: Test\r\n\r\ncaf\u00e9";
        byte[] messageBytes = message.getBytes(StandardCharsets.UTF_8);
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(timeZone));
            Locale.setDefault(Locale.FRANCE);
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            storage.put("messageBufferMaxBytes", bufferSize);
            Factories.setStorageProcessors(List.of(() -> (connection, parser) -> {
                MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
                savedMessage.write(envelope.readMessageBytes());
                var source = envelope.getMessageSource();
                MessageEnvelope queuedEnvelope = envelope.clone();
                try {
                    RelaySession relay = new RelaySession(Factories.getSession().addEnvelope(queuedEnvelope));
                    assertTrue(QueueFiles.persistEnvelopeFiles(relay));
                    assertArrayEquals(savedMessage.toByteArray(), Files.readAllBytes(Path.of(queuedEnvelope.getFile())));
                } finally {
                    if (source instanceof RefCountedFileMessageSource refCounted) {
                        refCounted.release();
                    }
                }
                return true;
            }));
            ConnectionMock connection = new ConnectionMock(new StringBuilder(message + (bdat ? "" : "\r\n.\r\n")));
            connection.setSocket(new Socket());
            connection.getSession().setDirection(EmailDirection.INBOUND);
            connection.getSession().setEhlo("sender.example.com");
            connection.getSession().setFriendAddr("192.0.2.10");
            connection.getSession().setFriendRdns("sender.example.com");
            connection.getSession().setRdns("192.0.2.20");
            connection.getSession().setStartTls(true);
            connection.setProtocol("TLSv1.3");
            connection.setCipherSuite("TLS_AES_256_GCM_SHA384");
            MessageEnvelope envelope = new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com");
            if (recipientCount > 1) {
                envelope.addRcpt("private@example.com");
            }
            connection.getSession().addEnvelope(envelope);

            ZonedDateTime beforeReceipt = ZonedDateTime.now().minusSeconds(1);
            ServerData data = new ServerData().setEmailSizeLimit(messageBytes.length + (bdat ? 0 : 5));
            try {
                assertTrue(data.process(connection, new Verb(bdat ? "BDAT " + messageBytes.length + " LAST" : "DATA")));
            } finally {
                connection.getSession().close();
            }

            String stored = savedMessage.toString(StandardCharsets.UTF_8);
            assertTrue(stored.startsWith("Received: from sender.example.com (sender.example.com [192.0.2.10])\r\n"));
            assertTrue(stored.contains("by " + Config.getServer().getHostname() + " (RobinMTA)\r\n"));
            assertTrue(stored.contains("with ESMTPS (version=TLSv1.3 cipher=TLS_AES_256_GCM_SHA384 bits=256/256)\r\n"));
            assertTrue(stored.contains("id " + connection.getSession().getUID() + "\r\n"));
            assertEquals(recipientCount == 1, stored.contains("for <user@example.com>"));
            assertFalse(stored.contains("private@example.com"));
            int originalOffset = stored.indexOf(message);
            assertTrue(originalOffset > 0);
            assertEquals(message, stored.substring(originalOffset));
            String addedHeader = stored.substring(0, originalOffset);
            assertEquals(1, addedHeader.lines().filter(line -> line.startsWith("Received:")).count());
            String date = addedHeader.lines().reduce((first, second) -> second).orElseThrow().trim();
            assertTrue(date.endsWith(" " + expectedOffset), "Receipt date must use a numeric timezone: " + date);
            ZonedDateTime receiptTime = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME);
            assertFalse(receiptTime.isBefore(beforeReceipt));
            assertFalse(receiptTime.isAfter(ZonedDateTime.now()));
            assertEquals(messageBytes.length, data.getBytesReceived());
        } finally {
            TimeZone.setDefault(originalTimeZone);
            Locale.setDefault(originalLocale);
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
        }
    }

    @Test
    void returns451AndClosesStreamWhenReceivedHeaderCannotBeWritten() throws IOException {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean saved = new AtomicBoolean();
        OutputStream failingStream = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("Storage write failed");
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public OutputStream getStream() {
                return failingStream;
            }

            @Override
            public boolean save() {
                saved.set(true);
                return true;
            }
        });
        try {
            ConnectionMock connection = new ConnectionMock(new StringBuilder("QUIT\r\n"));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));

            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            // Refused before 354, so the client sends no message and the session goes on.
            assertFalse(connection.getOutput().contains(SmtpResponses.READY_WILLING_354), connection.getOutput());
            assertTrue(connection.getOutput().contains("451 4.3.2 Internal server error"));
            assertTrue(closed.get());
            assertFalse(saved.get());
            assertFalse(connection.getSocket().isClosed());
            assertEquals("QUIT\r\n", connection.readCommand());
        } finally {
            Factories.setStorageClient(null);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void storageFailingMidMessageIsRefusedAfterTheMessageIsRead(boolean timeout) throws IOException {
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public OutputStream getStream() {
                return new OutputStream() {
                    @Override
                    public void write(int value) {
                        // Header bytes are taken.
                    }

                    @Override
                    public void write(byte[] bytes, int offset, int length) throws IOException {
                        if (new String(bytes, offset, length, StandardCharsets.UTF_8).contains("Body")) {
                            // A storage timeout is not the client's: the session goes on.
                            throw timeout ? new SocketTimeoutException("Storage write timed out")
                                    : new IOException("Storage write failed");
                        }
                    }
                };
            }
        });
        try {
            ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Test\r\n\r\nBody\r\nMore\r\n.\r\nQUIT\r\n"));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));

            assertFalse(new ServerData().process(connection, new Verb("DATA")));

            assertTrue(connection.getOutput().endsWith(String.format(SmtpResponses.INTERNAL_ERROR_451,
                    connection.getSession().getUID()) + "\r\n"), connection.getOutput());
            assertFalse(connection.getSocket().isClosed());
            assertEquals("QUIT\r\n", connection.readCommand());
        } finally {
            Factories.setStorageClient(null);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dataOverTheSizeLimitIsReadToItsEndAndRefused(boolean blackholed) throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Big\r\n\r\n"
                + "a".repeat(100) + "\r\n" + "b".repeat(100) + "\r\n.\r\nRSET\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com").setBlackholed(blackholed));

        assertFalse(new ServerData().setEmailSizeLimit(50).process(connection, new Verb("DATA")));

        // The client reads the 552 after sending the whole message, and may go on (RFC 5321 4.2.5).
        assertTrue(connection.getOutput().endsWith(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()) + "\r\n"),
                connection.getOutput());
        assertFalse(connection.getSocket().isClosed());
        assertEquals("RSET\r\n", connection.readCommand());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dataOverTheSizeLimitWithARestOverItsDropLimitIsRefusedAndClosed(boolean blackholed) throws IOException {
        // The rest is more than 1 MB, the least that is read and dropped.
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Big\r\n\r\n"
                + ("x".repeat(998) + "\r\n").repeat(1100) + ".\r\nRSET\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com").setBlackholed(blackholed));

        assertFalse(new ServerData().setEmailSizeLimit(50).process(connection, new Verb("DATA")));

        assertTrue(connection.getOutput().endsWith(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()) + "\r\n"),
                connection.getOutput());
        assertTrue(connection.isRefused());
        assertTrue(connection.getSocket().isClosed(), "The unread rest must not be read as commands");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dataDroppedTooSlowlyIsRefusedAndTheConnectionClosed(boolean blackholed) throws IOException {
        // Dropped either way: blackholed, or over the size limit from its first line.
        ConnectionMock connection = new ConnectionMock(slowLines("Subject: Slow\r\n\r\n" + "Body\r\n".repeat(8) + ".\r\n", 1100));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com").setBlackholed(blackholed));
        ServerData data = new ServerData().setEmailSizeLimit(blackholed ? 10242400 : 5);
        data.setListenerConfig(new ListenerConfig());

        assertFalse(data.process(connection, new Verb("DATA")));

        assertTrue(connection.getOutput().contains("Slow transfer detected"), connection.getOutput());
        assertTrue(connection.getSocket().isClosed(), "The unread message must not be read as commands");
    }

    /**
     * Client input whose lines each arrive after the given delay.
     */
    private static InputStream slowLines(String input, int delayMillis) {
        return new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)) {
            private boolean lineStart = true;

            @Override
            public synchronized int read(byte[] bytes, int offset, int length) {
                if (lineStart) Sleep.nap(delayMillis);
                int end = pos;
                while (end < count && buf[end] != '\n') end++;
                int read = super.read(bytes, offset, Math.min(length, end - pos + 1));
                lineStart = read > 0 && bytes[offset + read - 1] == '\n';
                return read;
            }
        };
    }

    @Test
    void dataOverTheSizeLimitWithALoneDotNextToABareLineEndingIsRefusedAndClosed() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Big\r\n\r\n"
                + "a".repeat(100) + "\n.\nMAIL FROM:<smuggled@example.com>\r\n.\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));

        assertFalse(new ServerData().setEmailSizeLimit(50).process(connection, new Verb("DATA")));

        assertTrue(connection.getOutput().contains(SmtpResponses.BARE_LINE_ENDING_DOT_554), connection.getOutput());
        assertTrue(connection.isRefused());
        assertTrue(connection.getSocket().isClosed(), "Nothing after an ambiguous terminator may be read as commands");
    }

    @Test
    void slowDataIsRefusedAndTheConnectionClosed() throws IOException {
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public OutputStream getStream() {
                return new ByteArrayOutputStream() {
                    @Override
                    public void write(byte[] bytes, int offset, int length) {
                        Sleep.nap(1100);
                        super.write(bytes, offset, length);
                    }
                };
            }
        });
        try {
            ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Slow\r\n\r\nBody\r\n.\r\n"));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));
            ServerData data = new ServerData();
            data.setListenerConfig(new ListenerConfig(Map.of("maxDataTimeoutSeconds", 1)));

            assertFalse(data.process(connection, new Verb("DATA")));

            assertTrue(connection.getOutput().contains("Slow transfer detected"), connection.getOutput());
            assertTrue(connection.getSocket().isClosed(), "The unread message must not be read as commands");
        } finally {
            Factories.setStorageClient(null);
        }
    }

    @Test
    void bufferedReceiptCloseFailureAbortsInsteadOfSaving() throws IOException {
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicBoolean saved = new AtomicBoolean();
        OutputStream failingStream = new ByteArrayOutputStream() {
            @Override
            public void close() throws IOException {
                throw new IOException("Storage flush failed");
            }
        };
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public OutputStream getStream() {
                return failingStream;
            }

            @Override
            public void abort() {
                aborted.set(true);
            }

            @Override
            public boolean save() {
                saved.set(true);
                return true;
            }
        });
        try {
            ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Test\r\n\r\nBody\r\n.\r\n"));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));

            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            assertTrue(connection.getOutput().contains("451 4.3.2 Internal server error"));
            assertTrue(aborted.get());
            assertFalse(saved.get());
        } finally {
            Factories.setStorageClient(null);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blackholedMessageDoesNotOpenStorage(boolean bdat) throws IOException {
        Factories.setStorageClient(() -> {
            throw new AssertionError("Blackholed messages must not open storage");
        });
        try {
            String message = "Subject: Test\r\n\r\nBody";
            ConnectionMock connection = new ConnectionMock(new StringBuilder(message + (bdat ? "" : "\r\n.\r\n")));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com").setBlackholed(true));

            ServerData data = new ServerData();
            assertTrue(data.process(connection, new Verb(bdat ? "BDAT " + message.length() + " LAST" : "DATA")));
            assertEquals(message.length(), data.getBytesReceived());
        } finally {
            Factories.setStorageClient(null);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 500", "true, 500", "false, 200", "true, 200"})
    void aRawWebhookDoesNotChangeTheReply(boolean bdat, int status) throws IOException {
        String message = "Subject: Test\r\n\r\nBody";
        Map<String, Object> server = Config.getServer().getMap();
        Object originalWebhooks = server.get("webhooks");
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        AtomicInteger called = new AtomicInteger();
        ConnectionMock connection = new ConnectionMock(new StringBuilder(message + (bdat ? "" : "\r\n.\r\n")));
        try {
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            server.put("webhooks", Map.of("raw", Map.of("enabled", true, "url", "http://webhook.test/raw", "ignoreErrors", false)));
            Factories.setStorageProcessors(List.of());
            Factories.setWebhookCaller(() -> new WebhookCaller() {
                @Override
                public WebhookResponse callRaw(WebhookConfig config, Connection connection) {
                    called.incrementAndGet();
                    return new WebhookResponse(status, "{\"smtpResponse\": \"451 4.7.1 Try again later\"}", status == 200);
                }
            });
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com"));

            assertTrue(new ServerData().process(connection, new Verb(bdat ? "BDAT " + message.length() + " LAST" : "DATA")));

            assertEquals(1, called.get());
            // Its recipients have the message, so a refusal would make the client deliver it again.
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("250 ")).count(), connection.getOutput());
            assertFalse(connection.getOutput().contains("451 "), connection.getOutput());
        } finally {
            Factories.setWebhookCaller(null);
            Factories.setStorageProcessors(originalProcessors);
            if (originalWebhooks == null) {
                server.remove("webhooks");
            } else {
                server.put("webhooks", originalWebhooks);
            }
            storage.clear();
            storage.putAll(originalStorage);
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void onlyAMessageForAProxyServerIsSentToIt(boolean bdat, boolean proxied) throws IOException {
        String message = "Subject: Test\r\n\r\nBody";
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        AtomicInteger sent = new AtomicInteger();
        ConnectionMock connection = new ConnectionMock(new StringBuilder(message + (bdat ? "" : "\r\n.\r\n")));
        try {
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            storage.put("messageBufferMaxBytes", 1);
            Factories.setStorageProcessors(List.of());
            connection.setSocket(new Socket());
            MessageEnvelope earlier = new MessageEnvelope().setMail("sender@example.com").addRcpt("user@proxied.example");
            MessageEnvelope envelope = new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com");
            connection.getSession().addEnvelope(earlier).addEnvelope(envelope);
            // The connection to a proxy server stays open for the session's later messages.
            connection.getSession().setProxyConnection(new ProxyRule(Map.of("hosts", List.of("localhost"))),
                    new ProxyEmailDelivery(connection.getSession(), proxied ? envelope : earlier) {
                        @Override
                        public boolean isConnected() {
                            return true;
                        }

                        @Override
                        public boolean sendData() {
                            sent.incrementAndGet();
                            return true;
                        }

                        @Override
                        public void close() {
                            // Never connected.
                        }
                    });

            assertTrue(new ServerData().process(connection, new Verb(bdat ? "BDAT " + message.length() + " LAST" : "DATA")));

            assertEquals(proxied ? 1 : 0, sent.get());
            assertNull(envelope.getMessageSource(), "The message is not kept until the connection ends");
            try (var files = Files.walk(tempDirectory)) {
                assertEquals(List.of(), files.filter(Files::isRegularFile).toList());
            }
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("250 ")).count());
        } finally {
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
            connection.getSession().close();
        }
    }

    @Test
    void messagesForAProxyServerShareItsConnection() throws IOException {
        String first = "Subject: First\r\n\r\nBody";
        String second = "Subject: Second\r\n\r\nBody";
        Map<String, Object> server = Config.getServer().getMap();
        Object originalProxy = server.get("proxy");
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        ConnectionMock connection = new ConnectionMock(new StringBuilder(first + "\r\n.\r\n" + second));
        try (SmtpMockServer target = new SmtpMockServer()) {
            server.put("proxy", Map.of("enabled", true, "rules", List.of(Map.of(
                    "rcpt", ".*@proxied\\.example", "hosts", List.of("127.0.0.1"), "port", target.getPort()))));
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            Factories.setStorageProcessors(List.of());
            connection.setSocket(new Socket());

            connection.getSession().addEnvelope(new MessageEnvelope().setMail("first@example.com"));
            assertTrue(new ServerRcpt().process(connection, new Verb("RCPT TO:<user@proxied.example>")));
            assertTrue(new ServerData().process(connection, new Verb("DATA")));

            connection.getSession().addEnvelope(new MessageEnvelope().setMail("second@example.com"));
            assertTrue(new ServerRcpt().process(connection, new Verb("RCPT TO:<user@proxied.example>")));
            assertFalse(new ServerRcpt().process(connection, new Verb("RCPT TO:<refused@proxied.example>")));
            assertTrue(new ServerData().process(connection, new Verb("BDAT " + second.length() + " LAST")));
            connection.getSession().closeProxyConnections();

            assertEquals(List.of("user@proxied.example"), connection.getSession().getEnvelopes().getLast().getRcpts(),
                    "A recipient the proxy server refused is not one of the message");
            assertEquals(List.of("MAIL FROM:<first@example.com>", "RCPT TO:<user@proxied.example>", "DATA", "RSET",
                    "MAIL FROM:<second@example.com>", "RCPT TO:<user@proxied.example>",
                    "RCPT TO:<refused@proxied.example>", "DATA", "QUIT"),
                    target.getCommands().subList(1, target.getCommands().size()));
            assertEquals(2, target.getMessages().size());
            assertTrue(target.getMessages().get(0).endsWith(first + "\r\n"), target.getMessages().get(0).replace("\r", "<CR>").replace("\n", "<LF>"));
            assertTrue(target.getMessages().get(1).endsWith(second + "\r\n"), target.getMessages().get(1));
        } finally {
            if (originalProxy != null) {
                server.put("proxy", originalProxy);
            } else {
                server.remove("proxy");
            }
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLaterMessageOfAConnectionIsNotReadFromTheFileOfAnEarlierOne(boolean bdat) throws Exception {
        String first = "Subject: First\r\n\r\nBody";
        String second = "Subject: Second\r\n\r\nBody";
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        List<String> stored = new ArrayList<>();
        ConnectionMock connection = new ConnectionMock(new StringBuilder(bdat ? first + second
                : first + "\r\n.\r\n" + second + "\r\n.\r\n"));
        try {
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            Factories.setStorageProcessors(List.of(() -> (conn, parser) -> {
                MessageEnvelope envelope = conn.getSession().getEnvelopes().getLast();
                stored.add(envelope.hasMaterializedFile() ? Files.readString(Path.of(envelope.getFile()))
                        : new String(envelope.readMessageBytes(), StandardCharsets.UTF_8));
                return true;
            }));
            connection.setSocket(new Socket());

            for (String message : List.of(first, second)) {
                connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com"));
                assertTrue(new ServerData().process(connection, new Verb(bdat ? "BDAT " + message.length() + " LAST" : "DATA")));
            }

            assertEquals(2, stored.size());
            assertTrue(stored.get(0).endsWith(first), stored.get(0));
            assertTrue(stored.get(1).endsWith(second), stored.get(1));
            try (Stream<Path> files = Files.walk(tempDirectory)) {
                assertEquals(List.of(), files.filter(Files::isRegularFile).toList(),
                        "A message held in memory is not written out for a raw webhook that reads its stream");
            }
        } finally {
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
            connection.getSession().close();
        }
    }

    @Test
    void dataUnstuffsLinesStartingWithADot() throws Exception {
        String wire = "Subject: Dots\r\n\r\n..\r\n...\r\n..hidden\r\n . indented\r\nbare\r.cr\r\n.\r\n";
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        ByteArrayOutputStream saved = new ByteArrayOutputStream();
        ConnectionMock connection = new ConnectionMock(new StringBuilder(wire));
        try {
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            Factories.setStorageProcessors(List.of(() -> (conn, parser) -> {
                saved.write(conn.getSession().getEnvelopes().getLast().readMessageBytes());
                return true;
            }));
            connection.setSocket(new Socket());
            connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com"));

            assertTrue(new ServerData().process(connection, new Verb("DATA")));

            String stored = saved.toString(StandardCharsets.UTF_8);
            assertTrue(stored.endsWith("Subject: Dots\r\n\r\n.\r\n..\r\n.hidden\r\n . indented\r\nbare\r.cr"), stored);
        } finally {
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
            connection.getSession().close();
        }
    }

    @Test
    void processAscii() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("MIME-Version: 1.0\r\n");
        stringBuilder.append("From: <tony@example.com>\r\n");
        stringBuilder.append("To: <pepper@example.com>\r\n");
        stringBuilder.append("Subject: Lost in space\r\n");
        stringBuilder.append("\r\n");
        stringBuilder.append("Rescue me!\r\n");
        stringBuilder.append(".\r\n\r\n\r\n");

        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.setSocket(new Socket());
        connection.enableSmtpAudit("smtp");
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        Verb verb = new Verb("DATA");

        ServerData data = new ServerData();
        boolean process = data.process(connection, verb);

        assertTrue(process);

        connection.parseLines();
        assertEquals(SmtpResponses.READY_WILLING_354 + "\r\n", connection.getLine(1));
        assertTrue(connection.getLine(2).startsWith("250 2.0.0 Received OK"), "startsWith(\"250 2.0.0 Received OK\")");
        assertEquals(stringBuilder.toString().length() - (5 + 4), data.getBytesReceived());
        assertEquals(1, connection.getSmtpAuditContext().getAcceptedMessages());
        assertEquals(data.getBytesReceived(), connection.getSmtpAuditContext().getMessageBytes());
    }

    @Test
    void processAsciiLF() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("MIME-Version: 1.0\n");
        stringBuilder.append("From: <tony@example.com>\n");
        stringBuilder.append("To: <pepper@example.com>\n");
        stringBuilder.append("Subject: Lost in space\n");
        stringBuilder.append("\n");
        stringBuilder.append("Rescue me!\r\n");
        stringBuilder.append(".\r\n\n\n");

        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.setSocket(new Socket());
        connection.enableSmtpAudit("smtp");
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        Verb verb = new Verb("DATA");

        ServerData data = new ServerData();
        boolean process = data.process(connection, verb);

        assertTrue(process);

        connection.parseLines();
        assertEquals(SmtpResponses.READY_WILLING_354 + "\r\n", connection.getLine(1));
        assertTrue(connection.getLine(2).startsWith("250 2.0.0 Received OK"), "startsWith(\"250 2.0.0 Received OK\")");
        assertEquals(stringBuilder.toString().length() - (5 + 2), data.getBytesReceived());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n.\n", "\r.\r", "\n.\r\n", "\r\n.\n", "\r.\r\n", "\r\n.\r"})
    void dataRefusesLoneDotNextToBareLineEnding(String smuggled) throws IOException {
        String input = "Subject: Smuggled\r\n\r\nFirst" + smuggled
                + "MAIL FROM:<attacker@example.com>\r\nRCPT TO:<victim@example.com>\r\nDATA\r\n"
                + "Subject: Second\r\n\r\nSecond\r\n.\r\n";
        ConnectionMock connection = new ConnectionMock(new StringBuilder(input));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        assertFalse(new ServerData().process(connection, new Verb("DATA")));

        assertTrue(connection.getOutput().contains(SmtpResponses.BARE_LINE_ENDING_DOT_554), connection.getOutput());
        assertFalse(connection.getOutput().contains("250 "), connection.getOutput());
        assertTrue(connection.getSocket().isClosed());
    }

    @Test
    void dataEndsOnTheDotLineRightAfterTheDataCommand() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(".\r\nQUIT\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        ServerData data = new ServerData();
        data.process(connection, new Verb("DATA"));

        // Storage may refuse the empty message, but the data ended and the next command is left unread.
        assertEquals(0, data.getBytesReceived());
        assertEquals("QUIT\r\n", connection.read());
    }

    @Test
    void dataCutShortIsNotAccepted() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Cut\r\n\r\nNo end of data\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        try (LogCapture logs = new LogCapture(ServerProcessor.class)) {
            assertFalse(new ServerData().process(connection, new Verb("DATA")));

            assertFalse(logs.getLog().contains("durable storage"), logs.getLog());
        }
        assertFalse(connection.getOutput().contains("250 "), connection.getOutput());
    }

    @Test
    void aBdatChunkCutShortIsNotTakenForAStorageFailureOrAProtocolError() throws IOException {
        String chunk = "Subject: Cut\r\n\r\nNo end of chunk\r\n";
        ConnectionMock connection = bdatConnection(chunk);
        try (LogCapture logs = new LogCapture(ServerProcessor.class)) {
            assertFalse(new ServerData().process(connection, new Verb("BDAT " + (chunk.length() + 100) + " LAST")));

            assertFalse(logs.getLog().contains("durable storage"), logs.getLog());
            assertFalse(connection.isRefused());
            assertFalse(connection.getOutput().contains("250 "), connection.getOutput());
        } finally {
            connection.getSession().close();
        }
    }

    @Test
    void processAsciiCRRejectsAmbiguousHeaderFraming() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("MIME-Version: 1.0\r");
        stringBuilder.append("From: <tony@example.com>\r");
        stringBuilder.append("To: <pepper@example.com>\r");
        stringBuilder.append("Subject: Lost in space\r");
        stringBuilder.append("\r");
        stringBuilder.append("Rescue me!\r");
        stringBuilder.append(".\r\r\r");

        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.setSocket(new Socket());
        connection.enableSmtpAudit("smtp");
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        Verb verb = new Verb("DATA");

        ServerData data = new ServerData();
        boolean process = data.process(connection, verb);

        assertFalse(process);
        assertTrue(connection.getOutput().contains(SmtpResponses.INVALID_HEADER_FRAMING_554));
        assertFalse(connection.getOutput().contains("250 "));
        assertTrue(connection.getSocket().isClosed());
    }

    @Test
    void processAsciiReturns451WhenDiskSafetyFails() throws IOException {
        Object originalDiskSafety = Config.getServer().getQueue().getMap().get("diskSafety");
        Config.getServer().getQueue().getMap().put("diskSafety", Map.of(
                "enabled", true,
                "minUsableBytes", Long.MAX_VALUE
        ));
        try {
            StringBuilder stringBuilder = new StringBuilder();
            stringBuilder.append("MIME-Version: 1.0\r\n");
            stringBuilder.append("From: <tony@example.com>\r\n");
            stringBuilder.append("To: <pepper@example.com>\r\n");
            stringBuilder.append("Subject: Lost in space\r\n");
            stringBuilder.append("\r\n");
            stringBuilder.append("Rescue me!\r\n");
            stringBuilder.append(".\r\n");

            ConnectionMock connection = new ConnectionMock(stringBuilder);
            connection.setSocket(new Socket());
            connection.enableSmtpAudit("smtp");
            connection.getSession().addEnvelope(new MessageEnvelope());
            connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

            boolean process = new ServerData().process(connection, new Verb("DATA"));

            assertFalse(process);
            connection.parseLines();
            assertTrue(connection.getLine(1).startsWith("451 4.3.2 Internal server error"));
            assertEquals(1, connection.getSmtpAuditContext().getRejectedMessages());
            assertEquals(451, connection.getSmtpAuditContext().getLastSmtpStatus());
        } finally {
            if (originalDiskSafety == null) {
                Config.getServer().getQueue().getMap().remove("diskSafety");
            } else {
                Config.getServer().getQueue().getMap().put("diskSafety", originalDiskSafety);
            }
        }
    }

    @Test
    void releaseCompletedEnvelopeSourceReleasesSpoolFile() throws IOException {
        Path file = Files.createTempFile("serverdata-release-", ".eml");
        Files.writeString(file, "body");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);

        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        connection.setSocket(new Socket());
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMessageSource(source);
        connection.getSession().addEnvelope(envelope);

        ServerData data = new ServerData();
        data.connection = connection;

        // A completed message with no async consumers: releasing the receipt's
        // reference must delete the spool file instead of holding it until the
        // connection closes.
        data.releaseCompletedEnvelopeSource();
        assertEquals(0, source.getRefCount());
        assertFalse(Files.exists(file), "completed message spool file must be released");

        // The source/file refs are cleared so Session.close() does not double-release.
        connection.getSession().close();
        assertEquals(0, source.getRefCount(), "Session.close() must not double-release");
    }

    /**
     * Runs BDAT chunks through fresh ServerData instances, as the server does per command,
     * and captures what the storage processors saw.
     */
    private ByteArrayOutputStream runChunks(ConnectionMock connection, int sizeLimit, List<Boolean> results,
                                            String... chunks) throws Exception {
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Map<String, Object> originalStorage = new HashMap<>(storage);
        List<Callable<StorageProcessor>> originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        ByteArrayOutputStream saved = new ByteArrayOutputStream();
        try {
            storage.put("path", tempDirectory.toString());
            storage.put("enabled", true);
            Factories.setStorageProcessors(List.of(() -> (conn, parser) -> {
                saved.write(conn.getSession().getEnvelopes().getLast().readMessageBytes());
                return true;
            }));
            for (int i = 0; i < chunks.length; i++) {
                String verb = "BDAT " + chunks[i].getBytes(StandardCharsets.UTF_8).length
                        + (i == chunks.length - 1 ? " LAST" : "");
                results.add(new ServerData().setEmailSizeLimit(sizeLimit).process(connection, new Verb(verb)));
            }
        } finally {
            Factories.setStorageProcessors(originalProcessors);
            storage.clear();
            storage.putAll(originalStorage);
        }
        return saved;
    }

    private static ConnectionMock bdatConnection(String... chunks) {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(String.join("", chunks)));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("user@example.com"));
        return connection;
    }

    @Test
    void multipleBdatChunksAreStoredAsOneMessage() throws Exception {
        String[] chunks = {
                "From: sender@example.com\r\nSubject: Chunked\r\n",
                "\r\nfirst body line\r\n",
                "second body line\r\n"
        };
        ConnectionMock connection = bdatConnection(chunks);
        List<Boolean> results = new ArrayList<>();
        try {
            ByteArrayOutputStream saved = runChunks(connection, 10240, results, chunks);

            assertEquals(List.of(true, true, true), results);
            String stored = saved.toString(StandardCharsets.UTF_8);
            assertTrue(stored.endsWith(String.join("", chunks)), stored);
            assertEquals(1, stored.lines().filter(line -> line.startsWith("Received:")).count());
            assertEquals(3, connection.getOutput().lines().filter(line -> line.startsWith("250")).count());
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bdatSizeLimitAppliesToTheWholeMessage(boolean blackholed) throws Exception {
        String[] chunks = {"Subject: Big\r\n\r\n" + "a".repeat(30), "b".repeat(40)};
        ConnectionMock connection = bdatConnection(chunks);
        connection.getSession().getEnvelopes().getLast().setBlackholed(blackholed);
        List<Boolean> results = new ArrayList<>();
        try {
            ByteArrayOutputStream saved = runChunks(connection, 60, results, chunks);

            assertEquals(List.of(true, false), results);
            assertTrue(connection.getOutput().contains("552 "), connection.getOutput());
            assertEquals(0, saved.size(), "Nothing may be stored for an oversized message");
            assertTrue(connection.getSession().getEnvelopes().getLast().getPendingReceipt() == null);
        } finally {
            connection.getSession().close();
        }
    }

    @Test
    void rsetAbortsUnfinishedBdatMessage() throws Exception {
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicBoolean saved = new AtomicBoolean();
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public boolean save() {
                saved.set(true);
                return true;
            }

            @Override
            public void abort() throws IOException {
                aborted.set(true);
                super.abort();
            }
        });
        String chunk = "Subject: Abandoned\r\n\r\n";
        ConnectionMock connection = bdatConnection(chunk);
        try {
            assertTrue(new ServerData().process(connection, new Verb("BDAT " + chunk.length())));
            assertTrue(connection.getSession().getEnvelopes().getLast().getPendingReceipt() != null);

            assertTrue(new ServerRset().process(connection, new Verb("RSET")));

            assertTrue(aborted.get());
            assertFalse(saved.get());
            assertTrue(connection.getSession().getEnvelopes().isEmpty(), "RSET drops the unfinished transaction");
        } finally {
            Factories.setStorageClient(null);
            connection.getSession().close();
        }
    }

    @Test
    void slowBdatChunkIsRefusedAndTheConnectionClosed() throws IOException {
        Factories.setStorageClient(() -> new LocalStorageClient() {
            @Override
            public OutputStream getStream() {
                return new ByteArrayOutputStream() {
                    @Override
                    public void write(byte[] bytes, int offset, int length) {
                        // The Received header is written first; the chunk arrives slowly.
                        if (size() > 0) Sleep.nap(2100);
                        super.write(bytes, offset, length);
                    }
                };
            }
        });
        String chunk = "Subject: Slow\r\n\r\nBody\r\n";
        ConnectionMock connection = bdatConnection(chunk);
        try {
            ServerData data = new ServerData();
            data.setListenerConfig(new ListenerConfig(Map.of("maxDataTimeoutSeconds", 1)));

            assertFalse(data.process(connection, new Verb("BDAT " + chunk.length() + " LAST")));

            assertTrue(connection.getOutput().contains("Slow transfer detected"), connection.getOutput());
            assertTrue(connection.getSocket().isClosed());
        } finally {
            Factories.setStorageClient(null);
            connection.getSession().close();
        }
    }

    @Test
    void bdatWithoutRecipientsIsConsumedAndRefused() throws IOException {
        String chunk = "Subject: Nobody\r\n\r\nRSET\r\n";
        ConnectionMock connection = new ConnectionMock(new StringBuilder(chunk));
        connection.setSocket(new Socket());

        assertFalse(new ServerData().process(connection, new Verb("BDAT " + chunk.length() + " LAST")));
        assertTrue(connection.getOutput().startsWith("554 "), connection.getOutput());
    }

    @Test
    void processBinary() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("MIME-Version: 1.0\r\n");
        stringBuilder.append("From: <tony@example.com>\r\n");
        stringBuilder.append("To: <pepper@example.com>\r\n");
        stringBuilder.append("Subject: Lost in space\r\n");
        stringBuilder.append("\r\n");
        stringBuilder.append("Rescue me!\r\n\r\n");

        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope());
        connection.getSession().getEnvelopes().getLast().addRcpt("john@example.com");

        Verb verb = new Verb("BDAT 109 LAST");

        ServerData data = new ServerData();
        boolean process = data.process(connection, verb);

        assertTrue(process);

        connection.parseLines();
        assertTrue(connection.getLine(1).startsWith("250 2.0.0 Chunk OK"), "startsWith(\"250 2.0.0 Chunk OK\")");
        assertEquals(stringBuilder.toString().length() - 2, data.getBytesReceived());
    }
}
