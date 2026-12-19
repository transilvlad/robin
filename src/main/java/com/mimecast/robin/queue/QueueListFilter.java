package com.mimecast.robin.queue;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Queue listing filter.
 */
public class QueueListFilter {
    private Set<QueueItemState> states = EnumSet.of(QueueItemState.READY, QueueItemState.CLAIMED);
    // Creation time and UID of the item listings start after, for paging by key.
    private long afterCreatedEpochSeconds;
    private String afterUid;
    private String protocol;
    private Integer minRetryCount;
    private Integer maxRetryCount;
    private String ownerNode;
    private boolean unowned;
    private String search;

    public static QueueListFilter activeOnly() {
        return new QueueListFilter();
    }

    public Set<QueueItemState> getStates() {
        return states;
    }

    public QueueListFilter setStates(Set<QueueItemState> states) {
        this.states = states;
        return this;
    }

    public String getProtocol() {
        return protocol;
    }

    public QueueListFilter setProtocol(String protocol) {
        this.protocol = protocol;
        return this;
    }

    public Integer getMinRetryCount() {
        return minRetryCount;
    }

    public QueueListFilter setMinRetryCount(Integer minRetryCount) {
        this.minRetryCount = minRetryCount;
        return this;
    }

    public Integer getMaxRetryCount() {
        return maxRetryCount;
    }

    public QueueListFilter setMaxRetryCount(Integer maxRetryCount) {
        this.maxRetryCount = maxRetryCount;
        return this;
    }

    public long getAfterCreatedEpochSeconds() {
        return afterCreatedEpochSeconds;
    }

    public String getAfterUid() {
        return afterUid;
    }

    /**
     * Lists only the items after this one in creation order, ties broken by UID, so pages follow
     * on from the last item listed even while items leave the listing.
     */
    public QueueListFilter setAfter(QueueItem<?> item) {
        this.afterCreatedEpochSeconds = item.getCreatedAtEpochSeconds();
        this.afterUid = item.getUid();
        return this;
    }

    public String getOwnerNode() {
        return ownerNode;
    }

    /**
     * Lists only the items this node owns.
     */
    public QueueListFilter setOwnerNode(String ownerNode) {
        this.ownerNode = ownerNode;
        return this;
    }

    public boolean isUnowned() {
        return unowned;
    }

    /**
     * Lists only the items no node owns.
     */
    public QueueListFilter setUnowned(boolean unowned) {
        this.unowned = unowned;
        return this;
    }

    /**
     * Whether only an item's state, creation time and UID decide if it matches, so a queue can
     * match items by its indexes without reading them.
     */
    public boolean matchesByStateAndOrder() {
        return protocol == null && minRetryCount == null && maxRetryCount == null && ownerNode == null
                && !unowned && search == null;
    }

    public String getSearch() {
        return search;
    }

    /**
     * Lists only the items whose queue UID or session UID contains this text, ignoring case.
     */
    public QueueListFilter setSearch(String search) {
        this.search = search == null || search.isBlank() ? null : search.trim().toLowerCase(Locale.ROOT);
        return this;
    }

    public boolean matches(QueueItem<?> item) {
        if (item == null) {
            return false;
        }
        if (states != null && !states.contains(item.getState())) {
            return false;
        }
        if (protocol != null && !protocol.equalsIgnoreCase(item.getProtocol())) {
            return false;
        }
        if (minRetryCount != null && item.getRetryCount() < minRetryCount) {
            return false;
        }
        if (maxRetryCount != null && item.getRetryCount() > maxRetryCount) {
            return false;
        }
        if (afterUid != null && (item.getCreatedAtEpochSeconds() < afterCreatedEpochSeconds
                || item.getCreatedAtEpochSeconds() == afterCreatedEpochSeconds && item.getUid().compareTo(afterUid) <= 0)) {
            return false;
        }
        if (ownerNode != null && !ownerNode.equals(item.getOwnerNode())) {
            return false;
        }
        if (unowned && item.getOwnerNode() != null) {
            return false;
        }
        if (search != null && !contains(item.getUid(), search) && !contains(item.getSessionUid(), search)) {
            return false;
        }
        return true;
    }

    private static boolean contains(String value, String search) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(search);
    }
}
