package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;

import java.io.InvalidObjectException;
import java.io.Serializable;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryQueueDatabaseTest {

    @Test
    void aClaimSetsAsideAnItemItCannotCopyAndClaimsTheRest() {
        InMemoryQueueDatabase<Payload> queue = new InMemoryQueueDatabase<>();
        queue.enqueue(QueueItem.restore("first", 100, new Payload(false)).readyAt(1));
        queue.enqueue(QueueItem.restore("refused", 101, new Payload(true)).readyAt(1));
        queue.enqueue(QueueItem.restore("last", 102, new Payload(false)).readyAt(1));

        List<String> claimed = queue.claimReady(10, 2, "worker", 1000).stream().map(QueueItem::getUid).toList();

        assertEquals(List.of("first", "last"), claimed, "The items due with it are claimed");
        assertEquals(2, queue.stats().claimedCount(), "None is left claimed without being handed out");
        QueueItem<Payload> refused = queue.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .filter(item -> item.getUid().equals("refused")).findFirst().orElseThrow();
        assertEquals(QueueItemState.READY, refused.getState());
        assertEquals(2 + QueueDatabase.UNREADABLE_RETRY_SECONDS, refused.getNextAttemptAtEpochSeconds(), "Set aside");
        assertTrue(refused.getLastError().startsWith("Queue payload cannot be read"), refused.getLastError());
        assertEquals(List.of(), queue.claimReady(10, 3, "worker", 1000), "Not claimed again until then");
    }

    @Test
    void newItemsOfABatchAreQueuedAllOrNone() {
        InMemoryQueueDatabase<Payload> queue = new InMemoryQueueDatabase<>() {
            @Override
            public synchronized QueueItem<Payload> enqueue(QueueItem<Payload> item) {
                if (item.getPayload().refused()) throw new IllegalStateException("Failed to enqueue item");
                return super.enqueue(item);
            }
        };

        assertThrows(IllegalStateException.class, () -> queue.applyMutations(new QueueMutationBatch<>(List.of(),
                List.of(new Payload(false), new Payload(true), new Payload(false)))));

        assertEquals(0, queue.size(), "No part of the batch is queued");
        assertEquals(List.of(), queue.claimReady(10, Long.MAX_VALUE / 2, "worker", Long.MAX_VALUE / 2 + 60));
    }

    /**
     * A payload whose copy fails to be read when refused, as one the payload filter refuses.
     */
    private record Payload(boolean refused) implements Serializable {
        private Object readResolve() throws InvalidObjectException {
            if (refused) throw new InvalidObjectException("refused payload");
            return this;
        }
    }
}
