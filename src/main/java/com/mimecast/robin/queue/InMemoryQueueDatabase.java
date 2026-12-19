package com.mimecast.robin.queue;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * In-memory scheduled work queue used in tests.
 *
 * @param <T> payload type
 */
public class InMemoryQueueDatabase<T extends Serializable> implements QueueDatabase<T> {
    private static final Logger log = LogManager.getLogger(InMemoryQueueDatabase.class);

    private final Map<String, QueueItem<T>> items = new LinkedHashMap<>();
    private final NavigableMap<IndexKey, String> createdIndex = new TreeMap<>();
    private final NavigableMap<IndexKey, String> readyIndex = new TreeMap<>();
    private final NavigableMap<IndexKey, String> claimedIndex = new TreeMap<>();
    // The queue lives as long as this instance, and so does its ID.
    private final String queueId = UUID.randomUUID().toString();

    @Override
    public synchronized void initialize() {
        // No-op.
    }

    @Override
    public synchronized QueueItem<T> enqueue(QueueItem<T> item) {
        upsert(item.readyAt(item.getNextAttemptAtEpochSeconds()).syncFromPayload());
        return item;
    }

    @Override
    public synchronized Set<String> applyMutations(QueueMutationBatch<T> batch) {
        if (batch == null || batch.isEmpty()) {
            return Set.of();
        }

        Set<String> stale = new LinkedHashSet<>();
        for (QueueMutation<T> mutation : batch.mutations()) {
            if (mutation == null || mutation.item() == null) {
                continue;
            }

            QueueItem<T> item = mutation.item();
            QueueItem<T> stored = items.get(item.getUid());
            if (mutation.isStale(stored)) {
                stale.add(item.getUid());
                continue;
            }
            switch (mutation.type()) {
                case ACK -> deleteInternal(item.getUid());
                case RESCHEDULE -> {
                    QueueItem<T> existing = items.get(item.getUid());
                    if (existing != null) {
                        removeIndexes(existing);
                        existing.setPayload(item.getPayload())
                                .setRetryCount(item.getRetryCount())
                                .setProtocol(item.getProtocol())
                                .setSessionUid(item.getSessionUid())
                                .setLastError(mutation.lastError())
                                .readyAt(mutation.nextAttemptAtEpochSeconds());
                        upsert(existing);
                    }
                }
                case POSTPONE -> {
                    QueueItem<T> existing = items.get(item.getUid());
                    if (existing != null) {
                        removeIndexes(existing);
                        existing.setLastError(mutation.lastError()).readyAt(mutation.nextAttemptAtEpochSeconds());
                        upsert(existing);
                    }
                }
                case DEAD -> {
                    QueueItem<T> existing = items.get(item.getUid());
                    if (existing != null) {
                        removeIndexes(existing);
                        existing.setPayload(item.getPayload())
                                .setRetryCount(item.getRetryCount())
                                .setProtocol(item.getProtocol())
                                .setSessionUid(item.getSessionUid())
                                .dead(mutation.lastError());
                        upsert(existing);
                    }
                }
            }
        }

        // All new items or none: they may be the parts of one message, which is refused when one fails.
        List<QueueItem<T>> queued = new ArrayList<>();
        try {
            for (T newItem : batch.itemsToEnqueue(stale)) {
                queued.add(enqueue(QueueItem.ready(newItem)));
            }
        } catch (RuntimeException e) {
            queued.forEach(item -> deleteInternal(item.getUid()));
            throw e;
        }
        return stale;
    }

