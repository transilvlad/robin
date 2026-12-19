package com.mimecast.robin.bots;

import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.mime.parts.TextMimePart;
import com.mimecast.robin.mx.util.LocalDnsResolver;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.scanners.DkimSigningLookupStub;
import com.mimecast.robin.signing.RobinAdminDkimKeySource;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Type;

import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bot replies follow RFC 3834, and a bot response that cannot be signed is deferred, not lost.
 */
@Isolated // Replaces the queue, the storage path, the DNS resolver and the DKIM signing configuration.
class BotHelperTest {
    private static final String MESSAGE = "From: robot@example.com\r\nSubject: report\r\n\r\nbody\r\n";

    @TempDir
    Path directory;

    private final List<Runnable> retries = new ArrayList<>();
    private BotHelper.Scheduler scheduler;
    private Object storagePath;
    private Object rspamd;

    @BeforeAll
    static void init() throws Exception {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void setUp() {
        scheduler = BotHelper.signingRetry;
        BotHelper.signingRetry = (task, delaySeconds) -> retries.add(task);
        storagePath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", directory.toString());
        rspamd = Config.getServer().getMap().get("rspamd");
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
    }

    @AfterEach
    void tearDown() {
        BotHelper.signingRetry = scheduler;
        restore(Config.getServer().getStorage().getMap(), "path", storagePath);
        restore(Config.getServer().getMap(), "rspamd", rspamd);
        DkimSigningLookup.close();
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(null);
    }

    @Test
    void aResponseThatCannotBeSignedWaitsInTheStoreAndIsQueuedOnceItIs() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Config.getServer().getMap().put("rspamd", Map.of("dkimSigning", Map.of("enabled", true, "backend", "native",
                "jdbcUrl", "jdbc:postgresql://127.0.0.1:" + closedPort + "/robin", "connectionTimeoutMillis", 500L,
                "keyPath", directory + "/$domain.$selector.key", "signingQuery", "SELECT 1 WHERE ? IS NOT NULL")));
        DkimSigningLookup.close();
        Path reply = Files.writeString(directory.resolve("reply.eml"), MESSAGE);
        RelaySession relaySession = new RelaySession(new Session().addEnvelope(new MessageEnvelope()
                .setMail("robot@example.com").setRcpt("sender@example.net").setFile(reply.toString())));

        assertFalse(BotHelper.signAndQueue(relaySession, 1));
        assertEquals(MESSAGE, Files.readString(reply), "Kept unsigned in the store");
        assertEquals(0, queueFiles(), "Nothing enters the queue folder");
        assertEquals(0, PersistentQueue.getInstance().size());
        assertEquals(1, retries.size(), "Signing is tried again");

        // The signing lookup answers again.
        Config.getServer().getMap().put("rspamd", Map.of("dkimSigning", Map.of("enabled", false)));
        retries.removeFirst().run();

        assertEquals(1, PersistentQueue.getInstance().size());
        assertEquals(1, queueFiles());
        assertFalse(Files.exists(reply), "The store copy is removed once queued");
        assertTrue(retries.isEmpty());
    }

    @Test
    void aResponseWhoseKeyIsMissingIsQueuedUnsignedAtOnce() throws Exception {
        Config.getServer().getMap().put("rspamd", Map.of("dkimSigning", Map.of("enabled", true, "backend", "native",
                "keyPath", directory + "/$domain.$selector.key")));
        DkimSigningLookupStub.install(List.<String[]>of(new String[]{"example.com", "s1"}));
        Path reply = Files.writeString(directory.resolve("reply.eml"), MESSAGE);
        RelaySession relaySession = new RelaySession(new Session().addEnvelope(new MessageEnvelope()
                .setMail("robot@example.com").setRcpt("sender@example.net").setFile(reply.toString())));

        assertTrue(BotHelper.signAndQueue(relaySession, 1), "Only an administrator can supply the key");
        assertEquals(1, PersistentQueue.getInstance().size());
        assertEquals(1, queueFiles());
        assertFalse(Files.exists(reply), "The store copy is removed once queued");
        assertTrue(retries.isEmpty(), "Not tried again");
        try (Stream<Path> files = Files.list(directory.resolve("queue"))) {
            assertEquals(MESSAGE, Files.readString(files.findFirst().orElseThrow()), "Queued unsigned");
        }
    }

    @Test
    void aResponseIsQueuedUnsignedWhenRobinAdminRefusesTheApiKeyAndWaitsWhileItFails() throws Exception {
        Path apiKey = Files.writeString(directory.resolve("api_key"), "secret-api-key");
        try (MockWebServer admin = new MockWebServer()) {
            admin.start();
            Config.getServer().getMap().put("rspamd", Map.of("dkimSigning", Map.of("enabled", true,
                    "backend", "native", "keySource", "robin-admin", "robinAdmin", Map.of(
                            "url", admin.url("/").toString(), "apiKeyFile", apiKey.toString(), "cacheSeconds", 0))));
            RobinAdminDkimKeySource.reset();
            try {
                Path waiting = Files.writeString(directory.resolve("waiting.eml"), MESSAGE);
                admin.enqueue(new MockResponse().setResponseCode(500));
                assertFalse(BotHelper.signAndQueue(response(waiting), 1));
                assertEquals(1, retries.size(), "Signing is tried again while Robin Admin fails");
                assertEquals(0, PersistentQueue.getInstance().size());

                Path refused = Files.writeString(directory.resolve("refused.eml"), MESSAGE);
                admin.enqueue(new MockResponse().setResponseCode(403));
                assertTrue(BotHelper.signAndQueue(response(refused), 1), "Only an administrator can fix the API key");
                assertEquals(1, PersistentQueue.getInstance().size());
                assertEquals(1, retries.size(), "Not tried again");
            } finally {
                RobinAdminDkimKeySource.reset();
            }
        }
    }

