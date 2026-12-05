/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import com.azure.core.credential.TokenCredential;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;

import ai.philterd.batch.config.RunConfig;
import com.google.cloud.storage.HttpStorageOptions;
import com.google.cloud.storage.StorageOptions;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;
import java.time.Duration;

/** Builds the configured object store. */
public final class ObjectStores {

    private ObjectStores() {
    }

    /** The configured store, of one of {@link RunConfig.Store#TYPES}. */
    public static ObjectStore create(final RunConfig.Store store, final int connections) {
        return switch (store.type()) {
            case "s3" -> s3(store, connections);
            case "gcs" -> gcs(store);
            case "azure" -> azure(store);
            default -> throw new IllegalArgumentException("Unknown store type " + store.type());
        };
    }

    /** A key's URI in the store, for messages, such as {@code s3://bucket/key}. */
    public static String uri(final RunConfig.Store store, final String bucket, final String key) {
        return switch (store.type()) {
            case "s3" -> "s3://" + bucket + "/" + key;
            case "gcs" -> "gs://" + bucket + "/" + key;
            case "azure" -> store.endpoint().replaceAll("/+$", "") + "/" + bucket + "/" + key;
            default -> store.type() + "://" + bucket + "/" + key;
        };
    }

    /**
     * A GCS store with Application Default Credentials, so GKE Workload Identity, a service account's key file
     * ({@code GOOGLE_APPLICATION_CREDENTIALS}), and gcloud's credentials all work with no settings here.
     */
    private static ObjectStore gcs(final RunConfig.Store store) {
        final HttpStorageOptions.Builder builder = StorageOptions.http();
        if (store.endpoint() != null) {
            builder.setHost(store.endpoint());
        }
        return new GcsObjectStore(builder.build().getService());
    }

    /**
     * An Azure Blob Storage store at the account's endpoint with {@code DefaultAzureCredential}, so AKS Workload
     * Identity, a managed identity, environment variables, and the Azure CLI's sign-in all work with no settings
     * here, and no key is ever configured. The JDK's HTTP client carries the requests.
     */
    private static ObjectStore azure(final RunConfig.Store store) {
        final TokenCredential credential = new DefaultAzureCredentialBuilder().build();
        final BlobServiceClient client = new BlobServiceClientBuilder().endpoint(store.endpoint())
                .credential(credential).httpClient(new JdkHttpClientBuilder().build()).buildClient();
        return new AzureObjectStore(client, credential);
    }

    /**
     * An S3 store with the SDK's default credentials chain, so EKS Pod Identity, IRSA, instance profiles, and
     * environment variables all work with no settings here.
     */
    private static ObjectStore s3(final RunConfig.Store store, final int connections) {
        final S3ClientBuilder builder = S3Client.builder()
                .httpClientBuilder(ApacheHttpClient.builder().maxConnections(Math.max(50, connections))
                        .connectionTimeout(Duration.ofSeconds(10)).socketTimeout(Duration.ofMinutes(2)))
                .forcePathStyle(store.pathStyle());
        if (store.region() != null) {
            builder.region(Region.of(store.region()));
        }
        if (store.endpoint() != null) {
            builder.endpointOverride(URI.create(store.endpoint()));
        }
        return new S3ObjectStore(builder.build());
    }

}
