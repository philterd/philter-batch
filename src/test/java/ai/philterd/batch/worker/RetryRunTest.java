/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.worker;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.Fixtures;
import ai.philterd.batch.TestClock;
import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.ConfigLoader;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.finalize.Finalizer;
import ai.philterd.batch.inventory.Inventory;
import ai.philterd.batch.redaction.TextRedactor;
import ai.philterd.batch.run.Formats.ManifestEntry;
import ai.philterd.batch.run.Formats.Report;
import ai.philterd.batch.run.Formats.RetrySource;
import ai.philterd.batch.run.Formats.RunSettings;
import ai.philterd.batch.run.Formats.TextRecord;
import ai.philterd.batch.run.Hashes;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.InMemoryObjectStore;
import ai.philterd.batch.store.ObjectInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryRunTest {

    private static final byte[] POLICY = Fixtures.REGEX_POLICY.getBytes(StandardCharsets.UTF_8);

    private final TestClock clock = TestClock.at("2026-11-25T12:00:00Z");
    private final InMemoryObjectStore store = new InMemoryObjectStore(clock);

    /** Fails on texts holding FLAKY while {@code failing}, as a timeout on a busy node would, and redacts otherwise. */
    private static final class Flaky implements TextRedactor {
        final Fixtures.FakeRedactor inner = new Fixtures.FakeRedactor();
        volatile boolean failing = true;

        @Override
        public Redaction redact(final String text) throws Exception {
            if (failing && text.contains("FLAKY")) {
                throw new IllegalStateException("busy");
            }
            return inner.redact(text);
        }
    }

    private final Flaky redactor = new Flaky();

    private static RunConfig config(final String runId, final String extra) {
        return ConfigLoader.parse("""
                run_id: %s
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: out/}
                lease: {initial_seconds: 60, renew_seconds: 10, max_clock_skew_seconds: 30}
                worker: {threads: 2, onnx_threads: 1}
                sample: {enabled: false}
                """.formatted(runId) + extra);
    }

    private void runToEnd(final RunConfig config, final byte[] policy) {
        new Inventory(store, config, clock).run(policy);
        assertEquals(ExitCodes.OK, new Worker(store, config, redactor, List.of(), clock, new StopSignal(), "proc")
                .run(false));
        assertEquals(ExitCodes.OK, new Finalizer(store, config, clock).run());
    }

    private String text(final String key) {
        return new String(store.get(Fixtures.OUTPUT, key).orElseThrow().data(), StandardCharsets.UTF_8);
    }

    private Map<String, ManifestEntry> manifest(final RunLayout layout) {
        final Map<String, ManifestEntry> byKey = new TreeMap<>();
        for (final ObjectInfo o : store.list(layout.bucket(), layout.manifestPrefix() + "documents-")) {
            for (final String line : text(o.key()).split("\n")) {
                final ManifestEntry m = Json.read(line.getBytes(StandardCharsets.UTF_8), ManifestEntry.class);
                byKey.put(m.key() + "#" + m.segment(), m);
            }
        }
        return byKey;
    }

    private List<TextRecord> records(final RunLayout layout) {
        final List<TextRecord> records = new ArrayList<>();
        for (final ObjectInfo part : store.list(layout.bucket(), layout.partsPrefix())) {
            for (final String line : text(part.key()).split("\n")) {
                records.add(Json.read(line.getBytes(StandardCharsets.UTF_8), TextRecord.class));
            }
        }
        return records;
    }

    private Report report(final RunLayout layout) {
        return Json.read(store.get(layout.bucket(), layout.report()).orElseThrow().data(), Report.class);
    }

    /** Every object of a run, with its ETag, to show a retry leaves its source alone. */
    private Map<String, String> objects(final RunLayout layout) {
        return store.list(layout.bucket(), layout.root()).stream()
                .collect(Collectors.toMap(ObjectInfo::key, ObjectInfo::etag, (a, b) -> a, TreeMap::new));
    }

    /** A source run with one good file, one that fails while the redactor is busy, one that always fails, and one
     * that is not UTF-8. */
    private RunLayout sourceRun() {
        Fixtures.put(store, "in/good.txt", "fine secret-a\n");
        Fixtures.put(store, "in/flaky.txt", "FLAKY secret-b\n");
        Fixtures.put(store, "in/broken.txt", "EXPLODE secret-c\n");
        store.put(Fixtures.INPUT, "in/latin.txt", "café secret-d\n".getBytes(StandardCharsets.ISO_8859_1),
                "text/plain");
        final RunConfig source = config("source", "");
        runToEnd(source, POLICY);
        final Map<String, ManifestEntry> m = manifest(new RunLayout(source));
        assertEquals("REDACTION_FAILED", m.get("in/flaky.txt#0").reason());
        assertEquals("REDACTION_FAILED", m.get("in/broken.txt#0").reason());
        assertEquals("UNDECODABLE", m.get("in/latin.txt#0").reason());
        return new RunLayout(source);
    }

    @Test
    void aRetryRedactsWhatNowSucceedsAndQuarantinesWhatFailsAgain() {
        final RunLayout source = sourceRun();
        final Map<String, String> before = objects(source);
        final Map<String, ManifestEntry> sourceManifest = manifest(source);

        redactor.failing = false;
        final RunConfig retry = config("retry", "retry_of: {run_id: source, reasons: [REDACTION_FAILED]}\n");
        runToEnd(retry, POLICY);
        final RunLayout layout = new RunLayout(retry);

        // Only the entries quarantined for the chosen reason were retried.
        final Map<String, ManifestEntry> m = manifest(layout);
        assertEquals(List.of("in/broken.txt#0", "in/flaky.txt#0"), List.copyOf(m.keySet()));
        assertEquals("redacted", m.get("in/flaky.txt#0").status());
        assertEquals("quarantined", m.get("in/broken.txt#0").status());
        assertTrue(m.values().stream().allMatch(e -> "REDACTION_FAILED".equals(e.sourceReason())));

        // The retried record keeps the source's document ID, so the two runs' output combines by ID.
        final String flakyId = sourceManifest.get("in/flaky.txt#0").documentId();
        assertEquals(flakyId, m.get("in/flaky.txt#0").documentId());
        final List<TextRecord> records = records(layout);
        assertEquals(1, records.size());
        assertEquals(flakyId, records.getFirst().id());
        assertEquals("FLAKY [REDACTED]\n", records.getFirst().text());
        assertEquals("retry", records.getFirst().runId());

        final RunSettings settings = Json.read(store.get(layout.bucket(), layout.settings()).orElseThrow().data(),
                RunSettings.class);
        assertEquals(new RetrySource("source", List.of("REDACTION_FAILED")), settings.retryOf());
        final Report report = report(layout);
        assertEquals("source", report.retryOf().runId());
        assertEquals(Map.of("REDACTION_FAILED", Map.of("redacted", 1L, "quarantined", 1L)),
                report.retryOf().entriesBySourceReason());
        assertTrue(report.retryOf().companionEntries().isEmpty());
        assertEquals(2, report.entries());

        assertEquals(before, objects(source), "the source run is not modified");
    }

    @Test
    void aRetryCanUseAnotherPolicyAndConfiguration() {
        final RunLayout source = sourceRun();
        final byte[] otherPolicy = Fixtures.REGEX_POLICY.replace("\"test\"", "\"test-2\"")
                .getBytes(StandardCharsets.UTF_8);
        final RunConfig retry = config("retry-latin", """
                plain_text: {charset: ISO-8859-1}
                retry_of: {run_id: source, reasons: [UNDECODABLE]}
                """);
        runToEnd(retry, otherPolicy);
        final RunLayout layout = new RunLayout(retry);

        final Map<String, ManifestEntry> m = manifest(layout);
        assertEquals(List.of("in/latin.txt#0"), List.copyOf(m.keySet()));
        assertEquals("redacted", m.get("in/latin.txt#0").status());
        assertEquals("café [REDACTED]\n", records(layout).getFirst().text());

        // Both are recorded as for any run.
        final RunSettings settings = Json.read(store.get(layout.bucket(), layout.settings()).orElseThrow().data(),
                RunSettings.class);
        final RunSettings sourceSettings = Json.read(store.get(source.bucket(), source.settings()).orElseThrow()
                .data(), RunSettings.class);
        assertEquals(Hashes.sha256(otherPolicy), settings.policySha256());
        assertNotEquals(sourceSettings.policySha256(), settings.policySha256());
        assertEquals("ISO-8859-1", settings.charset());
        assertEquals("UTF-8", sourceSettings.charset());
    }

    @Test
    void everyReasonIsRetriedWhenNoneIsNamed() {
        sourceRun();
        redactor.failing = false;
        final RunConfig retry = config("retry-all", "retry_of: {run_id: source}\n");
        runToEnd(retry, POLICY);
        assertEquals(List.of("in/broken.txt#0", "in/flaky.txt#0", "in/latin.txt#0"),
                List.copyOf(manifest(new RunLayout(retry)).keySet()));
        assertEquals(List.of(), report(new RunLayout(retry)).retryOf().reasons());
    }

    @Test
    void aRetryOfARunThatHasNotFinishedIsRefusedAndWritesNothing() {
        Fixtures.put(store, "in/flaky.txt", "FLAKY secret-b\n");
        final RunConfig source = config("source", "");
        new Inventory(store, source, clock).run(POLICY);
        new Worker(store, source, redactor, List.of(), clock, new StopSignal(), "proc").run(false);
        // Not finalized.
        final RunConfig retry = config("retry", "retry_of: {run_id: source}\n");
        final ConfigException e = assertThrows(ConfigException.class,
                () -> new Inventory(store, retry, clock).run(POLICY));
        assertTrue(e.getMessage().contains("has not finished"), e.getMessage());
        assertTrue(objects(new RunLayout(retry)).isEmpty(), "nothing of the refused retry is written");
    }

    @Test
    void aRetryOfAMissingRunIsRefused() {
        final RunConfig retry = config("retry", "retry_of: {run_id: nowhere}\n");
        final ConfigException e = assertThrows(ConfigException.class,
                () -> new Inventory(store, retry, clock).run(POLICY));
        assertTrue(e.getMessage().contains("no run nowhere"), e.getMessage());
    }

    @Test
    void aRetryOfAnotherInputBucketIsRefused() {
        sourceRun();
        final RunConfig retry = ConfigLoader.parse("""
                run_id: retry
                input: {bucket: other-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: out/}
                sample: {enabled: false}
                retry_of: {run_id: source}
                """);
        final ConfigException e = assertThrows(ConfigException.class,
                () -> new Inventory(store, retry, clock).run(POLICY));
        assertTrue(e.getMessage().contains("did not read input.bucket"), e.getMessage());
    }

    @Test
    void aRetryWithNothingToRetryIsRefused() {
        sourceRun();
        final RunConfig retry = config("retry", "retry_of: {run_id: source, reasons: [TIMEOUT]}\n");
        final ConfigException e = assertThrows(ConfigException.class,
                () -> new Inventory(store, retry, clock).run(POLICY));
        assertTrue(e.getMessage().contains("no quarantined entries to retry for TIMEOUT"), e.getMessage());
    }

    @Test
    void documentOutputRetriesEveryPieceOfAnAffectedDocument() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append(i == 30 ? "FLAKY line " : "line ").append(i).append(" secret-v").append(i).append('\n');
        }
        Fixtures.put(store, "in/big.log", sb.toString());
        final String split = """
                output: {bucket: output-bucket, prefix: out/, mode: both}
                inventory: {shard_target_bytes: 400, segment_bytes: 200, max_line_bytes: 100}
                """;
        final RunConfig source = config("source", split);
        runToEnd(source, POLICY);
        final RunLayout sourceLayout = new RunLayout(source);
        final Map<String, ManifestEntry> sm = manifest(sourceLayout);
        final int segments = sm.values().iterator().next().segments();
        assertTrue(segments > 2);
        assertEquals(1, sm.values().stream().filter(e -> "REDACTION_FAILED".equals(e.reason())).count());
        assertTrue(store.list(sourceLayout.bucket(), sourceLayout.documentsPrefix()).isEmpty(), "withheld");

        redactor.failing = false;
        final RunConfig retry = config("retry", split + "retry_of: {run_id: source}\n");
        runToEnd(retry, POLICY);
        final RunLayout layout = new RunLayout(retry);
        final Map<String, ManifestEntry> m = manifest(layout);
        assertEquals(segments, m.size(), "every segment of the document is retried");
        assertEquals(1, m.values().stream().filter(e -> e.sourceReason() != null).count());
        final String id = m.values().iterator().next().documentId();
        assertEquals(sb.toString().replaceAll("secret-v\\d+", "[REDACTED]"), text(layout.document(id, "log")));
        final Report report = report(layout);
        assertEquals(Map.of("REDACTION_FAILED", Map.of("redacted", 1L)), report.retryOf().entriesBySourceReason());
        assertEquals(Map.of("redacted", (long) segments - 1), report.retryOf().companionEntries());
    }

    @Test
    void documentOutputCountsASegmentQuarantinedForAnotherReasonUnderThatReason() {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < 60; i++) {
            final String line = (i == 30 ? "FLAKY line " : "line ") + i + " secret-v" + i + (i == 5 ? " caf\u00e9" : "")
                    + "\n";
            // Line 5 is ISO-8859-1, so its segment is not valid UTF-8.
            bytes.writeBytes(line.getBytes(i == 5 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8));
        }
        store.put(Fixtures.INPUT, "in/big.log", bytes.toByteArray(), "text/plain");
        final String split = """
                output: {bucket: output-bucket, prefix: out/, mode: document}
                inventory: {shard_target_bytes: 400, segment_bytes: 200, max_line_bytes: 100}
                """;
        runToEnd(config("source", split), POLICY);

        redactor.failing = false;
        final RunConfig retry = config("retry", split + "retry_of: {run_id: source, reasons: [REDACTION_FAILED]}\n");
        runToEnd(retry, POLICY);
        final Report report = report(new RunLayout(retry));
        // Retried because the file is only written whole, and still undecodable: counted under its own reason.
        assertEquals(Map.of("REDACTION_FAILED", Map.of("redacted", 1L), "UNDECODABLE", Map.of("quarantined", 1L)),
                report.retryOf().entriesBySourceReason());
        assertFalse(report.retryOf().companionEntries().containsKey("quarantined"));
        assertTrue(store.list(Fixtures.OUTPUT, new RunLayout(retry).documentsPrefix()).isEmpty(),
                "still withheld: one segment is still quarantined");
    }

    @Test
    void textOutputRetriesOnlyTheQuarantinedSegments() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append(i == 30 ? "FLAKY line " : "line ").append(i).append(" secret-v").append(i).append('\n');
        }
        Fixtures.put(store, "in/big.log", sb.toString());
        final String split = "inventory: {shard_target_bytes: 400, segment_bytes: 200, max_line_bytes: 100}\n";
        final RunConfig source = config("source", split);
        runToEnd(source, POLICY);
        final List<TextRecord> sourceRecords = records(new RunLayout(source));

        redactor.failing = false;
        final RunConfig retry = config("retry", split + "retry_of: {run_id: source}\n");
        runToEnd(retry, POLICY);
        final List<TextRecord> retried = records(new RunLayout(retry));
        assertEquals(1, retried.size());
        // Combined by ID, the two runs' records are the whole file, each segment once.
        final Map<String, TextRecord> combined = new TreeMap<>();
        sourceRecords.forEach(r -> combined.put(r.id(), r));
        retried.forEach(r -> combined.put(r.id(), r));
        assertFalse(sourceRecords.stream().anyMatch(r -> r.id().equals(retried.getFirst().id())));
        assertEquals(sourceRecords.getFirst().segments(), combined.size());
        assertEquals(sb.toString().replaceAll("secret-v\\d+", "[REDACTED]"),
                combined.values().stream().map(TextRecord::text).collect(Collectors.joining()));
    }

    @Test
    void aWorkerWithoutTheRetrySettingIsRefused() {
        sourceRun();
        redactor.failing = false;
        final RunConfig retry = config("retry", "retry_of: {run_id: source}\n");
        new Inventory(store, retry, clock).run(POLICY);
        assertThrows(ConfigException.class, () -> Worker.checkSettings(store, config("retry", "")));
        assertNull(Json.read(store.get(Fixtures.OUTPUT, new RunLayout(config("source", "")).settings()).orElseThrow()
                .data(), RunSettings.class).retryOf());
    }

    @Test
    void retryOfIsChecked() {
        assertTrue(assertThrows(ConfigException.class, () -> config("source", "retry_of: {run_id: source}\n"))
                .getMessage().contains("another run"));
        assertTrue(assertThrows(ConfigException.class, () -> config("r", "retry_of: {run_id: s, reasons: [SLOW]}\n"))
                .getMessage().contains("'SLOW'"));
        assertTrue(assertThrows(ConfigException.class,
                () -> config("r", "retry_of: {run_id: s, reasons: [SEGMENT_QUARANTINED]}\n"))
                .getMessage().contains("SEGMENT_QUARANTINED"));
        assertThrows(ConfigException.class, () -> config("r", "retry_of: {reasons: [TIMEOUT]}\n"));
    }

}
