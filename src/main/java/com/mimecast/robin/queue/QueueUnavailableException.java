package com.mimecast.robin.queue;

/**
 * The queue could not be reached, so nothing was written to it.
 * <p>Other failures may come after the queue received a write, which it may still have applied.
 */
public class QueueUnavailableException extends RuntimeException {

    public QueueUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
