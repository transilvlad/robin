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
 * item is claimed again, the first worker's late outcome must not overwrite the new claim.
 */
class QueueClaimFencingTest {

    @TempDir
    Path tempDir;

    @Test
    void inMemoryDiscardsOutcomesOfExpiredClaims() {
        assertDiscardsOutcomesOfExpiredClaims(new InMemoryQueueDatabase<>());
    }

    @Test
    void mapDbDiscardsOutcomesOfExpiredClaims() {
        MapDBQueueDatabase<String> database = new MapDBQueueDatabase<>(tempDir.resolve("fencing.db").toFile(), 1);
        database.initialize();
        try {
            assertDiscardsOutcomesOfExpiredClaims(database);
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

        Set<String> stale = database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.acknowledge(first).withDerivedItems(List.of("late notification"))), List.of()));
        assertEquals(Set.of("slow"), stale, "A late acknowledgement does not remove the item");
        assertEquals(QueueItemState.CLAIMED, database.getByUID("slow").getState());
        assertEquals("worker-b", database.getByUID("slow").getClaimOwner());
        assertEquals(1, database.size(), "A stale outcome's notification is not enqueued");
        assertFalse(database.reschedule(first, 50, "late retry"));
        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.dead(first, "late failure")), List.of())));
        assertEquals(QueueItemState.CLAIMED, database.getByUID("slow").getState());
        assertEquals(20, database.getByUID("slow").getClaimedUntilEpochSeconds());

        assertTrue(database.reschedule(second.setPayload("retried"), 30, "451 Try later"));
        QueueItem<String> stored = database.getByUID("slow");
        assertEquals(QueueItemState.READY, stored.getState());
        assertEquals(30, stored.getNextAttemptAtEpochSeconds());
        assertEquals("retried", stored.getPayload());

        QueueItem<String> third = database.claimReady(1, 31, "worker-b", 40).getFirst();
        assertEquals(Set.of("slow"), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.acknowledge(second)), List.of())),
                "The same owner's earlier claim is stale too");
        assertEquals(Set.of(), database.applyMutations(new QueueMutationBatch<>(List.of(
                QueueMutation.acknowledge(third).withDerivedItems(List.of("notification"))), List.of())));
        assertNull(database.getByUID("slow"));
        assertEquals(1, database.size(), "The applied outcome's notification is enqueued");
        assertEquals(Set.of(), database.applyMutations(new QueueMutationBatch<>(
                List.of(QueueMutation.acknowledge(third)), List.of())), "An item already gone is not stale");
    }
}
