/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import com.google.cloud.NoCredentials;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;

/**
 * fake-gcs-server, a Google Cloud Storage emulator, in a container, for the integration tests. Unauthenticated, so
 * its client is built here rather than by {@code ObjectStores}, which uses Application Default Credentials.
 */
public final class GcsEmulator implements AutoCloseable {

    private static final String IMAGE = "fsouza/fake-gcs-server:1.56.1";

    private final GenericContainer<?> server;
    private final String endpoint;

    public GcsEmulator() {
        server = new GenericContainer<>(IMAGE).withExposedPorts(4443)
                .withCommand("-scheme", "http", "-port", "4443", "-backend", "memory")
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofMinutes(2));
        server.start();
        endpoint = "http://" + server.getHost() + ":" + server.getMappedPort(4443);
    }

    /** A client of the emulator. */
    public Storage client() {
        return StorageOptions.http().setHost(endpoint).setProjectId("test-project")
                .setCredentials(NoCredentials.getInstance()).build().getService();
    }

    /** A store on the emulator. */
    public GcsObjectStore store() {
        return new GcsObjectStore(client());
    }

    public void createBuckets(final String... buckets) throws Exception {
        try (Storage storage = client()) {
            for (final String bucket : buckets) {
                storage.create(BucketInfo.of(bucket));
            }
        }
    }

    @Override
    public void close() {
        server.stop();
    }

}
