/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.config;

import ai.philterd.batch.run.DocumentType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads and checks a run's YAML configuration. */
public final class ConfigLoader {

    /** A run ID: letters, digits, dots, underscores, and hyphens, starting with a letter or digit. */
    public static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    /** An extension in plain_text.extensions. */
    public static final Pattern EXTENSION = Pattern.compile("[a-z0-9]{1,10}");

    private static final ObjectMapper YAML = JsonMapper.builder(new YAMLFactory())
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .build();

    private ConfigLoader() {
    }

    public static RunConfig load(final Path path) {
        try {
            return parse(Files.readString(path));
        } catch (final IOException e) {
            throw new ConfigException("Could not read the configuration file: " + e.getMessage(), e);
        }
    }

    public static RunConfig parse(final String yaml) {
        final RunConfig config;
        try {
            config = YAML.readValue(yaml, RunConfig.class);
        } catch (final IOException e) {
            throw invalid(e);
        }
        if (config == null) {
            throw new ConfigException("The configuration is empty.");
        }
        validate(config);
        return config;
    }

    /**
     * Settings a deployment sets for each pod, which a run's stored configuration must leave out. {@code policy} is
     * stored beside the configuration instead.
     */
    static final List<String> SET_BY_DEPLOYMENT = List.of("/policy", "/worker/threads", "/worker/onnx_threads",
            "/worker/shutdown_grace_seconds");

    /**
     * A run's configuration as stored in a deployment ({@code config/run.yaml}): the deployment's store and output
     * location fill in what the configuration leaves out, and must equal what it gives.
     */
    public static RunConfig parseStored(final String yaml, final Deployment deployment) {
        final JsonNode tree;
        try {
            tree = YAML.readTree(yaml);
        } catch (final IOException e) {
            throw invalid(e);
        }
        if (tree == null || tree.isMissingNode() || tree.isNull()) {
            throw new ConfigException("The configuration is empty.");
        }
        if (!tree.isObject()) {
            throw new ConfigException("The configuration must be a YAML mapping.");
        }
        final ObjectNode node = (ObjectNode) tree;
        for (final String pointer : SET_BY_DEPLOYMENT) {
            if (!node.at(pointer).isMissingNode()) {
                throw new ConfigException(pointer.substring(1).replace('/', '.') + " is set by the deployment, not by "
                        + "the run's configuration: " + (pointer.equals("/policy")
                        ? "store the policy with set-policy." : "remove it (the Helm chart's workers values set it)."));
            }
        }
        if (!node.has("store")) {
            node.set("store", YAML.valueToTree(deployment.store()));
        }
        final JsonNode output = node.get("output");
        final ObjectNode out = output instanceof ObjectNode o ? o : node.putObject("output");
        if (output != null && !output.isObject() && !output.isNull()) {
            throw new ConfigException("output must be a mapping.");
        }
        if (!out.has("bucket")) {
            out.put("bucket", deployment.output().bucket());
        }
        if (!out.has("prefix")) {
            out.put("prefix", deployment.output().prefix());
        }
        if (!node.has("pseudonymization")) {
            node.set("pseudonymization", YAML.valueToTree(deployment.pseudonymization()));
        }
        final RunConfig config;
        try {
            config = YAML.treeToValue(node, RunConfig.class);
        } catch (final IOException e) {
            throw invalid(e);
        }
        validate(config);
        if (!config.store().equals(deployment.store())) {
            throw new ConfigException("store differs from the deployment's store; leave it out of the configuration.");
        }
        if (!config.output().bucket().equals(deployment.output().bucket())
                || !config.output().prefix().equals(deployment.output().prefix())) {
            throw new ConfigException("output.bucket and output.prefix differ from the deployment's ("
                    + deployment.output().bucket() + ", " + deployment.output().prefix() + "); leave them out.");
        }
        if (!config.pseudonymization().equals(deployment.pseudonymization())) {
            throw new ConfigException("pseudonymization differs from the deployment's; leave it out of the "
                    + "configuration (the Helm chart's pseudonymization values set it).");
        }
        return config;
    }

