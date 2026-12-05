/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import ai.philterd.batch.config.RunConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store contract on Azure Blob Storage: against Azurite, or, when {@code PHILTER_BATCH_TEST_AZURE_ENDPOINT} and
 * {@code PHILTER_BATCH_TEST_AZURE_CONTAINER} name an account's blob endpoint and a container in it, against that
 * container with {@code DefaultAzureCredential}. The tests write under {@code contract/} and leave their blobs there.
 */
class AzureObjectStoreIT extends ObjectStoreContract {

    private static final String REAL_ENDPOINT = System.getenv("PHILTER_BATCH_TEST_AZURE_ENDPOINT");
    private static final String REAL_CONTAINER = System.getenv("PHILTER_BATCH_TEST_AZURE_CONTAINER");

    private static AzuriteEmulator emulator;
    private static ObjectStore store;
    private static String container;

    @BeforeAll
    static void start() {
        if (REAL_ENDPOINT != null && !REAL_ENDPOINT.isBlank()) {
            container = REAL_CONTAINER;
            store = ObjectStores.create(new RunConfig.Store("azure", null, REAL_ENDPOINT, false), 16);
        } else {
            emulator = new AzuriteEmulator();
            container = "scratch";
            emulator.createContainers(container);
            store = emulator.store();
        }
    }

    @AfterAll
    static void stop() {
        if (store != null) {
            store.close();
        }
        if (emulator != null) {
            emulator.close();
        }
    }

    @Override
    protected ObjectStore store() {
        return store;
    }

    @Override
    protected String bucket() {
        return container;
    }

    /** One source copied in several blocks, which a source over Azure's 4000 MiB per block would take. */
    @Test
    void composesASourceInSeveralBlocks() {
        if (emulator == null) {
            return;
        }
        final ObjectStore small = emulator.store(4);
        small.put(container, "blocks/a", "0123456789".getBytes(StandardCharsets.UTF_8), "text/plain");
        small.put(container, "blocks/b", "abc".getBytes(StandardCharsets.UTF_8), "text/plain");
        small.put(container, "blocks/empty", new byte[0], "text/plain");
        small.compose(container, "blocks/out", List.of("blocks/a", "blocks/empty", "blocks/b"), "text/plain");
        assertEquals("0123456789abc", new String(small.get(container, "blocks/out").orElseThrow().data(),
                StandardCharsets.UTF_8));
    }

    /** Past the blocks one blob takes, compose names the limit and writes nothing. */
    @Test
    void composePastTheBlockLimitSaysSo() {
        if (emulator == null) {
            return;
        }
        // Ten bytes in blocks of four take three blocks.
        final ObjectStore limited = emulator.store(4, 2);
        limited.put(container, "limit/a", "0123456789".getBytes(StandardCharsets.UTF_8), "text/plain");
        final ObjectStoreException e = assertThrows(ObjectStoreException.class,
                () -> limited.compose(container, "limit/out", List.of("limit/a"), "text/plain"));
        assertEquals("Compose: the target would take 3 blocks, more than the 2 Azure allows in one blob; use larger "
                + "segments or parts.", e.getMessage());
        assertTrue(!e.transientFailure());
        assertTrue(limited.get(container, "limit/out").isEmpty());
    }

    /**
     * A missing container fails, rather than reading as a missing object: 404 ContainerNotFound, or, where the
     * identity's roles are assigned per container as the docs advise, 403, since it has none on that one.
     */
    @Test
    void aMissingContainerIsNotAMissingObject() {
        final ObjectStoreException e = assertThrows(ObjectStoreException.class,
                () -> store.get("no-such-container-0", "x"));
        assertTrue(e.getMessage().contains("ContainerNotFound") || e.getMessage().contains("403"), e.getMessage());
        assertTrue(!e.transientFailure());
    }

}
