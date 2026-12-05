/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.common.StorageSharedKeyCredential;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;

/**
 * Azurite's Blob service, Microsoft's Azure Storage emulator, in a container, for the integration tests. It takes
 * Azurite's well-known development account and key, which Microsoft publishes, so its client is built here rather
 * than by {@code ObjectStores}, which takes no keys.
 */
public final class AzuriteEmulator implements AutoCloseable {

    private static final String IMAGE = "mcr.microsoft.com/azure-storage/azurite:3.38.0";
    private static final String ACCOUNT = "devstoreaccount1";
    private static final String KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

    private final GenericContainer<?> server;
    private final String endpoint;

    public AzuriteEmulator() {
        server = new GenericContainer<>(IMAGE).withExposedPorts(10000)
                .withCommand("azurite-blob", "--blobHost", "0.0.0.0", "--inMemoryPersistence", "--skipApiVersionCheck")
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofMinutes(2));
        server.start();
        endpoint = "http://" + server.getHost() + ":" + server.getMappedPort(10000) + "/" + ACCOUNT;
    }

    public String endpoint() {
        return endpoint;
    }

    /** A client of the emulator. */
    public BlobServiceClient client() {
        return new BlobServiceClientBuilder().endpoint(endpoint)
                .credential(new StorageSharedKeyCredential(ACCOUNT, KEY))
                .httpClient(new JdkHttpClientBuilder().build()).buildClient();
    }

    /** A store on the emulator: compose's sources are read with a SAS. */
    public AzureObjectStore store() {
        return new AzureObjectStore(client(), null);
    }

    /** A store that copies at most this many bytes per block, so one source takes several. */
    public AzureObjectStore store(final long maxBlockBytes) {
        return new AzureObjectStore(client(), null, maxBlockBytes, AzureObjectStore.MAX_BLOCKS);
    }

    /** A store with these limits on block size and count. */
    public AzureObjectStore store(final long maxBlockBytes, final int maxBlocks) {
        return new AzureObjectStore(client(), null, maxBlockBytes, maxBlocks);
    }

    public void createContainers(final String... containers) {
        final BlobServiceClient client = client();
        for (final String container : containers) {
            client.createBlobContainer(container);
        }
    }

    @Override
    public void close() {
        server.stop();
    }

}
