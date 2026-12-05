/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.store;

import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpAuthorization;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.util.BinaryData;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobProperties;
import com.azure.storage.blob.models.BlobRange;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.DeleteSnapshotsOptionType;
import com.azure.storage.blob.models.DownloadRetryOptions;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.azure.storage.blob.options.BlockBlobSimpleUploadOptions;
import com.azure.storage.blob.options.BlockBlobStageBlockFromUrlOptions;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.azure.storage.blob.specialized.BlockBlobClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Azure Blob Storage. A bucket is a container, and an ETag is the blob's ETag without its quotes. Conditional writes
 * use {@code If-None-Match: *} and {@code If-Match}. {@code compose} assembles the target from the sources' bytes
 * with Put Block From URL, server-side, and commits them with one Put Block List, so the target appears whole.
 *
 * <p>Put Block From URL reads each source with its own authorization: with a token credential (Microsoft Entra ID,
 * as {@code DefaultAzureCredential} gives on AKS), a bearer token for Azure Storage from that credential, so the
 * identity needs read on the sources, which it has; without one (a shared key, for Azurite in tests), a short-lived
 * read-only SAS for each source.</p>
 */
public final class AzureObjectStore implements ObjectStore {

    /** The most committed blocks a block blob takes. */
    static final int MAX_BLOCKS = 50_000;

    /** The largest range one Put Block From URL copies. */
    static final long MAX_BLOCK_BYTES = 4000L * 1024 * 1024;

    private static final String STORAGE_SCOPE = "https://storage.azure.com/.default";

    private final BlobServiceClient service;
    private final TokenCredential credential;
    private final long maxBlockBytes;
    private final int maxBlocks;

    /**
     * @param service The client, with its endpoint and credential.
     * @param credential The client's token credential, for compose's source authorization, or null when the client
     *                   uses a shared key (then each source gets a SAS).
     */
    public AzureObjectStore(final BlobServiceClient service, final TokenCredential credential) {
        this(service, credential, MAX_BLOCK_BYTES, MAX_BLOCKS);
    }

    /** With smaller limits, so tests can compose a source in several blocks and reach the block count's limit. */
    AzureObjectStore(final BlobServiceClient service, final TokenCredential credential, final long maxBlockBytes,
                     final int maxBlocks) {
        this.service = service;
        this.credential = credential;
        this.maxBlockBytes = maxBlockBytes;
        this.maxBlocks = maxBlocks;
    }

    private BlobContainerClient container(final String bucket) {
        return service.getBlobContainerClient(bucket);
    }

    private BlobClient blob(final String bucket, final String key) {
        return container(bucket).getBlobClient(key);
    }

    @Override
    public List<ObjectInfo> list(final String bucket, final String prefix) {
        try {
            final List<ObjectInfo> result = new ArrayList<>();
            for (final BlobItem item : container(bucket).listBlobs(new ListBlobsOptions().setPrefix(prefix), null)) {
                result.add(new ObjectInfo(item.getName(), item.getProperties().getContentLength(),
                        etag(item.getProperties().getETag())));
            }
            return result;
        } catch (final BlobStorageException e) {
            throw translate("List", e);
        } catch (final RuntimeException e) {
            throw failure("List", e);
        }
    }

    @Override
    public List<String> listPrefixes(final String bucket, final String prefix) {
        try {
            final List<String> result = new ArrayList<>();
            for (final BlobItem item : container(bucket).listBlobsByHierarchy("/",
                    new ListBlobsOptions().setPrefix(prefix), null)) {
                if (Boolean.TRUE.equals(item.isPrefix())) {
                    result.add(item.getName());
                }
            }
            return result;
        } catch (final BlobStorageException e) {
            throw translate("List", e);
        } catch (final RuntimeException e) {
            throw failure("List", e);
        }
    }

    @Override
    public Optional<StoredObject> get(final String bucket, final String key) {
        try {
            return Optional.of(download(bucket, key, null));
        } catch (final ObjectNotFoundException e) {
            return Optional.empty();
        }
    }

    @Override
    public StoredObject getIfMatch(final String bucket, final String key, final String etag) {
        return download(bucket, key, new BlobRequestConditions().setIfMatch(quoted(etag)));
    }

    /** One GET, so the data and the ETag are of the same version. */
    private StoredObject download(final String bucket, final String key, final BlobRequestConditions conditions) {
        try {
            final var response = blob(bucket, key).downloadContentWithResponse(new DownloadRetryOptions(), conditions,
                    null, Context.NONE);
            return new StoredObject(response.getValue().toBytes(),
                    etag(response.getDeserializedHeaders().getETag()), date(response.getHeaders()));
        } catch (final BlobStorageException e) {
            throw translate("Read", e);
        } catch (final RuntimeException e) {
            throw failure("Read", e);
        }
    }