    @Override
    public synchronized List<QueueItem<T>> claimReady(int limit, long nowEpochSeconds, String consumerId,
                                                      long claimUntilEpochSeconds) {
        List<QueueItem<T>> claimed = new ArrayList<>();
        if (limit <= 0) {
            return claimed;
        }

        // Due keys are read one at a time, so a claim reads as many as it takes, not every due one.
        Iterator<String> due = readyIndex.headMap(indexKey(nowEpochSeconds, Long.MAX_VALUE, "￿"), true).values().iterator();
        List<QueueItem<T>> setAside = new ArrayList<>();
        while (claimed.size() < limit && due.hasNext()) {
            String uid = due.next();
            due.remove();
            QueueItem<T> item = items.get(uid);
            if (item == null || item.getState() != QueueItemState.READY) {
                continue;
            }
            QueueItem<T> copy;
            try {
                copy = copyItem(item);
            } catch (QueuePayloadException e) {
                // Set aside, as the other backends do, so it does not fail the claims of the items due with it.
                log.error("Queue item {} is set aside for {}s, as its payload cannot be read: {}",
                        uid, UNREADABLE_RETRY_SECONDS, e.getMessage());
                item.setNextAttemptAtEpochSeconds(nowEpochSeconds + UNREADABLE_RETRY_SECONDS);
                item.setUpdatedAtEpochSeconds(nowEpochSeconds);
                item.setLastError("Queue payload cannot be read: " + e.getMessage());
                setAside.add(item);
                continue;
            }
            item.claim(consumerId, claimUntilEpochSeconds);
            copy.claim(consumerId, claimUntilEpochSeconds).setUpdatedAtEpochSeconds(item.getUpdatedAtEpochSeconds());
            claimedIndex.put(indexKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), uid), uid);
            claimed.add(copy.holdClaim());
        }
        setAside.forEach(this::upsert);
        return claimed;
    }

    @Override
    public synchronized QueueItem<T> claimByUID(String uid, String consumerId, long claimUntilEpochSeconds) {
        QueueItem<T> item = uid == null ? null : items.get(uid);
        if (item == null || item.getState() != QueueItemState.READY) {
            return null;
        }
        removeIndexes(item);
        item.claim(consumerId, claimUntilEpochSeconds);
        upsert(item);
        return copyItem(item).holdClaim();
    }

    @Override
    public synchronized boolean acknowledge(String uid) {
        QueueMutationBatch<T> batch = new QueueMutationBatch<>(
                List.of(QueueMutation.acknowledge(QueueItem.restore(uid, 0L, null))),
                List.of()
        );
        boolean existed = items.containsKey(uid);
        applyMutations(batch);
        return existed;
    }

    @Override
    public synchronized boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        boolean existed = items.containsKey(item.getUid());
        Set<String> stale = applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.reschedule(item, nextAttemptAtEpochSeconds, lastError)), List.of()));
        return existed && stale.isEmpty();
    }

    @Override
    public synchronized int releaseExpiredClaims(long nowEpochSeconds) {
        int released = 0;
        List<IndexKey> keys = new ArrayList<>(claimedIndex.headMap(indexKey(nowEpochSeconds, Long.MAX_VALUE, "￿"), true).keySet());
        for (IndexKey key : keys) {
            String uid = claimedIndex.remove(key);
            QueueItem<T> item = items.get(uid);
            if (item == null || item.getState() != QueueItemState.CLAIMED) {
                continue;
            }
            item.readyAt(nowEpochSeconds);
            readyIndex.put(indexKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), uid), uid);
            released++;
        }
        return released;
    }

    @Override
    public synchronized boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        QueueItem<T> stored = items.get(item.getUid());
        if (!item.hasHeldClaim() || stored == null || !item.isHeldClaimCurrent(stored)) {
            return false;
        }
        removeIndexes(stored);
        stored.setClaimedUntilEpochSeconds(claimUntilEpochSeconds);
        upsert(stored);
        item.renewHeldClaim(claimUntilEpochSeconds);
        return true;
    }

    @Override
    public synchronized boolean markDead(String uid, String lastError) {
        QueueItem<T> item = items.get(uid);
        if (item == null) {
            return false;
        }
        applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.dead(item, lastError)), List.of()));
        return true;
    }

    @Override
    public synchronized long size() {
        return items.values().stream().filter(QueueItem::isActive).count();
    }

    @Override
    public synchronized QueueStats stats() {
        long ready = readyIndex.size();
        long claimed = claimedIndex.size();
        long dead = items.size() - ready - claimed;
        long oldestReady = readyIndex.isEmpty() ? 0L : readyIndex.firstKey().primaryEpochSeconds;
        long oldestClaimed = claimedIndex.isEmpty() ? 0L : claimedIndex.firstKey().primaryEpochSeconds;
        return new QueueStats(ready, claimed, dead, ready + claimed, oldestReady, oldestClaimed);
    }

    @Override
    public synchronized QueuePage<T> list(int offset, int limit, QueueListFilter filter) {
        List<QueueItem<T>> all = new ArrayList<>();
        for (IndexKey key : createdIndex.keySet()) {
            QueueItem<T> item = items.get(createdIndex.get(key));
            if (item != null && (filter == null || filter.matches(item))) {
                all.add(item);
            }
        }

        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(0, limit);
        int end = Math.min(all.size(), safeOffset + safeLimit);
        List<QueueItem<T>> slice = safeOffset >= all.size() ? List.of() : new ArrayList<>(all.subList(safeOffset, end));
        return new QueuePage<>(all.size(), slice.stream().map(this::listedCopy).toList());
    }

    @Override
    public synchronized QueueItem<T> getByUID(String uid) {
        QueueItem<T> item = items.get(uid);
        return item == null ? null : copyItem(item);
    }

    @Override
    public synchronized Set<String> existingUIDs(Collection<String> uids) {
        Set<String> existing = new HashSet<>();
        for (String uid : uids) {
            if (items.containsKey(uid)) {
                existing.add(uid);
            }
        }
        return existing;
    }

    @Override
    public synchronized boolean deleteByUID(String uid) {
        return deleteInternal(uid);
    }

    @Override
    public synchronized boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
        return QueueDatabase.super.deleteUnlessClaimed(uid, nowEpochSeconds);
    }

    @Override
    public synchronized int deleteByUIDs(List<String> uids) {
        if (uids == null || uids.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (String uid : new LinkedHashSet<>(uids)) {
            if (deleteInternal(uid)) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public synchronized List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit) {
        List<QueueItem<T>> purged = new ArrayList<>();
        // An item dies after it is created, so only those created before the time can have died before it.
        for (String uid : new ArrayList<>(createdIndex.headMap(indexKey(deadBeforeEpochSeconds, 0, ""), false).values())) {
            if (purged.size() >= limit) {
                break;
            }
            QueueItem<T> item = items.get(uid);
            if (item != null && item.getState() == QueueItemState.DEAD
                    && item.getUpdatedAtEpochSeconds() < deadBeforeEpochSeconds && deleteInternal(uid)) {
                purged.add(item);
            }
        }
        return purged;
    }

    @Override
    public synchronized void clear() {
        items.clear();
        createdIndex.clear();
        readyIndex.clear();
        claimedIndex.clear();
    }

    @Override
    public String getBackendName() {
        return "InMemory";
    }

    @Override
    public String getQueueId() {
        return queueId;
    }

    @Override
    public synchronized void close() {
        clear();
    }

    private void upsert(QueueItem<T> item) {
        items.put(item.getUid(), item);
        createdIndex.put(indexKey(item.getCreatedAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        if (item.getState() == QueueItemState.READY) {
            readyIndex.put(indexKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        } else if (item.getState() == QueueItemState.CLAIMED) {
            claimedIndex.put(indexKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        }
    }

    private boolean deleteInternal(String uid) {
        QueueItem<T> item = items.remove(uid);
        if (item == null) {
            return false;
        }
        removeIndexes(item);
        return true;
    }

    private void removeIndexes(QueueItem<T> item) {
        createdIndex.remove(indexKey(item.getCreatedAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
        readyIndex.remove(indexKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
        claimedIndex.remove(indexKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
    }

    private QueueItem<T> copyItem(QueueItem<T> item) {
        if (item == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        T payloadCopy = (T) QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(item.getPayload()));
        return copyFields(item, QueueItem.restore(item.getUid(), item.getCreatedAtEpochSeconds(), payloadCopy));
    }

    /**
     * Copies an item to list, without its payload when that cannot be read, as the other backends list it.
     */
    private QueueItem<T> listedCopy(QueueItem<T> item) {
        try {
            return copyItem(item);
        } catch (QueuePayloadException e) {
            log.warn("Queue item {} listed without its payload, which cannot be read: {}", item.getUid(), e.getMessage());
            return copyFields(item, QueueItem.unreadable(item.getUid(), item.getCreatedAtEpochSeconds()));
        }
    }

    private QueueItem<T> copyFields(QueueItem<T> item, QueueItem<T> copy) {
        copy.setState(item.getState());
        copy.setUpdatedAtEpochSeconds(item.getUpdatedAtEpochSeconds());
        copy.setNextAttemptAtEpochSeconds(item.getNextAttemptAtEpochSeconds());
        copy.setClaimedUntilEpochSeconds(item.getClaimedUntilEpochSeconds());
        copy.setClaimOwner(item.getClaimOwner());
        copy.setRetryCount(item.getRetryCount());
        copy.setProtocol(item.getProtocol());
        copy.setSessionUid(item.getSessionUid());
        copy.setLastError(item.getLastError());
        return copy;
    }

    private static IndexKey indexKey(long primaryEpochSeconds, long secondaryEpochSeconds, String uid) {
        return new IndexKey(primaryEpochSeconds, secondaryEpochSeconds, uid);
    }

    private static final class IndexKey implements Comparable<IndexKey> {
        private final long primaryEpochSeconds;
        private final long secondaryEpochSeconds;
        private final String uid;

        private IndexKey(long primaryEpochSeconds, long secondaryEpochSeconds, String uid) {
            this.primaryEpochSeconds = primaryEpochSeconds;
            this.secondaryEpochSeconds = secondaryEpochSeconds;
            this.uid = uid;
        }

        @Override
        public int compareTo(IndexKey other) {
            int primaryCompare = Long.compare(primaryEpochSeconds, other.primaryEpochSeconds);
            if (primaryCompare != 0) {
                return primaryCompare;
            }

            int secondaryCompare = Long.compare(secondaryEpochSeconds, other.secondaryEpochSeconds);
            if (secondaryCompare != 0) {
                return secondaryCompare;
            }

            return uid.compareTo(other.uid);
        }
    }
}
