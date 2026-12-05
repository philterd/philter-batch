/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import com.google.api.gax.paging.Page;
import com.google.auth.Credentials;
import com.google.cloud.NoCredentials;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Google Cloud Storage. An object's ETag here is its generation, which changes on every write: GCS's conditional
 * requests take a generation ({@code ifGenerationMatch}, with 0 for "no live object"), not an ETag. Credentials come
 * from the client it is given (Application Default Credentials in normal use, so GKE Workload Identity needs no
 * settings).
 */
public final class GcsObjectStore implements ObjectStore {

    /** The most sources one compose request takes. */
    static final int MAX_COMPOSE_SOURCES = 32;

    /** How many times a read retries when the object changes between reading its generation and its data. */
    private static final int READ_ATTEMPTS = 5;

    private final Storage storage;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public GcsObjectStore(final Storage storage) {
        this.storage = storage;
    }

    @Override
    public List<ObjectInfo> list(final String bucket, final String prefix) {
        try {
            final List<ObjectInfo> result = new ArrayList<>();
            final Page<Blob> page = storage.list(bucket, Storage.BlobListOption.prefix(prefix));
            for (final Blob blob : page.iterateAll()) {
                result.add(new ObjectInfo(blob.getName(), blob.getSize(), etag(blob)));
            }
            return result;
        } catch (final StorageException e) {
            throw translate("List", e);
        }
    }

    @Override
    public List<String> listPrefixes(final String bucket, final String prefix) {
        try {
            final List<String> result = new ArrayList<>();
            for (final Blob blob : storage.list(bucket, Storage.BlobListOption.prefix(prefix),
                    Storage.BlobListOption.currentDirectory()).iterateAll()) {
                if (blob.isDirectory()) {
                    result.add(blob.getName());
                }
            }
            return result;
        } catch (final StorageException e) {
            throw translate("List", e);
        }
    }

    @Override
    public Optional<StoredObject> get(final String bucket, final String key) {
        for (int attempt = 1; ; attempt++) {
            final Blob blob = live(bucket, key);
            if (blob == null) {
                return Optional.empty();
            }
            try {
                return Optional.of(new StoredObject(read(bucket, key, blob.getGeneration()), etag(blob), null));
            } catch (final PreconditionFailedException | ObjectNotFoundException e) {
                if (attempt == READ_ATTEMPTS) {
                    throw new ObjectStoreException("Get: the object kept changing while it was read.", null);
                }
            }
        }
    }

    /**
     * Checks the live generation, then reads the data of that generation, so the data is always the ETag's. (A read
     * with {@code ifGenerationMatch} would be one request, but the emulator the tests use ignores it on reads.)
     */
    @Override
    public StoredObject getIfMatch(final String bucket, final String key, final String etag) {
        final long generation = current(bucket, key, etag);
        // No time: a read's response time is not available from the client. Leases take it from writes.
        return new StoredObject(read(bucket, key, generation), etag, null);
    }

    /**
     * Reads the whole range before returning, so a changed or missing object is reported here, as the interface
     * says, rather than on the first read. Ranges are a segment of a file, which a worker reads whole anyway.
     */
    @Override
    public InputStream openRange(final String bucket, final String key, final String etag, final long start,
                                 final long endInclusive) {
        final long generation = current(bucket, key, etag);
        try (ReadChannel reader = storage.reader(BlobId.of(bucket, key, generation))) {
            reader.seek(start);
            reader.limit(endInclusive + 1);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            while (reader.read(buffer) >= 0) {
                buffer.flip();
                out.write(buffer.array(), 0, buffer.limit());
                buffer.clear();
            }
            return new ByteArrayInputStream(out.toByteArray());
        } catch (final StorageException e) {
            if (e.getCode() == 416) {
                return InputStream.nullInputStream();
            }
            throw changed(bucket, key, "Read", e);
        } catch (final IOException e) {
            final StorageException cause = storageCause(e);
            if (cause != null && cause.getCode() == 416) {
                return InputStream.nullInputStream();
            }
            if (cause != null) {
                throw changed(bucket, key, "Read", cause);
            }
            throw new ObjectStoreException("Read failed: " + e.getClass().getSimpleName(), null);
        }
    }

    /** The object's live metadata, or null. */
    private Blob live(final String bucket, final String key) {
        try {
            return storage.get(BlobId.of(bucket, key));
        } catch (final StorageException e) {
            throw translate("Get", e);
        }
    }