    /**
     * Reads the whole range before returning, so a changed or missing object is reported here, as the interface
     * says, rather than on the first read. A range starting at or past the end is empty.
     */
    @Override
    public InputStream openRange(final String bucket, final String key, final String etag, final long start,
                                 final long endInclusive) {
        if (endInclusive < start) {
            return InputStream.nullInputStream();
        }
        try {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            blob(bucket, key).downloadStreamWithResponse(out, new BlobRange(start, endInclusive - start + 1),
                    new DownloadRetryOptions(), new BlobRequestConditions().setIfMatch(quoted(etag)), false, null,
                    Context.NONE);
            return new ByteArrayInputStream(out.toByteArray());
        } catch (final BlobStorageException e) {
            if (e.getStatusCode() == 416) {
                return InputStream.nullInputStream();
            }
            throw translate("Read", e);
        } catch (final RuntimeException e) {
            throw failure("Read", e);
        }
    }

    @Override
    public PutResult put(final String bucket, final String key, final byte[] data, final String contentType) {
        return upload(bucket, key, data, contentType, null);
    }

    @Override
    public PutResult putIfAbsent(final String bucket, final String key, final byte[] data, final String contentType) {
        return upload(bucket, key, data, contentType, new BlobRequestConditions().setIfNoneMatch("*"));
    }

    @Override
    public PutResult putIfMatch(final String bucket, final String key, final byte[] data, final String contentType,
                                final String etag) {
        try {
            return upload(bucket, key, data, contentType, new BlobRequestConditions().setIfMatch(quoted(etag)));
        } catch (final ObjectNotFoundException e) {
            throw new PreconditionFailedException("Write: the object does not exist");
        }
    }

    private PutResult upload(final String bucket, final String key, final byte[] data, final String contentType,
                             final BlobRequestConditions conditions) {
        try {
            final var response = blob(bucket, key).getBlockBlobClient().uploadWithResponse(
                    new BlockBlobSimpleUploadOptions(BinaryData.fromBytes(data))
                            .setHeaders(new BlobHttpHeaders().setContentType(contentType))
                            .setRequestConditions(conditions), null, Context.NONE);
            return new PutResult(etag(response.getValue().getETag()), date(response.getHeaders()));
        } catch (final BlobStorageException e) {
            throw translate("Write", e);
        } catch (final RuntimeException e) {
            throw failure("Write", e);
        }
    }

    @Override
    public void delete(final String bucket, final String key) {
        try {
            blob(bucket, key).deleteIfExistsWithResponse(DeleteSnapshotsOptionType.INCLUDE, null, null, Context.NONE);
        } catch (final BlobStorageException e) {
            throw translate("Delete", e);
        } catch (final RuntimeException e) {
            throw failure("Delete", e);
        }
    }

    /**
     * Stages each source as one or more blocks of the target, copied server-side from the source (Put Block From
     * URL, at most {@link #MAX_BLOCK_BYTES} each), then commits them in order with one Put Block List. Until the
     * commit the target is unchanged, so it appears whole. Empty sources add no block. Block IDs carry a random
     * prefix per compose, so a concurrent compose of the same target cannot commit this one's blocks; blocks left
     * uncommitted are discarded by the commit or by Azure after a week.
     * @throws ObjectNotFoundException When a source does not exist.
     * @throws ObjectStoreException When the target would need more blocks than one blob takes ({@link #MAX_BLOCKS}).
     */
    @Override
    public void compose(final String bucket, final String targetKey, final List<String> sourceKeys,
                        final String contentType) {
        final List<long[]> ranges = new ArrayList<>();
        final List<BlobClient> sources = new ArrayList<>();
        for (final String key : sourceKeys) {
            final BlobClient source = blob(bucket, key);
            final long size = size(source);
            for (long offset = 0; offset < size; offset += maxBlockBytes) {
                ranges.add(new long[]{sources.size(), offset, Math.min(maxBlockBytes, size - offset)});
            }
            sources.add(source);
        }
        if (ranges.size() > maxBlocks) {
            throw new ObjectStoreException("Compose: the target would take " + ranges.size() + " blocks, more than "
                    + "the " + maxBlocks + " Azure allows in one blob; use larger segments or parts.", null, false);
        }
        final String attempt = UUID.randomUUID().toString().substring(0, 8);
        final BlockBlobClient target = blob(bucket, targetKey).getBlockBlobClient();
        final List<String> ids = new ArrayList<>();
        final String token = credential == null ? null : token();
        try {
            for (final long[] range : ranges) {
                final BlobClient source = sources.get((int) range[0]);
                final String id = Base64.getEncoder().encodeToString(String.format("%s-%08d", attempt, ids.size())
                        .getBytes(StandardCharsets.US_ASCII));
                final BlockBlobStageBlockFromUrlOptions options = new BlockBlobStageBlockFromUrlOptions(id,
                        token == null ? sasUrl(source) : source.getBlobUrl())
                        .setSourceRange(new BlobRange(range[1], range[2]));
                if (token != null) {
                    options.setSourceAuthorization(new HttpAuthorization("Bearer", token));
                }
                target.stageBlockFromUrlWithResponse(options, null, Context.NONE);
                ids.add(id);
            }
            target.commitBlockListWithResponse(new BlockBlobCommitBlockListOptions(ids)
                    .setHeaders(new BlobHttpHeaders().setContentType(contentType)), null, Context.NONE);
        } catch (final BlobStorageException e) {
            // A source deleted after its size was read.
            if (e.getStatusCode() == 404 || BlobErrorCode.CANNOT_VERIFY_COPY_SOURCE.equals(e.getErrorCode())) {
                for (final BlobClient source : sources) {
                    if (!exists(source)) {
                        throw new ObjectNotFoundException("Compose: a source does not exist");
                    }
                }
            }
            throw translate("Compose", e);
        } catch (final RuntimeException e) {
            throw failure("Compose", e);
        }
    }

