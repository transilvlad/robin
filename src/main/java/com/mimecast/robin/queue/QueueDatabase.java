package com.mimecast.robin.queue;

import java.io.Closeable;
import java.io.Serializable;
import java.util.List;
import java.util.Set;

/**
 * Contract for a scheduled work queue with claim/ack semantics.
 *
 * @param <T> payload type
 */
public interface QueueDatabase<T extends Serializable> extends Closeable {

    /**
     * Initialize external resources.
     */
    void initialize();

    /**
     * Inserts a ready queue item.
     */
    QueueItem<T> enqueue(QueueItem<T> item);

    /**
     * Applies a batch of dequeue outcomes and derived enqueues atomically when supported.
     *
     * <p>A mutation whose item holds a claim ({@link QueueItem#hasHeldClaim()}) is applied only while
     * the stored item is still claimed under it. Otherwise the claim expired and the item may have
     * been claimed again, so the mutation and its derived items are skipped and its UID is returned.
     * A mutation the backend cannot apply is skipped and returned the same way.
     *
     * @return UIDs of mutations that were not applied.
     */
    Set<String> applyMutations(QueueMutationBatch<T> batch);

    /**
     * Claims ready items for the given consumer until the lease expires.
     */
    List<QueueItem<T>> claimReady(int limit, long nowEpochSeconds, String consumerId, long claimUntilEpochSeconds);

    /**
     * Claims one READY item by queue UID, whatever its next attempt time.
     *
     * <p>The READY to CLAIMED transition is atomic, so an item a worker is delivering, a dead item
     * or a missing item returns null and the caller owns the item only when one is returned.
     */
    QueueItem<T> claimByUID(String uid, String consumerId, long claimUntilEpochSeconds);

    /**
     * Acknowledges successful completion and removes the item from the active queue.
     */
    boolean acknowledge(String uid);

    /**
     * Reschedules a claimed item for a future attempt.
     *
     * @return False when the item is missing or its held claim is no longer current.
     */
    boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError);

    /**
     * Releases expired claims back to READY.
     */
    int releaseExpiredClaims(long nowEpochSeconds);

    /**
     * Marks an item as dead.
     */
    boolean markDead(String uid, String lastError);

    /**
     * Active queue size.
     */
    long size();

    /**
     * Aggregate queue statistics.
     */
    QueueStats stats();

    /**
     * Returns a paged queue listing ordered by creation time.
     */
    QueuePage<T> list(int offset, int limit, QueueListFilter filter);

    /**
     * Returns the item by queue UID.
     */
    QueueItem<T> getByUID(String uid);

    /**
     * Removes the item by queue UID regardless of state.
     */
    boolean deleteByUID(String uid);

    /**
     * Removes multiple items by queue UID regardless of state.
     */
    int deleteByUIDs(List<String> uids);

    /**
     * Clears the full queue state, including dead items.
     */
    void clear();
}
