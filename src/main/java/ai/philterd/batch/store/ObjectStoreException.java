/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

/**
 * A store request failed for a reason other than a failed precondition or a missing object. The message carries
 * the status and error code only: store error messages can echo object keys, and keys can contain names.
 */
public class ObjectStoreException extends RuntimeException {

    private final boolean transientFailure;

    /** A failure that a later attempt may not see, such as an outage or throttling. */
    public ObjectStoreException(final String message, final Throwable cause) {
        this(message, cause, true);
    }

    /**
     * @param transientFailure Whether a later attempt may succeed (an outage, throttling, a dropped connection), as
     *                         opposed to one that would fail the same way (access denied, a bad request).
     */
    public ObjectStoreException(final String message, final Throwable cause, final boolean transientFailure) {
        super(message, cause);
        this.transientFailure = transientFailure;
    }

    public boolean transientFailure() {
        return transientFailure;
    }

}
