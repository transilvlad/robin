package com.mimecast.robin.queue;

import java.io.Serializable;
import java.util.List;

/**
 * One queue-state mutation produced by a dequeue worker.
 *
 * <p>Derived items, such as delivery status notifications, are enqueued only when the mutation
 * itself is applied, so a stale outcome adds nothing to the queue.
 *
 * @param <T> payload type
 */
public record QueueMutation<T extends Serializable>(
        QueueMutationType type,
        QueueItem<T> item,
        long nextAttemptAtEpochSeconds,
        String lastError,
        List<T> derivedItems
) {

    public QueueMutation {
        derivedItems = derivedItems == null ? List.of() : List.copyOf(derivedItems);
    }

    public static <T extends Serializable> QueueMutation<T> acknowledge(QueueItem<T> item) {
        return new QueueMutation<>(QueueMutationType.ACK, item, 0L, null, List.of());
    }

    public static <T extends Serializable> QueueMutation<T> reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        return new QueueMutation<>(QueueMutationType.RESCHEDULE, item, nextAttemptAtEpochSeconds, lastError, List.of());
    }

    public static <T extends Serializable> QueueMutation<T> dead(QueueItem<T> item, String lastError) {
        return new QueueMutation<>(QueueMutationType.DEAD, item, 0L, lastError, List.of());
    }

    /**
     * Returns this mutation with items to enqueue when it is applied.
     */
    public QueueMutation<T> withDerivedItems(List<T> items) {
        return new QueueMutation<>(type, item, nextAttemptAtEpochSeconds, lastError, items);
    }
}
