package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Outcomes are applied only under the claim they were made under: once a claim expires and the
 * item is claimed again, the first worker's late outcome must not overwrite the new claim. A late
 * acknowledgement still removes the item, since its message was delivered.
 */
class QueueClaimFencingTest {

    @TempDir
    Path tempDir;

    @Test
    void inMemoryDiscardsOutcomesOfExpiredClaims() {
        assertDiscardsOutcomesOfExpiredClaims(new InMemoryQueueDatabase<>());
        assertExtendsHeldClaims(new InMemoryQueueDatabase<>());
        assertPostponesWithoutThePayload(new InMemoryQueueDatabase<>());
    }

    @Test
    void mapDbDiscardsOutcomesOfExpiredClaims() {
        MapDBQueueDatabase<String> database = new MapDBQueueDatabase<>(tempDir.resolve("fencing.db").toFile(), 1);
        database.initialize();
        try {
            assertDiscardsOutcomesOfExpiredClaims(database);
            assertExtendsHeldClaims(database);
            assertPostponesWithoutThePayload(database);
        } finally {
            database.close();
        }
    }

    static void assertDiscardsOutcomesOfExpiredClaims(QueueDatabase<String> database) {
        database.enqueue(QueueItem.restore("slow", 100, "original").readyAt(1));
        QueueItem<String> first = database.claimReady(1, 2, "worker-a", 10).getFirst();
        assertTrue(first.hasHeldClaim());
        assertEquals(1, database.releaseExpiredClaims(10));
        QueueItem<String> second = database.claimReady(1, 11, "worker-b", 20).getFirst();

        assertFalse(database.reschedule(first, 50, "late retry"));
        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.dead(first, "late failure").withDerivedItems(List.of("late notification"))), List.of())));
        assertEquals(QueueItemState.CLAIMED, database.getByUID("slow").getState());
        assertEquals("worker-b", database.getByUID("slow").getClaimOwner());
        assertEquals(20, database.getByUID("slow").getClaimedUntilEpochSeconds());
        assertEquals(1, database.size(), "A stale outcome's notification is not enqueued");

        assertTrue(database.reschedule(second.setPayload("retried"), 30, "451 Try later"));
        QueueItem<String> stored = database.getByUID("slow");
        assertEquals(QueueItemState.READY, stored.getState());
        assertEquals(30, stored.getNextAttemptAtEpochSeconds());
        assertEquals("retried", stored.getPayload());

        QueueItem<String> third = database.claimReady(1, 31, "worker-b", 40).getFirst();
        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.reschedule(second, 60, "late retry")), List.of())),
                "The same owner's earlier claim is stale too");
        assertEquals(QueueItemState.CLAIMED, database.getByUID("slow").getState());

        assertEquals(Set.of(), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.acknowledge(first).withDerivedItems(List.of("notification"))), List.of())),
                "A late acknowledgement still removes the delivered item");
        assertNull(database.getByUID("slow"));
        assertEquals(1, database.size(), "The applied outcome's notification is enqueued");

        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.dead(third, "failure").withDerivedItems(List.of("bounce"))), List.of())),
                "An outcome for an item already gone is discarded");
        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.acknowledge(third)), List.of())));
        assertEquals(1, database.size(), "A discarded outcome's notification is not enqueued");
    }

    static void assertExtendsHeldClaims(QueueDatabase<String> database) {
        database.enqueue(QueueItem.restore("long", 100, "original").readyAt(1));
        QueueItem<String> worker = database.claimReady(1, 2, "worker-a", 10).getFirst();
        assertTrue(database.extendClaim(worker, 30));
        assertEquals(30, worker.getHeldClaimUntilEpochSeconds());
        assertEquals(0, database.releaseExpiredClaims(10), "An extended claim is not released");
        assertEquals(30, database.getByUID("long").getClaimedUntilEpochSeconds());
        assertTrue(database.extendClaim(worker, 50), "A claim can be extended again");
        assertTrue(database.reschedule(worker, 60, "451 Try later"),
                "The outcome is committed under the extended claim");
        assertEquals(QueueItemState.READY, database.getByUID("long").getState());

        QueueItem<String> late = database.claimReady(1, 60, "worker-a", 70).getFirst();
        assertEquals(1, database.releaseExpiredClaims(70));
        QueueItem<String> current = database.claimReady(1, 71, "worker-b", 80).getFirst();
        assertFalse(database.extendClaim(late, 100), "An expired claim is not extended");
        assertEquals(70, late.getHeldClaimUntilEpochSeconds());
        assertEquals("worker-b", database.getByUID("long").getClaimOwner());
        assertEquals(80, database.getByUID("long").getClaimedUntilEpochSeconds());

        assertEquals(Set.of(), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.acknowledge(current)), List.of())));
        assertFalse(database.extendClaim(current, 100), "A removed item's claim is not extended");
    }

    /**
     * A postponement changes only when the item is next due, under the claim it was made under,
     * and leaves the payload as stored.
     */
    static void assertPostponesWithoutThePayload(QueueDatabase<String> database) {
        database.enqueue(QueueItem.restore("deferred", 100, "original").readyAt(1));
        QueueItem<String> first = database.claimReady(1, 2, "worker-a", 10).getFirst();
        assertEquals(Set.of(), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.postpone(first.setPayload("changed"), 40, "Destination concurrency limit")), List.of())));
        QueueItem<String> stored = database.getByUID("deferred");
        assertEquals(QueueItemState.READY, stored.getState());
        assertEquals(40, stored.getNextAttemptAtEpochSeconds());
        assertEquals("Destination concurrency limit", stored.getLastError());
        assertNull(stored.getClaimOwner());
        assertEquals(0, stored.getClaimedUntilEpochSeconds());
        assertEquals("original", stored.getPayload(), "The payload is not written");
        assertTrue(database.claimReady(1, 39, "worker-a", 50).isEmpty());

        QueueItem<String> late = database.claimReady(1, 40, "worker-a", 50).getFirst();
        assertEquals(1, database.releaseExpiredClaims(50));
        database.claimReady(1, 51, "worker-b", 60);
        assertEquals(Set.of("deferred"), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.postpone(late, 90, "late")), List.of())), "A stale postponement is discarded");
        assertEquals("worker-b", database.getByUID("deferred").getClaimOwner());
        assertEquals(QueueItemState.CLAIMED, database.getByUID("deferred").getState());
        database.deleteByUID("deferred");
    }
}
