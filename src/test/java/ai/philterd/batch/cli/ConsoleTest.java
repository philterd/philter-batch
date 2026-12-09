/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.Fixtures;
import ai.philterd.batch.PhilterBatch;
import ai.philterd.batch.TestClock;
import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.console.Workflows;
import ai.philterd.batch.run.Formats.GateDecision;
import ai.philterd.batch.run.Formats.Report;
import ai.philterd.batch.run.Formats.Success;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.InMemoryObjectStore;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The console's commands, as an operator runs them through kubectl exec, against an in-memory bucket. */
class ConsoleTest {

    private static final String RUN = "console-run";

    private final Function<RunConfig.Store, ObjectStore> originalStore = Common.storeFactory;
    private final Function<String, String> originalEnvironment = Common.environment;
    private final PrintStream originalOut = Console.out;
    private final InputStream originalIn = Console.in;
    private final Supplier<Workflows> originalWorkflows = Console.workflows;
    private final java.time.Clock originalClock = Console.clock;
    private final java.util.function.BooleanSupplier originalTerminal = Console.terminal;
    private final Console.Sleeper originalSleeper = Console.sleeper;

    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final FakeWorkflows workflows = new FakeWorkflows();
    private ByteArrayOutputStream out;

    @TempDir
    Path dir;

    /** Records submissions; each submitted workflow is Running until the test says otherwise. */
    static final class FakeWorkflows implements Workflows {
        final List<Info> workflows = new ArrayList<>();
        boolean unreachable;

        @Override
        public String submit(final String runId) {
            final String name = runId + "-w" + workflows.size();
            workflows.addFirst(new Info(name, runId, "Running", Instant.parse("2026-11-26T12:00:00Z"), null, null));
            return name;
        }

        @Override
        public List<Info> list() {
            if (unreachable) {
                throw new ConfigException("Not in a Kubernetes pod with a service account.");
            }
            return List.copyOf(workflows);
        }

        void finish(final String phase) {
            final Info w = workflows.removeFirst();
            workflows.addFirst(new Info(w.name(), w.runId(), phase, w.started(), Instant.parse("2026-11-26T13:00:00Z"),
                    "Failed".equals(phase) ? "child failed" : null));
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Common.storeFactory = s -> store;
        final Path deployment = dir.resolve("deployment.yaml");
        Files.writeString(deployment, """
                store: {type: s3, region: us-east-1}
                output: {bucket: output-bucket, prefix: out/}
                """);
        Common.environment = name -> name.equals("PHILTER_BATCH_DEPLOYMENT") ? deployment.toString() : null;
        Console.workflows = () -> workflows;
        Console.clock = TestClock.at("2026-11-26T12:30:00Z");
        for (int i = 0; i < 12; i++) {
            Fixtures.put(store, "in/letter-" + i + ".txt", "Letter " + i + ": mail avery" + i + "@example.com or "
                    + "call about SSN 123-45-67" + String.format("%02d", i) + ".\n");
        }
    }

    @AfterEach
    void restore() {
        Common.storeFactory = originalStore;
        Common.environment = originalEnvironment;
        Console.out = originalOut;
        Console.in = originalIn;
        Console.workflows = originalWorkflows;
        Console.clock = originalClock;
        Console.terminal = originalTerminal;
        Console.sleeper = originalSleeper;
    }

