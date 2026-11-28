/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.worker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RedactionsTest {

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        final Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        pool.shutdownNow();
    }

    /** A redaction that ignores interrupts, as ONNX Runtime and regular expressions do, until released. */
    private String stuck() {
        while (true) {
            try {
                if (release.await(10, TimeUnit.MILLISECONDS)) {
                    return "late";
                }
            } catch (final InterruptedException ignored) {
                // Keeps running, like a redaction that does not stop for an interrupt.
            }
        }
    }

    @Test
    void aRedactionWithinTheTimeoutReturnsItsResult() throws Exception {
        final Redactions redactions = new Redactions(pool, 1, () -> { }, Duration.ofMillis(50));
        assertEquals("ok", redactions.run(() -> "ok", Duration.ofSeconds(5)));
        assertEquals(0, redactions.stuck());
    }

    @Test
    void failuresPropagate() {
        final Redactions redactions = new Redactions(pool, 1, () -> { }, Duration.ofMillis(50));
        assertThrows(ExecutionException.class, () -> redactions.run(() -> {
            throw new IllegalStateException("boom");
        }, Duration.ofSeconds(5)));
    }

    @Test
    void aCancelledRedactionThatStopsIsNotStuck() {
        final Redactions redactions = new Redactions(pool, 1, () -> { }, Duration.ofSeconds(5));
        assertThrows(TimeoutException.class, () -> redactions.run(() -> {
            Thread.sleep(60_000);
            return "never";
        }, Duration.ofMillis(50)));
        assertEquals(0, redactions.stuck());
    }

    @Test
    void stuckRedactionsAreCountedAndTheLimitCallsBack() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final Redactions redactions = new Redactions(pool, 2, calls::incrementAndGet, Duration.ofMillis(50));
        assertThrows(TimeoutException.class, () -> redactions.run(this::stuck, Duration.ofMillis(50)));
        assertEquals(1, redactions.stuck());
        assertEquals(0, calls.get());
        assertThrows(TimeoutException.class, () -> redactions.run(this::stuck, Duration.ofMillis(50)));
        assertEquals(2, redactions.stuck());
        assertEquals(1, calls.get());

        // When they finally end, they no longer count.
        release.countDown();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (redactions.stuck() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, redactions.stuck());
    }

}
