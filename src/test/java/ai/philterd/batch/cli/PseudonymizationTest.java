/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.Fixtures;
import ai.philterd.batch.PhilterBatch;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.keys.FakeSecrets;
import ai.philterd.batch.keys.MasterSecret;
import ai.philterd.batch.keys.RunKeys;
import ai.philterd.batch.keys.Secrets;
import ai.philterd.batch.run.Formats.RunSettings;
import ai.philterd.batch.run.Formats.SampleReport;
import ai.philterd.batch.run.Formats.TextRecord;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.InMemoryObjectStore;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs with keyed strategies, through the CLI as the workflow's pods run it, with Secrets Manager replaced by
 * {@link FakeSecrets}. Each command stands for a process: the process's reads of the secret are forgotten before it.
 * Every SSN, address, and secret value is invented.
 */
class PseudonymizationTest {

    /** SSNs by FPE, email addresses by AES-GCM, and the strategies the reviewer is warned about. */
    static final String KEYED_POLICY = """
            {"name":"keyed","identifiers":{
              "ssn":{"ssnFilterStrategies":[{"strategy":"FPE_ENCRYPT_REPLACE"}]},
              "emailAddress":{"emailAddressFilterStrategies":[{"strategy":"CRYPTO_REPLACE"}]},
              "creditCard":{"creditCardFilterStrategies":[{"strategy":"LAST_4"}]},
              "phoneNumber":{"phoneNumberFilterStrategies":[{"strategy":"HASH_SHA256_REPLACE"}]}}}
            """;

    private static final String V1 = "an invented pseudonymization secret, version one, over 32 bytes";
    private static final String V2 = "an invented pseudonymization secret, version two, over 32 bytes";
    private static final Pattern LINE = Pattern.compile("Record (\\d+): SSN (\\S+) for (\\S+) end");

