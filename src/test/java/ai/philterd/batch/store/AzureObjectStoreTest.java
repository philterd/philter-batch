/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import ai.philterd.batch.config.RunConfig;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.storage.blob.models.BlobStorageException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AzureObjectStoreTest {

    /** A service error with a status and Azure's error code, and a message naming an invented blob. */
    private static BlobStorageException error(final int status, final String code) {
        final HttpHeaders headers = new HttpHeaders().set("x-ms-error-code", code);
        final HttpResponse response = new HttpResponse(new HttpRequest(HttpMethod.GET,
                "https://examplestorage.blob.core.windows.net/c/Example%20Person.txt")) {
            @Override
            public int getStatusCode() {
                return status;
            }

            @Override
            @SuppressWarnings("deprecation")
            public String getHeaderValue(final String name) {
                return headers.getValue(name);
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }

            @Override
            public Flux<ByteBuffer> getBody() {
                return Flux.empty();
            }

            @Override
            public Mono<byte[]> getBodyAsByteArray() {
                return Mono.empty();
            }

            @Override
            public Mono<String> getBodyAsString() {
                return Mono.empty();
            }

            @Override
            public Mono<String> getBodyAsString(final Charset charset) {
                return Mono.empty();
            }
        };
        return new BlobStorageException("Status code " + status + ", Example Person.txt", response, null);
    }

    @Test
    void etagsLoseTheirQuotesAndRegainThemInConditions() {
        assertEquals("0x8DC1234567890AB", AzureObjectStore.etag("\"0x8DC1234567890AB\""));
        assertEquals("0x8DC1234567890AB", AzureObjectStore.etag("0x8DC1234567890AB"));
        assertEquals("\"0x8DC1234567890AB\"", AzureObjectStore.quoted("0x8DC1234567890AB"));
        // Anything this store did not issue matches no blob.
        assertThrows(PreconditionFailedException.class, () -> AzureObjectStore.quoted("\"quoted\""));
        assertThrows(PreconditionFailedException.class, () -> AzureObjectStore.quoted(null));
        assertThrows(PreconditionFailedException.class, () -> AzureObjectStore.quoted(""));
    }

    @Test
    void failuresKeepOnlyTheStatusAndErrorCode() {
        assertInstanceOf(PreconditionFailedException.class,
                AzureObjectStore.translate("Write", error(412, "ConditionNotMet")));
        // Create-if-absent on an existing blob.
        assertInstanceOf(PreconditionFailedException.class,
                AzureObjectStore.translate("Write", error(409, "BlobAlreadyExists")));
        assertInstanceOf(ObjectNotFoundException.class, AzureObjectStore.translate("Read", error(404, "BlobNotFound")));
        final ObjectStoreException container = (ObjectStoreException) AzureObjectStore.translate("Read",
                error(404, "ContainerNotFound"));
        assertFalse(container.transientFailure());
        final ObjectStoreException denied = (ObjectStoreException) AzureObjectStore.translate("Read",
                error(403, "AuthorizationPermissionMismatch"));
        assertEquals("Read failed: 403 AuthorizationPermissionMismatch", denied.getMessage());
        assertFalse(denied.transientFailure());
        assertTrue(((ObjectStoreException) AzureObjectStore.translate("Write", error(503, "ServerBusy")))
                .transientFailure());
        assertTrue(((ObjectStoreException) AzureObjectStore.translate("Write", error(429, "")))
                .transientFailure());
        for (final int status : new int[]{403, 404, 409, 412, 503}) {
            assertFalse(AzureObjectStore.translate("Read", error(status, "X")).getMessage().contains("Example"));
        }
    }

    @Test
    void aNetworkFailureIsTransient() {
        final ObjectStoreException e = (ObjectStoreException) AzureObjectStore.failure("Read",
                new UncheckedIOException(new ConnectException("Connection refused")));
        assertTrue(e.transientFailure());
        assertEquals("Read failed: ConnectException", e.getMessage());
        assertFalse(((ObjectStoreException) AzureObjectStore.failure("Read", new IllegalStateException("x")))
                .transientFailure());
    }

    @Test
    void aKeysUriIsItsUrl() {
        final RunConfig.Store store = new RunConfig.Store("azure", null,
                "https://examplestorage.blob.core.windows.net/", false);
        assertEquals("https://examplestorage.blob.core.windows.net/output/a/b.txt",
                ObjectStores.uri(store, "output", "a/b.txt"));
    }

}