    /** Reads and checks a deployment file. */
    public static Deployment loadDeployment(final Path path) {
        final Deployment deployment;
        try {
            deployment = YAML.readValue(Files.readString(path), Deployment.class);
        } catch (final IOException e) {
            throw new ConfigException("The deployment file " + path + " is not valid: "
                    + (e instanceof JsonProcessingException j ? j.getOriginalMessage() : e.getMessage()), e);
        }
        if (deployment == null || deployment.output() == null || blank(deployment.output().bucket())) {
            throw new ConfigException("The deployment file " + path + " needs output.bucket.");
        }
        validateStore("The deployment's store", deployment.store());
        validateContainer("The deployment's output.bucket", deployment.store(), deployment.output().bucket());
        validatePseudonymization("The deployment's pseudonymization", deployment.pseudonymization(), deployment.store());
        return deployment;
    }

    private static ConfigException invalid(final IOException e) {
        return new ConfigException("The configuration is not valid: "
                + (e instanceof JsonProcessingException j ? j.getOriginalMessage() : e.getMessage()), e);
    }

    public static void validate(final RunConfig c) {
        if (c.runId() == null || !RUN_ID.matcher(c.runId()).matches()) {
            throw new ConfigException("run_id is required: letters, digits, '.', '_', and '-', up to 64 characters.");
        }
        validateStore("store", c.store());
        if (c.input() == null || blank(c.input().bucket())) {
            throw new ConfigException("input.bucket is required.");
        }
        if (blank(c.output().bucket())) {
            throw new ConfigException("output.bucket is required.");
        }
        validateContainer("input.bucket", c.store(), c.input().bucket());
        validateContainer("output.bucket", c.store(), c.output().bucket());
        if (c.input().bucket().equals(c.output().bucket())
                && (c.input().prefix().startsWith(c.output().prefix()) || c.output().prefix().startsWith(c.input().prefix()))) {
            throw new ConfigException("The input and output prefixes overlap in one bucket, so a run would read its own output.");
        }
        if (c.plainText().extensions().isEmpty()) {
            throw new ConfigException("plain_text.extensions must name at least one extension.");
        }
        for (final String extension : c.plainText().extensions()) {
            if (!EXTENSION.matcher(extension).matches()) {
                throw new ConfigException("plain_text.extensions: '" + extension + "' must be 1 to 10 letters or digits.");
            }
        }
        try {
            final Charset charset = c.plainText().charsetValue();
            if (!charset.canEncode()) {
                throw new ConfigException("plain_text.charset " + charset + " cannot encode, so document output cannot be written.");
            }
        } catch (final IllegalArgumentException e) {
            throw new ConfigException("plain_text.charset is not a supported character set: " + c.plainText().charset());
        }
        validateInputTypes(c);
        final RunConfig.Inventory i = c.inventory();
        positive("inventory.shard_target_bytes", i.shardTargetBytes());
        positive("inventory.max_entries_per_shard", i.maxEntriesPerShard());
        positive("inventory.segment_bytes", i.segmentBytes());
        positive("inventory.max_file_bytes", i.maxFileBytes());
        positive("inventory.max_line_bytes", i.maxLineBytes());
        final RunConfig.Lease l = c.lease();
        positive("lease.initial_seconds", l.initialSeconds());
        positive("lease.renew_seconds", l.renewSeconds());
        positive("lease.poison_attempts", l.poisonAttempts());
        positive("lease.max_clock_skew_seconds", l.maxClockSkewSeconds());
        if (l.expiryGraceSeconds() < 0) {
            throw new ConfigException("lease.expiry_grace_seconds must not be negative.");
        }
        if (l.maxSeconds() < l.initialSeconds()) {
            throw new ConfigException("lease.max_seconds must be at least lease.initial_seconds.");
        }
        if (l.renewSeconds() * 3L > l.initialSeconds()) {
            throw new ConfigException("lease.renew_seconds must be at most a third of lease.initial_seconds, so a "
                    + "holder renews several times before its lease can expire.");
        }
        final RunConfig.Worker w = c.worker();
        positive("worker.threads", w.threads());
        positive("worker.onnx_threads", w.onnxThreads());
        positive("worker.flush_bytes", w.flushBytes());
        positive("worker.flush_seconds", w.flushSeconds());
        positive("worker.file_timeout_seconds", w.fileTimeoutSeconds());
        positive("worker.shutdown_grace_seconds", w.shutdownGraceSeconds());
        final RunConfig.Sample sample = c.sample();
        positive("sample.size", sample.size());
        positive("sample.report_max_chars", sample.reportMaxChars());
        final double maxPercent = c.quarantine().maxPercent();
        if (!(maxPercent >= 0 && maxPercent <= 100)) {
            throw new ConfigException("quarantine.max_percent must be from 0 to 100.");
        }
        if (sample.pricePerWorkerHour() != null && !(sample.pricePerWorkerHour() >= 0)) {
            throw new ConfigException("sample.price_per_worker_hour must not be negative.");
        }
        if (!sample.currency().matches("[A-Za-z]{1,10}")) {
            throw new ConfigException("sample.currency must be 1 to 10 letters, such as USD.");
        }
        validatePseudonymization("pseudonymization", c.pseudonymization(), c.store());
        validateRetryOf(c);
    }

