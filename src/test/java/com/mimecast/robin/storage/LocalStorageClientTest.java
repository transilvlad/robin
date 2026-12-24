package com.mimecast.robin.storage;

import com.mimecast.robin.bots.BotProcessor;
import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.naming.ConfigurationException;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(value = "storage-config", mode = ResourceAccessMode.READ_WRITE)
class LocalStorageClientTest {
    @TempDir
    static Path tempDir;

    private static String previousStoragePath;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
        previousStoragePath = Config.getServer().getStorage().getStringProperty("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.resolve("store").toString());
        // These tests check stored bytes and file names exactly; Robin's trace headers would rewrite both.
        Config.getServer().getMap().put("traceHeaders", java.util.Map.of("authenticationResults", false, "spam", false));
    }

    @AfterAll
    static void after() {
        Config.getServer().getMap().remove("traceHeaders");
        if (previousStoragePath != null) {
            Config.getServer().getStorage().getMap().put("path", previousStoragePath);
        }
    }

    @Test
    void simple() {
        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(new ConnectionMock(Factories.getSession()))
                .setExtension("dat");

        assertTrue(localStorageClient.getFile().contains(new SimpleDateFormat("yyyyMMdd", Config.getProperties().getLocale()).format(new Date()) + "."));
        assertTrue(localStorageClient.getFile().contains(".dat"));
    }

    @Test
    void connection() {
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
        connection.getSession().addEnvelope(envelope);
        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("dat");

        assertTrue(localStorageClient.getFile().contains(new SimpleDateFormat("yyyyMMdd", Config.getProperties().getLocale()).format(new Date()) + "."));
        assertTrue(localStorageClient.getFile().contains(".dat"));
    }

    @Test
    void stream() throws IOException {
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
        connection.getSession().addEnvelope(envelope);
        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("eml");

        String content = "Mime-Version: 1.0\r\n";
        localStorageClient.getStream().write(content.getBytes());
        localStorageClient.save();

        assertNotNull(envelope.getMessageSource());
        assertEquals(content, new String(envelope.readMessageBytes(), StandardCharsets.UTF_8));
        assertFalse(Files.exists(Path.of(localStorageClient.getFile())));
    }

    @Test
    void filename() throws IOException {
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
        connection.getSession().addEnvelope(envelope);
        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("dat");

        String content = "Mime-Version: 1.0\r\n" +
                "X-Robin-Filename: robin.eml\r\n" +
                "\r\n";
        localStorageClient.getStream().write(content.getBytes());

        assertTrue(localStorageClient.getFile().endsWith(".dat"));

        localStorageClient.save();

        assertTrue(localStorageClient.getFile().endsWith("robin.eml"));
        assertNotNull(envelope.getMessageSource());
        assertEquals(content, new String(envelope.readMessageBytes(), StandardCharsets.UTF_8));
        assertFalse(Files.exists(Path.of(localStorageClient.getFile())));
    }

