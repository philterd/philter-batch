/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch;

/**
 * Process exit codes, modeled on the OpenSearch Migration Assistant's RFS workers: a worker exits 0 only when no
 * work is left, and with a distinct code when work remains but every shard is claimed, so Kubernetes or Argo does not
 * restart it in a tight loop.
 */
public final class ExitCodes {

    /** Done: no work left (worker), or the step completed (inventory, finalize). */
    public static final int OK = 0;
    /** An error: bad configuration, a store failure that would repeat, or a settings mismatch with the run. */
    public static final int ERROR = 1;
    /** A command-line usage error (picocli's code). */
    public static final int USAGE = 2;
    /** Stopped by SIGTERM or SIGINT after saving progress. Work remains. */
    public static final int STOPPED = 3;
    /** Work remains, but every remaining shard is claimed by another worker. */
    public static final int ALL_LEASED = 4;
    /** Finalize: not every shard has a done marker yet. */
    public static final int INCOMPLETE = 5;
    /**
     * Finalize or run: the run is finalized, but its quarantined entries exceed {@code quarantine.max_percent} and no
     * release gate holds it for a person's decision.
     */
    public static final int QUARANTINE_LIMIT = 6;
    /**
     * The store kept failing in a way a later attempt may not (an outage, throttling, dropped connections). Nothing
     * is lost: a retry resumes from the saved progress once the store is back.
     */
    public static final int STORE_UNAVAILABLE = 7;
    /** {@code status --watch}: the run waits on a person, at a gate, to be configured, or to be submitted. */
    public static final int WAITING_ON_PERSON = 8;
    /** {@code status --watch}: the run's workflow failed before the run ended. */
    public static final int WORKFLOW_FAILED = 9;
    /** {@code status --watch}: the run ended because the sample or the release was rejected. */
    public static final int REJECTED = 10;

    /** Whether a failure is the store's and may pass: {@link #STORE_UNAVAILABLE} rather than {@link #ERROR}. */
    public static boolean storeUnavailable(final Throwable e) {
        return e instanceof ai.philterd.batch.store.ObjectStoreException s && s.transientFailure();
    }

    private ExitCodes() {
    }

}
