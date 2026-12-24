package com.mimecast.robin.queue;

import java.io.Closeable;
import java.io.Serializable;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
     * <p>A mutation whose item holds a claim ({@link QueueItem#hasHeldClaim()}) is skipped with its
     * derived items when it is stale ({@link QueueMutation#isStale}): the item is gone, or for any
     * outcome but an acknowledgement, its claim expired and it may have been claimed again. A
     * mutation the backend cannot apply is skipped the same way. The UIDs of skipped mutations are
     * returned.
     *
     * @return UIDs of mutations that were not applied.
     * @throws QueueUnavailableException The queue could not be reached, so nothing was applied.
     */
    Set<String> applyMutations(QueueMutationBatch<T> batch);

    /**
     * How long a claimed item whose payload cannot be read waits before it is claimed again.
     */
    long UNREADABLE_RETRY_SECONDS = 900L;

    /**
     * Claims ready items for the given consumer until the lease expires.
     *
     * <p>An item whose payload cannot be read is not returned: its claim is handed back and it is
     * set aside for {@link #UNREADABLE_RETRY_SECONDS}, with the reason as its last error, so it does
     * not fail the claims of the items due with it. Another node, or this one once upgraded, may read
     * it later; until then it stays listed, so an administrator can delete it.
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
     * Extends the claim an item's copy holds, for a worker that is still delivering it.
     *
     * <p>The claim is extended only while the stored item is still claimed under the claim the copy
     * holds; the copy then holds the extended claim. An earlier time cuts the claim short, as a node
     * that stops does to hand back items it will not finish. A backend that cannot extend claims
     * keeps returning false, and its claims expire as they did before claims were extended.
     *
     * @return False when the item is gone or no longer claimed under the held claim.
     */
    default boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        return false;
    }

    /**
     * Gives this node an item another node owns, or no node owns, once this node holds that item's
     * files.
     *
     * <p>The item is taken only while {@code fromNode} still owns it, or with a null
     * {@code fromNode} while no node owns it, and no live claim holds it; an expired claim is
     * released, so the item is ready again.
     *
     * @return False when the item is gone, owned by another node or claimed past now.
     * @throws UnsupportedOperationException When this queue does not scope rows to a node.
     */
    default boolean adopt(String uid, String fromNode, long nowEpochSeconds) {
        throw new UnsupportedOperationException(getBackendName() + " queue rows are not owned by nodes");
    }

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
     * Counts the items in each state by the node that owns them, across every node sharing the
     * queue. Backends that do not record owners count every item under a null owner.
     */
    default List<QueueOwnerCount> countByOwner() {
        QueueStats stats = stats();
        return List.of(
                new QueueOwnerCount(null, QueueItemState.READY, stats.readyCount()),
                new QueueOwnerCount(null, QueueItemState.CLAIMED, stats.claimedCount()),
                new QueueOwnerCount(null, QueueItemState.DEAD, stats.deadCount()));
    }

    /**
     * Checks whether any node owns a row of the queue, which other nodes then share. Backends
     * that do not record owners have none.
     *
     * @throws RuntimeException When the queue does not answer.
     */
    default boolean hasNodeOwnedRows() {
        return false;
    }

    /**
     * Counts by owner the rows of other nodes sharing the queue that have waited since before
     * {@code dueBeforeEpochSeconds}, due or with their claim expired, while their owner holds no
     * live claim, as rows a node left when its node ID changed, or when it was retired, do.
     * Backends that do not record owners have none.
     *
     * @throws RuntimeException When the queue does not answer.
     */
    default Map<String, Long> waitingRowsOfIdleOwners(long nowEpochSeconds, long dueBeforeEpochSeconds) {
        return Map.of();
    }

    /**
     * Returns a paged queue listing ordered by creation time.
     */
    QueuePage<T> list(int offset, int limit, QueueListFilter filter);

    /**
     * Returns the first items of a listing, as {@link #list} does, without counting every item
     * the filter matches, for a caller that pages with {@link QueueListFilter#setAfter} through a
     * large queue.
     */
    default List<QueueItem<T>> listItems(int limit, QueueListFilter filter) {
        return list(0, limit, filter).items();
    }

    /**
     * Returns the item by queue UID.
     */
    QueueItem<T> getByUID(String uid);

    /**
     * Returns those of the given queue UIDs that name an item, in any state and owned by any node.
     */
    default Set<String> existingUIDs(Collection<String> uids) {
        Set<String> existing = new HashSet<>();
        for (String uid : uids) {
            if (getByUID(uid) != null) {
                existing.add(uid);
            }
        }
        return existing;
    }

    /**
     * Removes the item by queue UID regardless of state.
     */
    boolean deleteByUID(String uid);

    /**
     * Removes the item by queue UID unless a live claim holds it, as while a worker delivers it.
     * Backends check the claim and remove the item in one step.
     *
     * @return True when the item was removed.
     */
    default boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
        QueueItem<T> item = getByUID(uid);
        if (item == null || item.getState() == QueueItemState.CLAIMED
                && item.getClaimedUntilEpochSeconds() > nowEpochSeconds) {
            return false;
        }
        return deleteByUID(uid);
    }

    /**
     * Removes multiple items by queue UID regardless of state.
     */
    int deleteByUIDs(List<String> uids);

    /**
     * Removes up to {@code limit} items dead since before the given time, oldest first as near as
     * the backend can tell, so dead items do not pile up. A SQL queue shared by nodes removes only
     * the rows this node may deliver, whose files are on its disk.
     *
     * @return The removed items, so their files can be removed too; one whose payload cannot be
     * read is removed and returned without it, except by MapDB, which keeps it: it stores state and
     * payload as one record, so it cannot tell that such an item is dead.
     */
    List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit);

    /**
     * Clears the full queue state, including dead items.
     */
    void clear();

    /**
     * Backend name reported to administrators.
     */
    default String getBackendName() {
        return getClass().getSimpleName();
    }

    /**
     * Node whose rows this queue claims, or null when its rows are not scoped to a node.
     */
    default String getNodeId() {
        return null;
    }

    /**
     * ID of the queue, the same on every node sharing it, so nodes on one queue can be told apart
     * from nodes on another. Backends keep it with the queue, creating it when first asked.
     * <p>Never throws: a queue that cannot keep or read its ID returns null.
     *
     * @return The ID, or null when it cannot be read.
     */
    default String getQueueId() {
        return null;
    }
}