    private static void validateRetryOf(final RunConfig c) {
        final RunConfig.RetryOf retry = c.retryOf();
        if (retry == null) {
            return;
        }
        if (retry.runId() == null || !RUN_ID.matcher(retry.runId()).matches()) {
            throw new ConfigException("retry_of.run_id must name the run to retry: letters, digits, '.', '_', and '-'.");
        }
        if (retry.runId().equals(c.runId())) {
            throw new ConfigException("retry_of.run_id must name another run than run_id: a retry is a new run.");
        }
        for (final String reason : retry.reasons()) {
            final boolean known = java.util.Arrays.stream(ai.philterd.batch.worker.ReasonCode.values())
                    .anyMatch(r -> r.name().equals(reason));
            // SEGMENT_QUARANTINED is only in a manifest, never an entry's result: it cannot select anything.
            if (!known || reason.equals(ai.philterd.batch.worker.ReasonCode.SEGMENT_QUARANTINED.name())) {
                throw new ConfigException("retry_of.reasons: '" + reason + "' is not a reason an entry is "
                        + "quarantined for, such as TIMEOUT or REDACTION_FAILED.");
            }
        }
    }

    /** A Secrets Manager secret's ARN, as AWS gives it: the name ends in a hyphen and six random characters. */
    public static final Pattern SECRET_ARN = Pattern.compile(
            "arn:aws[a-z-]*:secretsmanager:[a-z]{2}(-[a-z]+)+-[0-9]:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+-[A-Za-z0-9]{6}");

    /** An S3 region's name. AWS's look like us-east-1; an S3-compatible store may use its own, such as garage. */
    private static final Pattern S3_REGION = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** The store's type, and the settings that type takes. */
    private static void validateStore(final String what, final RunConfig.Store store) {
        if (!RunConfig.Store.TYPES.contains(store.type())) {
            throw new ConfigException(what + ".type '" + store.type() + "' is not a store type; use "
                    + "s3, gcs, or azure.");
        }
        switch (store.type()) {
            case "s3" -> {
                if (store.region() != null && !S3_REGION.matcher(store.region()).matches()) {
                    throw new ConfigException(what + ".region must be a region's name, such as us-east-1.");
                }
                if (store.endpoint() != null && !httpUrl(store.endpoint())) {
                    throw new ConfigException(what + ".endpoint must be an http or https URL, such as "
                            + "https://s3.storage.example.test.");
                }
            }
            case "gcs" -> {
                if (store.region() != null || store.pathStyle()) {
                    throw new ConfigException(what + ".region and " + what + ".path_style are for s3 stores; a gcs "
                            + "store takes only endpoint.");
                }
                if (store.endpoint() != null && !httpUrl(store.endpoint())) {
                    throw new ConfigException(what + ".endpoint must be an http or https URL, such as "
                            + "https://storage-example.p.googleapis.com.");
                }
            }
            case "azure" -> {
                if (store.region() != null || store.pathStyle()) {
                    throw new ConfigException(what + ".region and " + what + ".path_style are for s3 stores; an azure "
                            + "store takes only endpoint.");
                }
                if (store.endpoint() == null || !httpUrl(store.endpoint())) {
                    throw new ConfigException(what + ".endpoint is required for an azure store: the storage account's "
                            + "blob endpoint, such as https://examplestorage.blob.core.windows.net.");
                }
            }
            default -> throw new IllegalStateException(store.type());
        }
    }

