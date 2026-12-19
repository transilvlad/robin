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

    /**
     * Puts off a claimed item that was not tried, as when its destination is saturated, without
     * writing its payload again.
     */
    public static <T extends Serializable> QueueMutation<T> postpone(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        return new QueueMutation<>(QueueMutationType.POSTPONE, item, nextAttemptAtEpochSeconds, lastError, List.of());
    }

    public static <T extends Serializable> QueueMutation<T> dead(QueueItem<T> item, String lastError) {
        return new QueueMutation<>(QueueMutationType.DEAD, item, 0L, lastError, List.of());
    }

    /**
     * Checks whether this mutation is discarded instead of applied to the item as stored.
     *
     * <p>A mutation whose item holds no claim is never stale. One that holds a claim is stale when
     * the item is gone. An acknowledgement is otherwise applied whatever the claim: the message was
     * delivered, and keeping it queued would only deliver it again. Any other outcome is stale
     * unless the item is still claimed under the claim it holds.
     *
     * @param stored Item as currently stored, or null when it is gone.
     * @return True when the mutation must be discarded.
     */
    public boolean isStale(QueueItem<T> stored) {
        if (!item.hasHeldClaim()) {
            return false;
        }
        if (stored == null) {
            return true;
        }
        return type != QueueMutationType.ACK && !item.isHeldClaimCurrent(stored);
    }

    /**
     * Returns this mutation with items to enqueue when it is applied.
     */
    public QueueMutation<T> withDerivedItems(List<T> items) {
        return new QueueMutation<>(type, item, nextAttemptAtEpochSeconds, lastError, items);
    }
}
