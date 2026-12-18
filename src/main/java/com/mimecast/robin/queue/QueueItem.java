package com.mimecast.robin.queue;

import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

/**
 * Persistent queue item with scheduling and claim metadata.
 *
 * @param <T> payload type
 */
public class QueueItem<T extends Serializable> implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    private final String uid;
    private final long createdAtEpochSeconds;
    private long updatedAtEpochSeconds;
    private long nextAttemptAtEpochSeconds;
    private long claimedUntilEpochSeconds;
    private String claimOwner;
    private QueueItemState state;
    private int retryCount;
    private String protocol;
    private String sessionUid;
    private String lastError;
    private T payload;

    // Claim this copy was handed out under. Later state changes keep it, so the outcome can be
    // applied only while the queue still records the same claim.
    private transient String heldClaimOwner;
    // Renewed by the dispatcher while a worker delivers the item.
    private transient volatile long heldClaimUntilEpochSeconds;
    // When the claim this copy holds was taken, then when its delivery began.
    private transient long heldClaimSinceEpochSeconds;
    /** Expiry asked for by an extension of the held claim whose result is not known, 0 if none. */
    private transient long unansweredClaimUntilEpochSeconds;
    // Node whose spool holds the item's files, as read from a backend that scopes rows to a node.
    private transient String ownerNode;
    // Set when the stored payload could not be read, so the item has none.
    private transient boolean unreadable;

    private QueueItem(String uid, long nowEpochSeconds, T payload) {
        this.uid = uid;
        this.createdAtEpochSeconds = nowEpochSeconds;
        this.updatedAtEpochSeconds = nowEpochSeconds;
        this.nextAttemptAtEpochSeconds = nowEpochSeconds;
        this.state = QueueItemState.READY;
        this.payload = payload;
    }

    /**
     * Creates a queue item using the relay session UID when available.
     */
    public static <T extends Serializable> QueueItem<T> ready(T payload) {
        long now = Instant.now().getEpochSecond();
        return new QueueItem<>(extractUid(payload), now, payload).syncFromPayload();
    }

    /**
     * Restores a persisted queue item using stored metadata and payload.
     */
    public static <T extends Serializable> QueueItem<T> restore(String uid, long createdAtEpochSeconds, T payload) {
        return new QueueItem<>(uid, createdAtEpochSeconds, payload).syncFromPayload();
    }

    /**
     * Restores a persisted queue item whose payload cannot be read, so a listing can still show it
     * by its stored metadata.
     */
    public static <T extends Serializable> QueueItem<T> unreadable(String uid, long createdAtEpochSeconds) {
        QueueItem<T> item = new QueueItem<>(uid, createdAtEpochSeconds, null);
        item.unreadable = true;
        return item;
    }

    /**
     * Checks whether the stored payload could not be read, so the item has none and cannot be
     * delivered.
     */
    public boolean isUnreadable() {
        return unreadable;
    }

    private static <T extends Serializable> String extractUid(T payload) {
        if (payload instanceof RelaySession relaySession) {
            return relaySession.getUID();
        }
        return UUID.randomUUID().toString();
    }

    /**
     * Synchronizes metadata fields that are mirrored from the payload.
     */
    public QueueItem<T> syncFromPayload() {
        if (payload instanceof RelaySession relaySession) {
            this.retryCount = relaySession.getRetryCount();
            this.protocol = relaySession.getProtocol();
            this.sessionUid = relaySession.getSession() != null ? relaySession.getSession().getUID() : null;
        }
        return this;
    }

    public String getUid() {
        return uid;
    }

    public long getCreatedAtEpochSeconds() {
        return createdAtEpochSeconds;
    }

    public long getUpdatedAtEpochSeconds() {
        return updatedAtEpochSeconds;
    }

    public QueueItem<T> setUpdatedAtEpochSeconds(long updatedAtEpochSeconds) {
        this.updatedAtEpochSeconds = updatedAtEpochSeconds;
        return this;
    }

    public long getNextAttemptAtEpochSeconds() {
        return nextAttemptAtEpochSeconds;
    }

    public QueueItem<T> setNextAttemptAtEpochSeconds(long nextAttemptAtEpochSeconds) {
        this.nextAttemptAtEpochSeconds = nextAttemptAtEpochSeconds;
        return this;
    }

    public long getClaimedUntilEpochSeconds() {
        return claimedUntilEpochSeconds;
    }

    public QueueItem<T> setClaimedUntilEpochSeconds(long claimedUntilEpochSeconds) {
        this.claimedUntilEpochSeconds = claimedUntilEpochSeconds;
        return this;
    }

    public String getClaimOwner() {
        return claimOwner;
    }

    public QueueItem<T> setClaimOwner(String claimOwner) {
        this.claimOwner = claimOwner;
        return this;
    }

    public QueueItemState getState() {
        return state;
    }

    public QueueItem<T> setState(QueueItemState state) {
        this.state = state;
        return this;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public QueueItem<T> setRetryCount(int retryCount) {
        this.retryCount = retryCount;
        return this;
    }

    public String getProtocol() {
        return protocol;
    }

    public QueueItem<T> setProtocol(String protocol) {
        this.protocol = protocol;
        return this;
    }

    public String getSessionUid() {
        return sessionUid;
    }

    public QueueItem<T> setSessionUid(String sessionUid) {
        this.sessionUid = sessionUid;
        return this;
    }

    public String getLastError() {
        return lastError;
    }

    public QueueItem<T> setLastError(String lastError) {
        this.lastError = lastError;
        return this;
    }

    /**
     * Node that owns the item, or null when the backend does not scope rows to a node or no node
     * owns it.
     */
    public String getOwnerNode() {
        return ownerNode;
    }

    public QueueItem<T> setOwnerNode(String ownerNode) {
        this.ownerNode = ownerNode;
        return this;
    }

    public T getPayload() {
        return payload;
    }

    public QueueItem<T> setPayload(T payload) {
        this.payload = payload;
        return this;
    }

    public boolean isActive() {
        return state == QueueItemState.READY || state == QueueItemState.CLAIMED;
    }

    public QueueItem<T> readyAt(long nextAttemptAtEpochSeconds) {
        long now = Instant.now().getEpochSecond();
        this.state = QueueItemState.READY;
        this.nextAttemptAtEpochSeconds = nextAttemptAtEpochSeconds;
        this.claimedUntilEpochSeconds = 0L;
        this.claimOwner = null;
        this.updatedAtEpochSeconds = now;
        return this;
    }

    public QueueItem<T> claim(String owner, long claimUntilEpochSeconds) {
        long now = Instant.now().getEpochSecond();
        this.state = QueueItemState.CLAIMED;
        this.claimOwner = owner;
        this.claimedUntilEpochSeconds = claimUntilEpochSeconds;
        this.updatedAtEpochSeconds = now;
        return this;
    }

    /**
     * Records the current claim as the one this copy holds.
     * <p>Backends call this on the copies they return from a claim, so an outcome built from the
     * copy is only applied while the queue still records that claim.
     */
    public QueueItem<T> holdClaim() {
        if (state == QueueItemState.CLAIMED && claimOwner != null) {
            this.heldClaimOwner = claimOwner;
            this.heldClaimUntilEpochSeconds = claimedUntilEpochSeconds;
            this.heldClaimSinceEpochSeconds = Instant.now().getEpochSecond();
        }
        return this;
    }

    /**
     * Records when the delivery under the claim this copy holds began, from when the claim is
     * timed instead of from when it was taken, as the delivery may first wait for a free worker.
     */
    public QueueItem<T> beginHeldClaimDelivery(long nowEpochSeconds) {
        this.heldClaimSinceEpochSeconds = nowEpochSeconds;
        return this;
    }

    /**
     * Records that the claim this copy holds was extended to a new expiry.
     */
    public QueueItem<T> renewHeldClaim(long claimUntilEpochSeconds) {
        this.heldClaimUntilEpochSeconds = claimUntilEpochSeconds;
        this.unansweredClaimUntilEpochSeconds = 0;
        return this;
    }

    /**
     * Records the expiry an extension of the claim this copy holds asked for, when the queue did
     * not tell whether it was applied.
     */
    public QueueItem<T> awaitClaimExtension(long claimUntilEpochSeconds) {
        this.unansweredClaimUntilEpochSeconds = claimUntilEpochSeconds;
        return this;
    }

    public long getUnansweredClaimUntilEpochSeconds() {
        return unansweredClaimUntilEpochSeconds;
    }

    public boolean hasHeldClaim() {
        return heldClaimOwner != null;
    }

    public String getHeldClaimOwner() {
        return heldClaimOwner;
    }

    public long getHeldClaimUntilEpochSeconds() {
        return heldClaimUntilEpochSeconds;
    }

    public long getHeldClaimSinceEpochSeconds() {
        return heldClaimSinceEpochSeconds;
    }

    /**
     * Checks whether the stored item still records the claim this copy holds.
     *
     * @param stored Item as currently stored.
     * @return True when this copy holds no claim, or the stored item is still claimed under it.
     */
    public boolean isHeldClaimCurrent(QueueItem<T> stored) {
        return !hasHeldClaim() || stored != null
                && stored.getState() == QueueItemState.CLAIMED
                && heldClaimOwner.equals(stored.getClaimOwner())
                && heldClaimUntilEpochSeconds == stored.getClaimedUntilEpochSeconds();
    }

    public QueueItem<T> dead(String error) {
        long now = Instant.now().getEpochSecond();
        this.state = QueueItemState.DEAD;
        this.lastError = error;
        this.claimOwner = null;
        this.claimedUntilEpochSeconds = 0L;
        this.updatedAtEpochSeconds = now;
        return this;
    }
}
