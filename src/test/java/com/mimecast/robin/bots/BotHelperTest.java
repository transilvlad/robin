package com.mimecast.robin.bots;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.scanners.DkimSigningLookupStub;
import com.mimecast.robin.signing.RobinAdminDkimKeySource;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.ServerSocket;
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
 * A bot response that cannot be signed is deferred, not lost.
 */
@Isolated // Replaces the queue, the storage path and the DKIM signing configuration.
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