    /**
     * The ETag's generation, if it is the live one.
     * @throws PreconditionFailedException When the object has changed.
     * @throws ObjectNotFoundException When it does not exist.
     */
    private long current(final String bucket, final String key, final String etag) {
        final long generation = generation(etag);
        final Blob blob = live(bucket, key);
        if (blob == null) {
            throw new ObjectNotFoundException("Read: the object does not exist");
        }
        if (blob.getGeneration() != generation) {
            throw new PreconditionFailedException("Read: the object has changed");
        }
        return generation;
    }

    /** The data of one generation of the object. */
    private byte[] read(final String bucket, final String key, final long generation) {
        try {
            return storage.readAllBytes(BlobId.of(bucket, key, generation));
        } catch (final StorageException e) {
            throw changed(bucket, key, "Read", e);
        }
    }

    /**
     * A read of a generation that was found live failed: a 404 means it has been replaced since (or deleted, when
     * the object is gone too), not that the object is missing.
     */
    private RuntimeException changed(final String bucket, final String key, final String operation,
                                     final StorageException e) {
        if (e.getCode() == 404 && live(bucket, key) != null) {
            return new PreconditionFailedException(operation + ": the object has changed");
        }
        return translate(operation, e);
    }

    @Override
    public PutResult put(final String bucket, final String key, final byte[] data, final String contentType) {
        return write("Write", BlobId.of(bucket, key), data, contentType);
    }

    @Override
    public PutResult putIfAbsent(final String bucket, final String key, final byte[] data, final String contentType) {
        return write("Write", BlobId.of(bucket, key), data, contentType, Storage.BlobTargetOption.doesNotExist());
    }

    @Override
    public PutResult putIfMatch(final String bucket, final String key, final byte[] data, final String contentType,
                                final String etag) {
        final long generation = generation(etag);
        try {
            return write("Write", BlobId.of(bucket, key), data, contentType,
                    Storage.BlobTargetOption.generationMatch(generation));
        } catch (final ObjectNotFoundException e) {
            throw new PreconditionFailedException("Write: the object does not exist");
        }
    }

    private PutResult write(final String operation, final BlobId id, final byte[] data, final String contentType,
                            final Storage.BlobTargetOption... options) {
        try {
            final Blob blob = storage.create(BlobInfo.newBuilder(id).setContentType(contentType).build(), data,
                    options);
            return new PutResult(etag(blob), time(blob));
        } catch (final StorageException e) {
            throw translate(operation, e);
        }
    }

    @Override
    public void delete(final String bucket, final String key) {
        try {
            storage.delete(BlobId.of(bucket, key));
        } catch (final StorageException e) {
            throw translate("Delete", e);
        }
    }

    /**
     * Composes up to 32 sources in one request. More are composed 32 at a time into intermediate objects named
     * after the first source, which are composed in turn and then deleted, so the target is written once, whole.
     * Finalize composes from its staging area and clears it, intermediates included if a deletion here failed.
     */
    @Override
    public void compose(final String bucket, final String targetKey, final List<String> sourceKeys,
                        final String contentType) {
        if (sourceKeys.isEmpty()) {
            put(bucket, targetKey, new byte[0], contentType);
            return;
        }
        final List<String> intermediates = new ArrayList<>();
        try {
            List<String> level = sourceKeys;
            final String base = sourceKeys.getFirst() + ".compose-" + UUID.randomUUID() + "-";
            while (level.size() > MAX_COMPOSE_SOURCES) {
                final List<String> next = new ArrayList<>();
                for (int i = 0; i < level.size(); i += MAX_COMPOSE_SOURCES) {
                    final String intermediate = base + intermediates.size();
                    composeOnce(bucket, intermediate, level.subList(i, Math.min(level.size(),
                            i + MAX_COMPOSE_SOURCES)), contentType);
                    intermediates.add(intermediate);
                    next.add(intermediate);
                }
                level = next;
            }
            composeOnce(bucket, targetKey, level, contentType);
        } finally {
            for (final String intermediate : intermediates) {
                try {
                    delete(bucket, intermediate);
                } catch (final RuntimeException e) {
                    // Left for finalize, which clears the staging area the sources are in.
                }
            }
        }
    }