    private static Connection connection(String mail) {
        Session session = new Session();
        session.addEnvelope(new MessageEnvelope().setMail(mail));
        return new Connection(session);
    }

    private static EmailParser parse(String headers) throws Exception {
        return new EmailParser(new ByteArrayInputStream((headers + "\r\nBody\r\n")
                .getBytes(StandardCharsets.US_ASCII))).parse();
    }

    @Test
    void repliesToOrdinaryMessages() throws Exception {
        try (EmailParser parser = parse("From: a@example.com\r\nAuto-Submitted: no (manual)\r\nPrecedence: first-class\r\n")) {
            assertTrue(BotHelper.isReplyAllowed(connection("a@example.com"), parser, false));
        }
        assertTrue(BotHelper.isReplyAllowed(connection("a@example.com"), null, false));
    }

    @Test
    void doesNotReplyToNullReversePath() throws Exception {
        try (EmailParser parser = parse("From: a@example.com\r\n")) {
            assertFalse(BotHelper.isReplyAllowed(connection(""), parser, true));
        }
        assertFalse(BotHelper.isReplyAllowed(new Connection(new Session()), null, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Auto-Submitted: auto-replied", "Auto-Submitted: Auto-Generated", "Precedence: bulk",
            "Precedence: list", "Precedence: JUNK", "List-Id: <list.example.com>"})
    void doesNotReplyToAutomaticOrListMessages(String header) throws Exception {
        try (EmailParser parser = parse("From: a@example.com\r\n" + header + "\r\n")) {
            assertFalse(BotHelper.isReplyAllowed(connection("a@example.com"), parser, false));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Precedence: bulk", "List-Id: <list.example.com>"})
    void botsThatReplyToBulkMailStillDoNotReplyToAutomaticMessages(String header) throws Exception {
        try (EmailParser parser = parse("From: a@example.com\r\n" + header + "\r\n")) {
            assertTrue(BotHelper.isReplyAllowed(connection("a@example.com"), parser, true));
        }
        try (EmailParser parser = parse("From: a@example.com\r\n" + header + "\r\nAuto-Submitted: auto-generated\r\n")) {
            assertFalse(BotHelper.isReplyAllowed(connection("a@example.com"), parser, true));
        }
    }

    @Test
    void onlyTheEmailAnalysisBotRepliesToBulkMailByDefault() {
        assertTrue(new BotConfig.BotDefinition(Map.of("botName", "email")).isReplyToBulk());
        assertFalse(new BotConfig.BotDefinition(Map.of("botName", "session")).isReplyToBulk());
        assertFalse(new BotConfig.BotDefinition(Map.of("botName", "email", "replyToBulk", false)).isReplyToBulk());
        assertTrue(new BotConfig.BotDefinition(Map.of("botName", "session", "replyToBulk", true)).isReplyToBulk());
    }

    @Test
    void queuedResponseIsAutoRepliedWithNullReversePath() throws Exception {
        Lookup.setDefaultResolver(new LocalDnsResolver());
        LocalDnsResolver.put("robin-bot-reply.com", Type.MX, List.of("mx.robin-bot-reply.com."));
        LocalDnsResolver.put("mx.robin-bot-reply.com", Type.A, List.of("192.0.2.25"));
        // MX routing checks MTA-STS, which needs a readable truststore: use the JDK default.
        var serverConfig = Config.getServer().getMap();
        Object truststore = serverConfig.put("truststore", "");
        try {
            List<MimePart> parts = List.of(new TextMimePart("Report".getBytes(StandardCharsets.US_ASCII))
                    .addHeader("Content-Type", "text/plain"));
            BotHelper.queueBotResponse(new Session(), "robot+token@bots.example", "user@robin-bot-reply.com",
                    "Report", parts);

            var items = PersistentQueue.getInstance().list(0, 10, QueueListFilter.activeOnly()).items();
            assertEquals(1, items.size());
            MessageEnvelope envelope = items.getFirst().getPayload().getSession().getEnvelopes().getFirst();
            assertEquals("", envelope.getMail());
            String message = Files.readString(Path.of(envelope.getFile()), StandardCharsets.US_ASCII);
            assertTrue(message.contains("Auto-Submitted: auto-replied\r\n"), message);
            assertTrue(message.contains("From: robot@bots.example\r\n"), message);
        } finally {
            restore(serverConfig, "truststore", truststore);
        }
    }

    private static RelaySession response(Path file) {
        return new RelaySession(new Session().addEnvelope(new MessageEnvelope()
                .setMail("robot@example.com").setRcpt("sender@example.net").setFile(file.toString())));
    }

    private long queueFiles() throws Exception {
        Path queue = directory.resolve("queue");
        if (!Files.exists(queue)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(queue)) {
            return files.count();
        }
    }

    private static void restore(Map<String, Object> map, String key, Object value) {
        if (value == null) {
            map.remove(key);
        } else {
            map.put(key, value);
        }
    }
}
