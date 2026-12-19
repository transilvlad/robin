package com.mimecast.robin.queue;

/**
 * Mutation types applied after dequeue workers finish processing.
 */
public enum QueueMutationType {
    ACK,
    RESCHEDULE,
    /**
     * Reschedules an item left as it was claimed, changing only when it is next due and its last
     * error, so its payload is not written again.
     */
    POSTPONE,
    DEAD
}