    private void composeOnce(final String bucket, final String targetKey, final List<String> sourceKeys,
                             final String contentType) {
        try {
            storage.compose(Storage.ComposeRequest.newBuilder().addSource(sourceKeys)
                    .setTarget(BlobInfo.newBuilder(BlobId.of(bucket, targetKey)).setContentType(contentType).build())
                    .build());
        } catch (final StorageException e) {
            // GCS answers a missing source with 404; check the sources rather than rely on the status alone.
            for (final String source : sourceKeys) {
                if (live(bucket, source) == null) {
                    throw new ObjectNotFoundException("Compose: a source does not exist");
                }
            }
            throw translate("Compose", e);
        }
    }

    /**
     * The {@code Date} header of a listing request to the bucket's JSON API. The client does not give a response's
     * headers, so this request is made directly, with the client's host and credentials. Listing needs only the
     * {@code storage.objects.list} permission the identities already have.
     */
    @Override
    public Instant serverTime(final String bucket) {
        final String host = storage.getOptions().getHost().replaceAll("/+$", "");
        final URI uri = URI.create(host + "/storage/v1/b/" + URLEncoder.encode(bucket, StandardCharsets.UTF_8)
                + "/o?maxResults=1&fields=kind");
        final HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        try {
            final Credentials credentials = storage.getOptions().getCredentials();
            if (credentials != null && !(credentials instanceof NoCredentials)) {
                for (final Map.Entry<String, List<String>> header : credentials.getRequestMetadata(uri).entrySet()) {
                    for (final String value : header.getValue()) {
                        request.header(header.getKey(), value);
                    }
                }
            }
            final HttpResponse<Void> response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 != 2) {
                throw new ObjectStoreException("Reading the store's time failed: " + response.statusCode(), null,
                        transientStatus(response.statusCode()));
            }
            final Instant date = response.headers().firstValue("Date").map(S3ObjectStore::parseDate).orElse(null);
            if (date == null) {
                throw new ObjectStoreException("The store sent no Date header, so it cannot be the lease clock.", null,
                        false);
            }
            return date;
        } catch (final IOException e) {
            throw new ObjectStoreException("Reading the store's time failed: " + e.getClass().getSimpleName(), null);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ObjectStoreException("Reading the store's time was interrupted.", null);
        }
    }

    @Override
    public void close() {
        http.close();
        try {
            storage.close();
        } catch (final Exception e) {
            // Nothing is left to do with it.
        }
    }

    private static String etag(final BlobInfo blob) {
        return String.valueOf(blob.getGeneration());
    }

    /** A generation from an ETag. Anything else was not issued by this store, so it matches no object. */
    static long generation(final String etag) {
        try {
            return Long.parseLong(etag);
        } catch (final NumberFormatException | NullPointerException e) {
            throw new PreconditionFailedException("The ETag is not a GCS generation");
        }
    }

    /** The write's time on the store's clock. */
    private static Instant time(final BlobInfo blob) {
        return blob.getUpdateTimeOffsetDateTime() == null ? null : blob.getUpdateTimeOffsetDateTime().toInstant();
    }

    private static StorageException storageCause(final Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof StorageException s) {
                return s;
            }
        }
        return null;
    }

    /** Server errors, throttling, and timeouts may pass; any other client error would repeat. */
    static boolean transientStatus(final int status) {
        return status >= 500 || status == 429 || status == 408;
    }

    /**
     * Maps a client failure to this package's exceptions, keeping only the status and reason: GCS's messages can
     * echo object names, and names can contain personal names.
     */
    static RuntimeException translate(final String operation, final StorageException e) {
        if (e.getCode() == 412) {
            return new PreconditionFailedException(operation + ": 412 " + reason(e));
        }
        if (e.getCode() == 404) {
            return new ObjectNotFoundException(operation + ": 404 " + reason(e));
        }
        if (e.getCode() <= 0) {
            // No response: the network's failure, or the client's own (such as missing credentials).
            return new ObjectStoreException(operation + " failed: " + rootClass(e), null,
                    S3ObjectStore.transientClientFailure(e.getCause()));
        }
        return new ObjectStoreException(operation + " failed: " + e.getCode() + " " + reason(e), null,
                transientStatus(e.getCode()));
    }

    private static String reason(final StorageException e) {
        return e.getReason() == null ? "" : e.getReason();
    }

    private static String rootClass(final Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName();
    }

}
