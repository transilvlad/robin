package com.mimecast.robin.signing;

import com.mimecast.robin.signing.DkimSigningMetrics.Reason;

/**
 * Thrown when the DKIM keys of a sender domain cannot be looked up.
 * <p>{@link Reason#LOOKUP_FAILED} is a fault retrying can fix, so the message is deferred;
 * {@link Reason#KEY_UNAUTHORIZED} is one only an administrator can fix, so it is sent unsigned.
 */
public class DkimLookupException extends Exception {
    private final transient Reason reason;

    /**
     * Constructs a new DkimLookupException.
     *
     * @param reason  {@link Reason#LOOKUP_FAILED} or {@link Reason#KEY_UNAUTHORIZED}.
     * @param message Failure, never holding a key.
     * @param cause   Cause, or null.
     */
    public DkimLookupException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * @return Why the lookup failed.
     */
    public Reason getReason() {
        return reason;
    }
}
