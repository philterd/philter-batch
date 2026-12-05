/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import ai.philterd.batch.config.RunConfig;
import com.google.cloud.storage.StorageException;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsObjectStoreTest {

    @Test
    void anEtagIsAGeneration() {
        assertEquals(1796501236425755L, GcsObjectStore.generation("1796501236425755"));
        // An S3 ETag, or anything else this store did not issue, matches no object.
        assertThrows(PreconditionFailedException.class, () -> GcsObjectStore.generation("\"5d41402abc4b2a76\""));
        assertThrows(PreconditionFailedException.class, () -> GcsObjectStore.generation(null));
    }

    @Test
    void failuresKeepOnlyTheStatusAndReason() {
        assertInstanceOf(PreconditionFailedException.class, GcsObjectStore.translate("Write",
                new StorageException(412, "conditionNotMet for Example Person.txt", "conditionNotMet", null)));
        assertInstanceOf(ObjectNotFoundException.class, GcsObjectStore.translate("Read",
                new StorageException(404, "No such object: Example Person.txt", "notFound", null)));
        final ObjectStoreException denied = (ObjectStoreException) GcsObjectStore.translate("Read",
                new StorageException(403, "Example Person.txt: access denied", "forbidden", null));
        assertEquals("Read failed: 403 forbidden", denied.getMessage());
        assertFalse(denied.transientFailure());
        final ObjectStoreException throttled = (ObjectStoreException) GcsObjectStore.translate("Write",
                new StorageException(429, "slow down", "rateLimitExceeded", null));
        assertTrue(throttled.transientFailure());
        assertTrue(((ObjectStoreException) GcsObjectStore.translate("Write",
                new StorageException(503, "unavailable", "backendError", null))).transientFailure());
        // No response: the network's failure may pass.
        final ObjectStoreException network = (ObjectStoreException) GcsObjectStore.translate("List",
                new StorageException(new SocketTimeoutException("Read timed out")));
        assertTrue(network.transientFailure());
        assertFalse(network.getMessage().contains("timed out"), network.getMessage());
    }

    @Test
    void aKeysUriUsesTheStoresScheme() {
        assertEquals("gs://b/runs/x", ObjectStores.uri(new RunConfig.Store("gcs", null, null, false), "b", "runs/x"));
        assertEquals("s3://b/runs/x", ObjectStores.uri(new RunConfig.Store("s3", null, null, false), "b", "runs/x"));
    }

}
