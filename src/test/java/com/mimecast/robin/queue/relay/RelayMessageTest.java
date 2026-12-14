package com.mimecast.robin.queue.relay;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueUnavailableException;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class RelayMessageTest {

    private PersistentQueue<RelaySession> queue;

    @BeforeAll
    static void beforeAll() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void setUp() {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
        queue = PersistentQueue.getInstance();
        queue.clear();
    }

    @AfterEach
    void tearDown() {
        if (queue != null) {
            queue.clear();
            queue.close();
        }
        Factories.setQueueDatabase(null);
        PersistentQueue.getInstance().close();
        var relay = Config.getServer().getRelay().getMap();
        relay.remove("inboundEnabled");
        relay.remove("outboundEnabled");
        relay.remove("host");
        relay.put("disableRelayHeader", true);
    }

    /**
     * Uses a queue that takes the given number of items and then cannot be reached, as while its database is down.
     */
    private void queueTaking(int items) {
        queueTaking(items, new QueueUnavailableException("Failed to enqueue item", null));
    }

    /**
     * Uses a queue that takes the given number of items and then fails with the given exception.
     */
    private void queueTaking(int items, RuntimeException failure) {
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            private int taken;

            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                if (taken++ >= items) {
                    throw failure;
                }
                return super.enqueue(item);
            }
        });
        queue = PersistentQueue.getInstance();
    }

    private void enableInboundRelay() {
        var relay = Config.getServer().getRelay().getMap();
        relay.put("enabled", true);
        relay.put("inboundEnabled", true);
        relay.put("outboundEnabled", false);
        relay.put("host", "relay.example.com");
        relay.put("port", 25);
        relay.put("protocol", "esmtp");
    }

    private static Set<Path> queueFiles() throws IOException {
        Path queueDir = Path.of(Config.getServer().getStorage().getStringProperty("path", "/tmp/store"), "queue");
        if (!Files.isDirectory(queueDir)) {
            return Set.of();
        }
        try (Stream<Path> files = Files.list(queueDir)) {
            return files.collect(Collectors.toSet());
        }
    }

    private Connection inboundConnection(RefCountedFileMessageSource source, Path file) {
        Session session = new Session();
        session.setUID("relay-test-" + System.nanoTime());
        session.setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .setRcpts(new ArrayList<>(List.of("user@example.com")));
        envelope.setFile(file.toString());
        envelope.setMessageSource(source);
        session.addEnvelope(envelope);
        return new Connection(session);
    }

    @Test
    void inboundRelayOffByDefaultDoesNotEnqueueOrAcquire() throws Exception {
        var relay = Config.getServer().getRelay().getMap();
        relay.put("enabled", true);      // master switch on (queue workers)
        relay.remove("inboundEnabled");  // absent -> false
        relay.put("outboundEnabled", false);

        Path file = Files.createTempFile("relay-off-", ".eml");
        Files.writeString(file, "body");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);

        new RelayMessage(inboundConnection(source, file), null).relay();

        assertEquals(0, queue.size(), "inbound relay must not enqueue when inboundEnabled is off");
        assertEquals(1, source.getRefCount(), "no clone should be acquired when inbound relay is off");
    }

    @Test
    void inboundRelayReleasesClonedReferenceAfterEnqueue() throws Exception {
        var relay = Config.getServer().getRelay().getMap();
        relay.put("enabled", true);
        relay.put("inboundEnabled", true);
        relay.put("outboundEnabled", false);
        relay.put("host", "relay.example.com");
        relay.put("port", 25);
        relay.put("protocol", "esmtp");

        Path file = Files.createTempFile("relay-on-", ".eml");
        Files.writeString(file, "body");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);

        new RelayMessage(inboundConnection(source, file), null).relay();

        assertEquals(1, queue.size(), "inbound relay must enqueue one session");
        assertEquals(1, source.getRefCount(), "the clone's reference must be released after enqueue");
    }

    @Test
    void aRelayTheQueueDoesNotTakeLeavesNoQueueFileAndReleasesItsReference() throws Exception {
        enableInboundRelay();
        queueTaking(0);

        Path file = Files.createTempFile("relay-down-", ".eml");
        Files.writeString(file, "body");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), null);
        assertThrows(IOException.class, relayMessage::relay);

        assertEquals(0, queue.size(), "nothing may stay queued");
        assertEquals(before, queueFiles(), "the queue file persisted for the relay must be deleted");
        assertEquals(1, source.getRefCount(), "the clone's reference must be released");
        assertEquals(true, Files.exists(file), "the received message file must be left in place");
    }

    @Test
    void aRelayTheQueueMayStillHaveTakenKeepsItsQueueFile() throws Exception {
        enableInboundRelay();
        queueTaking(0, new RuntimeException("Failed to enqueue item"));

        Path file = Files.createTempFile("relay-doubt-", ".eml");
        Files.writeString(file, "body");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), null);
        assertThrows(IOException.class, relayMessage::relay);

        Set<Path> kept = new HashSet<>(queueFiles());
        kept.removeAll(before);
        assertEquals(1, kept.size(), "the queue may deliver the relay, which needs its file");
        assertEquals(1, source.getRefCount(), "the clone's reference must be released");
        for (Path path : kept) {
            Files.deleteIfExists(path);
        }
    }

    @Test
    void aMessageThatCannotBeQueuedWholeWithdrawsTheRelaysAlreadyQueued() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        queueTaking(1);

        Path file = Files.createTempFile("relay-partial-", ".eml");
        Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n\r\nbody\r\n");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
            RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), parser);
            assertThrows(IOException.class, relayMessage::relay);
        }

        assertEquals(0, queue.size(), "the relay queued before the failure must be withdrawn");
        assertEquals(before, queueFiles(), "no queue file may be left behind");
        assertEquals(1, source.getRefCount(), "every clone's reference must be released");
    }

    @Test
    void aRelayAWorkerAlreadyDeliversIsNotWithdrawn() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            private String first;

            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                if (first == null) {
                    first = item.getUid();
                    return super.enqueue(item);
                }
                // A worker claims the first relay before the second fails to queue.
                claimByUID(first, "worker", Instant.now().getEpochSecond() + 300);
                throw new QueueUnavailableException("Failed to enqueue item", null);
            }
        });
        queue = PersistentQueue.getInstance();

        Path file = Files.createTempFile("relay-claimed-", ".eml");
        Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n\r\nbody\r\n");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
            RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), parser);
            assertThrows(IOException.class, relayMessage::relay);
        }

        assertEquals(1, queue.size(), "the relay a worker delivers must stay queued");
        Set<Path> kept = new HashSet<>(queueFiles());
        kept.removeAll(before);
        assertEquals(1, kept.size(), "the worker delivering the relay needs its file");
        for (Path path : kept) {
            Files.deleteIfExists(path);
        }
    }

    @Test
    void aRelayTheQueueCannotWithdrawIsLoggedWithWhy() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        var down = new QueueUnavailableException("Failed to claim item", null);
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            private boolean taken;

            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                if (taken) {
                    throw new QueueUnavailableException("Failed to enqueue item", null);
                }
                taken = true;
                return super.enqueue(item);
            }

            @Override
            public synchronized QueueItem<RelaySession> claimByUID(String uid, String consumerId, long claimUntil) {
                throw down;
            }
        });
        queue = PersistentQueue.getInstance();

        Path file = Files.createTempFile("relay-unwithdrawn-", ".eml");
        Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n\r\nbody\r\n");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        List<LogEvent> warnings = new CopyOnWriteArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(RelayMessage.class);
        AbstractAppender appender = new AbstractAppender("relay-message-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getMessage().getFormattedMessage().startsWith("Unable to withdraw")) {
                    warnings.add(event.toImmutable());
                }
            }
        };
        // Another test may have raised the level, which would drop the warning before any appender.
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
            RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), parser);
            assertThrows(IOException.class, relayMessage::relay);
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        assertEquals(1, queue.size(), "a relay the queue cannot withdraw stays queued and is delivered");
        assertEquals(1, warnings.size());
        assertSame(down, warnings.getFirst().getThrown(), "the warning says why it could not be withdrawn");
        Set<Path> kept = new HashSet<>(queueFiles());
        kept.removeAll(before);
        for (Path path : kept) {
            Files.deleteIfExists(path);
        }
    }
}
