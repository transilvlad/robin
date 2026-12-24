package com.mimecast.robin.queue;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.mapdb.Atomic;
import org.mapdb.BTreeMap;
import org.mapdb.DB;
import org.mapdb.DataInput2;
import org.mapdb.DBMaker;
import org.mapdb.Serializer;
import org.mapdb.serializer.SerializerJava;

import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * MapDB-backed scheduled work queue.
 *
 * @param <T> payload type
 */
public class MapDBQueueDatabase<T extends Serializable> implements QueueDatabase<T> {

    private static final Logger log = LogManager.getLogger(MapDBQueueDatabase.class);

    private final File file;
    private final int concurrencyScale;
    private DB db;
    private BTreeMap<String, QueueItem<T>> items;
    private BTreeMap<String, String> createdIndex;
    private BTreeMap<String, String> readyIndex;
    private BTreeMap<String, String> claimedIndex;
    private Atomic.Long deadCount;
    private Atomic.String queueId;
    private final boolean validateOnStartup;
    private final int maxValidationEntries;
    private final Set<String> quarantinedUids = new HashSet<>();

    public MapDBQueueDatabase(File file, int concurrencyScale) {
        this(file, concurrencyScale, true, 100);
    }

    public MapDBQueueDatabase(File file, int concurrencyScale, boolean validateOnStartup, int maxValidationEntries) {
        this.file = file;
        this.concurrencyScale = concurrencyScale;
        this.validateOnStartup = validateOnStartup;
        this.maxValidationEntries = Math.max(0, maxValidationEntries);
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void initialize() {
        boolean isTempFile = file.getAbsolutePath().contains("temp")
                || file.getAbsolutePath().contains("junit")
                || file.getName().startsWith("test-");

        DBMaker.Maker dbMaker = DBMaker
                .fileDB(file)
                .concurrencyScale(concurrencyScale)
                .closeOnJvmShutdown();

        try {
            if (isTempFile) {
                this.db = dbMaker.fileLockDisable().fileChannelEnable().make();
            } else {
                this.db = dbMaker.fileMmapEnableIfSupported().transactionEnable().make();
            }

            SerializerJava serializer = new FilteredSerializer();
            this.items = (BTreeMap<String, QueueItem<T>>) db.treeMap("queue_items", Serializer.STRING, serializer).createOrOpen();
            this.createdIndex = db.treeMap("queue_created_index", Serializer.STRING, Serializer.STRING).createOrOpen();
            this.readyIndex = db.treeMap("queue_ready_index", Serializer.STRING, Serializer.STRING).createOrOpen();
            this.claimedIndex = db.treeMap("queue_claimed_index", Serializer.STRING, Serializer.STRING).createOrOpen();
            this.deadCount = db.atomicLong("queue_dead_count").createOrOpen();
            // Kept in the file, so the queue keeps its ID across restarts.
            this.queueId = db.atomicString("queue_id", UUID.randomUUID().toString()).createOrOpen();
            commit();

            if (validateOnStartup) {
                validateIntegrity();
            }
        } catch (Exception | AssertionError e) {
            // MapDB passes on the serializer's exceptions, checked ones included, undeclared.
            closeAfterFailedValidation();
            String message = "MapDB queue file failed integrity check for " + file.getAbsolutePath()
                    + "; switch backend or rebuild queue file";
            log.error(message, e);
            throw new IllegalStateException(message, e);
        }
    }

    @Override
    public synchronized QueueItem<T> enqueue(QueueItem<T> item) {
        removeIndexes(item);
        item.readyAt(item.getNextAttemptAtEpochSeconds()).syncFromPayload();
        putItem(item);
        commit();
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
            if (quarantinedUids.contains(item.getUid())) {
                log.warn("Skipping quarantined MapDB queue mutation: uid={}, type={}", item.getUid(), mutation.type());
                stale.add(item.getUid());
                continue;
            }

            try {
                QueueItem<T> stored = readItem(item.getUid());
                if (mutation.isStale(stored)) {
                    stale.add(item.getUid());
                    continue;
                }
                switch (mutation.type()) {
                    case ACK -> deleteInternal(item.getUid());
                    case RESCHEDULE -> {
                        QueueItem<T> existing = readItem(item.getUid());
                        if (existing != null) {
                            removeIndexes(existing);
                            existing.setPayload(item.getPayload())
                                    .setRetryCount(item.getRetryCount())
                                    .setProtocol(item.getProtocol())
                                    .setSessionUid(item.getSessionUid())
                                    .setLastError(mutation.lastError())
                                    .readyAt(mutation.nextAttemptAtEpochSeconds());
                            putItem(existing);
                        }
                    }
                    case POSTPONE -> {
                        QueueItem<T> existing = readItem(item.getUid());
                        if (existing != null) {
                            removeIndexes(existing);
                            existing.setLastError(mutation.lastError()).readyAt(mutation.nextAttemptAtEpochSeconds());
                            putItem(existing);
                        }
                    }
                    case DEAD -> {
                        QueueItem<T> existing = readItem(item.getUid());
                        if (existing != null) {
                            removeIndexes(existing);
                            if (existing.getState() != QueueItemState.DEAD) {
                                deadCount.set(deadCount.get() + 1L);
                            }
                            existing.setPayload(item.getPayload())
                                    .setRetryCount(item.getRetryCount())
                                    .setProtocol(item.getProtocol())
                                    .setSessionUid(item.getSessionUid())
                                    .dead(mutation.lastError());
                            putItem(existing);
                        }
                    }
                }
            } catch (Exception | AssertionError e) {
                // Writing an item reads those stored beside it too; see readItem.
                quarantineMutation(item.getUid(), String.valueOf(mutation.type()), e);
                stale.add(item.getUid());
            }
        }

        // All new items or none: they may be the parts of one message, which is refused when one fails.
        List<QueueItem<T>> queued = new ArrayList<>();
        try {
            for (T newItem : batch.itemsToEnqueue(stale)) {
                QueueItem<T> queueItem = QueueItem.ready(newItem);
                queued.add(queueItem);
                removeIndexes(queueItem);
                putItem(queueItem);
            }
        } catch (Exception | AssertionError e) {
            // Writing an item reads those stored beside it too; see readItem.
            for (QueueItem<T> queueItem : queued) {
                try {
                    deleteInternal(queueItem.getUid());
                } catch (Exception | AssertionError undo) {
                    log.error("MapDB queue item of a failed batch not removed: uid={}, file={}, error={}",
                            queueItem.getUid(), file.getAbsolutePath(), undo.getMessage());
                }
            }
            throw e;
        }

        commit();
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
        String toKey = sortKey(nowEpochSeconds, Long.MAX_VALUE, "~");
        boolean changed = false;
        Iterator<String> readyKeys = readyIndex.headMap(toKey, true).keySet().iterator();
        while (claimed.size() < limit && readyKeys.hasNext()) {
            String readyKey = readyKeys.next();
            String uid = null;
            try {
                // An item that cannot be read keeps its index entry, for a node that can read it.
                uid = readyIndex.get(readyKey);
                if (uid != null && quarantinedUids.contains(uid)) {
                    // Met at every claim while it is due; its quarantine was logged.
                    log.debug("Skipping quarantined MapDB queue item during claim: uid={}", uid);
                    continue;
                }
                QueueItem<T> item = readItem(uid);
                if (item == null || item.getState() != QueueItemState.READY) {
                    readyIndex.remove(readyKey);
                    changed = true;
                    continue;
                }
                item.claim(consumerId, claimUntilEpochSeconds);
                items.put(uid, item);
                readyIndex.remove(readyKey);
                changed = true;
                claimedIndex.put(sortKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), uid), uid);
                claimed.add(copyItem(item).holdClaim());
            } catch (Exception | AssertionError e) {
                // Writing an item reads those stored beside it too; see readItem.
                quarantineMutation(uid, "CLAIM", e);
            }
        }
        if (changed) {
            commit();
        }
        return claimed;
    }

    @Override
    public synchronized QueueItem<T> claimByUID(String uid, String consumerId, long claimUntilEpochSeconds) {
        if (uid == null || quarantinedUids.contains(uid)) {
            return null;
        }
        QueueItem<T> item = readItem(uid);
        if (item == null || item.getState() != QueueItemState.READY) {
            return null;
        }
        removeIndexes(item);
        item.claim(consumerId, claimUntilEpochSeconds);
        putItem(item);
        commit();
        return copyItem(item).holdClaim();
    }

    @Override
    public synchronized boolean acknowledge(String uid) {
        boolean removed = deleteInternal(uid);
        if (removed) {
            commit();
        }
        return removed;
    }

    @Override
    public synchronized boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        boolean exists = items.containsKey(item.getUid());
        Set<String> stale = applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.reschedule(item, nextAttemptAtEpochSeconds, lastError)), List.of()));
        return exists && stale.isEmpty();
    }

    @Override
    public synchronized int releaseExpiredClaims(long nowEpochSeconds) {
        int released = 0;
        String toKey = sortKey(nowEpochSeconds, Long.MAX_VALUE, "~");
        List<String> claimKeys = new ArrayList<>(claimedIndex.headMap(toKey, true).keySet());
        for (String claimKey : claimKeys) {
            String uid = claimedIndex.get(claimKey);
            if (uid != null && quarantinedUids.contains(uid)) {
                continue;
            }
            try {
                // An item that cannot be read keeps its index entry, for a node that can read it.
                QueueItem<T> item = readItem(uid);
                if (item == null || item.getState() != QueueItemState.CLAIMED) {
                    claimedIndex.remove(claimKey);
                    continue;
                }
                item.readyAt(nowEpochSeconds);
                items.put(uid, item);
                claimedIndex.remove(claimKey);
                readyIndex.put(sortKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), uid), uid);
                released++;
            } catch (Exception | AssertionError e) {
                // Writing an item reads those stored beside it too; see readItem.
                quarantineMutation(uid, "RELEASE", e);
            }
        }
        if (released > 0) {
            commit();
        }
        return released;
    }

    @Override
    public synchronized boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        if (quarantinedUids.contains(item.getUid())) {
            return false;
        }
        try {
            QueueItem<T> stored = readItem(item.getUid());
            if (!item.hasHeldClaim() || stored == null || !item.isHeldClaimCurrent(stored)) {
                return false;
            }
            removeIndexes(stored);
            stored.setClaimedUntilEpochSeconds(claimUntilEpochSeconds);
            putItem(stored);
            commit();
            item.renewHeldClaim(claimUntilEpochSeconds);
            return true;
        } catch (Exception | AssertionError e) {
            // Writing an item reads those stored beside it too; see readItem. The claim is lost, not the
            // queue: a failure here would stop the claims of the other deliveries being extended.
            quarantineMutation(item.getUid(), "EXTEND", e);
            return false;
        }
    }

    @Override
    public synchronized boolean markDead(String uid, String lastError) {
        QueueItem<T> item = readItem(uid);
        if (item == null) {
            return false;
        }
        applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.dead(item, lastError)), List.of()));
        return true;
    }

    @Override
    public synchronized long size() {
        return readyIndex.sizeLong() + claimedIndex.sizeLong();
    }

    @Override
    public synchronized QueueStats stats() {
        long ready = readyIndex.sizeLong();
        long claimed = claimedIndex.sizeLong();
        long dead = deadCount.get();
        long oldestReady = readyIndex.isEmpty() ? 0L : parseEpoch(readyIndex.firstKey());
        long oldestClaimed = claimedIndex.isEmpty() ? 0L : parseEpoch(claimedIndex.firstKey());
        return new QueueStats(ready, claimed, dead, ready + claimed, oldestReady, oldestClaimed);
    }

    /**
     * {@inheritDoc}
     * <p>A filter on state and position alone is matched by the indexes, and only the page's items
     * are read; any other reads every item.
     */
    @Override
    public synchronized QueuePage<T> list(int offset, int limit, QueueListFilter filter) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(0, limit);
        boolean byIndexes = filter == null || filter.matchesByStateAndOrder();
        Set<String> ready = byIndexes ? new HashSet<>(readyIndex.values()) : Set.of();
        Set<String> claimed = byIndexes ? new HashSet<>(claimedIndex.values()) : Set.of();
        int total = 0;
        List<QueueItem<T>> page = new ArrayList<>();
        for (Map.Entry<String, String> created : createdIndex.entrySet()) {
            String uid = created.getValue();
            long createdAt = parseEpoch(created.getKey());
            QueueItem<T> item;
            if (byIndexes) {
                QueueItemState state = ready.contains(uid) ? QueueItemState.READY
                        : claimed.contains(uid) ? QueueItemState.CLAIMED : QueueItemState.DEAD;
                if (filter != null && !filter.matches(QueueItem.<T>unreadable(uid, createdAt).setState(state))) {
                    continue;
                }
                item = total >= safeOffset && page.size() < safeLimit ? getListed(uid, createdAt) : null;
                if (item != null && item.isUnreadable()) {
                    item.setState(state);
                }
            } else {
                item = getListed(uid, createdAt);
                if (item == null || filter != null && !filter.matches(item)) {
                    continue;
                }
            }
            if (total >= safeOffset && page.size() < safeLimit && item != null) {
                page.add(item.isUnreadable() ? item : copyItem(item));
            }
            total++;
        }
        return new QueuePage<>(total, page);
    }

    /**
     * Gets a listed item, one that cannot be read included, so such an item does not fail every
     * listing it falls in: it is listed by its UID and creation time. The items stored beside it
     * in the file cannot be read either.
     */
    private QueueItem<T> getListed(String uid, long createdAtEpochSeconds) {
        try {
            return readItem(uid);
        } catch (QueuePayloadException e) {
            log.warn("Queue item {} listed without its payload, which cannot be read: {}", uid, e.getMessage());
            return QueueItem.unreadable(uid, createdAtEpochSeconds);
        }
    }

    /**
     * Reads a stored item. MapDB stores items together in the file, so an item that cannot be read,
     * as its stored bytes are corrupt or its class changed, makes those stored beside it unreadable
     * too, and writing any of them fails the same way.
     *
     * @return The item, or null when there is none.
     * @throws QueuePayloadException If it cannot be read.
     */
    private QueueItem<T> readItem(String uid) {
        try {
            return items.get(uid);
        } catch (Exception | AssertionError e) {
            // MapDB passes on the serializer's exceptions, checked ones included, undeclared.
            throw new QueuePayloadException("Queue item " + uid + " cannot be read: " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized QueueItem<T> getByUID(String uid) {
        QueueItem<T> item = readItem(uid);
        return item == null ? null : copyItem(item);
    }

    /**
     * {@inheritDoc}
     * <p>Without copying the items, and with those quarantined, as their files may still be needed.
     */
    @Override
    public synchronized Set<String> existingUIDs(Collection<String> uids) {
        Set<String> existing = new HashSet<>();
        for (String uid : uids) {
            if (quarantinedUids.contains(uid) || items.containsKey(uid)) {
                existing.add(uid);
            }
        }
        return existing;
    }

    @Override
    public synchronized boolean deleteByUID(String uid) {
        boolean removed = deleteInternal(uid);
        if (removed) {
            commit();
        }
        return removed;
    }

    @Override
    public synchronized List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit) {
        Set<String> live = new HashSet<>(readyIndex.values());
        live.addAll(claimedIndex.values());
        List<QueueItem<T>> purged = new ArrayList<>();
        // An item dies after it is created, so only those created before the time can have died
        // before it; and only those in neither index of live items are read.
        for (String uid : new ArrayList<>(createdIndex.headMap(sortKey(deadBeforeEpochSeconds, 0, ""), false).values())) {
            if (purged.size() >= limit) {
                break;
            }
            if (live.contains(uid)) {
                continue;
            }
            QueueItem<T> item;
            try {
                item = readItem(uid);
            } catch (QueuePayloadException e) {
                // Left for an administrator, as its state cannot be read.
                continue;
            }
            if (item != null && item.getState() == QueueItemState.DEAD
                    && item.getUpdatedAtEpochSeconds() < deadBeforeEpochSeconds && deleteInternal(uid)) {
                purged.add(item);
            }
        }
        if (!purged.isEmpty()) {
            commit();
        }
        return purged;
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
        if (removed > 0) {
            commit();
        }
        return removed;
    }

    @Override
    public synchronized void clear() {
        items.clear();
        createdIndex.clear();
        readyIndex.clear();
        claimedIndex.clear();
        deadCount.set(0L);
        commit();
    }

    @Override
    public String getBackendName() {
        return "MapDB";
    }

    @Override
    public synchronized String getQueueId() {
        return queueId != null && db != null && !db.isClosed() ? queueId.get() : null;
    }

    @Override
    public synchronized void close() {
        if (db != null) {
            try {
                if (!db.isClosed()) {
                    db.commit();
                    db.close();
                }
            } catch (Exception e) {
                log.warn("Error closing MapDB database for file {}: {}", file.getAbsolutePath(), e.getMessage());
            } finally {
                db = null;
            }
        }
    }

    private QueueItem<T> copyItem(QueueItem<T> item) {
        if (item == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        T payloadCopy = (T) QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(item.getPayload()));
        QueueItem<T> copy = QueueItem.restore(item.getUid(), item.getCreatedAtEpochSeconds(), payloadCopy);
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

    private void putItem(QueueItem<T> item) {
        items.put(item.getUid(), item);
        createdIndex.put(sortKey(item.getCreatedAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        if (item.getState() == QueueItemState.READY) {
            readyIndex.put(sortKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        } else if (item.getState() == QueueItemState.CLAIMED) {
            claimedIndex.put(sortKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()), item.getUid());
        }
    }

    private boolean deleteInternal(String uid) {
        QueueItem<T> item = items.remove(uid);
        if (item == null) {
            return false;
        }
        if (item.getState() == QueueItemState.DEAD) {
            deadCount.set(Math.max(0L, deadCount.get() - 1L));
        }
        removeIndexes(item);
        return true;
    }

    private void removeIndexes(QueueItem<T> item) {
        createdIndex.remove(sortKey(item.getCreatedAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
        readyIndex.remove(sortKey(item.getNextAttemptAtEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
        claimedIndex.remove(sortKey(item.getClaimedUntilEpochSeconds(), item.getCreatedAtEpochSeconds(), item.getUid()));
    }

    private void commit() {
        if (db != null && !db.isClosed()) {
            db.commit();
        }
    }

    private void validateIntegrity() {
        items.sizeLong();
        createdIndex.sizeLong();
        readyIndex.sizeLong();
        claimedIndex.sizeLong();
        deadCount.get();
        validateIndex(createdIndex, "created");
        validateIndex(readyIndex, "ready");
        validateIndex(claimedIndex, "claimed");
    }

    private void validateIndex(BTreeMap<String, String> index, String name) {
        if (maxValidationEntries <= 0) {
            log.debug("Skipped {} MapDB queue index validation: file={}", name, file.getAbsolutePath());
            return;
        }
        int checked = 0;
        for (String key : index.keySet()) {
            if (checked >= maxValidationEntries) {
                break;
            }
            String uid = index.get(key);
            if (uid != null) {
                readItem(uid);
            }
            checked++;
        }
        log.debug("Validated {} MapDB queue index entries: index={}, file={}", checked, name, file.getAbsolutePath());
    }

    private void quarantineMutation(String uid, String operation, Throwable e) {
        if (uid != null) {
            quarantinedUids.add(uid);
        }
        log.error("Quarantining MapDB queue operation: uid={}, operation={}, file={}, error={}",
                uid, operation, file.getAbsolutePath(), e.getMessage(), e);
    }

    private void closeAfterFailedValidation() {
        try {
            if (db != null && !db.isClosed()) {
                db.close();
            }
        } catch (Exception closeError) {
            log.warn("Error closing failed MapDB database for file {}: {}", file.getAbsolutePath(), closeError.getMessage());
        } finally {
            db = null;
        }
    }

    private static String sortKey(long primaryEpochSeconds, long secondaryEpochSeconds, String uid) {
        return String.format("%020d|%020d|%s", primaryEpochSeconds, secondaryEpochSeconds, uid);
    }

    private static long parseEpoch(String key) {
        int end = key.indexOf('|');
        return end < 0 ? 0L : Long.parseLong(key.substring(0, end));
    }

    /**
     * Reads stored items, and the B-tree nodes that hold them, only as far as
     * {@link QueuePayloadCodec#PAYLOAD_FILTER} allows, as the other backends read their payloads;
     * an item it refuses then cannot be read, as one whose class changed cannot.
     */
    private static class FilteredSerializer extends SerializerJava {

        @Override
        public Object deserialize(DataInput2 in, int available) throws IOException {
            return read(in);
        }

        @Override
        public Object[] valueArrayDeserialize(DataInput2 in, int size) throws IOException {
            return (Object[]) read(in);
        }

        private Object read(DataInput2 in) throws IOException {
            ObjectInputStream input = new ObjectInputStream(new DataInput2.DataInputToStream(in)) {
                @Override
                protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
                    try {
                        return Class.forName(desc.getName(), false, classLoader);
                    } catch (ClassNotFoundException e) {
                        return super.resolveClass(desc);
                    }
                }
            };
            input.setObjectInputFilter(QueuePayloadCodec.PAYLOAD_FILTER);
            try {
                return input.readObject();
            } catch (ClassNotFoundException e) {
                throw new IOException(e);
            }
        }
    }
}
