package com.mimecast.robin.queue.relay;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueMutationBatch;
import com.mimecast.robin.queue.QueueUnavailableException;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void aMessageWithSeveralRelaysIsQueuedInOneWrite() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        List<Integer> writes = new ArrayList<>();
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            @Override
            public synchronized Set<String> applyMutations(QueueMutationBatch<RelaySession> batch) {
                writes.add(batch.newItems().size());
                return super.applyMutations(batch);
            }
        });
        queue = PersistentQueue.getInstance();

        Path file = Files.createTempFile("relay-together-", ".eml");
        Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n\r\nbody\r\n");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);

        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
            new RelayMessage(inboundConnection(source, file), parser).relay();
        }

        assertEquals(List.of(2), writes, "both relays must be queued in one write");
        assertEquals(2, queue.size());
        assertEquals(1, source.getRefCount(), "every clone's reference must be released");
    }

    @Test
    void aMessageTheQueueDoesNotTakeQueuesNoneOfItsRelays() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        queueTaking(0);

        Path file = Files.createTempFile("relay-none-", ".eml");
        Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n\r\nbody\r\n");
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
        Set<Path> before = queueFiles();

        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
            RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), parser);
            assertThrows(IOException.class, relayMessage::relay);
        }

        assertEquals(0, queue.size(), "no relay of the message may be queued");
        assertEquals(before, queueFiles(), "no queue file may be left behind");
        assertEquals(1, source.getRefCount(), "every clone's reference must be released");
    }

    @Test
    void aChaosHeaderMakesTheQueueRefuseTheMessage() throws Exception {
        enableInboundRelay();
        Config.getServer().getRelay().getMap().put("disableRelayHeader", false);
        Object chaosHeaders = Config.getServer().getMap().put("chaosHeaders", true);
        try {
            Path file = Files.createTempFile("relay-chaos-", ".eml");
            Files.writeString(file, "X-Robin-Relay: other.example.com:2525\r\n"
                    + "X-Robin-Chaos: PersistentQueue\r\n\r\nbody\r\n");
            RefCountedFileMessageSource source = new RefCountedFileMessageSource(file);
            Set<Path> before = queueFiles();

            try (EmailParser parser = new EmailParser(new ByteArrayInputStream(
                    Files.readString(file).getBytes(StandardCharsets.UTF_8))).parse()) {
                RelayMessage relayMessage = new RelayMessage(inboundConnection(source, file), parser);
                IOException e = assertThrows(IOException.class, relayMessage::relay);
                assertEquals("Unable to enqueue item: refused by chaos header", e.getMessage());
            }

            assertEquals(0, queue.size(), "no relay of the message may be queued");
            assertEquals(before, queueFiles(), "no queue file may be left behind");
            assertEquals(1, source.getRefCount(), "every clone's reference must be released");
        } finally {
            Config.getServer().getMap().put("chaosHeaders", chaosHeaders);
        }
    }
}
