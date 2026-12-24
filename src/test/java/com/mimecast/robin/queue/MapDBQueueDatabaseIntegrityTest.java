package com.mimecast.robin.queue;

import com.google.gson.Gson;
import com.mimecast.robin.config.assertion.AssertConfig;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.File;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.NotSerializableException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapDBQueueDatabaseIntegrityTest {

    /**
     * Lock of the tests that switch whether {@link NewerPayload} can be read.
     */
    private static final String NEWER_PAYLOAD = "MapDBQueueDatabaseIntegrityTest.NewerPayload";

    @TempDir
    Path tempDir;

    @Test
    void scheduledItemsAndIndexesSurviveReopening() {
        Path queueFile = tempDir.resolve("test-persistent-queue.db");
        MapDBQueueDatabase<String> database = new MapDBQueueDatabase<>(queueFile.toFile(), 1);
        database.initialize();
        try {
            database.enqueue(QueueItem.restore("claimed", 100, "claimed payload").readyAt(1));
            database.claimReady(1, 2, "consumer", 1000);
            database.enqueue(QueueItem.restore("ready", 101, "ready payload").readyAt(3));
            database.enqueue(QueueItem.restore("dead", 102, "dead payload").readyAt(4));
            database.markDead("dead", "permanent failure");
        } finally {
            database.close();
        }

        database = new MapDBQueueDatabase<>(queueFile.toFile(), 1);
        database.initialize();
        try {
            assertEquals("ready payload", database.getByUID("ready").getPayload());
            assertEquals(QueueItemState.CLAIMED, database.getByUID("claimed").getState());
            assertEquals("consumer", database.getByUID("claimed").getClaimOwner());
            assertEquals(QueueItemState.DEAD, database.getByUID("dead").getState());
            assertEquals("permanent failure", database.getByUID("dead").getLastError());
            assertEquals(1, database.stats().readyCount());
            assertEquals(1, database.stats().claimedCount());
            assertEquals(1, database.stats().deadCount());
            assertEquals(1, database.releaseExpiredClaims(1001));
            assertEquals(2, database.claimReady(10, 1001, "next", 2000).size());
            assertTrue(database.acknowledge("ready"));
            assertTrue(database.acknowledge("claimed"));
            assertEquals(0, database.size());
        } finally {
            database.close();
        }
    }

    @Test
    void newItemsOfABatchAreQueuedAllOrNone() {
        MapDBQueueDatabase<Payload> database = new MapDBQueueDatabase<>(tempDir.resolve("partial.db").toFile(), 1);
        database.initialize();
        try {
            Payload unstorable = new Payload();
            unstorable.unwritable = true;

            // The parts of one message relayed to several destinations: its sender is refused, and sends it again.
            assertThrows(Exception.class, () -> database.applyMutations(
                    new QueueMutationBatch<>(List.of(), List.of(new Payload(), unstorable, new Payload()))));

            assertEquals(0, database.size(), "No part of the batch is queued");
            assertTrue(database.claimReady(10, Long.MAX_VALUE / 2, "next", Long.MAX_VALUE / 2 + 60).isEmpty(),
                    "No part of the batch is delivered");
        } finally {
            database.close();
        }
    }

    @Test
    void anOutcomeItCannotStoreIsReturnedUnappliedWithoutItsDerivedItems() {
        MapDBQueueDatabase<Payload> database = new MapDBQueueDatabase<>(tempDir.resolve("unstorable.db").toFile(), 1);
        database.initialize();
        try {
            database.enqueue(QueueItem.restore("item", 100, new Payload()).readyAt(1));
            QueueItem<Payload> claimed = database.claimReady(1, 2, "consumer", 1000).getFirst();
            claimed.getPayload().unwritable = true;

            Set<String> unapplied = database.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.reschedule(claimed, 10, "retry").withDerivedItems(List.of(new Payload()))), List.of()));

            assertEquals(Set.of("item"), unapplied);

            // The item is now set aside, and later outcomes for it are returned unapplied too.
            claimed.getPayload().unwritable = false;
            assertEquals(Set.of("item"), database.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.acknowledge(claimed).withDerivedItems(List.of(new Payload()))), List.of())));
            assertTrue(database.claimReady(10, Long.MAX_VALUE / 2, "next", Long.MAX_VALUE / 2 + 60).isEmpty(),
                    "Neither derived item was queued");
        } finally {
            database.close();
        }
    }

    @Test
    void itemsInAnyStateExist() {
        MapDBQueueDatabase<String> database = new MapDBQueueDatabase<>(tempDir.resolve("existing.db").toFile(), 1);
        database.initialize();
        try {
            database.enqueue(QueueItem.restore("ready", 100, "ready payload").readyAt(1));
            database.enqueue(QueueItem.restore("claimed", 101, "claimed payload").readyAt(1));
            database.claimByUID("claimed", "consumer", 1000);
            database.enqueue(QueueItem.restore("dead", 102, "dead payload").readyAt(1));
            database.markDead("dead", "permanent failure");

            assertEquals(Set.of("ready", "claimed", "dead"),
                    database.existingUIDs(List.of("ready", "claimed", "dead", "absent")));
        } finally {
            database.close();
        }
    }

    @Test
    void storedItemsAreReadThroughThePayloadFilter() {
        File queueFile = tempDir.resolve("filtered.db").toFile();
        MapDBQueueDatabase<Deep> database = new MapDBQueueDatabase<>(queueFile, 1);
        database.initialize();
        try {
            database.enqueue(QueueItem.restore("shallow", 100, Deep.nested(3)).readyAt(1));
        } finally {
            database.close();
        }
        MapDBQueueDatabase<Deep> reopened = new MapDBQueueDatabase<>(queueFile, 1);
        reopened.initialize();
        try {
            assertTrue(reopened.getByUID("shallow").getPayload().next.next.last, "Items within the limits are read");

            // Nested past the filter's depth, standing in for a payload the filter refuses.
            reopened.enqueue(QueueItem.restore("deep", 100, Deep.nested(100)).readyAt(1));
            Deep.read.set(0);
            assertThrows(QueuePayloadException.class, () -> reopened.getByUID("deep"));
            assertEquals(0, Deep.read.get(), "The refused part is not read from the queue file");
        } finally {
            reopened.close();
        }
    }

    @Test
    void aRelaySessionAsDeliveryLeavesItIsReadThroughTheFilter() {
        File queueFile = tempDir.resolve("relay.db").toFile();
        Map<String, Object> parsed = new Gson().fromJson("{\"mime\": {\"headers\": [[\"X-Test\", \"1\"]]}, \"size\": 2}", Map.class);
        Session session = new Session().setUID("relay-1").setMx(List.of("example.net"));
        session.putMagic("robinUid", "relay-1");
        session.putMagic("config", parsed);
        session.saveResults("query", List.of(Map.of("answer", 42L)));
        session.addEnvelope(new MessageEnvelope().setMail("author@example.com")
                .setRcpts(new ArrayList<>(List.of("one@example.net"))).setAssertions(new AssertConfig(parsed)));
        session.getSessionTransactionList().addTransaction("MAIL", "451 4.3.0 Busy", true);
        RelaySession relay = new RelaySession(session).setProtocol("esmtp");

        MapDBQueueDatabase<RelaySession> database = new MapDBQueueDatabase<>(queueFile, 1);
        database.initialize();
        try {
            database.enqueue(QueueItem.restore("relay-1", 100, relay).readyAt(1));
        } finally {
            database.close();
        }
        MapDBQueueDatabase<RelaySession> reopened = new MapDBQueueDatabase<>(queueFile, 1);
        reopened.initialize();
        try {
            RelaySession read = reopened.getByUID("relay-1").getPayload();
            assertEquals("one@example.net", read.getSession().getEnvelopes().getFirst().getRcpts().getFirst());
            assertEquals("esmtp", read.getProtocol());
            assertEquals(2.0, read.getSession().getEnvelopes().getFirst().getAssertions().getMap().get("size"));
        } finally {
            reopened.close();
        }
    }

    private static class Deep implements Serializable {
        static final AtomicInteger read = new AtomicInteger();
        Deep next;
        boolean last;

        static Deep nested(int count) {
            Deep head = new Deep();
            head.last = true;
            for (int i = 1; i < count; i++) {
                Deep outer = new Deep();
                outer.next = head;
                head = outer;
            }
            return head;
        }

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            if (last) read.incrementAndGet();
        }
    }

    @Test
    void anItemThatCannotBeReadIsListedAsUnreadable() {
        MapDBQueueDatabase<Payload> database = new MapDBQueueDatabase<>(tempDir.resolve("unreadable.db").toFile(), 1);
        database.initialize();
        try {
            Payload corrupt = new Payload();
            corrupt.unreadable = true;
            database.enqueue(QueueItem.restore("corrupt", 100, corrupt).readyAt(1));

            QueuePage<Payload> page = database.list(0, 10, QueueListFilter.activeOnly());

            assertEquals(1, page.total());
            QueueItem<Payload> listed = page.items().getFirst();
            assertEquals("corrupt", listed.getUid());
            assertEquals(100, listed.getCreatedAtEpochSeconds());
            assertTrue(listed.isUnreadable());
            assertEquals(Set.of("corrupt"), database.existingUIDs(List.of("corrupt", "absent")),
                    "Its files are still needed");
        } finally {
            database.close();
        }
    }

    @Test
    void aClaimQuarantinesTheItemsThatCannotBeReadAndClaimsTheOthers() {
        File queueFile = tempDir.resolve("claim-unreadable.db").toFile();
        MapDBQueueDatabase<Payload> database = new MapDBQueueDatabase<>(queueFile, 1);
        database.initialize();
        for (int i = 0; i < 100; i++) {
            database.enqueue(QueueItem.restore(String.format("item-%03d", i), 100 + i, new Payload()).readyAt(1));
        }
        Payload corrupt = new Payload();
        corrupt.unreadable = true;
        database.enqueue(QueueItem.restore("unreadable", 200, corrupt).readyAt(1));
        database.close();

        // Started again without reading the items first, as with startup validation turned off.
        database = new MapDBQueueDatabase<>(queueFile, 1, false, 0);
        database.initialize();
        try {
            List<String> claimed = database.claimReady(200, 2, "consumer", 1000).stream().map(QueueItem::getUid).toList();

            assertFalse(claimed.contains("unreadable"));
            // Those stored beside it in the file cannot be read either; the rest are claimed.
            assertTrue(claimed.size() >= 50, "Claimed " + claimed.size());
            assertEquals(List.of(), database.claimReady(200, 2, "consumer", 1000), "Quarantined, not claimed again");
            assertEquals(claimed.size(), database.releaseExpiredClaims(1001));
        } finally {
            database.close();
        }
    }

    @Test
    @ResourceLock(NEWER_PAYLOAD)
    void aClaimOnAnItemThatCanNoLongerBeReadIsLostNotAFailureOfTheQueue() {
        MapDBQueueDatabase<NewerPayload> database =
                new MapDBQueueDatabase<>(tempDir.resolve("extend-unreadable.db").toFile(), 1, false, 0);
        database.initialize();
        try {
            NewerPayload.readable = true;
            database.enqueue(QueueItem.restore("claimed", 100, new NewerPayload()).readyAt(1));
            QueueItem<NewerPayload> claimed = database.claimReady(1, 2, "consumer", 1000).getFirst();

            NewerPayload.readable = false;

            // An exception would be taken for a queue that does not answer, and hold up every other renewal.
            assertFalse(database.extendClaim(claimed, 2000));
            assertFalse(database.extendClaim(claimed, 2000), "Quarantined, not read again");
        } finally {
            NewerPayload.readable = false;
            database.close();
        }
    }

    @Test
    @ResourceLock(NEWER_PAYLOAD)
    void anItemANodeCouldNotReadIsDeliveredByOneThatCan() {
        File queueFile = tempDir.resolve("readable-again.db").toFile();
        MapDBQueueDatabase<NewerPayload> database = new MapDBQueueDatabase<>(queueFile, 1, false, 0);
        database.initialize();
        try {
            NewerPayload.readable = true;
            database.enqueue(QueueItem.restore("claimed", 100, new NewerPayload()).readyAt(1));
            database.enqueue(QueueItem.restore("ready", 101, new NewerPayload()).readyAt(1));
            assertEquals(List.of("claimed"),
                    database.claimReady(1, 2, "consumer", 1000).stream().map(QueueItem::getUid).toList());

            // Rolled back to a version that cannot read them.
            NewerPayload.readable = false;
            assertEquals(List.of(), database.claimReady(10, 1001, "consumer", 2000));
            assertEquals(0, database.releaseExpiredClaims(1001));
            database.close();

            // Upgraded again: they are in the queue's indexes still, so they are delivered.
            NewerPayload.readable = true;
            database = new MapDBQueueDatabase<>(queueFile, 1, false, 0);
            database.initialize();
            assertEquals(1, database.releaseExpiredClaims(1001));
            assertEquals(List.of("ready", "claimed"),
                    database.claimReady(10, 1002, "consumer", 2000).stream().map(QueueItem::getUid).toList());
        } finally {
            NewerPayload.readable = false;
            database.close();
        }
    }

    @Test
    void initializeFailsClearlyWhenAnItemCannotBeRead() {
        Path queueFile = tempDir.resolve("startup-unreadable.db");
        MapDBQueueDatabase<Payload> database = new MapDBQueueDatabase<>(queueFile.toFile(), 1);
        database.initialize();
        Payload corrupt = new Payload();
        corrupt.unreadable = true;
        database.enqueue(QueueItem.restore("unreadable", 100, corrupt).readyAt(1));
        database.close();

        MapDBQueueDatabase<Payload> reopened = new MapDBQueueDatabase<>(queueFile.toFile(), 1);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, reopened::initialize);
        assertTrue(thrown.getMessage().contains("switch backend or rebuild queue file"), thrown.getMessage());
    }

    @Test
    void initializeFailsClearlyWhenMapDbFileIsCorrupt() throws Exception {
        Path queueFile = tempDir.resolve("test-corrupt-queue.db");
        Files.writeString(queueFile, "not a mapdb database");

        MapDBQueueDatabase<RelaySession> database = new MapDBQueueDatabase<>(
                queueFile.toFile(),
                1,
                true,
                10
        );

        IllegalStateException thrown = assertThrows(IllegalStateException.class, database::initialize);
        assertTrue(thrown.getMessage().contains("MapDB queue file failed integrity check"));
        assertTrue(thrown.getMessage().contains("switch backend or rebuild queue file"));
    }

    /**
     * A payload only a newer version reads.
     */
    private static class NewerPayload implements Serializable {
        static volatile boolean readable;

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            if (!readable) {
                throw new InvalidObjectException("payload of a newer version");
            }
        }
    }

    private static class Payload implements Serializable {
        transient boolean unwritable;
        boolean unreadable;

        private void writeObject(ObjectOutputStream out) throws IOException {
            if (unwritable) {
                throw new NotSerializableException("unwritable payload");
            }
            out.defaultWriteObject();
        }

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            if (unreadable) {
                throw new InvalidObjectException("unreadable payload");
            }
        }
    }
}
