package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InMemoryQueueDatabaseTest {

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
     * A payload the queue refuses to take.
     */
    private record Payload(boolean refused) implements Serializable {
    }
}
