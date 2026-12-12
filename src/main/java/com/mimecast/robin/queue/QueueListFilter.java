package com.mimecast.robin.queue;

import java.util.EnumSet;
import java.util.Set;

/**
 * Queue listing filter.
 */
public class QueueListFilter {
    private Set<QueueItemState> states = EnumSet.of(QueueItemState.READY, QueueItemState.CLAIMED);
    private String protocol;
    private Integer minRetryCount;
    private Integer maxRetryCount;
    private String ownerNode;
    private boolean unowned;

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
        if (ownerNode != null && !ownerNode.equals(item.getOwnerNode())) {
            return false;
        }
        if (unowned && item.getOwnerNode() != null) {
            return false;
        }
        return true;
    }
}
