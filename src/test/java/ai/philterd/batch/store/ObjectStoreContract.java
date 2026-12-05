/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link ObjectStore} must do, as coordination, inventory, workers, and finalize rely on it. A store's test
 * extends this and gives the store and a bucket that exists. Each test writes under its own prefix, so a store can be
 * shared by every test and by other tests.
 *
 * <p>ETags are compared only with each other: each store has its own form, and the tests never make one up. Writing
 * the same bytes again may or may not change the ETag (S3 keeps it, GCS's generation changes), so nothing here
 * depends on it either way.</p>
 */
public abstract class ObjectStoreContract {

    /** The store under test. */
    protected abstract ObjectStore store();

    /** A bucket in the store that the tests may write to. */
    protected abstract String bucket();

    /** How many objects a listing must page through: more than one page for the store. */
    protected int pagedListingSize() {
        return 1001;
    }

    private String p;

    @BeforeEach
    void prefix() {
        p = "contract/" + UUID.randomUUID() + "/";
    }

    private static byte[] b(final String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private String text(final String key) {
        return new String(store().get(bucket(), key).orElseThrow().data(), StandardCharsets.UTF_8);
    }

    @Test
    void getsWhatWasPutWithItsEtag() {
        final PutResult put = store().put(bucket(), p + "k", b("one"), "text/plain");
        assertNotNull(put.etag());
        final StoredObject got = store().get(bucket(), p + "k").orElseThrow();
        assertArrayEquals(b("one"), got.data());
        assertEquals(put.etag(), got.etag());
        assertTrue(store().get(bucket(), p + "missing").isEmpty());
        store().put(bucket(), p + "k", b("two"), "text/plain");
        assertEquals("two", text(p + "k"));
        store().put(bucket(), p + "empty", new byte[0], "text/plain");
        assertEquals(0, store().get(bucket(), p + "empty").orElseThrow().data().length);
    }

    @Test
    void createIfAbsentIsRefusedWhenTheObjectExists() {
        store().putIfAbsent(bucket(), p + "k", b("one"), "text/plain");
        assertThrows(PreconditionFailedException.class, () -> store().putIfAbsent(bucket(), p + "k", b("two"),
                "text/plain"));
        assertEquals("one", text(p + "k"));
        store().put(bucket(), p + "plain", b("x"), "text/plain");
        assertThrows(PreconditionFailedException.class, () -> store().putIfAbsent(bucket(), p + "plain", b("y"),
                "text/plain"));
        // After a delete, the key is free again: claims are deleted and taken anew.
        store().delete(bucket(), p + "k");
        store().putIfAbsent(bucket(), p + "k", b("three"), "text/plain");
        assertEquals("three", text(p + "k"));
    }

    @Test
    void writeIfMatchNeedsTheCurrentEtag() {
        final PutResult first = store().putIfAbsent(bucket(), p + "k", b("one"), "text/plain");
        final PutResult second = store().putIfMatch(bucket(), p + "k", b("two"), "text/plain", first.etag());
        assertNotEquals(first.etag(), second.etag());
        assertEquals(second.etag(), store().get(bucket(), p + "k").orElseThrow().etag());
        assertThrows(PreconditionFailedException.class, () -> store().putIfMatch(bucket(), p + "k", b("three"),
                "text/plain", first.etag()));
        assertEquals("two", text(p + "k"));
        assertThrows(PreconditionFailedException.class, () -> store().putIfMatch(bucket(), p + "missing", b("x"),
                "text/plain", second.etag()));
        assertTrue(store().get(bucket(), p + "missing").isEmpty());
        // A deleted object's ETag matches nothing, even once the key is written again.
        store().delete(bucket(), p + "k");
        assertThrows(PreconditionFailedException.class, () -> store().putIfMatch(bucket(), p + "k", b("four"),
                "text/plain", second.etag()));
        store().put(bucket(), p + "k", b("five"), "text/plain");
        assertThrows(PreconditionFailedException.class, () -> store().putIfMatch(bucket(), p + "k", b("six"),
                "text/plain", second.etag()));
    }

    @Test
    void writesReportTheStoresTime() {
        final Instant now = Instant.now();
        final PutResult put = store().put(bucket(), p + "k", b("x"), "text/plain");
        assertNotNull(put.serverTime(), "a write's response time is the lease clock");
        assertTrue(Duration.between(now, put.serverTime()).abs().toMinutes() < 5, put.serverTime().toString());
        assertNotNull(store().putIfAbsent(bucket(), p + "a", b("x"), "text/plain").serverTime());
        assertNotNull(store().putIfMatch(bucket(), p + "k", b("y"), "text/plain", put.etag()).serverTime());
        final Instant server = store().serverTime(bucket());
        assertTrue(Duration.between(now, server).abs().toMinutes() < 5, server.toString());
    }

    @Test
    void readIfMatchIsRefusedOnceTheObjectChanged() {
        final PutResult first = store().put(bucket(), p + "k", b("one"), "text/plain");
        assertArrayEquals(b("one"), store().getIfMatch(bucket(), p + "k", first.etag()).data());
        final PutResult second = store().put(bucket(), p + "k", b("two"), "text/plain");
        assertThrows(PreconditionFailedException.class, () -> store().getIfMatch(bucket(), p + "k", first.etag()));
        assertEquals(second.etag(), store().getIfMatch(bucket(), p + "k", second.etag()).etag());
        assertThrows(ObjectNotFoundException.class, () -> store().getIfMatch(bucket(), p + "missing", second.etag()));
    }

    @Test
    void readsRangesClippedToTheObject() throws Exception {
        final String etag = store().put(bucket(), p + "k", b("0123456789"), "text/plain").etag();
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 0, 0)) {
            assertEquals("0", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 3, 5)) {
            assertEquals("345", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 8, 100)) {
            assertEquals("89", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 0, 9)) {
            assertEquals("0123456789", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // A range starting at or past the end, as a segment's look-ahead can.
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 10, 20)) {
            assertEquals(0, in.readAllBytes().length);
        }
        try (InputStream in = store().openRange(bucket(), p + "k", etag, 50, 100)) {
            assertEquals(0, in.readAllBytes().length);
        }
        store().put(bucket(), p + "k", b("changed"), "text/plain");
        assertThrows(PreconditionFailedException.class, () -> store().openRange(bucket(), p + "k", etag, 0, 1));
        assertThrows(ObjectNotFoundException.class, () -> store().openRange(bucket(), p + "missing", etag, 0, 1));
    }

    @Test
    void listsByPrefixInKeyOrderWithTheEtagsReadsUse() throws Exception {
        store().put(bucket(), p + "in/b", b("bb"), "text/plain");
        store().put(bucket(), p + "in/a", b("a"), "text/plain");
        store().put(bucket(), p + "in/c/deeper", b("ccc"), "text/plain");
        store().put(bucket(), p + "inside", b("x"), "text/plain");
        store().put(bucket(), p + "out/a", b("x"), "text/plain");
        final List<ObjectInfo> listed = store().list(bucket(), p + "in/");
        assertEquals(List.of(p + "in/a", p + "in/b", p + "in/c/deeper"), listed.stream().map(ObjectInfo::key).toList());
        assertEquals(List.of(1L, 2L, 3L), listed.stream().map(ObjectInfo::size).toList());
        // The inventory lists the input, and workers read each object by the listed ETag.
        final ObjectInfo b = listed.get(1);
        assertEquals(store().get(bucket(), b.key()).orElseThrow().etag(), b.etag());
        assertArrayEquals(b("bb"), store().getIfMatch(bucket(), b.key(), b.etag()).data());
        try (InputStream in = store().openRange(bucket(), b.key(), b.etag(), 1, 1)) {
            assertEquals("b", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(List.of(), store().list(bucket(), p + "nothing/"));
    }

    @Test
    void listsPastOnePage() throws Exception {
        final int count = pagedListingSize();
        final ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            final List<Future<PutResult>> puts = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                final String key = p + "many/" + String.format("%05d", i);
                puts.add(pool.submit(() -> store().put(bucket(), key, b("x"), "text/plain")));
            }
            for (final Future<PutResult> f : puts) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        final List<String> keys = store().list(bucket(), p + "many/").stream().map(ObjectInfo::key).toList();
        assertEquals(IntStream.range(0, count).mapToObj(i -> p + "many/" + String.format("%05d", i)).toList(), keys);
    }

    @Test
    void listsTheFoldersDirectlyUnderAPrefix() {
        store().put(bucket(), p + "runs/b/x/y", b("x"), "text/plain");
        store().put(bucket(), p + "runs/a/x", b("x"), "text/plain");
        store().put(bucket(), p + "runs/a/z", b("x"), "text/plain");
        store().put(bucket(), p + "runs/loose", b("x"), "text/plain");
        store().put(bucket(), p + "other/c/x", b("x"), "text/plain");
        assertEquals(List.of(p + "runs/a/", p + "runs/b/"), store().listPrefixes(bucket(), p + "runs/"));
        assertEquals(List.of(), store().listPrefixes(bucket(), p + "nothing/"));
    }

    @Test
    void keepsKeysAsWritten() {
        // Input keys are file names: spaces, plus signs, percent signs, and non-ASCII letters must survive. (Not a
        // ".." segment: RustFS refuses such a key, so a store need not hold one.)
        final List<String> keys = List.of(p + "folder 1/Example Person.txt", p + "a+b=c&d.txt", p + "100% done.txt",
                p + "Ünïcødé/naïve café.txt");
        for (final String key : keys) {
            store().put(bucket(), key, b(key), "text/plain");
        }
        for (final String key : keys) {
            assertEquals(key, text(key));
        }
        assertEquals(keys.stream().sorted().toList(),
                store().list(bucket(), p).stream().map(ObjectInfo::key).toList());
    }

    @Test
    void deletesAndIgnoresAMissingObject() {
        store().put(bucket(), p + "k", b("x"), "text/plain");
        store().delete(bucket(), p + "k");
        assertTrue(store().get(bucket(), p + "k").isEmpty());
        assertEquals(List.of(), store().list(bucket(), p));
        store().delete(bucket(), p + "never");
    }

    @Test
    void composesSourcesInOrderAndLeavesThem() {
        store().put(bucket(), p + "a", b("alpha,"), "text/plain");
        store().put(bucket(), p + "empty", new byte[0], "text/plain");
        store().put(bucket(), p + "c", b("gamma"), "text/plain");
        store().put(bucket(), p + "out", b("replaced"), "text/plain");
        store().compose(bucket(), p + "out", List.of(p + "c", p + "empty", p + "a"), "text/plain");
        assertEquals("gammaalpha,", text(p + "out"));
        assertEquals("alpha,", text(p + "a"));
        assertEquals("gamma", text(p + "c"));
        store().compose(bucket(), p + "one", List.of(p + "a"), "text/plain");
        assertEquals("alpha,", text(p + "one"));
        store().compose(bucket(), p + "twice", List.of(p + "a", p + "a"), "text/plain");
        assertEquals("alpha,alpha,", text(p + "twice"));
        store().compose(bucket(), p + "none", List.of(), "text/plain");
        assertEquals(0, store().get(bucket(), p + "none").orElseThrow().data().length);
        assertThrows(ObjectNotFoundException.class, () -> store().compose(bucket(), p + "x",
                List.of(p + "a", p + "missing"), "text/plain"));
    }

    @Test
    void composesManySources() {
        // Finalize assembles a segmented file from all its segments: more than one call's worth on some stores.
        final List<String> sources = new ArrayList<>();
        final StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 70; i++) {
            final String key = p + "part/" + String.format("%03d", i);
            store().put(bucket(), key, b("line " + i + "\n"), "text/plain");
            sources.add(key);
            expected.append("line ").append(i).append('\n');
        }
        store().compose(bucket(), p + "whole", sources, "text/plain");
        assertEquals(expected.toString(), text(p + "whole"));
    }

    @Test
    void exactlyOneConcurrentCreateWins() throws Exception {
        assertEquals(List.of(1, 1, 1, 1, 1, 1, 1, 1, 1, 1), race(i -> () -> {
            store().putIfAbsent(bucket(), p + "create/" + i.round(), b("w" + i.racer()), "text/plain");
            return null;
        }));
    }

    @Test
    void exactlyOneConcurrentReplaceWins() throws Exception {
        final List<String> etags = new ArrayList<>();
        for (int round = 0; round < 10; round++) {
            etags.add(store().put(bucket(), p + "replace/" + round, b("start"), "text/plain").etag());
        }
        assertEquals(List.of(1, 1, 1, 1, 1, 1, 1, 1, 1, 1), race(i -> () -> {
            store().putIfMatch(bucket(), p + "replace/" + i.round(), b("w" + i.racer()), "text/plain",
                    etags.get(i.round()));
            return null;
        }));
        for (int round = 0; round < 10; round++) {
            assertFalse(text(p + "replace/" + round).equals("start"));
        }
    }

    private record Racer(int round, int racer) {
    }

    /** Ten rounds of eight writers released together; the winners of each round. */
    private List<Integer> race(final java.util.function.Function<Racer, Supplier<Void>> write) throws Exception {
        final int racers = 8;
        final List<Integer> winners = new ArrayList<>();
        final ExecutorService pool = Executors.newFixedThreadPool(racers);
        try {
            for (int round = 0; round < 10; round++) {
                final CyclicBarrier barrier = new CyclicBarrier(racers);
                final AtomicInteger wins = new AtomicInteger();
                final List<Future<?>> futures = new ArrayList<>();
                for (int r = 0; r < racers; r++) {
                    final Supplier<Void> w = write.apply(new Racer(round, r));
                    futures.add(pool.submit(() -> {
                        barrier.await();
                        try {
                            w.get();
                            wins.incrementAndGet();
                        } catch (final PreconditionFailedException e) {
                            // Lost the race.
                        }
                        return null;
                    }));
                }
                for (final Future<?> f : futures) {
                    f.get();
                }
                winners.add(wins.get());
            }
        } finally {
            pool.shutdownNow();
        }
        return winners;
    }

}
