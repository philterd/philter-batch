/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import ai.philterd.batch.config.RunConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * The store contract on Google Cloud Storage: against the fake-gcs-server emulator, or, when
 * {@code PHILTER_BATCH_TEST_GCS_BUCKET} names a bucket, against that bucket in GCS with Application Default
 * Credentials. The tests write under {@code contract/} in it and leave their objects there.
 */
class GcsObjectStoreIT extends ObjectStoreContract {

    private static final String REAL_BUCKET = System.getenv("PHILTER_BATCH_TEST_GCS_BUCKET");

    private static GcsEmulator emulator;
    private static ObjectStore store;
    private static String bucket;

    @BeforeAll
    static void start() throws Exception {
        if (REAL_BUCKET != null && !REAL_BUCKET.isBlank()) {
            bucket = REAL_BUCKET;
            store = ObjectStores.create(new RunConfig.Store("gcs", null, null, false), 16);
        } else {
            emulator = new GcsEmulator();
            bucket = "scratch";
            emulator.createBuckets(bucket);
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
        return bucket;
    }

}
