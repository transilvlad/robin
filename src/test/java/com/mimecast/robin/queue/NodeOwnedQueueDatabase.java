package com.mimecast.robin.queue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * In-memory queue whose rows record owners as a shared MariaDB or PostgreSQL table does.
 *
 * <p>Rows it enqueues are owned by its node; tests set the owners other nodes would have recorded.
 */
public class NodeOwnedQueueDatabase extends InMemoryQueueDatabase<RelaySession> {
    private final String nodeId;
    private final Map<String, String> owners = new HashMap<>();
    // Rows another node takes just before this node next claims or adopts them.
    private final Map<String, String> takenFirst = new HashMap<>();
    // Row another node removes once this node has listed a page.
    private String removedAfterListing;
    // Rows listed as a shared table lists a row whose payload cannot be read.
    private final Set<String> unreadable = new HashSet<>();

    public NodeOwnedQueueDatabase(String nodeId) {
        this.nodeId = nodeId;
    }

    /**
     * Records the row's owner, or with a null owner that no node owns it.
     */
    public synchronized NodeOwnedQueueDatabase setOwner(String uid, String owner) {
        owners.put(uid, owner);
        return this;
    }

    public synchronized String getOwner(String uid) {
        return owners.get(uid);
    }

    /**
     * Lets another node take the row just before this node next claims or adopts it.
     */
    public synchronized NodeOwnedQueueDatabase takenFirstBy(String uid, String node) {
        takenFirst.put(uid, node);
        return this;
    }

    /**
     * Lets another node remove the row, as by delivering it, once this node has listed a page.
     */
    public synchronized NodeOwnedQueueDatabase removedAfterListing(String uid) {
        removedAfterListing = uid;
        return this;
    }

    /**
     * Lists the row as one whose payload cannot be read.
     */
    public synchronized NodeOwnedQueueDatabase unreadable(String uid) {
        unreadable.add(uid);
        return this;
    }

    @Override
    public String getNodeId() {
        return nodeId;
    }

    @Override
    public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
        QueueItem<RelaySession> stored = super.enqueue(item);
        owners.put(stored.getUid(), nodeId);
        return stored;
    }

    @Override
    public synchronized QueueItem<RelaySession> getByUID(String uid) {
        return withOwner(super.getByUID(uid));
    }

    @Override
    public synchronized QueueItem<RelaySession> claimByUID(String uid, String consumerId, long claimUntil) {
        takeFirst(uid);
        return withOwner(super.claimByUID(uid, consumerId, claimUntil));
    }

    @Override
    public synchronized QueuePage<RelaySession> list(int offset, int limit, QueueListFilter filter) {
        String owner = filter.getOwnerNode();
        boolean unowned = filter.isUnowned();
        filter.setOwnerNode(null).setUnowned(false);
        List<QueueItem<RelaySession>> stored = super.list(0, Integer.MAX_VALUE, filter).items();
        filter.setOwnerNode(owner).setUnowned(unowned);
        List<QueueItem<RelaySession>> rows = stored.stream().map(this::withOwner).filter(filter::matches)
                .map(this::readable).toList();
        int from = Math.min(offset, rows.size());
        QueuePage<RelaySession> page = new QueuePage<>(rows.size(), List.copyOf(rows.subList(from, Math.min(from + limit, rows.size()))));
        if (removedAfterListing != null) {
            super.deleteByUID(removedAfterListing);
            removedAfterListing = null;
        }
        return page;
    }

    @Override
    public synchronized boolean adopt(String uid, String fromNode, long nowEpochSeconds) {
        takeFirst(uid);
        QueueItem<RelaySession> item = super.getByUID(uid);
        if (item == null || !Objects.equals(fromNode, owners.get(uid))
                || item.getState() == QueueItemState.CLAIMED && item.getClaimedUntilEpochSeconds() > nowEpochSeconds) {
            return false;
        }
        if (item.getState() == QueueItemState.CLAIMED) {
            // The expired claim is released, as the shared tables release it, so this node can claim the row.
            super.deleteByUID(uid);
            super.enqueue(item.readyAt(nowEpochSeconds));
        }
        owners.put(uid, nodeId);
        return true;
    }

    private void takeFirst(String uid) {
        String node = takenFirst.remove(uid);
        if (node != null) {
            owners.put(uid, node);
        }
    }

    private QueueItem<RelaySession> readable(QueueItem<RelaySession> item) {
        if (!unreadable.contains(item.getUid())) {
            return item;
        }
        QueueItem<RelaySession> listed = QueueItem.unreadable(item.getUid(), item.getCreatedAtEpochSeconds());
        return listed.setState(item.getState()).setClaimedUntilEpochSeconds(item.getClaimedUntilEpochSeconds())
                .setOwnerNode(item.getOwnerNode());
    }

    private QueueItem<RelaySession> withOwner(QueueItem<RelaySession> item) {
        return item == null ? null : item.setOwnerNode(owners.get(item.getUid()));
    }
}
