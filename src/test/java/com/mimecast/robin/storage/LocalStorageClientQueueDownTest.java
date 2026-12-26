package com.mimecast.robin.storage;

import com.mimecast.robin.bots.BotProcessor;
import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueUnavailableException;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A received message the queue does not take, as while its database is down.
 */
@Isolated
class LocalStorageClientQueueDownTest {
    @TempDir
    Path tempDir;

    private String previousStoragePath;
    private Object previousRelayHost;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @AfterEach
    void tearDown() {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(null);
        PersistentQueue.getInstance().close();
        var relay = Config.getServer().getRelay().getMap();
        relay.remove("inboundEnabled");
        if (previousRelayHost != null) {
            relay.put("host", previousRelayHost);
        }
        if (previousStoragePath != null) {
            Config.getServer().getStorage().getMap().put("path", previousStoragePath);
        }
    }

    @Test
    void botsDoNotActOnAMessageRefusedBecauseTheQueueDidNotTakeIt() throws Exception {
        previousStoragePath = Config.getServer().getStorage().getStringProperty("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        var relay = Config.getServer().getRelay().getMap();
        previousRelayHost = relay.get("host");
        relay.put("inboundEnabled", true);
        relay.put("host", "relay.example.com");
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                throw new QueueUnavailableException("Failed to enqueue item", null);
            }
        });

        AtomicInteger invocations = new AtomicInteger();
        Factories.registerBot(new BotProcessor() {
            @Override
            public void process(Connection connection, EmailParser emailParser, String botAddress,
                                BotConfig.BotDefinition botDefinition) {
                invocations.incrementAndGet();
            }

            @Override
            public String getName() {
                return "queue-down";
            }
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService previousExecutor = setBotExecutor(executor);
        Connection connection = new Connection(new Session().setDirection(EmailDirection.INBOUND));
        try {
            connection.getSession().addEnvelope(new MessageEnvelope()
                    .setMail("sender@example.com")
                    .addRcpt("bot@example.com")
                    // Only this one is relayed.
                    .addRcpt("user@example.com")
                    .addBotAddress("bot@example.com", "queue-down"));
            LocalStorageClient client = new LocalStorageClient().setConnection(connection).setExtension("eml");
            client.getStream().write(("From: sender@example.com\r\n" +
                    "To: bot@example.com\r\n" +
                    "\r\n" +
                    "Hello\r\n").getBytes(StandardCharsets.UTF_8));

            assertFalse(client.save(), "Refused with a temporary failure, so the sender retries");
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            setBotExecutor(previousExecutor);
            connection.getSession().close();
        }
        assertEquals(0, invocations.get(), "The sender's retry is the one bots act on");
    }

    private static ExecutorService setBotExecutor(ExecutorService executor) throws ReflectiveOperationException {
        Field field = Server.class.getDeclaredField("botExecutor");
        field.setAccessible(true);
        ExecutorService previous = (ExecutorService) field.get(null);
        field.set(null, executor);
        return previous;
    }
}
