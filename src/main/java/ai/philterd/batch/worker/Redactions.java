/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.worker;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs redactions within the file timeout, and keeps count of the ones still running after it. Cancelling a
 * redaction interrupts its thread, but neither ONNX Runtime nor a regular expression stops for an interrupt, so a
 * timed-out redaction can keep a CPU busy for as long as it runs. Whenever as many are stuck as the limit, the
 * callback is run: the worker stops cleanly, and its restart gets a process without them.
 */
public final class Redactions {

    /** How long a cancelled redaction is given to end before it counts as stuck. */
    static final Duration CANCEL_GRACE = Duration.ofSeconds(5);

    private static final int QUEUED = 0;
    private static final int RUNNING = 1;
    private static final int FINISHED = 2;
    private static final int ABANDONED = 3;

    private final ExecutorService pool;
    private final int maxStuck;
    private final Runnable tooManyStuck;
    private final AtomicInteger stuck = new AtomicInteger();
    private final Duration cancelGrace;

    /**
     * @param maxStuck     Stuck redactions at which {@code tooManyStuck} runs; 0 for no limit.
     * @param tooManyStuck Run when the limit is reached, such as stopping the worker.
     */
    public Redactions(final ExecutorService pool, final int maxStuck, final Runnable tooManyStuck) {
        this(pool, maxStuck, tooManyStuck, CANCEL_GRACE);
    }

    Redactions(final ExecutorService pool, final int maxStuck, final Runnable tooManyStuck,
               final Duration cancelGrace) {
        this.pool = pool;
        this.maxStuck = maxStuck;
        this.tooManyStuck = tooManyStuck;
        this.cancelGrace = cancelGrace;
    }

    /** No limit on stuck redactions. */
    public static Redactions unlimited(final ExecutorService pool) {
        return new Redactions(pool, 0, () -> { });
    }

    /** Timed-out redactions that are still running. */
    public int stuck() {
        return stuck.get();
    }

    /**
     * Runs the redaction, waiting up to the timeout.
     * @throws TimeoutException The redaction took longer; it was cancelled.
     * @throws ExecutionException The redaction failed.
     */
    public <T> T run(final Callable<T> redaction, final Duration timeout) throws TimeoutException, ExecutionException {
        final AtomicInteger state = new AtomicInteger(QUEUED);
        final CountDownLatch ended = new CountDownLatch(1);
        final Future<T> future = pool.submit(() -> {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                return null;
            }
            try {
                return redaction.call();
            } finally {
                if (!state.compareAndSet(RUNNING, FINISHED)) {
                    stuck.decrementAndGet();
                }
                ended.countDown();
            }
        });
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException e) {
            future.cancel(true);
            abandon(state, ended);
            throw e;
        } catch (final InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while redacting.", e);
        }
    }

    private void abandon(final AtomicInteger state, final CountDownLatch ended) {
        try {
            if (ended.await(cancelGrace.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Counted only if it is still running; one that never started or has just finished is not stuck.
        if (state.compareAndSet(RUNNING, ABANDONED)) {
            final int now = stuck.incrementAndGet();
            if (maxStuck > 0 && now >= maxStuck) {
                tooManyStuck.run();
            }
        } else {
            state.compareAndSet(QUEUED, ABANDONED);
        }
    }

}