    /** A container's name: 3 to 63 lowercase letters, digits, and single hyphens, starting with a letter or digit. */
    static final Pattern AZURE_CONTAINER = Pattern.compile("(?=.{3,63}$)[a-z0-9]+(-[a-z0-9]+)*");

    private static void validateContainer(final String what, final RunConfig.Store store, final String bucket) {
        if (store.type().equals("azure") && !AZURE_CONTAINER.matcher(bucket).matches()) {
            throw new ConfigException(what + " must be an Azure container's name (3 to 63 lowercase letters, digits, "
                    + "and single hyphens, starting and ending with a letter or digit), such as philter-batch-output.");
        }
    }

    private static boolean httpUrl(final String value) {
        try {
            final URI uri = new URI(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (final URISyntaxException e) {
            return false;
        }
    }

    /** A Secret Manager secret's resource name: a project's ID or number, and the secret's ID. */
    static final Pattern GCP_SECRET = Pattern.compile(
            "projects/([a-z][a-z0-9-]{4,28}[a-z0-9]|[0-9]{1,20})/secrets/[A-Za-z0-9_-]{1,255}");

    /**
     * A Key Vault secret's identifier without a version: a vault's name (3 to 24 letters, digits, and hyphens), its
     * cloud's Key Vault domain, and the secret's name.
     */
    static final Pattern AZURE_SECRET = Pattern.compile("https://[A-Za-z][A-Za-z0-9-]{1,22}[A-Za-z0-9]"
            + "\\.(vault\\.azure\\.net|vault\\.azure\\.cn|vault\\.usgovcloudapi\\.net)/secrets/[A-Za-z0-9-]{1,127}");

    /** A Kubernetes Secret's name: a DNS subdomain. */
    static final Pattern KUBERNETES_NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");

    private static void validatePseudonymization(final String what, final RunConfig.Pseudonymization p,
                                                 final RunConfig.Store store) {
        if ((p.aws() ? 1 : 0) + (p.kubernetes() ? 1 : 0) + (p.gcp() ? 1 : 0) + (p.azure() ? 1 : 0) > 1) {
            throw new ConfigException(what + " sets more than one of secret_arn, gcp_secret, azure_secret, and "
                    + "kubernetes_secret; set one.");
        }
        if (p.azure() && !AZURE_SECRET.matcher(p.azureSecret()).matches()) {
            throw new ConfigException(what + ".azure_secret must be a Key Vault secret's identifier without a version, "
                    + "such as https://example-vault.vault.azure.net/secrets/philter-batch-pseudonymization.");
        }
        if (p.gcp() && !GCP_SECRET.matcher(p.gcpSecret()).matches()) {
            throw new ConfigException(what + ".gcp_secret must be a Secret Manager secret's resource name, such as "
                    + "projects/example-project/secrets/philter-batch-pseudonymization.");
        }
        if (p.kubernetes()) {
            if (!KUBERNETES_NAME.matcher(p.kubernetesSecret()).matches()) {
                throw new ConfigException(what + ".kubernetes_secret must be a Kubernetes Secret's name, such as "
                        + "philter-batch-pseudonymization.");
            }
            if (!p.directory().startsWith("/")) {
                throw new ConfigException(what + ".directory must be an absolute path.");
            }
            // In a cloud the secret stays in its secrets service, out of etcd: a Kubernetes Secret is for clusters
            // outside them, whose store is S3-compatible.
            if (!store.type().equals("s3") || store.endpoint() == null || store.endpoint().isBlank()) {
                throw new ConfigException(what + ".kubernetes_secret is for deployments outside AWS, Google Cloud, and "
                        + "Azure, whose store is S3-compatible (an s3 store with store.endpoint). With AWS S3, use secret_arn, a "
                        + "Secrets Manager secret.");
            }
        } else if (p.directory() != null) {
            throw new ConfigException(what + ".directory is set without kubernetes_secret.");
        }
        if (p.secretArn() != null && !SECRET_ARN.matcher(p.secretArn()).matches()) {
            throw new ConfigException(what + ".secret_arn must be a Secrets Manager secret's full ARN, such as "
                    + "arn:aws:secretsmanager:us-east-1:111122223333:secret:philter-batch-AbCdEf.");
        }
        if (p.endpoint() != null && !p.configured()) {
            throw new ConfigException(what + ".endpoint is set without secret_arn, gcp_secret, or azure_secret.");
        }
    }

    private static void validateInputTypes(final RunConfig c) {
        final RunConfig.InputTypes t = c.inputTypes();
        if (t.handled().isEmpty()) {
            throw new ConfigException("input_types.handled must name at least one type.");
        }
        for (final String name : t.handled()) {
            if (DocumentType.of(name).isEmpty()) {
                throw new ConfigException("input_types.handled: '" + name + "' is not a type. The types are "
                        + typeNames() + ".");
            }
        }
        for (final Map.Entry<String, List<String>> e : t.extensions().entrySet()) {
            final DocumentType type = DocumentType.of(e.getKey()).orElseThrow(() -> new ConfigException(
                    "input_types.extensions: '" + e.getKey() + "' is not a type. The types are " + typeNames() + "."));
            if (type == DocumentType.TEXT) {
                throw new ConfigException("input_types.extensions cannot set text's: use plain_text.extensions.");
            }
            if (e.getValue().isEmpty()) {
                throw new ConfigException("input_types.extensions." + e.getKey() + " must name at least one extension.");
            }
            for (final String extension : e.getValue()) {
                if (!EXTENSION.matcher(extension).matches()) {
                    throw new ConfigException("input_types.extensions." + e.getKey() + ": '" + extension
                            + "' must be 1 to 10 letters or digits.");
                }
            }
        }
        // An extension names one handled type, so inventory knows what each file is meant to be.
        final Map<String, DocumentType> owner = new HashMap<>();
        for (final DocumentType type : t.types()) {
            for (final String extension : c.extensions(type)) {
                final DocumentType other = owner.putIfAbsent(extension, type);
                if (other != null) {
                    throw new ConfigException("The extension '" + extension + "' is listed for both " + other.json()
                            + " and " + type.json() + ".");
                }
            }
        }
        positive("input_types.max_document_bytes", t.maxDocumentBytes());
        if (t.maxDocumentBytes() > Integer.MAX_VALUE - 8) {
            throw new ConfigException("input_types.max_document_bytes must be under 2 GiB: such files are read whole.");
        }
        if (c.output().mode() == RunConfig.OutputMode.BOTH && t.beyondPlainText()) {
            throw new ConfigException("output.mode both is for plain text only: with other input types, use text or "
                    + "document.");
        }
    }

    private static String typeNames() {
        return java.util.Arrays.stream(DocumentType.values()).map(DocumentType::json)
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static void positive(final String name, final Number value) {
        if (value.longValue() <= 0) {
            throw new ConfigException(name + " must be greater than zero.");
        }
    }

    private static boolean blank(final String s) {
        return s == null || s.isBlank();
    }

}
