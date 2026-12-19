package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A claim reads only as many due items as it takes, however many are due, as a backlog of a
 * destination that is down leaves many due at once. MapDB claims the same way, but its writes
 * take too long for a test to time its claims.
 */
class QueueClaimBacklogTest {

    @Test
    void inMemoryClaimsFromALargeBacklogWithoutReadingAllOfIt() {
        InMemoryQueueDatabase<String> queue = new InMemoryQueueDatabase<>();
        assertClaimsFromALargeBacklog(queue, 100_000, 1_000);
    }

    private static void assertClaimsFromALargeBacklog(QueueDatabase<String> queue, int due, int claims) {
        List<String> payloads = new ArrayList<>(due);
        for (int i = 0; i < due; i++) {
            payloads.add("payload " + i);
        }
        queue.applyMutations(new QueueMutationBatch<>(List.of(), payloads));
        long now = System.currentTimeMillis() / 1000 + 10;

        long started = System.nanoTime();
        for (int i = 0; i < claims; i++) {
            assertEquals(1, queue.claimReady(1, now, "worker", now + 300).size());
        }
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals(claims, queue.stats().claimedCount());
        // Each claim reading every due item takes seconds here; reading one takes milliseconds in all.
        assertTrue(millis < 1_000, claims + " claims took " + millis + " ms");
    }
}
