package com.mimecast.robin.queue;

import com.mimecast.robin.main.Factories;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Closeable;
import java.io.Serializable;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Persistent queue facade for relay sessions and queue administration.
 *
 * @param <T> payload type
 */
public class PersistentQueue<T extends Serializable> implements Closeable {

    private static final Logger log = LogManager.getLogger(PersistentQueue.class);

    /**
     * How long a claim taken on one item outside delivery holds it: long enough to change or
     * remove it, short enough that one left by a node stopping meanwhile soon expires.
     */
    public static final long ITEM_CLAIM_SECONDS = 300;

    /**
     * The claims taken on one item outside delivery, by their claim owner.
     */
    public enum ItemClaim {
        ADMIN_RETRY("admin-retry"),
        ADMIN_BOUNCE("admin-bounce");

        private final String owner;

        ItemClaim(String owner) {
            this.owner = owner;
        }

        public String owner() {
            return owner;
        }
    }

    private final QueueDatabase<T> database;

    private static PersistentQueue<RelaySession> instance;

    @SuppressWarnings("unchecked")
    public static synchronized PersistentQueue<RelaySession> getInstance() {
        if (instance == null) {
            instance = new PersistentQueue<>();
        }
        return instance;
    }

    @SuppressWarnings("unchecked")
    private PersistentQueue() {
        this.database = (QueueDatabase<T>) Factories.getQueueDatabase();
    }

    /**
     * Wraps the given queue database instead of the configured one.
     */
    PersistentQueue(QueueDatabase<T> database) {
        this.database = database;
    }

    /**
     * Enqueues a payload as a ready queue item.
     */
    public QueueItem<T> enqueue(T item) {
        return database.enqueue(QueueItem.ready(item));
    }

    /**
     * Applies a batch of dequeue outcomes and derived enqueues.
     *
     * @return UIDs of stale mutations that were not applied.
     */
    public Set<String> applyMutations(QueueMutationBatch<T> batch) {
        if (batch == null || batch.isEmpty()) {
            return Set.of();
        }
        return database.applyMutations(batch);
    }

    /**
     * Claims ready items.
     */
    public List<QueueItem<T>> claimReady(int limit, long nowEpochSeconds, String consumerId, long claimUntilEpochSeconds) {
        return database.claimReady(limit, nowEpochSeconds, consumerId, claimUntilEpochSeconds);
    }

    /**
     * Claims one READY item by UID, to change or remove it outside delivery, for
     * {@link #ITEM_CLAIM_SECONDS}; null when it is missing, claimed or dead.
     */
    public QueueItem<T> claimByUID(String uid, ItemClaim claim) {
        return database.claimByUID(uid, claim.owner(), Instant.now().getEpochSecond() + ITEM_CLAIM_SECONDS);
    }

    /**
     * Acknowledges a completed item.
     */
    public boolean acknowledge(String uid) {
        return database.acknowledge(uid);
    }