    @Test
    void eachMessageOfAConnectionHasItsOwnFile() {
        Connection connection = new Connection(new Session());
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("tony@example.com"));
        String first = new LocalStorageClient().setConnection(connection).setExtension("eml").getFile();
        connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("tony@example.com"));
        String second = new LocalStorageClient().setConnection(connection).setExtension("eml").getFile();

        assertTrue(first.endsWith(connection.getSession().getUID() + ".eml"), first);
        assertTrue(second.endsWith(connection.getSession().getUID() + "-2.eml"), second);
    }

    @Test
    void filenameRejectsPathTraversal() throws IOException {
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
        connection.getSession().addEnvelope(envelope);
        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("dat");

        String content = "Mime-Version: 1.0\r\n" +
                "X-Robin-Filename: ../../evil.eml\r\n" +
                "\r\n";
        localStorageClient.getStream().write(content.getBytes());

        localStorageClient.save();

        // Traversal segments are stripped: the renamed file stays confined to the storage directory.
        assertEquals(Path.of(localStorageClient.getPath(), "evil.eml").toString(), localStorageClient.getFile());
        assertFalse(localStorageClient.getFile().contains(".."));
        assertNotNull(envelope.getMessageSource());
        assertEquals(content, new String(envelope.readMessageBytes(), StandardCharsets.UTF_8));
        assertFalse(Files.exists(Path.of(localStorageClient.getFile())));
    }

    @Test
    void filenameHeaderDisabledByDefault() throws IOException {
        Config.getServer().getMap().put("renameHeaderEnabled", false);
        try {
            Connection connection = new Connection(new Session());
            MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
            connection.getSession().addEnvelope(envelope);
            LocalStorageClient localStorageClient = new LocalStorageClient()
                    .setConnection(connection)
                    .setExtension("dat");

            String content = "Mime-Version: 1.0\r\n" +
                    "X-Robin-Filename: robin.eml\r\n" +
                    "\r\n";
            localStorageClient.getStream().write(content.getBytes());

            localStorageClient.save();

            // Disabled by default: the header is ignored and the generated filename is kept.
            assertTrue(localStorageClient.getFile().endsWith(".dat"));
            assertFalse(localStorageClient.getFile().endsWith("robin.eml"));
        } finally {
            Config.getServer().getMap().put("renameHeaderEnabled", true);
        }
    }

    @ParameterizedTest
    @CsvSource({"0", "1"})
    void saveToDovecotLda(int param) throws IOException {
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("tony@example.com");
        connection.getSession().addEnvelope(envelope);

        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("dat");

        String content = "Mime-Version: 1.0\r\n";
        localStorageClient.getStream().write(content.getBytes());

        assertTrue(localStorageClient.getFile().endsWith(".dat"));

        localStorageClient.save();

        try { new File(localStorageClient.getFile()).delete(); } catch (Exception ignored) {}

        // Clean up the queue if we enqueued a bounce (uses in-memory queue from test config).
        if (param != 0) {
            try {
                PersistentQueue.getInstance().clear();
            } catch (Exception ignored) {}
        }
    }

    @Test
    void botAddressForceSpillToFile() throws IOException {
        // Test that bot addresses force spill to file for thread-safe access.
        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope()
                .addRcpt("dmarcReport@example.com")
                .addBotAddress("dmarcReport@example.com", "dmarc");
        connection.getSession().addEnvelope(envelope);

        LocalStorageClient localStorageClient = new LocalStorageClient()
                .setConnection(connection)
                .setExtension("eml");

        // Write a small email (below 1MB threshold).
        String content = "Mime-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"test\"\r\n" +
                "\r\n" +
                "--test\r\n" +
                "Content-Type: text/plain\r\n" +
                "\r\n" +
                "Hello\r\n" +
                "--test--\r\n";
        localStorageClient.getStream().write(content.getBytes(StandardCharsets.UTF_8));

        assertTrue(envelope.hasBotAddresses(), "Should have bot addresses");

        localStorageClient.save();

        // Verify file was created (force spilled).
        assertTrue(Files.exists(Path.of(localStorageClient.getFile())), 
                "Bot address should force spill to file");
        
        // Verify message source is RefCountedFileMessageSource.
        assertNotNull(envelope.getMessageSource());
        assertTrue(envelope.getMessageSource() instanceof com.mimecast.robin.smtp.RefCountedFileMessageSource,
                "Should be RefCountedFileMessageSource for bot addresses, got: " + 
                envelope.getMessageSource().getClass().getSimpleName());

        // Verify content is correct.
        assertEquals(content, new String(envelope.readMessageBytes(), StandardCharsets.UTF_8));

        // Clean up.
        try { Files.deleteIfExists(Path.of(localStorageClient.getFile())); } catch (Exception ignored) {}
    }

    @Test
    void abortRemovesBufferedSpillAndDoesNotDeleteAReplacement() throws IOException {
        Connection connection = new Connection(new Session());
        LocalStorageClient client = new LocalStorageClient().setConnection(connection).setExtension("eml");
        Path file = Path.of(client.getFile());
        client.stream = new MessageBufferOutputStream(1, file);
        client.stream.write("message".getBytes(StandardCharsets.US_ASCII));
        assertTrue(Files.exists(file));

        client.abort();
        assertFalse(Files.exists(file));
        Files.writeString(file, "replacement", StandardCharsets.US_ASCII);
        client.abort();
        assertEquals("replacement", Files.readString(file, StandardCharsets.US_ASCII));
    }

    @Test
    void botAddressDispatch_submitsSameBotNameOnce() throws Exception {
        CountingBot bot = new CountingBot();
        Factories.registerBot(bot);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService previousExecutor = setBotExecutor(executor);
        Connection connection = null;
        LocalStorageClient localStorageClient = null;
        try {
            connection = new Connection(new Session());
            MessageEnvelope envelope = new MessageEnvelope()
                    .addRcpt("counting+one@example.com")
                    .addRcpt("counting+two@example.com")
                    .addBotAddress("counting+one@example.com", "counting")
                    .addBotAddress("counting+two@example.com", "counting");
            connection.getSession().addEnvelope(envelope);

            localStorageClient = new LocalStorageClient()
                    .setConnection(connection)
                    .setExtension("eml");

            localStorageClient.getStream().write(("From: sender@example.com\r\n" +
                    "To: counting@example.com\r\n" +
                    "\r\n" +
                    "Hello\r\n").getBytes(StandardCharsets.UTF_8));

            assertTrue(localStorageClient.save());
            assertTrue(bot.await());
            assertEquals(1, bot.invocations());
            assertEquals("counting+one@example.com", bot.botAddress());
        } finally {
            executor.shutdown();
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
            setBotExecutor(previousExecutor);
            if (connection != null) {
                connection.getSession().close();
            }
        }
    }

    @Test
    void botAddressDispatch_sharesParsedEmailAndContinuesAfterBotFailure() throws Exception {
        SharedParserBot firstBot = new SharedParserBot("shared-parser-first", true, 1);
        SharedParserBot secondBot = new SharedParserBot("shared-parser-second", false, 1);
        Factories.registerBot(firstBot);
        Factories.registerBot(secondBot);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService previousExecutor = setBotExecutor(executor);
        Connection connection = null;
        try {
            connection = new Connection(new Session());
            MessageEnvelope envelope = new MessageEnvelope()
                    .addRcpt("shared@example.com")
                    .addBotAddress("shared@example.com", firstBot.getName())
                    .addBotAddress("shared@example.com", secondBot.getName());
            connection.getSession().addEnvelope(envelope);

            LocalStorageClient localStorageClient = new LocalStorageClient()
                    .setConnection(connection)
                    .setExtension("eml");
            localStorageClient.getStream().write(("From: sender@example.com\r\n" +
                    "To: shared@example.com\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "\r\n" +
                    "Shared body\r\n").getBytes(StandardCharsets.UTF_8));

            assertTrue(localStorageClient.save());
            assertTrue(firstBot.await());
            assertTrue(secondBot.await());
            assertEquals(1, firstBot.invocations());
            assertEquals(1, secondBot.invocations());
            assertNotNull(firstBot.parser());
            assertTrue(firstBot.parser() == secondBot.parser());
            assertEquals(1, secondBot.parser().getParts().size());
            assertEquals("sender@example.com",
                    secondBot.parser().getHeaders().get("From").orElseThrow().getValue());
        } finally {
            executor.shutdown();
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
            setBotExecutor(previousExecutor);
            if (connection != null) {
                connection.getSession().close();
            }
        }
    }

    @Test
    void botAddressDispatch_rejectedBatchReleasesMessageAndKeepsDelivery() throws Exception {
        CountingBot bot = new CountingBot();
        Factories.registerBot(bot);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        ExecutorService previousExecutor = setBotExecutor(executor);
        Connection connection = null;
        try {
            connection = new Connection(new Session());
            MessageEnvelope envelope = new MessageEnvelope()
                    .addRcpt("counting@example.com")
                    .addBotAddress("counting@example.com", "counting");
            connection.getSession().addEnvelope(envelope);

            LocalStorageClient localStorageClient = new LocalStorageClient()
                    .setConnection(connection)
                    .setExtension("eml");
            localStorageClient.getStream().write(("From: sender@example.com\r\n" +
                    "To: counting@example.com\r\n" +
                    "\r\n" +
                    "Hello\r\n").getBytes(StandardCharsets.UTF_8));

            assertTrue(localStorageClient.save());
            assertEquals(0, bot.invocations());
            assertEquals(1, ((RefCountedFileMessageSource) envelope.getMessageSource()).getRefCount());
        } finally {
            setBotExecutor(previousExecutor);
            if (connection != null) {
                connection.getSession().close();
            }
        }
    }

    @Test
    void aMessageThatCannotBeWrittenOutLeavesNoFile() throws Exception {
        Connection connection = new Connection(new Session());
        try {
            connection.getSession().addEnvelope(new MessageEnvelope().addRcpt("user@example.com"));
            LocalStorageClient client = new LocalStorageClient().setConnection(connection).setExtension("eml");
            // Spilled to its file at the first byte, and failing as when the disk is full.
            client.stream = new MessageBufferOutputStream(0, Path.of(client.getFile())) {
                @Override
                public void flush() throws IOException {
                    throw new IOException("No space left on device");
                }
            };
            client.getStream().write("From: sender@example.com\r\n\r\nHello\r\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(Files.exists(Path.of(client.getFile())));

            assertFalse(client.save());

            assertFalse(Files.exists(Path.of(client.getFile())), "Nothing else removes the file of a message not stored");
        } finally {
            connection.getSession().close();
        }
    }

    @Test
    void botAddressDispatch_refusesMessageWithoutRoomForItsBotsAndReleasesRoomOnceDone() throws Exception {
        CountingBot bot = new CountingBot();
        Factories.registerBot(bot);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService previousExecutor = setBotExecutor(executor);
        Semaphore slots = new Semaphore(0);
        Semaphore previousSlots = setBotSlots(slots);
        Connection connection = null;
        try {
            connection = new Connection(new Session());
            MessageEnvelope envelope = new MessageEnvelope()
                    .addRcpt("counting@example.com")
                    .addBotAddress("counting@example.com", "counting");
            connection.getSession().addEnvelope(envelope);
            byte[] message = ("From: sender@example.com\r\nTo: counting@example.com\r\n\r\nHello\r\n")
                    .getBytes(StandardCharsets.UTF_8);

            // No room: refused before delivery, for the sender to retry.
            LocalStorageClient refused = new LocalStorageClient().setConnection(connection).setExtension("eml");
            refused.getStream().write(message);
            // As a message too large to be held in memory.
            ((MessageBufferOutputStream) refused.getStream()).forceSpillToFile();
            long rejections = Server.getBotRejections();
            assertFalse(refused.save());
            assertEquals(rejections + 1, Server.getBotRejections());
            assertEquals(0, bot.invocations());
            assertFalse(Files.exists(Path.of(refused.getFile())), "Nothing else removes the file of a refused message");

            // Room for one: accepted, and the room is free again once the bot is done.
            slots.release();
            LocalStorageClient accepted = new LocalStorageClient().setConnection(connection).setExtension("eml");
            accepted.getStream().write(message);
            assertTrue(accepted.save());
            assertTrue(bot.await());
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, bot.invocations());
            assertEquals(1, slots.availablePermits());
        } finally {
            executor.shutdownNow();
            setBotSlots(previousSlots);
            setBotExecutor(previousExecutor);
            if (connection != null) {
                connection.getSession().close();
            }
        }
    }

    private Semaphore setBotSlots(Semaphore slots) throws ReflectiveOperationException {
        Field field = Server.class.getDeclaredField("botSlots");
        field.setAccessible(true);
        Semaphore previous = (Semaphore) field.get(null);
        field.set(null, slots);
        return previous;
    }

    private ExecutorService setBotExecutor(ExecutorService executor) throws ReflectiveOperationException {
        Field field = Server.class.getDeclaredField("botExecutor");
        field.setAccessible(true);
        ExecutorService previous = (ExecutorService) field.get(null);
        field.set(null, executor);
        return previous;
    }

    private static class CountingBot implements BotProcessor {
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicInteger invocations = new AtomicInteger();
        private volatile String botAddress;

        @Override
        public void process(Connection connection, EmailParser emailParser, String botAddress, BotConfig.BotDefinition botDefinition) {
            this.botAddress = botAddress;
            invocations.incrementAndGet();
            latch.countDown();
        }

        @Override
        public String getName() {
            return "counting";
        }

        boolean await() throws InterruptedException {
            return latch.await(5, TimeUnit.SECONDS);
        }

        int invocations() {
            return invocations.get();
        }

        String botAddress() {
            return botAddress;
        }
    }

    private static class SharedParserBot implements BotProcessor {
        private final String name;
        private final boolean fail;
        private final CountDownLatch latch;
        private final AtomicInteger invocations = new AtomicInteger();
        private final AtomicReference<EmailParser> parser = new AtomicReference<>();

        private SharedParserBot(String name, boolean fail, int expectedInvocations) {
            this.name = name;
            this.fail = fail;
            this.latch = new CountDownLatch(expectedInvocations);
        }

        @Override
        public void process(Connection connection, EmailParser emailParser, String botAddress,
                            BotConfig.BotDefinition botDefinition) {
            parser.set(emailParser);
            invocations.incrementAndGet();
            latch.countDown();
            if (fail) {
                throw new IllegalStateException("Expected test failure");
            }
        }

        @Override
        public String getName() {
            return name;
        }

        boolean await() throws InterruptedException {
            return latch.await(5, TimeUnit.SECONDS);
        }

        int invocations() {
            return invocations.get();
        }

        EmailParser parser() {
            return parser.get();
        }
    }
}
