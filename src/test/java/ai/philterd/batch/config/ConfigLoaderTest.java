/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.config;

import ai.philterd.batch.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {

    private static final String MINIMAL = """
            run_id: pilot-1
            input: {bucket: in-bucket, prefix: docs/}
            output: {bucket: out-bucket}
            policy: /etc/philter-batch/policy.json
            """;

    @Test
    void appliesDefaults() {
        final RunConfig c = ConfigLoader.parse(MINIMAL);
        assertEquals("pilot-1", c.runId());
        assertEquals("s3", c.store().type());
        assertFalse(c.store().pathStyle());
        assertEquals(RunConfig.OutputMode.TEXT, c.output().mode());
        assertEquals("", c.output().prefix());
        assertEquals(List.of("txt", "md", "log"), c.plainText().extensions());
        assertEquals(StandardCharsets.UTF_8, c.plainText().charsetValue());
        assertEquals(128L * 1024 * 1024, c.inventory().shardTargetBytes());
        assertEquals(600, c.lease().initialSeconds());
        assertTrue(c.worker().threads() >= 1);
        assertEquals("/opt/philter-batch/models", c.modelsDirectory());
    }

    @Test
    void readsEverySetting(@TempDir final Path dir) throws Exception {
        final Path file = dir.resolve("run.yaml");
        Files.writeString(file, """
                run_id: pilot-2
                store: {type: s3, region: us-east-2, endpoint: "http://localhost:9000", path_style: true}
                input: {bucket: in-bucket, prefix: docs/}
                output: {bucket: out-bucket, prefix: redacted/, mode: both}
                policy: policy.json
                models_directory: /models
                policy_files_directories: [/policy-files]
                plain_text: {extensions: [TXT, .csv], charset: ISO-8859-1}
                inventory: {shard_target_bytes: 1000, max_entries_per_shard: 5, segment_bytes: 100, max_file_bytes: 10000, max_line_bytes: 50}
                lease: {initial_seconds: 90, max_seconds: 900, renew_seconds: 30, expiry_grace_seconds: 2, max_clock_skew_seconds: 10, poison_attempts: 2}
                worker: {threads: 3, onnx_threads: 2, flush_bytes: 10, flush_seconds: 5, file_timeout_seconds: 7, shutdown_grace_seconds: 8}
                """);
        final RunConfig c = ConfigLoader.load(file);
        assertEquals(RunConfig.OutputMode.BOTH, c.output().mode());
        assertTrue(c.output().mode().text() && c.output().mode().document());
        assertEquals(List.of("txt", "csv"), c.plainText().extensions());
        assertEquals("ISO-8859-1", c.plainText().charsetValue().name());
        assertTrue(c.store().pathStyle());
        assertEquals(2, c.lease().poisonAttempts());
        assertEquals(3, c.worker().threads());
        assertEquals(List.of("/policy-files"), c.policyFilesDirectories());
    }

    @Test
    void rejectsInvalidConfigurations() {
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(""));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL.replace("pilot-1", "bad/id")));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "unknown_setting: 1\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL.replace("output: {bucket: out-bucket}",
                "output: {bucket: in-bucket, prefix: docs/redacted/}")));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "plain_text: {charset: NOPE-42}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "plain_text: {extensions: []}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "plain_text: {extensions: [\"t x\"]}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "lease: {initial_seconds: 60, renew_seconds: 30}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "lease: {initial_seconds: 600, max_seconds: 60}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "worker: {threads: 0}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "store: {type: ftp}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "output: {bucket: x, mode: pdf}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.load(Path.of("/nonexistent/run.yaml")));
    }

    @Test
    void theExampleIsValid() throws Exception {
        final RunConfig c = ConfigLoader.load(Path.of("examples/run.yaml"));
        assertEquals("pilot-2026-11", c.runId());
        assertEquals(4, c.worker().threads());
        // The example policy parses; its model is resolved only where the model is installed.
        final byte[] policy = Files.readAllBytes(Path.of("examples/policy.json"));
        assertThrows(ai.philterd.batch.redaction.PolicyException.class,
                () -> ai.philterd.batch.redaction.LoadedPolicy.load(policy, Path.of("/nonexistent")));
    }

    @Test
    void theConsistentExampleGivesValuesOneReplacementUnderAKey() throws Exception {
        final byte[] example = Files.readAllBytes(Path.of("examples/policy-consistent.json"));
        final com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(
                new String(example, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        final ai.philterd.batch.redaction.PolicyStrategies strategies =
                ai.philterd.batch.redaction.PolicyStrategies.of(json);
        assertTrue(strategies.needsKey());
        assertEquals(java.util.List.of(), strategies.warnings());

        // Its identifier filters, without the model, under a key derived as a run's is.
        json.getAsJsonObject("identifiers").remove("person");
        final java.util.function.Function<String, ai.philterd.batch.redaction.LoadedPolicy> keyed = secret -> {
            final ai.philterd.batch.redaction.LoadedPolicy p = ai.philterd.batch.redaction.LoadedPolicy.load(
                    json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), Path.of("/nonexistent"));
            p.applyKeys(ai.philterd.batch.keys.RunKeys.derive("arn:aws:secretsmanager:us-east-1:000000000000:secret:x",
                    new ai.philterd.batch.keys.MasterSecret(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            "v1")));
            return p;
        };
        final String text = "SSN 123-45-6789, phone 555-201-3344, card 4111 1111 1111 1111, mail a@example.com. "
                + "Again: SSN 123-45-6789. Another: SSN 123-45-6790.";
        final String one = new ai.philterd.batch.redaction.PhileasRedactor(keyed.apply(
                "an invented secret for the FPE example, over 32 bytes"),
                ai.philterd.batch.redaction.LoadedPolicy.phileasConfiguration(java.util.List.of())).redact(text).text();
        final java.util.regex.Matcher ssns = java.util.regex.Pattern.compile("SSN (\\d{3}-\\d{2}-\\d{4})")
                .matcher(one);
        final java.util.List<String> found = new java.util.ArrayList<>();
        while (ssns.find()) {
            found.add(ssns.group(1));
        }
        assertEquals(3, found.size(), one);
        assertFalse(one.contains("123-45-6789") || one.contains("123-45-6790") || one.contains("555-201-3344")
                || one.contains("4111 1111 1111 1111") || one.contains("a@example.com"), one);
        assertEquals(found.get(0), found.get(1), "the same SSN, the same replacement: " + one);
        assertNotEquals(found.get(0), found.get(2), "another SSN, another replacement: " + one);
        final java.util.regex.Matcher mail = java.util.regex.Pattern.compile("mail \\[email-address-([0-9a-f]{16})]\\.")
                .matcher(one);
        assertTrue(mail.find(), "the address becomes a 16-character token labeled with its type: " + one);
        final String other = new ai.philterd.batch.redaction.PhileasRedactor(keyed.apply(
                "another invented secret for the FPE example, over 32 bytes"),
                ai.philterd.batch.redaction.LoadedPolicy.phileasConfiguration(java.util.List.of())).redact(text).text();
        assertNotEquals(one, other, "another key, other replacements");
    }

    @Test
    void fixtureConfigIsValid() {
        assertEquals("test-run", Fixtures.config("").runId());
    }

    @Test
    void quarantineLimitDefaultsAndChecks() {
        assertEquals(5.0, ConfigLoader.parse(MINIMAL).quarantine().maxPercent());
        assertEquals(2.5, ConfigLoader.parse(MINIMAL + "quarantine: {max_percent: 2.5}\n").quarantine().maxPercent());
        assertEquals(0.0, ConfigLoader.parse(MINIMAL + "quarantine: {max_percent: 0}\n").quarantine().maxPercent());
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "quarantine: {max_percent: -1}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "quarantine: {max_percent: 100.5}\n"));
        final RunConfig.Quarantine limit = new RunConfig.Quarantine(5.0);
        assertFalse(limit.exceeded(5, 100), "at the limit is not above it");
        assertTrue(limit.exceeded(6, 100));
        assertFalse(limit.exceeded(0, 0), "no entries, nothing exceeded");
        assertFalse(new RunConfig.Quarantine(0.0).exceeded(0, 10));
        assertTrue(new RunConfig.Quarantine(0.0).exceeded(1, 10));
    }

    @Test
    void inputTypesDefaultsAndChecks() {
        final RunConfig c = ConfigLoader.parse(MINIMAL);
        assertEquals(java.util.Set.of(ai.philterd.batch.run.DocumentType.TEXT), c.inputTypes().types());
        assertFalse(c.inputTypes().beyondPlainText());
        assertEquals(256L * 1024 * 1024, c.inputTypes().maxDocumentBytes());
        final RunConfig all = ConfigLoader.parse(MINIMAL + "input_types: {handled: [TEXT, pdf, email], "
                + "extensions: {pdf: [PDF, .pdfa]}}\n");
        assertTrue(all.inputTypes().beyondPlainText());
        assertEquals(List.of("pdf", "pdfa"), all.extensions(ai.philterd.batch.run.DocumentType.PDF));
        assertEquals(List.of("eml", "msg"), all.extensions(ai.philterd.batch.run.DocumentType.EMAIL));
        assertEquals(List.of("txt", "md", "log"), all.extensions(ai.philterd.batch.run.DocumentType.TEXT));
        // A run may leave plain text out.
        assertFalse(ConfigLoader.parse(MINIMAL + "input_types: {handled: [pdf]}\n").inputTypes().types()
                .contains(ai.philterd.batch.run.DocumentType.TEXT));
        for (final String bad : List.of(
                "input_types: {handled: []}",
                "input_types: {handled: [pptx]}",
                "input_types: {extensions: {pptx: [pptx]}}",
                "input_types: {extensions: {text: [txt]}}",
                "input_types: {extensions: {pdf: []}}",
                "input_types: {extensions: {pdf: [\"p d f\"]}}",
                "input_types: {handled: [text, csv], extensions: {csv: [txt]}}",
                "input_types: {max_document_bytes: 0}",
                "input_types: {max_document_bytes: 4294967296}",
                "input_types: {handled: [text, pdf]}\noutput: {bucket: out-bucket, mode: both}")) {
            assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + bad + "\n"), bad);
        }
        // An extension listed for a type that is not handled does not conflict.
        ConfigLoader.parse(MINIMAL + "input_types: {extensions: {csv: [txt]}}\n");
        ConfigLoader.parse(MINIMAL + "output: {bucket: out-bucket, mode: both}\n");
    }

    @Test
    void sampleAndReleaseGateDefaultsAndChecks() {
        final RunConfig c = ConfigLoader.parse(MINIMAL);
        assertTrue(c.sample().enabled());
        assertEquals(50, c.sample().size());
        assertEquals(null, c.sample().seed());
        assertEquals(20_000, c.sample().reportMaxChars());
        assertEquals(null, c.sample().pricePerWorkerHour());
        assertEquals("USD", c.sample().currency());
        assertTrue(c.releaseGate().enabled());
        final RunConfig set = ConfigLoader.parse(MINIMAL + """
                sample: {enabled: false, size: 10, seed: 7, report_max_chars: 500, price_per_worker_hour: 0.42,
                         currency: EUR}
                release_gate: {enabled: false}
                """);
        assertFalse(set.sample().enabled());
        assertEquals(7L, set.sample().seed());
        assertEquals(0.42, set.sample().pricePerWorkerHour());
        assertFalse(set.releaseGate().enabled());
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "sample: {size: 0}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "sample: {report_max_chars: 0}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "sample: {price_per_worker_hour: -1}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "sample: {currency: \"US$\"}\n"));
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "release_gate: {on: true}\n"));
    }

    private static final Deployment DEPLOYMENT = new Deployment(new RunConfig.Store("s3", "us-east-1", null, null),
            new RunConfig.Location("out-bucket", "philter-batch/"));

    private static final String STORED = """
            run_id: pilot-1
            input: {bucket: in-bucket, prefix: docs/}
            """;

    @Test
    void aStoredConfigurationTakesTheDeploymentsLocation() {
        final RunConfig c = ConfigLoader.parseStored(STORED, DEPLOYMENT);
        assertEquals(DEPLOYMENT.store(), c.store());
        assertEquals("out-bucket", c.output().bucket());
        assertEquals("philter-batch/", c.output().prefix());
        assertEquals(RunConfig.OutputMode.TEXT, c.output().mode());
        final RunConfig both = ConfigLoader.parseStored(STORED + "output: {mode: both}\n", DEPLOYMENT);
        assertEquals(RunConfig.OutputMode.BOTH, both.output().mode());
        assertEquals("out-bucket", both.output().bucket());
        // The same location given explicitly is accepted; a different one is refused.
        ConfigLoader.parseStored(STORED + "store: {type: s3, region: us-east-1}\n"
                + "output: {bucket: out-bucket, prefix: philter-batch/}\n", DEPLOYMENT);
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored(STORED + "store: {region: eu-west-1}\n",
                DEPLOYMENT));
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored(STORED + "output: {prefix: elsewhere/}\n",
                DEPLOYMENT));
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored(STORED + "output: [1]\n", DEPLOYMENT));
        // Settings a deployment sets per pod are refused, with the reason.
        for (final String extra : List.of("policy: p.json\n", "worker: {threads: 2}\n", "worker: {onnx_threads: 2}\n",
                "worker: {shutdown_grace_seconds: 20}\n")) {
            final ConfigException e = assertThrows(ConfigException.class,
                    () -> ConfigLoader.parseStored(STORED + extra, DEPLOYMENT));
            assertTrue(e.getMessage().contains("set by the deployment"), e.getMessage());
        }
        ConfigLoader.parseStored(STORED + "worker: {flush_seconds: 30}\n", DEPLOYMENT);
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored("", DEPLOYMENT));
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored("- a\n", DEPLOYMENT));
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored("run_id: [", DEPLOYMENT));
    }

    @Test
    void theStoreTypeAndItsSettingsAreChecked(@TempDir final Path dir) throws Exception {
        final java.util.function.Function<String, String> refused = store -> assertThrows(ConfigException.class,
                () -> ConfigLoader.parse(MINIMAL + "store: " + store + "\n")).getMessage();
        assertEquals("store.type 'ftp' is not a store type; use s3, gcs, or azure.", refused.apply("{type: ftp}"));
        assertEquals("s3", ConfigLoader.parse(MINIMAL + "store: {type: S3}\n").store().type());
        assertEquals("store.endpoint must be an http or https URL, such as https://s3.storage.example.test.",
                refused.apply("{endpoint: s3.storage.example.test}"));
        assertEquals("store.endpoint must be an http or https URL, such as https://s3.storage.example.test.",
                refused.apply("{endpoint: \"ftp://s3.storage.example.test\"}"));
        assertEquals("store.endpoint must be an http or https URL, such as https://s3.storage.example.test.",
                refused.apply("{endpoint: \"https://bad host\"}"));
        assertEquals("store.region must be a region's name, such as us-east-1.", refused.apply("{region: \"us east\"}"));
        // An S3-compatible store may name its own region.
        assertEquals("garage", ConfigLoader.parse(MINIMAL
                + "store: {region: garage, endpoint: \"http://garage.storage:3900\", path_style: true}\n").store().region());

        // A gcs store takes only an endpoint.
        assertEquals("gcs", ConfigLoader.parse(MINIMAL + "store: {type: gcs}\n").store().type());
        assertEquals("https://storage-example.p.googleapis.com", ConfigLoader.parse(MINIMAL
                + "store: {type: gcs, endpoint: \"https://storage-example.p.googleapis.com\"}\n").store().endpoint());
        assertEquals("store.region and store.path_style are for s3 stores; a gcs store takes only endpoint.",
                refused.apply("{type: gcs, region: us-east1}"));
        assertEquals("store.region and store.path_style are for s3 stores; a gcs store takes only endpoint.",
                refused.apply("{type: gcs, path_style: true}"));
        assertEquals("store.endpoint must be an http or https URL, such as https://storage-example.p.googleapis.com.",
                refused.apply("{type: gcs, endpoint: storage.example.test}"));

        // An azure store needs its account's blob endpoint, and container names for buckets.
        final String azure = "store: {type: azure, endpoint: \"https://examplestorage.blob.core.windows.net\"}\n";
        assertEquals("azure", ConfigLoader.parse(MINIMAL + azure).store().type());
        assertEquals("store.endpoint is required for an azure store: the storage account's blob endpoint, such as "
                + "https://examplestorage.blob.core.windows.net.", refused.apply("{type: azure}"));
        assertEquals("store.region and store.path_style are for s3 stores; an azure store takes only endpoint.",
                refused.apply("{type: azure, endpoint: \"https://examplestorage.blob.core.windows.net\", region: eastus}"));
        for (final String bad : new String[]{"In-Bucket", "ab", "in--bucket", "-in", "in-", "in_bucket"}) {
            final String message = assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL.replace(
                    "in-bucket", bad) + azure), bad).getMessage();
            assertTrue(message.startsWith("input.bucket must be an Azure container's name"), message);
        }
        assertTrue(assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL.replace("out-bucket",
                "out.bucket") + azure)).getMessage().startsWith("output.bucket must be an Azure container's name"));
        // Container rules apply only to azure.
        assertEquals("in_bucket", ConfigLoader.parse(MINIMAL.replace("in-bucket", "in_bucket")).input().bucket());

        final Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "output: {bucket: Out}\n" + azure);
        assertTrue(assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file)).getMessage()
                .startsWith("The deployment's output.bucket must be an Azure container's name"));
        Files.writeString(file, "output: {bucket: b}\nstore: {type: ftp}\n");
        assertEquals("The deployment's store.type 'ftp' is not a store type; use s3, gcs, or azure.",
                assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file)).getMessage());
        Files.writeString(file, "output: {bucket: b}\nstore: {endpoint: \"not a url\"}\n");
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file));
    }

    @Test
    void readsADeploymentFile(@TempDir final Path dir) throws Exception {
        final Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "store: {type: s3, endpoint: http://store.example.test:9000, path_style: true}\n"
                + "output: {bucket: out-bucket, prefix: pb/}\n");
        final Deployment d = ConfigLoader.loadDeployment(file);
        assertEquals("http://store.example.test:9000", d.store().endpoint());
        assertTrue(d.store().pathStyle());
        assertEquals("pb/", d.output().prefix());
        Files.writeString(file, "output: {prefix: pb/}\n");
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file));
        Files.writeString(file, "output: {bucket: b}\nstore: {type: ftp}\n");
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file));
        Files.writeString(file, "output: {bucket: b}\nextra: 1\n");
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file));
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(dir.resolve("missing.yaml")));
    }

    private static final String ARN = "arn:aws:secretsmanager:us-east-1:111122223333:secret:philter-batch-AbCdEf";

    @Test
    void aKubernetesSecretIsForADeploymentOutsideAws(@TempDir final Path dir) throws Exception {
        final String s3Compatible = "store: {type: s3, endpoint: http://store.example.test:9000, path_style: true}\n";
        final Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "output: {bucket: b}\n" + s3Compatible
                + "pseudonymization: {kubernetes_secret: philter-batch-pseudonymization}\n");
        final RunConfig.Pseudonymization p = ConfigLoader.loadDeployment(file).pseudonymization();
        assertEquals("philter-batch-pseudonymization", p.kubernetesSecret());
        assertEquals(RunConfig.Pseudonymization.DEFAULT_DIRECTORY, p.directory());
        assertTrue(p.configured() && p.kubernetes() && !p.aws());

        // With AWS S3, the secret stays in Secrets Manager.
        Files.writeString(file, "output: {bucket: b}\npseudonymization: {kubernetes_secret: philter-batch-pseudonymization}\n");
        assertTrue(assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file)).getMessage()
                .contains("for deployments outside AWS"));
        // With GCS, even through an endpoint of its own, the secret is for its own secrets service.
        Files.writeString(file, "output: {bucket: b}\nstore: {type: gcs, endpoint: \"https://storage-example.p.googleapis.com\"}\n"
                + "pseudonymization: {kubernetes_secret: philter-batch-pseudonymization}\n");
        assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file));
        for (final String bad : List.of(
                "{kubernetes_secret: philter-batch-pseudonymization, secret_arn: \"" + ARN + "\"}",
                "{kubernetes_secret: Not_A_Name}",
                "{kubernetes_secret: philter-batch-pseudonymization, directory: relative/path}",
                "{directory: /var/run/elsewhere}")) {
            Files.writeString(file, "output: {bucket: b}\n" + s3Compatible + "pseudonymization: " + bad + "\n");
            assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file), bad);
        }
    }

    @Test
    void aGoogleSecretManagerSecretIsNamedByItsResourceName(@TempDir final Path dir) throws Exception {
        final String name = "projects/example-project/secrets/philter-batch-pseudonymization";
        final Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "output: {bucket: b}\nstore: {type: gcs}\npseudonymization: {gcp_secret: " + name + "}\n");
        final RunConfig.Pseudonymization p = ConfigLoader.loadDeployment(file).pseudonymization();
        assertTrue(p.configured() && p.gcp() && !p.aws() && !p.kubernetes());
        assertEquals(name, p.describe());
        // A project's number names it too.
        Files.writeString(file, "output: {bucket: b}\nstore: {type: gcs}\n"
                + "pseudonymization: {gcp_secret: projects/123456789012/secrets/s}\n");
        assertTrue(ConfigLoader.loadDeployment(file).pseudonymization().gcp());
        for (final String bad : List.of("{gcp_secret: philter-batch-pseudonymization}",
                "{gcp_secret: projects/example-project/secrets/s/versions/1}",
                "{gcp_secret: \"projects/example-project/secrets/../other\"}",
                "{gcp_secret: " + name + ", secret_arn: \"" + ARN + "\"}")) {
            Files.writeString(file, "output: {bucket: b}\nstore: {type: gcs}\npseudonymization: " + bad + "\n");
            assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file), bad);
        }
    }

    @Test
    void aKeyVaultSecretIsNamedByItsIdentifierWithoutAVersion(@TempDir final Path dir) throws Exception {
        final String id = "https://example-vault.vault.azure.net/secrets/philter-batch-pseudonymization";
        final Path file = dir.resolve("deployment.yaml");
        final String store = "store: {type: azure, endpoint: \"https://examplestorage.blob.core.windows.net\"}\n";
        Files.writeString(file, "output: {bucket: output}\n" + store + "pseudonymization: {azure_secret: \"" + id + "\"}\n");
        final RunConfig.Pseudonymization p = ConfigLoader.loadDeployment(file).pseudonymization();
        assertTrue(p.configured() && p.azure() && !p.aws() && !p.gcp() && !p.kubernetes());
        assertEquals(id, p.describe());
        // The sovereign clouds' Key Vault domains.
        for (final String good : List.of("https://example-vault.vault.azure.cn/secrets/s",
                "https://example-vault.vault.usgovcloudapi.net/secrets/s")) {
            Files.writeString(file, "output: {bucket: output}\n" + store + "pseudonymization: {azure_secret: \"" + good + "\"}\n");
            assertTrue(ConfigLoader.loadDeployment(file).pseudonymization().azure(), good);
        }
        for (final String bad : List.of("{azure_secret: philter-batch-pseudonymization}",
                "{azure_secret: \"" + id + "/0123456789abcdef0123456789abcdef\"}",
                "{azure_secret: \"http://example-vault.vault.azure.net/secrets/s\"}",
                "{azure_secret: \"https://example-vault.example.com/secrets/s\"}",
                "{azure_secret: \"https://example-vault.vault.azure.net/keys/s\"}",
                "{azure_secret: \"https://example-vault.vault.azure.net/secrets/../other\"}",
                "{azure_secret: \"" + id + "\", gcp_secret: projects/example-project/secrets/s}")) {
            Files.writeString(file, "output: {bucket: output}\n" + store + "pseudonymization: " + bad + "\n");
            assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file), bad);
        }
    }

    @Test
    void thePseudonymizationSecretComesFromTheDeployment(@TempDir final Path dir) throws Exception {
        final Deployment keyed = new Deployment(DEPLOYMENT.store(), DEPLOYMENT.output(),
                new RunConfig.Pseudonymization(ARN, null));
        final RunConfig c = ConfigLoader.parseStored(STORED, keyed);
        assertEquals(ARN, c.pseudonymization().secretArn());
        assertEquals("us-east-1", c.pseudonymization().region());
        ConfigLoader.parseStored(STORED + "pseudonymization: {secret_arn: " + ARN + "}\n", keyed);
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored(STORED
                + "pseudonymization: {secret_arn: " + ARN.replace("AbCdEf", "ZyXwVu") + "}\n", keyed));
        // A run in a deployment without a secret cannot name one.
        assertFalse(ConfigLoader.parseStored(STORED, DEPLOYMENT).pseudonymization().configured());
        assertThrows(ConfigException.class, () -> ConfigLoader.parseStored(STORED
                + "pseudonymization: {secret_arn: " + ARN + "}\n", DEPLOYMENT));

        final Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "output: {bucket: b}\npseudonymization: {secret_arn: " + ARN + "}\n");
        assertEquals(ARN, ConfigLoader.loadDeployment(file).pseudonymization().secretArn());
        for (final String bad : List.of("philter-batch", "arn:aws:secretsmanager:us-east-1:111122223333:secret:nosuffix",
                "arn:aws:s3:::bucket", "arn:aws:secretsmanager:us-east-1:1111:secret:x-AbCdEf")) {
            Files.writeString(file, "output: {bucket: b}\npseudonymization: {secret_arn: \"" + bad + "\"}\n");
            assertThrows(ConfigException.class, () -> ConfigLoader.loadDeployment(file), bad);
            assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL + "pseudonymization: {secret_arn: \""
                    + bad + "\"}\n"), bad);
        }
        assertThrows(ConfigException.class, () -> ConfigLoader.parse(MINIMAL
                + "pseudonymization: {endpoint: http://localhost:4566}\n"));
    }

}