    private final Function<RunConfig.Store, ObjectStore> originalStore = Common.storeFactory;
    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private FakeSecrets secrets;
    private final StringWriter logs = new StringWriter();
    private WriterAppender appender;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        Common.storeFactory = s -> store;
        secrets = new FakeSecrets().put("v1", V1).install();
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        appender = WriterAppender.newBuilder().setName("capture").setTarget(logs)
                .setLayout(PatternLayout.newBuilder().withPattern("%m%n").build()).build();
        appender.start();
        context.getConfiguration().addAppender(appender);
        context.getConfiguration().getRootLogger().addAppender(appender, null, null);
        context.updateLoggers();
    }

    @AfterEach
    void restore() {
        Common.storeFactory = originalStore;
        FakeSecrets.uninstall();
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        context.getConfiguration().getRootLogger().removeAppender("capture");
        context.updateLoggers();
        appender.stop();
    }

    /** {@code files} invented records, each naming one of 7 SSNs and one of 5 addresses. */
    private void input(final int files) {
        for (int i = 0; i < files; i++) {
            Fixtures.put(store, "in/record-" + i + ".txt", "Record " + i + ": SSN " + ssn(i % 7) + " for "
                    + email(i % 5) + " end\n");
        }
    }

    private static String ssn(final int n) {
        return "123-45-67" + String.format(Locale.ROOT, "%02d", n + 10);
    }

    private static String email(final int n) {
        return "person" + n + "@example.com";
    }

    private Path config(final String runId, final String extra) throws Exception {
        return config(runId, extra, KEYED_POLICY);
    }

    private Path config(final String runId, final String extra, final String policyJson) throws Exception {
        final Path policy = dir.resolve(runId + "-policy.json");
        Files.writeString(policy, policyJson);
        final Path config = dir.resolve(runId + ".yaml");
        Files.writeString(config, """
                run_id: %s
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: out/}
                policy: %s
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 2, onnx_threads: 1}
                inventory: {shard_target_bytes: 200}
                sample: {enabled: false}
                pseudonymization: {secret_arn: %s}
                """.formatted(runId, policy, FakeSecrets.ARN) + extra);
        return config;
    }

    /**
     * Runs three workers at once, each with one thread. Each worker's first done marker waits until all three have
     * reached theirs (or a minute passes), holding its shard's claim, so the other workers take other shards: the
     * shards are shared however fast the first worker is. Gives the workers' exit codes.
     */
    private List<Integer> threeWorkers(final String config) throws InterruptedException {
        final Set<Thread> arrived = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.CountDownLatch all = new java.util.concurrent.CountDownLatch(3);
        final ObjectStore gated = (ObjectStore) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStore.class.getClassLoader(), new Class<?>[]{ObjectStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("putIfAbsent") && ((String) args[1]).contains("/done/")
                            && arrived.add(Thread.currentThread())) {
                        all.countDown();
                        all.await(60, java.util.concurrent.TimeUnit.SECONDS);
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (final java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        Common.storeFactory = s -> gated;
        try {
            final List<Thread> workers = new ArrayList<>();
            final List<Integer> exits = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int i = 0; i < 3; i++) {
                workers.add(Thread.ofPlatform().start(() -> exits.add(PhilterBatch.execute("work", "-c", config,
                        "--threads", "1", "--wait"))));
            }
            for (final Thread t : workers) {
                t.join();
            }
            return exits;
        } finally {
            Common.storeFactory = s -> store;
        }
    }

    /** Runs a command as its own process would. */
    private static int process(final String... args) {
        ai.philterd.batch.keys.Secrets.forget();
        return PhilterBatch.execute(args);
    }

    /** The run's records: record number to its redacted line's SSN and address replacements. */
    private Map<Integer, String[]> records(final String runId) {
        final RunLayout layout = new RunLayout("output-bucket", "out/", runId);
        final Map<Integer, String[]> out = new HashMap<>();
        for (final ObjectInfo part : store.list(layout.bucket(), layout.partsPrefix())) {
            for (final String line : new String(store.get(layout.bucket(), part.key()).orElseThrow().data(),
                    StandardCharsets.UTF_8).split("\n")) {
                final TextRecord record = Json.read(line.getBytes(StandardCharsets.UTF_8), TextRecord.class);
                final Matcher m = LINE.matcher(record.text());
                assertTrue(m.find(), record.text());
                out.put(Integer.parseInt(m.group(1)), new String[]{m.group(2), m.group(3)});
            }
        }
        return out;
    }

    @Test
    void identifiersGetOneFpeReplacementAcrossShardsWorkersAndARotation() throws Exception {
        input(28);
        final String c = config("keyed-run", "").toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));

        // The run pins version v1. The secret then rotates; the run's workers keep v1.
        final RunLayout layout = new RunLayout("output-bucket", "out/", "keyed-run");
        final RunSettings settings = Json.read(store.get(layout.bucket(), layout.settings()).orElseThrow().data(),
                RunSettings.class);
        assertEquals("v1", settings.key().versionId());
        assertEquals(FakeSecrets.ARN, settings.key().secretArn());
        secrets.put("v2", V2);

        // Three workers at once, sharing the shards, then a resumed run that finds them done.
        assertEquals(List.of(0, 0, 0), threeWorkers(c));
        final Set<String> holders = new HashSet<>();
        for (final ObjectInfo done : store.list(layout.bucket(), layout.donePrefix())) {
            holders.add(Json.read(store.get(layout.bucket(), done.key()).orElseThrow().data(),
                    ai.philterd.batch.run.Formats.DoneMarker.class).holder());
        }
        assertEquals(3, holders.size(), "each worker did a shard: " + holders);
        assertEquals(ExitCodes.OK, process("run", "-c", c));

        final Map<Integer, String[]> records = records("keyed-run");
        assertEquals(28, records.size());
        final Map<String, Set<String>> ssnReplacements = new HashMap<>();
        final Map<String, Set<String>> emailReplacements = new HashMap<>();
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            final String[] r = e.getValue();
            assertNotEquals(ssn(e.getKey() % 7), r[0]);
            assertTrue(r[0].matches("\\d{3}-\\d{2}-\\d{4}"), "FPE keeps the format: " + r[0]);
            ssnReplacements.computeIfAbsent(ssn(e.getKey() % 7), k -> new HashSet<>()).add(r[0]);
            emailReplacements.computeIfAbsent(email(e.getKey() % 5), k -> new HashSet<>()).add(r[1]);
        }
        // One FPE replacement per SSN everywhere, and no two SSNs share one.
        final Set<String> all = new HashSet<>();
        for (final Set<String> replacements : ssnReplacements.values()) {
            assertEquals(1, replacements.size(), ssnReplacements.toString());
            all.addAll(replacements);
        }
        assertEquals(7, all.size());
        // AES-GCM has a random nonce: the same address gets different replacements.
        assertTrue(emailReplacements.values().stream().anyMatch(s -> s.size() > 1), emailReplacements.toString());

        // A second run under the same version gives the same replacements; one under v2 gives others.
        final String same = config("keyed-run-again", "").toString();
        secrets.versions.remove("v2");
        secrets.put("v1", V1);
        assertEquals(ExitCodes.OK, process("run", "-c", same));
        final Map<Integer, String[]> again = records("keyed-run-again");
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            assertEquals(e.getValue()[0], again.get(e.getKey())[0]);
        }
        secrets.put("v2", V2);
        assertEquals(ExitCodes.OK, process("run", "-c", config("keyed-run-v2", "").toString()));
        final Map<Integer, String[]> rotated = records("keyed-run-v2");
        assertNotEquals(records.get(0)[0], rotated.get(0)[0]);

        assertNoKeyMaterial();
    }

    /** SSNs and email addresses by keyed hash: a short bare token for the SSNs, the full one with its type for the addresses. */
    static final String HMAC_POLICY = """
            {"name":"hmac","identifiers":{
              "ssn":{"ssnFilterStrategies":[{"strategy":"HMAC_SHA256_REPLACE","hmacLength":16}]},
              "emailAddress":{"emailAddressFilterStrategies":[{"strategy":"HMAC_SHA256_REPLACE","hmacFormat":"[%t-%h]"}]}}}
            """;

    /**
     * The token docs/docs/configuration.md says a value gets, computed apart from Philter Batch's code: HKDF-SHA256 of the
     * secret with the hmac-key label, as lowercase hex, is the HMAC key; the token is the HMAC-SHA256 of the value
     * as Phileas normalizes it, as lowercase hex, cut to its length.
     */
    private static String token(final String secret, final String normalized, final int length) throws Exception {
        final javax.crypto.KDF hkdf = javax.crypto.KDF.getInstance("HKDF-SHA256");
        final byte[] key = hkdf.deriveData(javax.crypto.spec.HKDFParameterSpec.ofExtract()
                .addIKM(secret.getBytes(StandardCharsets.UTF_8))
                .thenExpand("philter-batch/v1/hmac-key".getBytes(StandardCharsets.US_ASCII), 32));
        final javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(java.util.HexFormat.of().formatHex(key)
                .getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8)))
                .substring(0, length);
    }

    @Test
    void valuesGetTheirKeyedHashTokenAcrossShardsWorkersAndRuns() throws Exception {
        input(28);
        final String c = config("hmac-run", "", HMAC_POLICY).toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        assertEquals(List.of(0, 0, 0), threeWorkers(c));
        final RunLayout layout = new RunLayout("output-bucket", "out/", "hmac-run");
        final Set<String> holders = new HashSet<>();
        for (final ObjectInfo done : store.list(layout.bucket(), layout.donePrefix())) {
            holders.add(Json.read(store.get(layout.bucket(), done.key()).orElseThrow().data(),
                    ai.philterd.batch.run.Formats.DoneMarker.class).holder());
        }
        assertEquals(3, holders.size(), "each worker did a shard: " + holders);
        assertEquals(ExitCodes.OK, process("finalize", "-c", c));

        // Every record's tokens are the ones the documented recipe gives: the same value, the same token, everywhere.
        final Map<Integer, String[]> records = records("hmac-run");
        assertEquals(28, records.size());
        final Set<String> ssnTokens = new HashSet<>();
        final Set<String> emailTokens = new HashSet<>();
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            // The SSN filter keeps only an SSN's digits before hashing.
            assertEquals(token(V1, ssn(e.getKey() % 7).replace("-", ""), 16), e.getValue()[0]);
            assertEquals("[email-address-" + token(V1, email(e.getKey() % 5), 64) + "]", e.getValue()[1]);
            ssnTokens.add(e.getValue()[0]);
            emailTokens.add(e.getValue()[1]);
        }
        assertEquals(7, ssnTokens.size());
        assertEquals(5, emailTokens.size());

        // Another run under the same version gives the same tokens; one under another version gives others.
        assertEquals(ExitCodes.OK, process("run", "-c", config("hmac-run-again", "", HMAC_POLICY).toString()));
        assertEquals(records.get(3)[1], records("hmac-run-again").get(3)[1]);
        secrets.put("v2", V2);
        assertEquals(ExitCodes.OK, process("run", "-c", config("hmac-run-v2", "", HMAC_POLICY).toString()));
        assertEquals("[email-address-" + token(V2, email(3), 64) + "]", records("hmac-run-v2").get(3)[1]);
        assertNotEquals(records.get(3)[1], records("hmac-run-v2").get(3)[1]);
        assertNoKeyMaterial();
    }

    /** Dates shifted by an offset keyed from the SSN found with them. */
    static final String SHIFT_POLICY = """
            {"name":"shift","identifiers":{
              "ssn":{"ssnFilterStrategies":[{"strategy":"REDACT"}]},
              "date":{"dateFilterStrategies":[{"strategy":"SHIFT",
                "shiftKey":{"filter":"ssn","minDays":1,"maxDays":365}}]}}}
            """;

    /**
     * The date docs/docs/configuration.md says a date moves to, computed apart from Philter Batch's code: HKDF-SHA256 of the
     * secret with the shift-key label, as lowercase hex, is the key, and the offset is Phileas's recipe over the SSN's
     * digits with 1 to 365 days.
     */
    private static String shifted(final String secret, final String ssnDigits, final java.time.LocalDate date)
            throws Exception {
        final javax.crypto.KDF hkdf = javax.crypto.KDF.getInstance("HKDF-SHA256");
        final byte[] key = hkdf.deriveData(javax.crypto.spec.HKDFParameterSpec.ofExtract()
                .addIKM(secret.getBytes(StandardCharsets.UTF_8))
                .thenExpand("philter-batch/v1/shift-key".getBytes(StandardCharsets.US_ASCII), 32));
        final javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(java.util.HexFormat.of().formatHex(key)
                .getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        final java.math.BigInteger n = new java.math.BigInteger(1, java.util.Arrays.copyOf(
                mac.doFinal(ssnDigits.getBytes(StandardCharsets.UTF_8)), 8));
        final java.math.BigInteger w = java.math.BigInteger.valueOf(365);
        final long offset = 1 + n.mod(w).longValueExact();
        final long days = n.divide(w).testBit(0) ? -offset : offset;
        return date.plusDays(days).format(java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy"));
    }

    @Test
    void datesMoveByTheirSsnsKeyedOffsetAcrossShardsWorkersAndRuns() throws Exception {
        final java.time.LocalDate seen = java.time.LocalDate.of(2020, 3, 15);
        for (int i = 0; i < 28; i++) {
            Fixtures.put(store, "in/record-" + i + ".txt", "Record " + i + ": SSN " + ssn(i % 7) + " for 03/15/2020 end\n");
        }
        final String c = config("shift-run", "", SHIFT_POLICY).toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        assertEquals(List.of(0, 0, 0), threeWorkers(c));
        final RunLayout layout = new RunLayout("output-bucket", "out/", "shift-run");
        final Set<String> holders = new HashSet<>();
        for (final ObjectInfo done : store.list(layout.bucket(), layout.donePrefix())) {
            holders.add(Json.read(store.get(layout.bucket(), done.key()).orElseThrow().data(),
                    ai.philterd.batch.run.Formats.DoneMarker.class).holder());
        }
        assertEquals(3, holders.size(), "each worker did a shard: " + holders);
        assertEquals(ExitCodes.OK, process("finalize", "-c", c));

        // Every record's date is where the documented recipe puts it: one SSN, one offset, everywhere.
        final Map<Integer, String[]> records = records("shift-run");
        assertEquals(28, records.size());
        final Set<String> dates = new HashSet<>();
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            assertEquals("{{{REDACTED-ssn}}}", e.getValue()[0]);
            assertEquals(shifted(V1, ssn(e.getKey() % 7).replace("-", ""), seen), e.getValue()[1]);
            dates.add(e.getValue()[1]);
        }
        assertTrue(dates.size() > 1, "different SSNs move dates differently: " + dates);

        // Another version of the secret gives other offsets.
        secrets.put("v2", V2);
        assertEquals(ExitCodes.OK, process("run", "-c", config("shift-run-v2", "", SHIFT_POLICY).toString()));
        assertEquals(shifted(V2, ssn(3).replace("-", ""), seen), records("shift-run-v2").get(3)[1]);

        // A shiftKey may not hold a key, in any form.
        for (final String key : List.of("an invented key written in the policy", "env:HOME")) {
            final String policy = SHIFT_POLICY.replace("\"minDays\"", "\"key\":\"" + key + "\",\"minDays\"");
            assertEquals(ExitCodes.ERROR, process("inventory", "-c", config("shift-with-key", "", policy).toString()));
        }
        assertTrue(logs.toString().contains("The policy sets identifiers.date.dateFilterStrategies[0].shiftKey.key."),
                logs.toString());
        assertFalse(logs.toString().contains("an invented key written in the policy"), "the refused key is not echoed");
        assertFalse(store.get(layout.bucket(), new RunLayout("output-bucket", "out/", "shift-with-key").settings())
                .isPresent());
        assertNoKeyMaterial();
    }

    @Test
    void aGoogleSecretManagerSecretKeysARunAsSecretsManagerDoesAndPinsItsVersion() throws Exception {
        input(28);
        assertEquals(ExitCodes.OK, process("run", "-c", config("aws-run", "").toString()));
        try (ai.philterd.batch.keys.FakeSecretManager google = new ai.philterd.batch.keys.FakeSecretManager()) {
            google.versions.put("1", V1);
            Secrets.factory = ai.philterd.batch.keys.FakeSecretManager::source;
            Secrets.forget();
            final Path policy = dir.resolve("gcp-run-policy.json");
            Files.writeString(policy, KEYED_POLICY);
            final Path config = dir.resolve("gcp-run.yaml");
            Files.writeString(config, """
                    run_id: gcp-run
                    input: {bucket: input-bucket, prefix: in/}
                    output: {bucket: output-bucket, prefix: out/}
                    store: {type: gcs}
                    policy: %s
                    lease: {initial_seconds: 60, renew_seconds: 10}
                    worker: {threads: 2, onnx_threads: 1}
                    inventory: {shard_target_bytes: 200}
                    sample: {enabled: false}
                    pseudonymization: {gcp_secret: %s, endpoint: "%s"}
                    """.formatted(policy, ai.philterd.batch.keys.FakeSecretManager.NAME, google.endpoint()));
            final String c = config.toString();
            assertEquals(ExitCodes.OK, process("inventory", "-c", c));
            final RunLayout layout = new RunLayout("output-bucket", "out/", "gcp-run");
            final ai.philterd.batch.run.Formats.KeyPin pin = Json.read(store.get(layout.bucket(), layout.settings())
                    .orElseThrow().data(), RunSettings.class).key();
            assertEquals(new ai.philterd.batch.run.Formats.KeyPin(null, null, "1", pin.fingerprint(),
                    ai.philterd.batch.keys.FakeSecretManager.NAME), pin);

            // A new version after the inventory: the run keeps version 1, and gives what Secrets Manager gave.
            google.versions.put("2", V2);
            assertEquals(ExitCodes.OK, process("run", "-c", c));
            final Map<Integer, String[]> gcp = records("gcp-run");
            assertEquals(28, gcp.size());
            for (final Map.Entry<Integer, String[]> e : records("aws-run").entrySet()) {
                assertEquals(e.getValue()[0], gcp.get(e.getKey())[0], "record " + e.getKey());
            }
            assertTrue(google.paths.stream().noneMatch(path -> path.endsWith("/versions/2:access")),
                    "only the pinned version is read after the inventory");

            // The pinned version gone: the run cannot resume, and says why without the value.
            google.versions.remove("1");
            Secrets.forget();
            logs.getBuffer().setLength(0);
            assertEquals(ExitCodes.ERROR, process("inventory", "-c", c));
            assertTrue(logs.toString().contains("(version 1): 404 NOT_FOUND"), logs.toString());
            assertFalse(logs.toString().contains(V1) || logs.toString().contains(V2), logs.toString());
        }
    }

    @Test
    void aKeyVaultSecretKeysARunAsSecretsManagerDoesAndPinsItsVersion() throws Exception {
        input(28);
        assertEquals(ExitCodes.OK, process("run", "-c", config("aws-run", "").toString()));
        final String id1 = "0123456789abcdef0123456789abcdef";
        final String id2 = "fedcba9876543210fedcba9876543210";
        try (ai.philterd.batch.keys.FakeKeyVault vault = new ai.philterd.batch.keys.FakeKeyVault()) {
            vault.versions.put(id1, V1);
            Secrets.factory = ai.philterd.batch.keys.FakeKeyVault::source;
            Secrets.forget();
            final Path policy = dir.resolve("azure-run-policy.json");
            Files.writeString(policy, KEYED_POLICY);
            final Path config = dir.resolve("azure-run.yaml");
            Files.writeString(config, """
                    run_id: azure-run
                    input: {bucket: input-bucket, prefix: in/}
                    output: {bucket: output-bucket, prefix: out/}
                    store: {type: azure, endpoint: "https://examplestorage.blob.core.windows.net"}
                    policy: %s
                    lease: {initial_seconds: 60, renew_seconds: 10}
                    worker: {threads: 2, onnx_threads: 1}
                    inventory: {shard_target_bytes: 200}
                    sample: {enabled: false}
                    pseudonymization: {azure_secret: "%s", endpoint: "%s"}
                    """.formatted(policy, ai.philterd.batch.keys.FakeKeyVault.SECRET, vault.endpoint()));
            final String c = config.toString();
            assertEquals(ExitCodes.OK, process("inventory", "-c", c));
            final RunLayout layout = new RunLayout("output-bucket", "out/", "azure-run");
            final ai.philterd.batch.run.Formats.KeyPin pin = Json.read(store.get(layout.bucket(), layout.settings())
                    .orElseThrow().data(), RunSettings.class).key();
            assertEquals(new ai.philterd.batch.run.Formats.KeyPin(null, null, id1, pin.fingerprint(), null,
                    ai.philterd.batch.keys.FakeKeyVault.SECRET), pin);

            // A new version after the inventory: the run keeps the pinned one, and gives what Secrets Manager gave.
            vault.versions.put(id2, V2);
            assertEquals(ExitCodes.OK, process("run", "-c", c));
            final Map<Integer, String[]> azure = records("azure-run");
            assertEquals(28, azure.size());
            for (final Map.Entry<Integer, String[]> e : records("aws-run").entrySet()) {
                assertEquals(e.getValue()[0], azure.get(e.getKey())[0], "record " + e.getKey());
            }
            assertTrue(vault.paths.stream().noneMatch(path -> path.endsWith("/" + id2)),
                    "only the pinned version is read after the inventory");

            // The pinned version disabled: the run cannot resume, and says why without the value.
            vault.disabled.add(id1);
            Secrets.forget();
            logs.getBuffer().setLength(0);
            assertEquals(ExitCodes.ERROR, process("inventory", "-c", c));
            assertTrue(logs.toString().contains("(version " + id1 + "): 403 Forbidden/SecretDisabled"), logs.toString());
            assertFalse(logs.toString().contains(V1) || logs.toString().contains(V2), logs.toString());
        }
    }

    @Test
    void aKubernetesSecretKeysARunAsSecretsManagerDoesAndPinsItsVersion() throws Exception {
        input(28);
        // The same value in Secrets Manager (the fake) and in a mounted Kubernetes Secret gives the same keys.
        assertEquals(ExitCodes.OK, process("run", "-c", config("aws-run", "").toString()));
        final Path secret = dir.resolve("pseudonymization");
        Files.createDirectories(secret);
        Files.writeString(secret.resolve("v1"), V1);
        Files.writeString(secret.resolve("current"), "v1\n");
        Secrets.factory = Secrets::source;
        Secrets.forget();
        final Path policy = dir.resolve("kube-run-policy.json");
        Files.writeString(policy, KEYED_POLICY);
        final Path config = dir.resolve("kube-run.yaml");
        Files.writeString(config, """
                run_id: kube-run
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: out/}
                store: {endpoint: "https://s3.storage.example.test", path_style: true}
                policy: %s
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 2, onnx_threads: 1}
                inventory: {shard_target_bytes: 200}
                sample: {enabled: false}
                pseudonymization: {kubernetes_secret: philter-batch-pseudonymization, directory: "%s"}
                """.formatted(policy, secret));
        final String c = config.toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        final RunLayout layout = new RunLayout("output-bucket", "out/", "kube-run");
        final ai.philterd.batch.run.Formats.KeyPin pin = Json.read(store.get(layout.bucket(), layout.settings())
                .orElseThrow().data(), RunSettings.class).key();
        assertEquals(new ai.philterd.batch.run.Formats.KeyPin(null, "philter-batch-pseudonymization", "v1",
                pin.fingerprint()), pin);

        // A rotation after the inventory: the run keeps v1.
        Files.writeString(secret.resolve("v2"), V2);
        Files.writeString(secret.resolve("current"), "v2");
        assertEquals(ExitCodes.OK, process("run", "-c", c));
        final Map<Integer, String[]> kube = records("kube-run");
        assertEquals(28, kube.size());
        final Map<Integer, String[]> aws = records("aws-run");
        // FPE_ENCRYPT_REPLACE is deterministic under its key; CRYPTO_REPLACE draws a new nonce each time.
        for (final Map.Entry<Integer, String[]> e : aws.entrySet()) {
            assertEquals(e.getValue()[0], kube.get(e.getKey())[0], "record " + e.getKey());
        }

        // The pinned version gone: the run cannot resume, and says why without the value.
        Files.delete(secret.resolve("v1"));
        Secrets.forget();
        logs.getBuffer().setLength(0);
        assertEquals(ExitCodes.ERROR, process("inventory", "-c", c));
        assertTrue(logs.toString().contains("it has no key v1"), logs.toString());
        assertFalse(logs.toString().contains(V1) || logs.toString().contains(V2), logs.toString());
    }

    @Test
    void aPolicyPhileasWouldRefuseIsRefusedWithItsReason() throws Exception {
        input(3);
        // The schema describes it: the inventory refuses it, naming the setting, and stores nothing.
        final String c = config("bad-format", "", HMAC_POLICY.replace("[%t-%h]", "[%t]")).toString();
        assertEquals(ExitCodes.ERROR, process("inventory", "-c", c));
        assertTrue(logs.toString().contains(
                "/identifiers/emailAddress/emailAddressFilterStrategies/0/hmacFormat does not match \"%h\""),
                logs.toString());
        assertTrue(store.list("output-bucket", "out/").isEmpty());

        // The schema cannot describe it: the first process that redacts refuses it as a policy error, with Phileas's
        // reason and without the pattern.
        final String regex = """
                {"identifiers":{"identifiers":[{"classification":"invented","pattern":"(an invented unclosed group"}]}}
                """;
        assertEquals(ExitCodes.ERROR, process("run", "-c", config("bad-regex", "", regex).toString()));
        assertTrue(logs.toString().contains("Phileas could not build the policy's filters: The identifier 'invented' "
                + "pattern is not a valid regular expression: Unclosed group. The pattern is not logged."), logs.toString());
        assertFalse(logs.toString().contains("an invented unclosed group"), logs.toString());
        final RunLayout layout = new RunLayout("output-bucket", "out/", "bad-regex");
        assertTrue(store.list(layout.bucket(), layout.partsPrefix()).isEmpty());
    }

    @Test
    void aRunStartedBeforeTheSchemaCheckIsResumed() throws Exception {
        input(3);
        // Accepted by Phileas, which ignores the misspelling, and not by the schema: as a run an earlier version
        // inventoried, with no check.
        final String policy = """
                {"identifiers":{"ssn":{"ssnFilterStrategies":[{"strategy":"REDACT"}]},
                  "date":{"dateFilterStrategies":[{"strategy":"REDACT","shiftDayz":3}]}}}
                """;
        final Path c = config("before-check", "", policy);
        assertEquals(ExitCodes.ERROR, process("inventory", "-c", c.toString()), "a new run is checked");
        new ai.philterd.batch.inventory.Inventory(store, ai.philterd.batch.config.ConfigLoader.load(c),
                java.time.Clock.systemUTC()).run(policy.getBytes(StandardCharsets.UTF_8), null);
        // Resumed by this version, it is not checked again, and finishes.
        assertEquals(ExitCodes.OK, process("run", "-c", c.toString()));
        assertEquals(3, records("before-check").size());
    }

    @Test
    void aWorkerStoppedMidShardAndAnotherProcessResumingItGiveTheSameReplacements() throws Exception {
        input(28);
        final Path c = config("resumed-run", "");
        // A part, and a progress save, after every entry, so a stop leaves the shard partly done.
        Files.writeString(c, Files.readString(c).replace("worker: {threads: 2, onnx_threads: 1}",
                "worker: {threads: 1, onnx_threads: 1, flush_bytes: 1}"));
        assertEquals(ExitCodes.OK, process("inventory", "-c", c.toString()));

        // The first worker is stopped, as by a SIGTERM on a reclaimed spot node, once it has written a part of a
        // shard with more entries, so that shard is left partly done. Shards are claimed in random order, and one
        // of a single entry would be done by then.
        final RunLayout shards = new RunLayout("output-bucket", "out/", "resumed-run");
        final Set<String> multiEntry = new HashSet<>();
        for (final ObjectInfo o : store.list(shards.bucket(), shards.shardsPrefix())) {
            final ai.philterd.batch.run.Formats.Shard shard = Json.read(store.get(shards.bucket(), o.key())
                    .orElseThrow().data(), ai.philterd.batch.run.Formats.Shard.class);
            if (shard.entries().size() > 1) {
                multiEntry.add(shard.shard());
            }
        }
        assertFalse(multiEntry.isEmpty());
        ai.philterd.batch.keys.Secrets.forget();
        final ai.philterd.batch.worker.StopSignal stop = new ai.philterd.batch.worker.StopSignal();
        final List<String> firstParts = java.util.Collections.synchronizedList(new ArrayList<>());
        final Pattern partOf = Pattern.compile(".*/parts/part-(\\d+)-.*");
        store.setFault((op, key) -> {
            final Matcher m = partOf.matcher(key);
            if (op.equals("put") && m.matches() && !stop.stopped() && multiEntry.contains(m.group(1))) {
                firstParts.add(key.substring(key.indexOf('/') + 1));
                stop.stop();
            }
            return false;
        });
        final int stopped = WorkerFactory.create(store, ai.philterd.batch.config.ConfigLoader.load(c), stop).run(false);
        store.setFault(null);
        assertEquals(ExitCodes.STOPPED, stopped);
        assertEquals(1, firstParts.size(), firstParts.toString());
        final RunLayout layout = new RunLayout("output-bucket", "out/", "resumed-run");
        final String stoppedShard = firstParts.getFirst().replaceAll(".*/parts/part-(\\d+)-.*", "$1");
        assertFalse(store.get(layout.bucket(), layout.done(stoppedShard)).isPresent(),
                "shard " + stoppedShard + " was left partly done");

        // A new process reads the key again, resumes that shard from its saved cursor, and does the rest.
        assertEquals(ExitCodes.OK, process("work", "-c", c.toString()));
        final Matcher partName = Pattern.compile(".*/part-\\d+-(.+)-\\d{5}\\.jsonl").matcher(firstParts.getFirst());
        assertTrue(partName.matches(), firstParts.getFirst());
        final String firstWorker = partName.group(1);
        boolean resumed = false;
        for (final ObjectInfo done : store.list(layout.bucket(), layout.donePrefix())) {
            final ai.philterd.batch.run.Formats.DoneMarker marker = Json.read(store.get(layout.bucket(), done.key())
                    .orElseThrow().data(), ai.philterd.batch.run.Formats.DoneMarker.class);
            if (marker.parts().contains(firstParts.getFirst())) {
                assertNotEquals(firstWorker, marker.holder());
                assertTrue(marker.parts().size() > 1, "the resumed shard has parts from both: " + marker.parts());
                resumed = true;
            }
        }
        assertTrue(resumed, "a second worker completed the stopped shard");
        assertEquals(ExitCodes.OK, process("finalize", "-c", c.toString()));

        // One replacement per SSN across both workers, no two SSNs sharing one, and the same as an uninterrupted run.
        final Map<Integer, String[]> records = records("resumed-run");
        assertEquals(28, records.size());
        // Resumed from the cursor, not redone: each record once.
        long lines = 0;
        for (final ObjectInfo part : store.list(layout.bucket(), layout.partsPrefix())) {
            lines += new String(store.get(layout.bucket(), part.key()).orElseThrow().data(), StandardCharsets.UTF_8)
                    .lines().count();
        }
        assertEquals(28, lines);
        final Map<String, Set<String>> bySsn = new HashMap<>();
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            bySsn.computeIfAbsent(ssn(e.getKey() % 7), k -> new HashSet<>()).add(e.getValue()[0]);
        }
        final Set<String> all = new HashSet<>();
        for (final Set<String> replacements : bySsn.values()) {
            assertEquals(1, replacements.size(), bySsn.toString());
            all.addAll(replacements);
        }
        assertEquals(7, all.size());
        assertEquals(ExitCodes.OK, process("run", "-c", config("uninterrupted-run", "").toString()));
        final Map<Integer, String[]> uninterrupted = records("uninterrupted-run");
        for (final Map.Entry<Integer, String[]> e : records.entrySet()) {
            assertEquals(uninterrupted.get(e.getKey())[0], e.getValue()[0]);
        }
        assertNoKeyMaterial();
    }

    @Test
    void aRetryKeepsItsSourceRunsKeyAfterARotation() throws Exception {
        input(7);
        // Not UTF-8, so the source run quarantines it; the retry reads it as ISO-8859-1.
        store.put("input-bucket", "in/latin.txt", ("Record 99: SSN " + ssn(0) + " for " + email(0) + " end caf\u00e9\n")
                .getBytes(StandardCharsets.ISO_8859_1), "text/plain");
        assertEquals(ExitCodes.OK, process("run", "-c", config("keyed-source", "quarantine: {max_percent: 50}\n").toString()));
        final Map<Integer, String[]> source = records("keyed-source");
        assertFalse(source.containsKey(99), "quarantined in the source run");

        secrets.put("v2", V2);
        assertEquals(ExitCodes.OK, process("run", "-c", config("keyed-retry", """
                plain_text: {charset: ISO-8859-1}
                retry_of: {run_id: keyed-source}
                """).toString()));
        final RunLayout layout = new RunLayout("output-bucket", "out/", "keyed-retry");
        final RunSettings settings = Json.read(store.get(layout.bucket(), layout.settings()).orElseThrow().data(),
                RunSettings.class);
        assertEquals("v1", settings.key().versionId(), "pinned to the source run's version, not the current v2");
        // The retried record's SSN gets the replacement the source run gave the same SSN.
        final Map<Integer, String[]> retried = records("keyed-retry");
        assertEquals(Set.of(99), retried.keySet());
        assertEquals(source.get(0)[0], retried.get(99)[0]);
    }

    @Test
    void readsTheSecretOncePerProcessWhateverTheNumberOfEntries() throws Exception {
        input(4);
        assertEquals(ExitCodes.OK, process("run", "-c", config("small", "").toString()));
        final int small = secrets.reads.getAndSet(0);
        for (int i = 0; i < 60; i++) {
            Fixtures.put(store, "in/large/record-" + i + ".txt", "Record " + i + ": SSN " + ssn(i % 7) + " for "
                    + email(i % 5) + " end\n");
        }
        assertEquals(ExitCodes.OK, process("run", "-c", config("large", "").toString()));
        assertEquals(small, secrets.reads.get());
        // One read for the process: inventory reads the current version, and the workers reuse it as the pin.
        assertEquals(1, small);

        // Step by step, one read per process that needs the key, and none for finalize.
        secrets.reads.set(0);
        final String c = config("steps", "").toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        assertEquals(ExitCodes.OK, process("work", "-c", c));
        assertEquals(ExitCodes.OK, process("work", "-c", c));
        assertEquals(ExitCodes.OK, process("finalize", "-c", c));
        assertEquals(3, secrets.reads.get());
    }

    @Test
    void aWorkerGivenAnotherKeyStopsBeforeWritingOutput() throws Exception {
        input(6);
        final String c = config("mismatch", "").toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        final List<String> before = keys();

        // The pinned version now holds another value (a secret recreated under the same name, in effect).
        secrets.versions.put("v1", V2.getBytes(StandardCharsets.UTF_8));
        assertEquals(ExitCodes.ERROR, process("work", "-c", c));
        assertTrue(logs.toString().contains("its fingerprint differs"), logs.toString());
        // A configuration naming another secret.
        secrets.versions.put("v1", V1.getBytes(StandardCharsets.UTF_8));
        final Path other = dir.resolve("other.yaml");
        Files.writeString(other, Files.readString(Path.of(c)).replace(FakeSecrets.ARN,
                "arn:aws:secretsmanager:us-east-1:111122223333:secret:other-ZyXwVu"));
        assertEquals(ExitCodes.ERROR, process("work", "-c", other.toString()));
        assertEquals(before, keys(), "nothing was written");

        // With the right key, the run goes on.
        assertEquals(ExitCodes.OK, process("work", "-c", c));
    }

    @Test
    void aKeyedPolicyNeedsASecretAndMayNotHoldAKey() throws Exception {
        input(2);
        final String none = config("no-secret", "").toString();
        Files.writeString(Path.of(none), Files.readString(Path.of(none)).replaceAll("pseudonymization: .*\n", ""));
        assertEquals(ExitCodes.ERROR, process("inventory", "-c", none));
        assertTrue(logs.toString().contains("need a key, and the deployment has no pseudonymization secret"),
                logs.toString());
        assertTrue(store.list("output-bucket", "out/").isEmpty());

        for (final String block : List.of("\"fpe\":{\"key\":\"2DE79D232DF5585D68CE47882AE256D6\",\"tweak\":\"CBD09280979564\"}",
                "\"fpe\":{\"key\":\"env:HOME\"}", "\"crypto\":{\"key\":\"${HOME}\"}", "\"crypto\":{\"iv\":\"00\"}",
                "\"hmac\":{\"key\":\"an invented key written in the policy\"}")) {
            final Path policy = dir.resolve("with-key.json");
            Files.writeString(policy, KEYED_POLICY.replace("{\"name\"", "{" + block + ",\"name\""));
            final Path c = dir.resolve("with-key.yaml");
            Files.writeString(c, Files.readString(config("with-key", "")).replaceAll("policy: .*\n",
                    Matcher.quoteReplacement("policy: " + policy + "\n")));
            assertEquals(ExitCodes.ERROR, process("inventory", "-c", c.toString()), block);
        }
        assertTrue(logs.toString().contains("Philter Batch does not take keys in a policy"), logs.toString());
        assertFalse(logs.toString().contains("2DE79D232DF5585D68CE47882AE256D6"), "the refused key is not echoed");
        assertTrue(store.list("output-bucket", "out/").isEmpty());
    }

    @Test
    void theSampleReportWarnsAboutRiskyStrategies() throws Exception {
        input(6);
        final String c = config("warned", "sample: {enabled: true, size: 3}\n").toString();
        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        assertTrue(logs.toString().contains("uses LAST_4"), logs.toString());
        assertEquals(ExitCodes.OK, process("sample", "-c", c));
        final RunLayout layout = new RunLayout("output-bucket", "out/", "warned");
        final SampleReport report = Json.read(store.get(layout.bucket(), layout.sampleReport()).orElseThrow().data(),
                SampleReport.class);
        final List<String> warned = new ArrayList<>();
        report.policyWarnings().forEach(w -> warned.add(w.strategy() + " " + w.where()));
        assertEquals(List.of("CRYPTO_REPLACE identifiers.emailAddress.emailAddressFilterStrategies[0]",
                "LAST_4 identifiers.creditCard.creditCardFilterStrategies[0]",
                "HASH_SHA256_REPLACE identifiers.phoneNumber.phoneNumberFilterStrategies[0]"), warned);
        final String html = new String(store.get(layout.bucket(), layout.sampleReportHtml()).orElseThrow().data(),
                StandardCharsets.UTF_8);
        assertTrue(html.contains("<h2>Policy warnings</h2>"), html);
        assertTrue(html.contains("<b>LAST_4</b>"), html);
        assertNoKeyMaterial();
    }

    @Test
    void fpeKeyPrintsTheRunsKeyAndNothingElseWritesIt() throws Exception {
        input(3);
        final String c = config("printed", "").toString();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final PrintStream original = Console.out;
        Console.out = new PrintStream(out, true, StandardCharsets.UTF_8);
        try {
            assertEquals(ExitCodes.OK, process("inventory", "-c", c));
            secrets.put("v2", V2);
            assertEquals(ExitCodes.OK, process("fpe-key", "-c", c));
        } finally {
            Console.out = original;
        }
        final RunKeys v1 = RunKeys.derive(FakeSecrets.ARN, new MasterSecret(V1.getBytes(StandardCharsets.UTF_8), "v1"));
        assertEquals("{\"fpe\":{\"key\":\"" + v1.fpe().getKey() + "\",\"tweak\":\"" + v1.fpe().getTweak() + "\"}}",
                out.toString(StandardCharsets.UTF_8).strip(), "the pinned version's, not the current one's");
        assertNoKeyMaterial();
    }

    private List<String> keys() {
        return store.list("output-bucket", "out/").stream().map(ObjectInfo::key).sorted().toList();
    }

    /** No secret value or derived key, as text or as raw bytes, in any object or log line. */
    private void assertNoKeyMaterial() {
        final List<String> forbidden = new ArrayList<>();
        for (final String value : List.of(V1, V2)) {
            forbidden.add(value);
            final RunKeys keys = RunKeys.derive(FakeSecrets.ARN, new MasterSecret(value.getBytes(StandardCharsets.UTF_8), "v"));
            for (final String hex : List.of(keys.fpe().getKey(), keys.fpe().getTweak(), keys.crypto().getKey(),
                    keys.hmac().getKeyAsWritten(), keys.shiftKey())) {
                forbidden.add(hex);
                forbidden.add(hex.toUpperCase(Locale.ROOT));
                forbidden.add(new String(java.util.HexFormat.of().parseHex(hex), StandardCharsets.ISO_8859_1));
            }
        }
        for (final String bucket : List.of("output-bucket", "input-bucket")) {
            for (final ObjectInfo o : store.list(bucket, "")) {
                final String data = new String(store.get(bucket, o.key()).orElseThrow().data(), StandardCharsets.ISO_8859_1);
                for (final String f : forbidden) {
                    assertFalse(data.contains(f), "key material in " + o.key());
                }
            }
        }
        assertNotNull(logs.toString());
        for (final String f : forbidden) {
            assertFalse(logs.toString().contains(f), "key material in the logs");
        }
    }

}