    /** Runs a command with the given standard input, and returns its exit code; its output is in {@link #out}. */
    private int execIn(final String stdin, final String... args) {
        out = new ByteArrayOutputStream();
        Console.out = new PrintStream(out, true, StandardCharsets.UTF_8);
        Console.in = new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8));
        return PhilterBatch.execute(args);
    }

    private int exec(final String... args) {
        return execIn("", args);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String runYaml(final String extra) {
        return """
                run_id: console-run
                input: {bucket: input-bucket, prefix: in/}
                output: {mode: text}
                lease: {initial_seconds: 60, renew_seconds: 10}
                sample: {size: 4, price_per_worker_hour: 1.25}
                """ + extra;
    }

    /** Configures the run and stores its policy, as the operator does first. */
    private void configured() {
        assertEquals(ExitCodes.OK, execIn(runYaml(""), "configure", "--stdin"));
        assertEquals(ExitCodes.OK, execIn(Fixtures.REGEX_POLICY, "set-policy", RUN, "--stdin"));
    }

    /** What the workflow's steps do, as its pods run them. */
    private void workflowUntilTheSampleGate() {
        assertEquals(ExitCodes.OK, exec("check-store", "--run-id", RUN));
        assertEquals(ExitCodes.OK, exec("inventory", "--run-id", RUN));
        assertEquals(ExitCodes.OK, exec("sample", "--run-id", RUN, "--threads", "2", "--worker-pods", "3"));
    }

    @Test
    void operatorRunsAWholeRunFromTheConsole() throws Exception {
        Fixtures.put(store, "in/plan.dwg", "a drawing, which no handled type reads");
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("not configured"), output());

        assertEquals(ExitCodes.OK, execIn(runYaml(""), "configure", "--stdin"));
        assertTrue(output().contains("Configured run console-run: s3://output-bucket/out/runs/console-run/config/run.yaml"),
                output());
        assertTrue(output().contains("set-policy console-run"), output());
        assertEquals(ExitCodes.ERROR, exec("submit", RUN), "no policy yet");
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("configured, without a policy"), output());
        assertTrue(output().contains("Sample gate:  not reached"), output());

        assertEquals(ExitCodes.OK, execIn(Fixtures.REGEX_POLICY, "set-policy", RUN, "--stdin"));
        assertTrue(output().contains("Stored the policy of run console-run (sha256:"), output());
        assertFalse(output().contains("leftover check"), output());

        assertEquals(ExitCodes.OK, exec("submit", RUN));
        assertTrue(output().contains("Submitted run console-run as workflow console-run-w0."), output());
        assertEquals(ExitCodes.ERROR, exec("submit", RUN), "already running");
        assertEquals(1, workflows.workflows.size());

        workflowUntilTheSampleGate();
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("waiting for a decision on the sample (waiting on a person)"), output());
        assertTrue(output().contains("console-run-w0, Running"), output());
        assertTrue(output().contains("12 documents"), output());
        assertTrue(output().contains("4 shards, 4 done; report written"), output());
        assertTrue(output().contains("Sample gate:  waiting"), output());
        assertEquals(ExitCodes.ERROR, exec("work", "--run-id", RUN), "not approved");

        assertEquals(ExitCodes.OK, exec("sample-report", RUN));
        final String html = output();
        assertTrue(html.startsWith("<!DOCTYPE html>"));
        assertTrue(html.contains("title=\"email-address\">{{{REDACTED-email-address}}}</mark>"), html);
        assertTrue(html.contains("title=\"ssn\">{{{REDACTED-ssn}}}</mark>"), html);
        assertFalse(html.contains("@example.com"), "no original value in the report");
        assertFalse(html.contains("123-45-67"), "no original value in the report");
        assertTrue(html.contains("USD (at 1.2500 USD per worker pod hour)"), html);
        assertTrue(html.contains("<b>1 file in the input was skipped.</b>"), html);
        assertFalse(html.contains("plan.dwg"), "no key in the report");
        assertEquals(ExitCodes.OK, exec("sample-report", RUN, "--json"));
        assertTrue(output().contains("\"worker_pods\":3"), output());

        final Path decision = dir.resolve("gate/decision");
        assertEquals(ExitCodes.OK, exec("approve", RUN, "sample", "--by", "Test Reviewer", "--note", "spot-checked"));
        assertTrue(output().contains("Recorded: the sample gate of run console-run is approved."), output());
        assertTrue(output().contains("Skipped, and neither redacted nor copied to the output: 1 (UNSUPPORTED_TYPE 1); "
                + "extensions not handled: dwg 1. The keys are in inventory/skipped-*.jsonl under the run's prefix."),
                output());
        assertEquals(ExitCodes.OK, exec("approve", RUN, "sample"));
        assertTrue(output().contains("Already recorded"), output());
        assertEquals(ExitCodes.ERROR, exec("reject", RUN, "sample"), "already approved");
        assertEquals(ExitCodes.OK, exec("await-gate", "--run-id", RUN, "--gate", "sample", "--decision-file",
                decision.toString()));
        assertEquals("approved\n", output());
        assertEquals("approved", Files.readString(decision));

        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Sample gate:  approved 2026-11-26T12:30:00Z by Test Reviewer: spot-checked"),
                output());
        assertEquals(ExitCodes.OK, exec("work", "--run-id", RUN, "--threads", "2"));
        assertEquals(ExitCodes.OK, exec("finalize", "--run-id", RUN));
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("waiting for a decision on the release (waiting on a person)"), output());
        assertEquals(ExitCodes.OK, exec("approve", RUN, "release", "--by", "Test Reviewer"));
        assertEquals(ExitCodes.OK, exec("await-gate", "--run-id", RUN, "--gate", "release"));
        assertEquals("approved\n", output());
        workflows.finish("Succeeded");

        assertEquals(ExitCodes.OK, exec("status", RUN, "--json"));
        assertTrue(output().contains("\"stage\":\"FINISHED\""), output());
        assertEquals(ExitCodes.OK, exec("status", RUN, "--watch"));
        assertTrue(output().contains("Stopped watching: the run finished."), output());
        assertEquals(ExitCodes.ERROR, exec("submit", RUN), "finished");
        final RunLayout layout = new RunLayout("output-bucket", "out/", RUN);
        final Success success = Json.read(store.get(layout.bucket(), layout.success()).orElseThrow().data(), Success.class);
        assertEquals(12, success.counts().records());
        assertEquals(ExitCodes.ERROR, execIn(runYaml(""), "configure", "--stdin"), "a started run's configuration is fixed");
        assertEquals(ExitCodes.ERROR, execIn(Fixtures.REGEX_POLICY, "set-policy", RUN, "--stdin"));
    }

    /** Three files that do not decode as UTF-8, quarantined UNDECODABLE: 3 of 15 entries, above the default 5%. */
    private void undecodable() {
        for (int i = 0; i < 3; i++) {
            store.put(Fixtures.INPUT, "in/binary-" + i + ".txt", new byte[] {(byte) 0xC3, (byte) 0x28, 0x41},
                    "text/plain");
        }
    }

    @Test
    void quarantinesAboveTheLimitHoldTheRelease() throws Exception {
        undecodable();
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        workflowUntilTheSampleGate();
        assertEquals(ExitCodes.OK, exec("approve", RUN, "sample"));
        assertEquals(ExitCodes.OK, exec("work", "--run-id", RUN, "--threads", "2"));

        // Before finalize: counted from the completed shards' counts objects.
        final RunLayout layout = new RunLayout("output-bucket", "out/", RUN);
        assertEquals(store.list(layout.bucket(), layout.donePrefix()).size(),
                store.list(layout.bucket(), layout.countsPrefix()).size(), "one counts object per done shard");
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Quarantined:  3 of 15 entries in completed shards (20.00%; limit 5%), above the "
                + "limit so far"), output());
        assertTrue(output().contains("by reason:  UNDECODABLE 3"), output());
        // A shard whose counts object is missing is counted from its done marker.
        for (final ObjectInfo o : store.list(layout.bucket(), layout.countsPrefix())) {
            store.delete(layout.bucket(), o.key());
        }
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Quarantined:  3 of 15 entries in completed shards (20.00%"), output());

        // The release gate holds the run: finalize succeeds, a plain approval is refused.
        assertEquals(ExitCodes.OK, exec("finalize", "--run-id", RUN));
        final Report report = Json.read(store.get(layout.bucket(), layout.report()).orElseThrow().data(), Report.class);
        assertEquals(20.0, report.quarantinedPercent(), 1e-9);
        assertEquals(5.0, report.quarantineMaxPercent());
        assertTrue(report.quarantineLimitExceeded());
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Quarantined:  3 of 15 entries (20.00%; limit 5%), ABOVE THE LIMIT"), output());
        assertTrue(output().contains("release --by \"<name>\" --accept-quarantine, or reject"), output());
        assertEquals(ExitCodes.ERROR, exec("approve", RUN, "release", "--by", "Test Reviewer"));
        assertEquals(ExitCodes.OK, exec("approve", RUN, "release", "--by", "Test Reviewer", "--accept-quarantine"));
        final GateDecision decision = Json.read(store.get(layout.bucket(), layout.gateMarker("release", "approved"))
                .orElseThrow().data(), GateDecision.class);
        assertEquals(Boolean.TRUE, decision.quarantineAccepted());
    }

    @Test
    void withoutAReleaseGateQuarantinesAboveTheLimitFailFinalize() {
        undecodable();
        assertEquals(ExitCodes.OK, execIn(runYaml("release_gate: {enabled: false}\nquarantine: {max_percent: 25}\n"),
                "configure", "--stdin"));
        assertEquals(ExitCodes.OK, execIn(Fixtures.REGEX_POLICY, "set-policy", RUN, "--stdin"));
        workflowUntilTheSampleGate();
        assertEquals(ExitCodes.OK, exec("approve", RUN, "sample"));
        assertEquals(ExitCodes.OK, exec("work", "--run-id", RUN, "--threads", "2"));
        assertEquals(ExitCodes.OK, exec("finalize", "--run-id", RUN), "20% is within a 25% limit");

        // The same run with the default limit (configure refuses a started run, so the stored file is replaced):
        // finalize ends with exit code 6, and again on a rerun.
        store.put("output-bucket", new RunLayout("output-bucket", "out/", RUN).storedConfig(),
                runYaml("release_gate: {enabled: false}\n").getBytes(StandardCharsets.UTF_8), "application/yaml");
        assertEquals(ExitCodes.QUARANTINE_LIMIT, exec("finalize", "--run-id", RUN));
        assertEquals(ExitCodes.QUARANTINE_LIMIT, exec("finalize", "--run-id", RUN));
    }

    @Test
    void aRejectedSampleEndsTheRun() {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        workflowUntilTheSampleGate();
        assertEquals(ExitCodes.OK, exec("reject", RUN, "sample", "--by", "Test Reviewer", "--note", "wrong policy"));
        assertEquals(ExitCodes.OK, exec("await-gate", "--run-id", RUN, "--gate", "sample"));
        assertEquals("rejected\n", output());
        workflows.finish("Succeeded");
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("ended: the sample was rejected"), output());
        assertEquals(ExitCodes.REJECTED, exec("status", RUN, "--watch"));
        assertTrue(output().contains("Stopped watching: the run ended: the sample was rejected."), output());
        assertEquals(ExitCodes.ERROR, exec("submit", RUN), "a rejected run is not resubmitted");
        assertEquals(ExitCodes.ERROR, exec("work", "--run-id", RUN));
        assertEquals(ExitCodes.ERROR, exec("approve", RUN, "sample"));
    }

    @Test
    void statusSaysWhenNoWorkflowIsRunningTheRun() {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        assertEquals(ExitCodes.OK, exec("inventory", "--run-id", RUN));
        workflows.finish("Failed");
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("redacting the sample"), output());
        assertTrue(output().contains("no workflow is running this run: philter-batch submit console-run"), output());
        assertTrue(output().contains("Failed"), output());
        assertEquals(ExitCodes.OK, exec("submit", RUN), "a stopped run is resubmitted to resume it");

        workflows.unreachable = true;
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("unknown (Not in a Kubernetes pod"), output());
    }

    @Test
    void configureChecksTheConfiguration() {
        assertEquals(ExitCodes.ERROR, execIn(runYaml("policy: /config/policy.json\n"), "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(runYaml("worker: {threads: 4}\n"), "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(runYaml("store: {type: s3, region: eu-west-1}\n"), "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(runYaml("").replace("output: {mode: text}", "output: {bucket: other}"),
                "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(runYaml("nonsense: 1\n"), "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn("", "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(runYaml(""), "configure"), "neither --stdin nor a file");
        // The same location, given explicitly, is accepted.
        assertEquals(ExitCodes.OK, execIn(runYaml("store: {type: s3, region: us-east-1}\n").replace(
                "output: {mode: text}", "output: {bucket: output-bucket, prefix: out/, mode: text}"),
                "configure", "--stdin"));
        // set-policy checks the policy, and needs a configured run.
        assertEquals(ExitCodes.ERROR, execIn("{\"identifiers\":", "set-policy", RUN, "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn("{\"identifiers\":{\"person\":{\"phEyeConfiguration\":{\"modelPath\":"
                + "\"not-in-this-image\"}}}}", "set-policy", RUN, "--stdin"));
        assertEquals(ExitCodes.ERROR, execIn(Fixtures.REGEX_POLICY, "set-policy", "other-run", "--stdin"));
        // A setting the schema refuses, here an HMAC length Phileas would refuse only in the workers, is refused
        // before anything is stored.
        assertEquals(ExitCodes.ERROR, execIn("{\"identifiers\":{\"ssn\":{\"ssnFilterStrategies\":[{\"strategy\":"
                + "\"REDACT\",\"hmacLength\":8}]}}}", "set-policy", RUN, "--stdin"));
        assertEquals(ExitCodes.ERROR, exec("status", "bad/run"));
        assertEquals(ExitCodes.ERROR, exec("sample-report", RUN), "no report yet");
        assertEquals(ExitCodes.ERROR, exec("approve", RUN, "nonsense"));
        assertEquals(ExitCodes.ERROR, exec("approve", RUN), "the gate is required");
    }

    @Test
    void podCommandsReadTheStoredRunAndRefuseAMissingOne() throws Exception {
        assertEquals(ExitCodes.ERROR, exec("inventory", "--run-id", RUN), "not configured");
        assertEquals(ExitCodes.OK, execIn(runYaml(""), "configure", "--stdin"));
        assertEquals(ExitCodes.ERROR, exec("inventory", "--run-id", RUN), "no policy");
        Common.environment = name -> null;
        assertEquals(ExitCodes.ERROR, exec("inventory", "--run-id", RUN), "no deployment");
        assertEquals(ExitCodes.USAGE, exec("inventory", "--run-id", RUN, "-c", "run.yaml"), "one or the other");
        assertEquals(ExitCodes.ERROR, exec("sample", "--run-id", RUN, "--worker-pods", "0"));
    }

    @Test
    void aLocalRunAboveTheQuarantineLimitExits6() throws Exception {
        undecodable();
        final Path policy = dir.resolve("policy.json");
        Files.writeString(policy, Fixtures.REGEX_POLICY);
        final Path config = dir.resolve("run.yaml");
        Files.writeString(config, """
                run_id: local-run
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: local/}
                policy: %s
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 2, onnx_threads: 1}
                sample: {enabled: false}
                """.formatted(policy));
        // run never waits at the release gate, so it exits 6 although release_gate.enabled is true.
        assertEquals(ExitCodes.QUARANTINE_LIMIT, exec("run", "-c", config.toString()));
        final RunLayout layout = new RunLayout("output-bucket", "local/", "local-run");
        final Success success = Json.read(store.get(layout.bucket(), layout.success()).orElseThrow().data(), Success.class);
        assertEquals(12, success.counts().records(), "the entries that were not quarantined are written");
        assertTrue(success.counts().quarantineLimitExceeded());
    }

    @Test
    void aLocalRunWaitsAtTheSampleGateUntilApproved() throws Exception {
        final Path policy = dir.resolve("policy.json");
        Files.writeString(policy, Fixtures.REGEX_POLICY);
        final Path config = dir.resolve("run.yaml");
        Files.writeString(config, """
                run_id: local-run
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: local/}
                policy: %s
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 2, onnx_threads: 1}
                sample: {size: 3}
                """.formatted(policy));
        final Thread approver = new Thread(() -> {
            final RunLayout layout = new RunLayout("output-bucket", "local/", "local-run");
            while (store.get(layout.bucket(), layout.sampleReport()).isEmpty()) {
                Thread.onSpinWait();
            }
            assertEquals(ExitCodes.OK, PhilterBatch.execute("approve", "-c", config.toString(), "sample"));
        });
        approver.start();
        assertEquals(ExitCodes.OK, exec("run", "-c", config.toString(), "--poll-seconds", "1"));
        approver.join();
        final RunLayout layout = new RunLayout("output-bucket", "local/", "local-run");
        final Success success = Json.read(store.get(layout.bucket(), layout.success()).orElseThrow().data(), Success.class);
        assertEquals(12, success.counts().records());
        assertEquals(ExitCodes.ERROR, exec("approve", "-c", config.toString(), "local-run", "sample"),
                "with -c, the gate only");
    }

    @Test
    void setPolicyNamesKeyedAndRiskyStrategies() throws Exception {
        configured();
        final String keyed = PseudonymizationTest.KEYED_POLICY;
        // Without a secret in the deployment, a keyed policy is refused.
        assertEquals(ExitCodes.ERROR, execIn(keyed, "set-policy", RUN, "--stdin"));

        final Path deployment = dir.resolve("deployment.yaml");
        Files.writeString(deployment, Files.readString(deployment) + "pseudonymization: {secret_arn: "
                + ai.philterd.batch.keys.FakeSecrets.ARN + "}\n");
        final ai.philterd.batch.keys.FakeSecrets secrets = new ai.philterd.batch.keys.FakeSecrets()
                .put("v1", "an invented console secret value, over 32 bytes").install();
        try {
            assertEquals(ExitCodes.OK, execIn(keyed, "set-policy", RUN, "--stdin"));
            assertTrue(output().contains("Warning: identifiers.creditCard.creditCardFilterStrategies[0] uses LAST_4. "
                    + "Keeps the last four characters of each value."), output());
            assertTrue(output().contains("uses CRYPTO_REPLACE"), output());
            assertTrue(output().contains("uses HASH_SHA256_REPLACE"), output());
            assertTrue(output().contains("Keyed from the pseudonymization secret " + ai.philterd.batch.keys.FakeSecrets.ARN
                    + ": CRYPTO_REPLACE, FPE_ENCRYPT_REPLACE."), output());
            assertEquals(0, secrets.reads.get(), "set-policy needs no key");
            // A policy with a key is refused, and the stored policy is the one before.
            final byte[] stored = store.get("output-bucket", "out/runs/console-run/config/policy.json").orElseThrow().data();
            assertEquals(ExitCodes.ERROR, execIn(keyed.replace("{\"name\"",
                    "{\"fpe\":{\"key\":\"2DE79D232DF5585D68CE47882AE256D6\",\"tweak\":\"CBD09280979564\"},\"name\""),
                    "set-policy", RUN, "--stdin"));
            assertTrue(java.util.Arrays.equals(stored,
                    store.get("output-bucket", "out/runs/console-run/config/policy.json").orElseThrow().data()));

            assertEquals(ExitCodes.OK, exec("submit", RUN));
            assertEquals(ExitCodes.OK, exec("inventory", "--run-id", RUN));
            assertEquals(ExitCodes.OK, exec("fpe-key", RUN));
            assertTrue(output().matches("\\{\"fpe\":\\{\"key\":\"[0-9a-f]{64}\",\"tweak\":\"[0-9a-f]{14}\"}}\\s*"),
                    output());
            assertEquals(ExitCodes.ERROR, exec("fpe-key"), "no run named");
        } finally {
            ai.philterd.batch.keys.FakeSecrets.uninstall();
        }
    }

    /** Runs a workflow step between refreshes, without its output. */
    private static void step(final String... args) {
        final PrintStream watching = Console.out;
        Console.out = new PrintStream(OutputStream.nullOutputStream());
        try {
            assertEquals(ExitCodes.OK, PhilterBatch.execute(args));
        } finally {
            Console.out = watching;
        }
    }

    @Test
    void watchPrintsALineARefreshUntilTheRunWaitsOnAPerson() {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        Console.terminal = () -> false;
        final TestClock clock = TestClock.at("2026-11-26T12:30:00Z");
        Console.clock = clock;
        final List<Runnable> between = List.of(
                () -> {
                    step("check-store", "--run-id", RUN);
                    step("inventory", "--run-id", RUN);
                },
                () -> step("sample", "--run-id", RUN, "--threads", "2", "--worker-pods", "3"));
        final int[] sleeps = {0};
        Console.sleeper = d -> {
            assertEquals(Duration.ofSeconds(5), d);
            clock.advance(d);
            between.get(sleeps[0]++).run();
        };
        assertEquals(ExitCodes.WAITING_ON_PERSON, exec("status", RUN, "--watch", "--interval", "5"));
        final List<String> lines = output().lines().toList();
        assertEquals(4, lines.size(), output());
        assertTrue(lines.get(0).startsWith("2026-11-26T12:30:00Z taking the inventory"), output());
        assertTrue(lines.get(1).startsWith("2026-11-26T12:30:05Z redacting the sample; shards 0 of "), output());
        assertTrue(lines.get(1).contains("; entries 0 of "), output());
        assertTrue(lines.get(2).startsWith("2026-11-26T12:30:10Z waiting for a decision on the sample"), output());
        assertTrue(lines.get(3).startsWith("Stopped watching: the run is waiting for a decision on the sample, waiting "
                + "on a person. Next: philter-batch sample-report console-run"), output());

        assertEquals(ExitCodes.ERROR, exec("status", RUN, "--watch", "--interval", "1"));
    }

    @Test
    void watchRedrawsATerminalAndShowsInterruptions() {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        workflowUntilTheSampleGate();
        final Workflows.Info w = workflows.workflows.removeFirst();
        workflows.workflows.addFirst(new Workflows.Info(w.name(), w.runId(), w.phase(), w.started(), null, null,
                Map.of(Workflows.STOPPED, 2, Workflows.NO_SHARD_LEFT, 1)));
        Console.terminal = () -> true;
        assertEquals(ExitCodes.WAITING_ON_PERSON, exec("status", RUN, "--watch"));
        assertTrue(output().startsWith("\033[H\033[2J"), output());
        assertTrue(output().contains("Refreshed 2026-11-26T12:30:00Z, every 10 seconds."), output());
        assertTrue(output().contains("Interrupted:  3 worker attempts (no shard left 1, stopped 2)"), output());
        assertTrue(output().contains("Stopped watching: the run is waiting for a decision on the sample, waiting on a "
                + "person.\n"), "the redrawn status already says what is next: " + output());

        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Interrupted:  3 worker attempts (no shard left 1, stopped 2)"), output());
    }

    @Test
    void watchStopsWhenTheWorkflowFailsOrIsGone() throws Exception {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        Console.sleeper = d -> workflows.finish("Failed");
        assertEquals(ExitCodes.WORKFLOW_FAILED, exec("status", RUN, "--watch", "--json"));
        final List<String> lines = output().lines().toList();
        assertEquals(2, lines.size(), "one JSON line a refresh, nothing else: " + output());
        assertEquals("Running", Json.MAPPER.readTree(lines.get(0)).path("workflow").path("phase").asText());
        assertEquals("Failed", Json.MAPPER.readTree(lines.get(1)).path("workflow").path("phase").asText());

        workflows.workflows.clear();
        Console.terminal = () -> false;
        assertEquals(ExitCodes.WAITING_ON_PERSON, exec("status", RUN, "--watch"));
        assertTrue(output().contains("Stopped watching: no workflow is running the run. Next: philter-batch submit "
                + "console-run"), output());
    }

    @Test
    void watchRidesOutAFewFailedRefreshes() throws Exception {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        assertEquals(ExitCodes.OK, exec("inventory", "--run-id", RUN));
        final int[] sleeps = {0};
        Console.sleeper = d -> {
            sleeps[0]++;
            workflows.unreachable = sleeps[0] < 3;
            if (sleeps[0] == 3) {
                workflows.finish("Failed");
            }
        };
        assertEquals(ExitCodes.WORKFLOW_FAILED, exec("status", RUN, "--watch", "--json"));
        final List<String> lines = output().lines().toList();
        assertEquals(2, lines.size(), "the failed refreshes are logged, not printed: " + output());
        for (final String line : lines) {
            assertEquals("console-run", Json.MAPPER.readTree(line).path("run_id").asText(), line);
        }

        assertEquals(ExitCodes.OK, exec("submit", RUN));
        Console.terminal = () -> false;
        sleeps[0] = 0;
        assertEquals(ExitCodes.WORKFLOW_FAILED, exec("status", RUN, "--watch"));
        assertTrue(output().contains("Z Refresh failed (2 in a row): Not in a Kubernetes pod"), output());
        assertEquals(5, output().lines().count(), "two refreshes, two failed ones, and why it stopped: " + output());
        assertTrue(output().lines().toList().getLast().startsWith("Stopped watching: workflow console-run-w1 Failed"),
                output());

        assertEquals(ExitCodes.OK, exec("submit", RUN));
        Console.sleeper = d -> workflows.unreachable = true;
        assertEquals(ExitCodes.ERROR, exec("status", RUN, "--watch"));
        assertTrue(output().contains("Refresh failed (4 in a row)"), output());
        assertFalse(output().contains("Refresh failed (5 in a row)"), output());
    }

    @Test
    void statusJsonHasTheProgressWithoutARate() throws Exception {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        assertEquals(ExitCodes.OK, exec("check-store", "--run-id", RUN));
        assertEquals(ExitCodes.OK, exec("inventory", "--run-id", RUN));
        assertEquals(ExitCodes.OK, exec("status", RUN, "--json"));
        final com.fasterxml.jackson.databind.JsonNode progress = Json.MAPPER.readTree(output()).path("progress");
        assertEquals(0, progress.path("entries_done").asLong(), output());
        assertTrue(progress.path("entries_total").asLong() > 0, output());
        assertEquals("measured only by status --watch", progress.path("note").asText(), output());
        assertTrue(progress.path("entries_per_minute").isMissingNode(), output());
        assertEquals(ExitCodes.OK, exec("status", RUN));
        assertTrue(output().contains("Rate:         measured only by status --watch"), output());
    }

    @Test
    void tuiNeedsATerminal() {
        Console.terminal = () -> false;
        assertEquals(ExitCodes.ERROR, exec("tui"));
    }

    /** Every screen the TUI can show for the run, rendered. */
    private static String screens(final ai.philterd.batch.tui.Tui tui) {
        return String.join("\n", tui.render(200, 60).lines());
    }

    @Test
    void tuiShowsTheRunAndRecordsTheSampleDecisionAsApproveDoes() throws Exception {
        configured();
        assertEquals(ExitCodes.OK, exec("submit", RUN));
        workflowUntilTheSampleGate();
        final ObjectStore s = Common.store(null);
        final TuiCommand.StoreData data = new TuiCommand.StoreData(s, Common.deployment(null));
        assertEquals(List.of(RUN), data.runIds());
        final ai.philterd.batch.tui.Tui tui = new ai.philterd.batch.tui.Tui(data, Console.clock,
                Duration.ofSeconds(5));
        tui.refresh();
        final StringBuilder seen = new StringBuilder(screens(tui));
        assertTrue(seen.toString().contains("console-run  Running     waiting for a decision on the sample"), seen.toString());
        tui.handle(ai.philterd.batch.tui.Key.of(ai.philterd.batch.tui.Key.Type.ENTER));
        seen.append(screens(tui));
        assertTrue(screens(tui).contains("Sample report (the report itself: philter-batch sample-report console-run"),
                screens(tui));
        assertTrue(screens(tui).contains("By type:      email-address 4, ssn 4"), screens(tui));
        tui.handle(ai.philterd.batch.tui.Key.of('a'));
        for (final char c : "Test Reviewer".toCharArray()) {
            tui.handle(ai.philterd.batch.tui.Key.of(c));
        }
        tui.handle(ai.philterd.batch.tui.Key.of(ai.philterd.batch.tui.Key.Type.ENTER));
        for (final char c : "spot-checked".toCharArray()) {
            tui.handle(ai.philterd.batch.tui.Key.of(c));
        }
        tui.handle(ai.philterd.batch.tui.Key.of(ai.philterd.batch.tui.Key.Type.ENTER));
        seen.append(screens(tui));
        tui.handle(ai.philterd.batch.tui.Key.of('y'));
        seen.append(screens(tui));
        assertTrue(screens(tui).contains("Recorded: the sample gate of run console-run is approved."), screens(tui));
        assertTrue(screens(tui).contains("Sample gate:  approved 2026-11-26T12:30:00Z by Test Reviewer: spot-checked"),
                screens(tui));

        // The marker approve writes, with the same fields.
        final RunLayout layout = new RunLayout("output-bucket", "out/", RUN);
        final GateDecision decision = Json.read(store.get(layout.bucket(), layout.gateMarker("sample", "approved"))
                .orElseThrow().data(), GateDecision.class);
        assertEquals("Test Reviewer", decision.by());
        assertEquals("spot-checked", decision.note());
        assertEquals(java.time.Instant.parse("2026-11-26T12:30:00Z"), decision.decided());
        assertTrue(decision.sampleReportSha256() != null && !decision.sampleReportSha256().isEmpty());
        assertEquals(ExitCodes.OK, exec("approve", RUN, "sample", "--by", "Test Reviewer"));
        assertTrue(output().contains("Already recorded"), output());

        // Counts and status only: no input text, value, or key on any screen.
        assertFalse(seen.toString().contains("@example.com"), seen.toString());
        assertFalse(seen.toString().contains("123-45-67"), seen.toString());
        assertFalse(seen.toString().contains("letter-"), seen.toString());
    }

    @Test
    void tuiDrawsOnATerminalAndGivesItBack() throws Exception {
        configured();
        final ByteArrayOutputStream screen = new ByteArrayOutputStream();
        // Like a person: Enter once the run list is drawn, opening the run; then q once the run is drawn.
        final InputStream keys = new InputStream() {
            private final String[][] script = {{"Philter Batch: runs in", "\r"}, {"Run console-run", "q"}};
            private int step;
            private byte[] pending = new byte[0];
            private int at;

            @Override
            public int read() throws java.io.IOException {
                while (at >= pending.length) {
                    if (step >= script.length) {
                        return -1;
                    }
                    final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    while (!screen.toString(StandardCharsets.UTF_8).contains(script[step][0])) {
                        if (System.nanoTime() > deadline) {
                            throw new java.io.IOException("never drawn: " + script[step][0]);
                        }
                        Thread.onSpinWait();
                    }
                    pending = script[step++][1].getBytes(StandardCharsets.UTF_8);
                    at = 0;
                }
                return pending[at++];
            }

            // One byte at a time: the default fills the buffer, waiting for keys the screen has not asked for yet.
            @Override
            public int read(final byte[] b, final int off, final int len) throws java.io.IOException {
                if (len == 0) {
                    return 0;
                }
                final int c = read();
                if (c < 0) {
                    return -1;
                }
                b[off] = (byte) c;
                return 1;
            }
        };
        // Built directly, so output is written to the stream as it is flushed. TerminalBuilder can give a terminal on a
        // pseudo-terminal whose output a thread copies to the stream, and closing it can lose what is not yet copied.
        final org.jline.terminal.Terminal terminal = new org.jline.terminal.impl.ExternalTerminal("test",
                "xterm-256color", keys, screen, StandardCharsets.UTF_8);
        terminal.setSize(new org.jline.terminal.Size(100, 30));
        final TuiCommand.Terminals original = TuiCommand.terminals;
        TuiCommand.terminals = () -> terminal;
        Console.terminal = () -> true;
        try {
            assertEquals(ExitCodes.OK, exec("tui", "--interval", "2"));
        } finally {
            TuiCommand.terminals = original;
        }
        final String drawn = screen.toString(StandardCharsets.UTF_8);
        assertTrue(drawn.contains("Philter Batch: runs in s3://output-bucket/out/runs/"), drawn);
        assertTrue(drawn.contains("Run console-run"), "Enter opened the run: " + drawn);
        assertTrue(drawn.contains("configured, not started"), drawn);
        assertTrue(drawn.contains("\u001b[?1049h") && drawn.contains("\u001b[?1049l"),
                "the alternate screen is entered and left");
        assertTrue(drawn.lastIndexOf("\u001b[?1049l") > drawn.lastIndexOf("Run console-run"), "left last");
    }

}
