package com.mimecast.robin.queue;

/**
 * A queue item's stored payload cannot be read, as when it is corrupt, so only its queue fields
 * are known.
 */
public class QueuePayloadException extends RuntimeException {

    public QueuePayloadException(String message) {
        super(message);
    }

    public QueuePayloadException(String message, Throwable cause) {
        super(message, cause);
    }
}