    /**
     * Reschedules an item for a future retry.
     */
    public boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        return database.reschedule(item, nextAttemptAtEpochSeconds, lastError);
    }

    /**
     * Releases expired claims.
     */
    public int releaseExpiredClaims(long nowEpochSeconds) {
        return database.releaseExpiredClaims(nowEpochSeconds);
    }

    /**
     * Extends the claim an item's copy holds.
     */
    public boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        return database.extendClaim(item, claimUntilEpochSeconds);
    }

    /**
     * Gives this node an item another node owns, or with a null {@code fromNode} no node owns, once
     * this node holds that item's files.
     */
    public boolean adopt(String uid, String fromNode, long nowEpochSeconds) {
        return database.adopt(uid, fromNode, nowEpochSeconds);
    }

    /**
     * Marks an item as dead.
     */
    public boolean markDead(String uid, String lastError) {
        return database.markDead(uid, lastError);
    }

    /**
     * Active queue size.
     */
    public long size() {
        return database.size();
    }

    public QueueStats stats() {
        return database.stats();
    }

    /**
     * Counts the items in each state by the node that owns them, across every node sharing the queue.
     */
    public List<QueueOwnerCount> countByOwner() {
        return database.countByOwner();
    }

    public QueuePage<T> list(int offset, int limit, QueueListFilter filter) {
        return database.list(offset, limit, filter);
    }

    /**
     * Returns the first items of a listing without counting every item the filter matches.
     */
    public List<QueueItem<T>> listItems(int limit, QueueListFilter filter) {
        return database.listItems(limit, filter);
    }

    public QueueItem<T> getByUID(String uid) {
        return database.getByUID(uid);
    }

    public Set<String> existingUIDs(Collection<String> uids) {
        return database.existingUIDs(uids);
    }

    public boolean deleteByUID(String uid) {
        return database.deleteByUID(uid);
    }

    /**
     * Removes the item unless a live claim holds it, as while a worker delivers it.
     *
     * @return True when the item was removed.
     */
    public boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
        return database.deleteUnlessClaimed(uid, nowEpochSeconds);
    }

    public int deleteByUIDs(List<String> uids) {
        return database.deleteByUIDs(uids);
    }

    /**
     * Removes up to {@code limit} items dead since before the given time.
     *
     * @return The removed items, so their files can be removed too.
     * @see QueueDatabase#purgeDead(long, int)
     */
    public List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit) {
        return database.purgeDead(deadBeforeEpochSeconds, limit);
    }

    public void clear() {
        database.clear();
    }

    /**
     * Backend name reported to administrators.
     */
    public String getBackendName() {
        return database.getBackendName();
    }

    /**
     * Node whose rows this queue claims, or null when its rows are not scoped to a node.
     */
    public String getNodeId() {
        return database.getNodeId();
    }

    /**
     * Explains a missing node ID on a MariaDB or PostgreSQL queue other nodes own rows of.
     *
     * @return The warning, or null when the node ID is set or no node owns a row.
     * @throws RuntimeException When the queue does not answer.
     */
    public String missingNodeId() {
        return QueueFactory.missingNodeId(database);
    }

    /**
     * Counts by owner the rows of other nodes sharing a MariaDB or PostgreSQL queue that have
     * waited since before {@code dueBeforeEpochSeconds} while their owner holds no live claim.
     *
     * @return The counts, empty for a queue other nodes do not share.
     * @throws RuntimeException When the queue does not answer.
     */
    public Map<String, Long> waitingRowsOfIdleOwners(long nowEpochSeconds, long dueBeforeEpochSeconds) {
        return database.waitingRowsOfIdleOwners(nowEpochSeconds, dueBeforeEpochSeconds);
    }

    /**
     * ID of the queue, the same on every node sharing it, or null when it cannot be read.
     */
    public String getQueueId() {
        return database.getQueueId();
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    /**
     * Makes an item ready for immediate delivery and bumps its retry count.
     *
     * <p>A READY item is claimed first, so it cannot be rescheduled under a worker that is
     * delivering it; an item a worker holds is left alone. A dead item is revived: workers never
     * touch dead items, so no claim is needed.
     *
     * @param uid Queue item UID.
     * @return True when the item was rescheduled; false when it is missing or being delivered.
     */
    @SuppressWarnings("unchecked")
    public boolean retryNow(String uid) {
        QueueItem<T> item = claimByUID(uid, ItemClaim.ADMIN_RETRY);
        if (item == null) {
            item = database.getByUID(uid);
            if (item == null || item.getState() != QueueItemState.DEAD) {
                return false;
            }
        }
        if (item.getPayload() instanceof RelaySession relaySession) {
            relaySession.bumpRetryCount();
            item.setPayload((T) relaySession).setRetryCount(relaySession.getRetryCount());
        } else {
            item.setRetryCount(item.getRetryCount() + 1);
        }
        item.setLastError(null);
        return database.reschedule(item, Instant.now().getEpochSecond(), null);
    }

    @Override
    public synchronized void close() {
        try {
            database.close();
        } catch (Exception e) {
            log.error("Error closing queue database: {}", e.getMessage());
        } finally {
            instance = null;
        }
    }
}
