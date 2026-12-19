package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dead items, and their files, are removed once they have been dead as long as they are kept.
 */
@Execution(ExecutionMode.SAME_THREAD)
@Isolated // Replaces the storage path, and uses the shared queue.
class QueueDeadRetentionTest {

    @TempDir
    Path tempDir;

    @BeforeAll
    static void before() throws Exception {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void inMemoryRemovesOnlyItemsDeadLongEnough() {
        assertPurgesOnlyLongDeadItems(new InMemoryQueueDatabase<>());
    }

    @Test
    void mapDbRemovesOnlyItemsDeadLongEnough() {
        MapDBQueueDatabase<String> database = new MapDBQueueDatabase<>(tempDir.resolve("dead.db").toFile(), 1);
        database.initialize();
        try {
            assertPurgesOnlyLongDeadItems(database);
        } finally {
            database.close();
        }
    }

    static void assertPurgesOnlyLongDeadItems(QueueDatabase<String> database) {
        long now = Instant.now().getEpochSecond();
        for (String uid : List.of("dead-1", "dead-2", "dead-3")) {
            database.enqueue(QueueItem.restore(uid, 100, "payload of " + uid).readyAt(1));
            assertTrue(database.markDead(uid, "550 failed"));
        }
        database.enqueue(QueueItem.restore("ready", 100, "waiting").readyAt(now + 3600));
        database.enqueue(QueueItem.restore("claimed", 100, "delivering").readyAt(1));
        assertEquals(1, database.claimReady(1, 2, "worker", now + 3600).size());

        QueueItem<String> revived = database.getByUID("dead-1");
        assertEquals(List.of(), database.purgeDead(now - 60, 10), "Not dead long enough");
        assertEquals(List.of(), database.purgeDead(now + 60, 0));

        List<QueueItem<String>> first = database.purgeDead(now + 60, 2);
        assertEquals(2, first.size(), "At most the limit");
        List<QueueItem<String>> rest = database.purgeDead(now + 60, 10);
        assertEquals(1, rest.size());
        assertEquals(List.of(), database.purgeDead(now + 60, 10));
        for (QueueItem<String> item : List.of(first.get(0), first.get(1), rest.getFirst())) {
            assertEquals("payload of " + item.getUid(), item.getPayload(), "Returned with its payload");
            assertNull(database.getByUID(item.getUid()));
        }
        assertFalse(database.reschedule(revived, now, null), "A removed item is not brought back by a late retry");
        assertNull(database.getByUID("dead-1"));
        assertEquals(QueueItemState.READY, database.getByUID("ready").getState());
        assertEquals(QueueItemState.CLAIMED, database.getByUID("claimed").getState());
        assertEquals(0, database.stats().deadCount());
        database.deleteByUIDs(List.of("ready", "claimed"));
    }

    @Test
    void deadItemsAndTheirFilesAreRemovedAfterTheirRetention() throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        queue.clear();
        try {
            Path source = Files.writeString(tempDir.resolve("source.eml"), "Subject: dead\r\n\r\nbody\r\n");
            RelaySession relay = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setMail("a@example.com").setFile(source.toString())));
            assertTrue(QueueFiles.persistEnvelopeFiles(relay));
            Path file = Path.of(relay.getSession().getEnvelopes().getFirst().getFile());
            assertTrue(Files.exists(file));
            QueueItem<RelaySession> item = queue.enqueue(relay);
            assertTrue(queue.markDead(item.getUid(), "550 failed"));
            long now = Instant.now().getEpochSecond();

            assertEquals(0, QueueDeadRetention.purge(queue, now + Duration.ofDays(29).toSeconds(), 30));
            assertEquals(0, QueueDeadRetention.purge(queue, now + Duration.ofDays(365).toSeconds(), 0), "0 keeps them");
            assertNotNull(queue.getByUID(item.getUid()));

            assertEquals(1, QueueDeadRetention.purge(queue, now + Duration.ofDays(31).toSeconds(), 30));
            assertNull(queue.getByUID(item.getUid()));
            assertFalse(Files.exists(file), "Its file is removed");
            assertTrue(Files.exists(source), "Files outside the queue folder are left");
        } finally {
            queue.clear();
            if (originalPath == null) {
                Config.getServer().getStorage().getMap().remove("path");
            } else {
                Config.getServer().getStorage().getMap().put("path", originalPath);
            }
        }
    }

    @Test
    void theFilesOfAnItemThatCannotBeReadAreRemovedToo() throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        InMemoryQueueDatabase<RelaySession> database = new InMemoryQueueDatabase<>() {
            @Override
            public synchronized List<QueueItem<RelaySession>> purgeDead(long deadBeforeEpochSeconds, int limit) {
                return super.purgeDead(deadBeforeEpochSeconds, limit).stream()
                        .map(item -> QueueItem.<RelaySession>unreadable(item.getUid(), item.getCreatedAtEpochSeconds()))
                        .toList();
            }
        };
        try {
            Path source = Files.writeString(tempDir.resolve("source.eml"), "Subject: dead\r\n\r\nbody\r\n");
            RelaySession relay = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setMail("a@example.com").setFile(source.toString())));
            assertTrue(QueueFiles.persistEnvelopeFiles(relay));
            Path file = Path.of(relay.getSession().getEnvelopes().getFirst().getFile());
            Path other = Files.writeString(file.resolveSibling("qeml-" + UUID.randomUUID() + "-0.eml"), "x");
            PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
            QueueItem<RelaySession> item = queue.enqueue(relay);
            assertTrue(queue.markDead(item.getUid(), "550 failed"));

            long now = Instant.now().getEpochSecond();
            assertEquals(1, QueueDeadRetention.purge(queue, now + Duration.ofDays(31).toSeconds(), 30));
            assertFalse(Files.exists(file), "Found by the item's UID");
            assertTrue(Files.exists(other), "Other items' files are left");
            assertTrue(Files.exists(source));
        } finally {
            if (originalPath == null) {
                Config.getServer().getStorage().getMap().remove("path");
            } else {
                Config.getServer().getStorage().getMap().put("path", originalPath);
            }
        }
    }

    @Test
    void retentionKeepsDeadItemsUnlessConfigured() {
        assertEquals(0, QueueDeadRetention.days(new BasicConfig(new HashMap<>())), "An upgrade removes nothing unasked");
        assertEquals(30, QueueDeadRetention.days(Config.getServer().getQueue()), "The shipped configuration keeps 30 days");
        assertEquals(0, QueueDeadRetention.days(new BasicConfig(new HashMap<>(Map.of("deadRetentionDays", 0)))));
        assertEquals(7, QueueDeadRetention.days(new BasicConfig(new HashMap<>(Map.of("deadRetentionDays", 7)))));
    }
}