    /** A source's size. */
    private static long size(final BlobClient source) {
        try {
            final BlobProperties properties = source.getProperties();
            return properties.getBlobSize();
        } catch (final BlobStorageException e) {
            if (e.getStatusCode() == 404) {
                throw new ObjectNotFoundException("Compose: a source does not exist");
            }
            throw translate("Compose", e);
        } catch (final RuntimeException e) {
            throw failure("Compose", e);
        }
    }

    private static boolean exists(final BlobClient blob) {
        try {
            return blob.exists();
        } catch (final RuntimeException e) {
            return true;
        }
    }

    /** A bearer token for Azure Storage, for Put Block From URL's source authorization. */
    private String token() {
        try {
            return credential.getTokenSync(new TokenRequestContext().addScopes(STORAGE_SCOPE)).getToken();
        } catch (final RuntimeException e) {
            throw new ObjectStoreException("Compose: could not get a token for Azure Storage: "
                    + e.getClass().getSimpleName(), null, false);
        }
    }

    /** The source's URL with a read-only SAS valid for an hour, signed with the client's shared key. */
    private static String sasUrl(final BlobClient source) {
        final String sas = source.generateSas(new BlobServiceSasSignatureValues(OffsetDateTime.now().plusHours(1),
                new BlobSasPermission().setReadPermission(true)));
        return source.getBlobUrl() + "?" + sas;
    }

    /**
     * The {@code Date} header of a request for the container's properties, which needs only the read access every
     * identity has on its containers.
     */
    @Override
    public Instant serverTime(final String bucket) {
        final HttpHeaders headers;
        try {
            headers = container(bucket).getPropertiesWithResponse(null, null, Context.NONE).getHeaders();
        } catch (final BlobStorageException e) {
            throw translate("Reading the store's time", e);
        } catch (final RuntimeException e) {
            throw failure("Reading the store's time", e);
        }
        final Instant date = date(headers);
        if (date == null) {
            throw new ObjectStoreException("The store sent no Date header, so it cannot be the lease clock.", null,
                    false);
        }
        return date;
    }

    private static Instant date(final HttpHeaders headers) {
        final String value = headers == null ? null : headers.getValue(HttpHeaderName.DATE);
        return value == null ? null : S3ObjectStore.parseDate(value);
    }

    /** An ETag without its quotes, as listings and responses give it with and without them. */
    static String etag(final String etag) {
        if (etag == null) {
            return null;
        }
        return etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"")
                ? etag.substring(1, etag.length() - 1) : etag;
    }

    /** An ETag for a condition header. */
    static String quoted(final String etag) {
        if (etag == null || etag.isEmpty() || etag.contains("\"")) {
            throw new PreconditionFailedException("The ETag is not an Azure ETag");
        }
        return "\"" + etag + "\"";
    }

    /** Server errors, throttling, and timeouts may pass; any other client error would repeat. */
    static boolean transientStatus(final int status) {
        return status >= 500 || status == 429 || status == 408;
    }

    /**
     * Maps a service error to this package's exceptions, keeping only the status and Azure's error code: messages
     * can carry a blob's name, and names can contain personal names. Create-if-absent on an existing blob is 409
     * {@code BlobAlreadyExists}.
     */
    static RuntimeException translate(final String operation, final BlobStorageException e) {
        final int status = e.getStatusCode();
        final String code = e.getErrorCode() == null ? "" : e.getErrorCode().toString();
        if (status == 412 || BlobErrorCode.BLOB_ALREADY_EXISTS.equals(e.getErrorCode())) {
            return new PreconditionFailedException(operation + ": " + status + " " + code);
        }
        if (BlobErrorCode.CONTAINER_NOT_FOUND.equals(e.getErrorCode())) {
            return new ObjectStoreException(operation + " failed: 404 ContainerNotFound (the container does not "
                    + "exist)", null, false);
        }
        if (status == 404) {
            return new ObjectNotFoundException(operation + ": 404 " + code);
        }
        return new ObjectStoreException(operation + " failed: " + status + " " + code, null, transientStatus(status));
    }

    /** A failure without a response: the network's (transient), or the client's own, such as missing credentials. */
    static RuntimeException failure(final String operation, final RuntimeException e) {
        if (e instanceof ObjectStoreException) {
            return e;
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return new ObjectStoreException(operation + " failed: " + root.getClass().getSimpleName(), null,
                S3ObjectStore.transientClientFailure(e));
    }

    @Override
    public void close() {
        // The client holds no resources of its own beyond the shared HTTP client.
    }

}
