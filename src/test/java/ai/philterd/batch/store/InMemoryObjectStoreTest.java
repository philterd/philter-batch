/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import ai.philterd.batch.TestClock;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The store contract, and what only the in-memory store does: its clock, S3's ETags, and injected faults. */
class InMemoryObjectStoreTest extends ObjectStoreContract {

    private final InMemoryObjectStore store = new InMemoryObjectStore();

    @Override
    protected ObjectStore store() {
        return store;
    }

    @Override
    protected String bucket() {
        return "b";
    }

    private static byte[] b(final String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void itsTimeIsTheClockItIsGiven() {
        final InMemoryObjectStore fixed = new InMemoryObjectStore(TestClock.at("2026-11-25T00:00:00Z"));
        assertEquals(TestClock.at("2026-11-25T00:00:00Z").instant(),
                fixed.put("b", "k", b("x"), "text/plain").serverTime());
        assertEquals(TestClock.at("2026-11-25T00:00:00Z").instant(), fixed.serverTime("b"));
    }

    @Test
    void sameBytesGiveTheSameEtagAsOnS3() {
        final PutResult a = store.put("b", "k", b("same"), "text/plain");
        final PutResult c = store.put("b", "k", b("same"), "text/plain");
        assertEquals(a.etag(), c.etag());
    }

    @Test
    void injectedFaults() {
        store.setFault((op, key) -> op.equals("put") && key.endsWith("/bad"));
        assertThrows(ObjectStoreException.class, () -> store.put("b", "bad", b("x"), "text/plain"));
        store.put("b", "good", b("x"), "text/plain");
        store.setFault(null);
        store.put("b", "bad", b("x"), "text/plain");
    }

}
