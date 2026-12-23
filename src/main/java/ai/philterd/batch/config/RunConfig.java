/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.config;

import ai.philterd.batch.run.DocumentType;
import com.fasterxml.jackson.annotation.JsonValue;

import java.nio.charset.Charset;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A run's configuration, read from YAML. Every setting but the run ID, the input and output locations, and the
 * policy has a default. See {@code docs/docs/configuration.md}.
 */
public record RunConfig(
        String runId,
        Store store,
        Location input,
        Output output,
        String policy,
        String modelsDirectory,
        List<String> policyFilesDirectories,
        PlainText plainText,
        InputTypes inputTypes,
        Inventory inventory,
        Lease lease,
        Worker worker,
        Sample sample,
        ReleaseGate releaseGate,
        Quarantine quarantine,
        Pseudonymization pseudonymization,
        RetryOf retryOf) {

    public RunConfig {
        store = store == null ? new Store(null, null, null, null) : store;
        output = output == null ? new Output(null, null, null) : output;
        modelsDirectory = modelsDirectory == null ? "/opt/philter-batch/models" : modelsDirectory;
        policyFilesDirectories = policyFilesDirectories == null ? List.of() : List.copyOf(policyFilesDirectories);
        plainText = plainText == null ? new PlainText(null, null) : plainText;
        inputTypes = inputTypes == null ? new InputTypes(null, null, null) : inputTypes;
        inventory = inventory == null ? new Inventory(null, null, null, null, null) : inventory;
        lease = lease == null ? new Lease(null, null, null, null, null, null) : lease;
        worker = worker == null ? new Worker(null, null, null, null, null, null) : worker;
        sample = sample == null ? new Sample(null, null, null, null, null, null) : sample;
        releaseGate = releaseGate == null ? new ReleaseGate(null) : releaseGate;
        quarantine = quarantine == null ? new Quarantine(null) : quarantine;
        pseudonymization = pseudonymization == null ? new Pseudonymization(null, null) : pseudonymization;
    }

    /** The extensions of a type: {@code plain_text.extensions} for plain text, else its configured or default ones. */
    public List<String> extensions(final DocumentType type) {
        return type == DocumentType.TEXT ? plainText.extensions()
                : inputTypes.extensions().getOrDefault(type.json(), type.defaultExtensions());
    }

    /** This configuration with the worker's settings replaced, for the per-pod settings a deployment sets. */
    public RunConfig withWorker(final Worker replacement) {
        return new RunConfig(runId, store, input, output, policy, modelsDirectory, policyFilesDirectories, plainText,
                inputTypes, inventory, lease, replacement, sample, releaseGate, quarantine, pseudonymization, retryOf);
    }

    /** This configuration with the store and output location replaced. */
    public RunConfig withLocation(final Store newStore, final Output newOutput) {
        return new RunConfig(runId, newStore, input, newOutput, policy, modelsDirectory, policyFilesDirectories,
                plainText, inputTypes, inventory, lease, worker, sample, releaseGate, quarantine, pseudonymization,
                retryOf);
    }

    /**
     * Makes this run a retry of a finished run: its inventory is that run's quarantined entries instead of a listing
     * of the input. Absent for an ordinary run.
     * @param runId The finished run, in the same output location.
     * @param reasons Only entries quarantined for these reason codes; empty for every reason.
     */
    public record RetryOf(String runId, List<String> reasons) {
        public RetryOf {
            reasons = reasons == null ? List.of() : List.copyOf(new java.util.TreeSet<>(reasons));
        }
    }

    /**
     * The sample gate: a sample of the input is redacted first, and the rest waits until a person approves it.
     * @param enabled Whether there is a sample and a gate. On by default.
     * @param size The most entries in the sample.
     * @param seed The seed of the random choice; by default derived from the run ID, so a rerun picks the same.
     * @param reportMaxChars The most characters of each sampled entry's text shown in the HTML report.
     * @param pricePerWorkerHour The price of one worker pod for an hour; when set, the report estimates the cost.
     * @param currency The currency of the price, as shown in the report.
     */
    public record Sample(Boolean enabled, Integer size, Long seed, Integer reportMaxChars, Double pricePerWorkerHour,
                         String currency) {
        public Sample {
            enabled = enabled == null || enabled;
            size = size == null ? 50 : size;
            reportMaxChars = reportMaxChars == null ? 20_000 : reportMaxChars;
            currency = currency == null ? "USD" : currency;
        }
    }

    /**
     * The secret that keys {@code FPE_ENCRYPT_REPLACE}, {@code CRYPTO_REPLACE}, {@code HMAC_SHA256_REPLACE}, and a date
     * filter's {@code shiftKey}: one random value of at least 32 bytes, from which the keys are derived. A policy never
     * holds a key. It is an AWS Secrets Manager secret ({@code secretArn}), a Google Secret Manager secret
     * ({@code gcpSecret}), an Azure Key Vault secret ({@code azureSecret}), or, for a deployment outside the clouds, a
     * Kubernetes Secret mounted into the pods ({@code kubernetesSecret}): one of the four. None: a policy using those strategies is refused.
     * @param secretArn The Secrets Manager secret's ARN.
     * @param endpoint The secrets service's endpoint instead of the cloud's, for testing.
     * @param kubernetesSecret The Kubernetes Secret's name, which holds one key per version and {@code current}.
     * @param directory Where the Kubernetes Secret is mounted; {@link #DEFAULT_DIRECTORY} when unset.
     * @param gcpSecret The Secret Manager secret's resource name, {@code projects/PROJECT/secrets/SECRET}.
     * @param azureSecret The Key Vault secret's identifier without a version,
     *                    {@code https://VAULT.vault.azure.net/secrets/NAME}.
     */
    public record Pseudonymization(String secretArn, String endpoint, String kubernetesSecret, String directory,
                                   String gcpSecret, String azureSecret) {

        /** Where the Helm chart mounts the Kubernetes Secret. */
        public static final String DEFAULT_DIRECTORY = "/var/run/philter-batch/pseudonymization";

        public Pseudonymization {
            if (kubernetesSecret != null && kubernetesSecret.isBlank()) {
                kubernetesSecret = null;
            }
            if (gcpSecret != null && gcpSecret.isBlank()) {
                gcpSecret = null;
            }
            if (azureSecret != null && azureSecret.isBlank()) {
                azureSecret = null;
            }
            directory = kubernetesSecret != null && (directory == null || directory.isBlank()) ? DEFAULT_DIRECTORY
                    : directory;
        }

        /** A Secrets Manager secret. */
        public Pseudonymization(final String secretArn, final String endpoint) {
            this(secretArn, endpoint, null, null, null, null);
        }

        /** A Secrets Manager secret or a Kubernetes Secret. */
        public Pseudonymization(final String secretArn, final String endpoint, final String kubernetesSecret,
                                final String directory) {
            this(secretArn, endpoint, kubernetesSecret, directory, null, null);
        }

        /** A Secrets Manager secret, a Kubernetes Secret, or a Secret Manager secret. */
        public Pseudonymization(final String secretArn, final String endpoint, final String kubernetesSecret,
                                final String directory, final String gcpSecret) {
            this(secretArn, endpoint, kubernetesSecret, directory, gcpSecret, null);
        }

        public boolean configured() {
            return aws() || kubernetes() || gcp() || azure();
        }

        /** Whether the secret is in Secrets Manager. */
        public boolean aws() {
            return secretArn != null && !secretArn.isBlank();
        }

        /** Whether the secret is a Kubernetes Secret. */
        public boolean kubernetes() {
            return kubernetesSecret != null;
        }

        /** Whether the secret is in Google Secret Manager. */
        public boolean gcp() {
            return gcpSecret != null;
        }

        /** Whether the secret is in Azure Key Vault. */
        public boolean azure() {
            return azureSecret != null;
        }

        /** The secret, for messages: its ARN, its Secret Manager name, its Key Vault identifier, or the Kubernetes Secret's name. */
        public String describe() {
            return aws() ? secretArn : gcp() ? gcpSecret : azure() ? azureSecret : "Kubernetes Secret " + kubernetesSecret;
        }

        /** The region in the ARN. */
        public String region() {
            return secretArn.split(":", 6)[3];
        }
    }

    /**
     * The release gate: after finalize, the run waits until a person approves its output.
     * @param enabled On by default.
     */
    public record ReleaseGate(Boolean enabled) {
        public ReleaseGate {
            enabled = enabled == null || enabled;
        }
    }

    /**
     * The quarantine limit: when more of a run's entries than this are quarantined, the release gate refuses a plain
     * approval, and without a release gate the run ends with exit code 6.
     * @param maxPercent Quarantined entries as a percentage of all entries, from 0 to 100. 5 by default.
     */
    public record Quarantine(Double maxPercent) {
        public Quarantine {
            maxPercent = maxPercent == null ? 5.0 : maxPercent;
        }

        /** Whether {@code quarantined} of {@code entries} is above the limit. */
        public boolean exceeded(final long quarantined, final long entries) {
            return entries > 0 && percent(quarantined, entries) > maxPercent;
        }

        public static double percent(final long quarantined, final long entries) {
            return entries == 0 ? 0 : 100.0 * quarantined / entries;
        }
    }

    /**
     * The object store. Each type takes its own settings, and {@code ConfigLoader} checks them.
     * @param type One of {@link #TYPES}: {@code s3}, the default, for Amazon S3 or an S3-compatible store, or
     *             {@code gcs}, for Google Cloud Storage.
     * @param region S3: the region; the SDK's default when unset.
     * @param endpoint S3: an S3-compatible endpoint, such as MinIO's, instead of AWS's. GCS: an endpoint instead of
     *                 Google's, such as a Private Service Connect endpoint.
     * @param pathStyle S3: path-style addressing, which S3-compatible stores usually need.
     */
    public record Store(String type, String region, String endpoint, Boolean pathStyle) {

        /** The store types, each built by {@code ObjectStores}. */
        public static final List<String> TYPES = List.of("s3", "gcs", "azure");

        public Store {
            type = type == null ? "s3" : type.toLowerCase(Locale.ROOT);
            pathStyle = pathStyle != null && pathStyle;
        }
    }

    /** A bucket and a key prefix in it. The prefix may be empty. */
    public record Location(String bucket, String prefix) {
        public Location {
            prefix = prefix == null ? "" : prefix;
        }
    }

    /** What a run writes. */
    public enum OutputMode {
        /** Redacted text as JSONL records. */
        TEXT,
        /** A redacted file of the same type as each input. */
        DOCUMENT,
        /** Both, from one detection pass. */
        BOTH;

        public boolean text() {
            return this != DOCUMENT;
        }

        public boolean document() {
            return this != TEXT;
        }

        @JsonValue
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Where and what a run writes. Everything goes under {@code <prefix>runs/<run_id>/}. */
    public record Output(String bucket, String prefix, OutputMode mode) {
        public Output {
            prefix = prefix == null ? "" : prefix;
            mode = mode == null ? OutputMode.TEXT : mode;
        }
    }

    /**
     * Which input objects are plain text, and how they are decoded.
     * @param extensions File extensions, without the dot, compared ignoring case. Every other object is skipped.
     * @param charset The input's character set. A file that does not decode in it is quarantined.
     */
    public record PlainText(List<String> extensions, String charset) {
        public static final List<String> DEFAULT_EXTENSIONS = List.of("txt", "md", "log");

        public PlainText {
            extensions = extensions == null ? DEFAULT_EXTENSIONS
                    : extensions.stream().map(e -> e.toLowerCase(Locale.ROOT).replaceFirst("^\\.", "")).toList();
            charset = charset == null ? "UTF-8" : charset;
        }

        public Charset charsetValue() {
            return Charset.forName(charset);
        }
    }

    /**
     * The input types a run redacts, beyond plain text. See {@code docs/docs/configuration.md}.
     * @param handled The types redacted, by name ({@code text}, {@code csv}, {@code pdf}, {@code docx}, {@code xlsx},
     *                {@code rtf}, {@code email}). Plain text only by default.
     * @param extensions Extensions per type other than {@code text}, replacing that type's defaults. Plain text's
     *                   are {@code plain_text.extensions}.
     * @param maxDocumentBytes Files of a type other than plain text larger than this are skipped. They are read
     *                         whole, unlike plain text, which is split into segments.
     */
    public record InputTypes(List<String> handled, Map<String, List<String>> extensions, Long maxDocumentBytes) {
        public InputTypes {
            handled = handled == null ? List.of(DocumentType.TEXT.json())
                    : handled.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
            final Map<String, List<String>> normalized = new TreeMap<>();
            if (extensions != null) {
                extensions.forEach((type, list) -> normalized.put(type.toLowerCase(Locale.ROOT), list == null
                        ? List.of() : list.stream().map(e -> e.toLowerCase(Locale.ROOT).replaceFirst("^\\.", "")).toList()));
            }
            extensions = Collections.unmodifiableMap(normalized);
            maxDocumentBytes = maxDocumentBytes == null ? 256L * 1024 * 1024 : maxDocumentBytes;
        }

        /** The handled types, in a fixed order. Names that are not types are left out; validation refuses them. */
        public Set<DocumentType> types() {
            final Set<DocumentType> types = EnumSet.noneOf(DocumentType.class);
            handled.forEach(name -> DocumentType.of(name).ifPresent(types::add));
            return types;
        }

        /** Whether any handled type is not plain text. */
        public boolean beyondPlainText() {
            return types().stream().anyMatch(t -> t != DocumentType.TEXT);
        }
    }

    /**
     * How the input is divided into shards.
     * @param shardTargetBytes The input bytes per shard.
     * @param maxEntriesPerShard The most files or segments per shard, which bounds a shard's progress object.
     * @param segmentBytes Files larger than this are split into segments of about this size, at line breaks.
     * @param maxFileBytes Files larger than this are skipped.
     * @param maxLineBytes The longest line a segment may end with; a longer one quarantines the segment.
     */
    public record Inventory(Long shardTargetBytes, Integer maxEntriesPerShard, Long segmentBytes, Long maxFileBytes,
                            Long maxLineBytes) {
        public Inventory {
            shardTargetBytes = shardTargetBytes == null ? 128L * 1024 * 1024 : shardTargetBytes;
            maxEntriesPerShard = maxEntriesPerShard == null ? 10_000 : maxEntriesPerShard;
            segmentBytes = segmentBytes == null ? 16L * 1024 * 1024 : segmentBytes;
            maxFileBytes = maxFileBytes == null ? 50L * 1024 * 1024 * 1024 : maxFileBytes;
            maxLineBytes = maxLineBytes == null ? 16L * 1024 * 1024 : maxLineBytes;
        }
    }

    /**
     * Shard leases, timed by the store's clock.
     * @param initialSeconds The first lease on a shard. Each takeover after an expiry doubles it.
     * @param maxSeconds The longest lease.
     * @param renewSeconds How often a holder renews.
     * @param expiryGraceSeconds How long past its expiry a claim must be before it is taken over, to absorb the
     *                           one-second resolution of the {@code Date} header.
     * @param maxClockSkewSeconds The largest difference between this process's clock and the store's that is
     *                            accepted. Leases use the store's clock either way; a larger difference is
     *                            refused as a sign of a misconfigured node.
     * @param poisonAttempts A shard whose cursor does not move across this many expired leases has the file at
     *                       its cursor quarantined.
     */
    public record Lease(Integer initialSeconds, Integer maxSeconds, Integer renewSeconds, Integer expiryGraceSeconds,
                        Integer maxClockSkewSeconds, Integer poisonAttempts) {
        public Lease {
            initialSeconds = initialSeconds == null ? 600 : initialSeconds;
            maxSeconds = maxSeconds == null ? 86_400 : maxSeconds;
            renewSeconds = renewSeconds == null ? 30 : renewSeconds;
            expiryGraceSeconds = expiryGraceSeconds == null ? 5 : expiryGraceSeconds;
            maxClockSkewSeconds = maxClockSkewSeconds == null ? 300 : maxClockSkewSeconds;
            poisonAttempts = poisonAttempts == null ? 3 : poisonAttempts;
        }
    }

    /**
     * The worker.
     * @param threads Shards processed at once in one process.
     * @param onnxThreads ONNX Runtime's intra-op threads per model call. Defaults to the processors divided by
     *                    {@code threads}, so the threads do not oversubscribe the CPUs.
     * @param flushBytes Buffered JSONL output that triggers an upload of a part and a progress write.
     * @param flushSeconds The longest time between progress writes while a shard is processed.
     * @param fileTimeoutSeconds The longest redaction of one file or segment; a longer one is quarantined.
     * @param shutdownGraceSeconds How long, after SIGTERM, the worker waits for the current files to finish.
     */
    public record Worker(Integer threads, Integer onnxThreads, Long flushBytes, Integer flushSeconds,
                         Integer fileTimeoutSeconds, Integer shutdownGraceSeconds) {
        public Worker {
            threads = threads == null ? Math.max(1, Runtime.getRuntime().availableProcessors() / 2) : threads;
            onnxThreads = onnxThreads == null ? Math.max(1, Runtime.getRuntime().availableProcessors() / threads)
                    : onnxThreads;
            flushBytes = flushBytes == null ? 8L * 1024 * 1024 : flushBytes;
            flushSeconds = flushSeconds == null ? 60 : flushSeconds;
            fileTimeoutSeconds = fileTimeoutSeconds == null ? 600 : fileTimeoutSeconds;
            shutdownGraceSeconds = shutdownGraceSeconds == null ? 25 : shutdownGraceSeconds;
        }
    }

}
