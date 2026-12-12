package com.mimecast.robin.queue;

/**
 * Number of queue items in one state owned by one node.
 *
 * @param ownerNode Node that owns the items, or null for items no node owns.
 * @param state     State of the items.
 * @param count     Number of items.
 */
public record QueueOwnerCount(String ownerNode, QueueItemState state, long count) {
}
