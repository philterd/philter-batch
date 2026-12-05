/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.Fixtures;
import ai.philterd.batch.PhilterBatch;
import ai.philterd.batch.run.Formats.Success;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.AzuriteEmulator;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;
import ai.philterd.batch.store.ObjectStores;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A whole run with its input and output in Azure Blob Storage, on Azurite. */
class AzureRunIT {

    private static AzuriteEmulator emulator;

    @BeforeAll
    static void start() {
        emulator = new AzuriteEmulator();
        emulator.createContainers(Fixtures.INPUT, Fixtures.OUTPUT);
    }

    @AfterAll
    static void stop() {
        if (emulator != null) {
            emulator.close();
        }
    }

    @AfterEach
    void restore() {
        Common.storeFactory = c -> ObjectStores.create(c, 8);
    }

    private static byte[] b(final String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(final ObjectStore store, final String bucket, final String key) {
        return new String(store.get(bucket, key).orElseThrow().data(), StandardCharsets.UTF_8);
    }

    @Test
    void runsAWholeRunInAzure(@TempDir final Path dir) throws Exception {
        // Each command opens and closes its own store, as separate processes would.
        Common.storeFactory = c -> {
            assertEquals("azure", c.type());
            return emulator.store();
        };
        final StringBuilder big = new StringBuilder();
        try (ObjectStore store = emulator.store()) {
            for (int i = 0; i < 6; i++) {
                store.put(Fixtures.INPUT, "az-in/folder " + i + "/Example Person " + i + ".txt",
                        b("Contact person" + i + "@example.com about case " + i + ".\n"), "text/plain");
            }
            for (int i = 0; i < 400; i++) {
                big.append("row ").append(i).append(" ssn 123-45-").append(String.format("%04d", 1000 + i))
                        .append('\n');
            }
            store.put(Fixtures.INPUT, "az-in/big.log", b(big.toString()), "text/plain");
        }
        final Path policy = dir.resolve("policy.json");
        Files.writeString(policy, Fixtures.REGEX_POLICY);
        final Path config = dir.resolve("run.yaml");
        // Segments of 200 bytes split the large file into many pieces, each a block of the composed document.
        Files.writeString(config, """
                run_id: azure-run
                store: {type: azure, endpoint: "%s"}
                input: {bucket: input-bucket, prefix: az-in/}
                output: {bucket: output-bucket, prefix: az-out/, mode: both}
                policy: %s
                inventory: {shard_target_bytes: 2000, segment_bytes: 200, max_line_bytes: 200}
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 3, onnx_threads: 1, flush_bytes: 500}
                sample: {size: 3}
                """.formatted(emulator.endpoint(), policy));

        final String c = config.toString();
        assertEquals(ExitCodes.OK, PhilterBatch.execute("check-store", "-c", c));
        assertEquals(ExitCodes.OK, PhilterBatch.execute("inventory", "-c", c));
        assertEquals(ExitCodes.OK, PhilterBatch.execute("sample", "-c", c));
        assertEquals(ExitCodes.OK, PhilterBatch.execute("approve", "-c", c, "sample"));
        assertEquals(ExitCodes.OK, PhilterBatch.execute("run", "-c", c));

        final RunLayout layout = new RunLayout(Fixtures.OUTPUT, "az-out/", "azure-run");
        try (ObjectStore store = emulator.store()) {
            final Success success = Json.read(store.get(layout.bucket(), layout.success()).orElseThrow().data(),
                    Success.class);
            assertEquals(7, success.counts().documents());
            assertEquals(7, success.counts().documentsWritten());
            assertEquals(Map.of(), success.counts().skippedByReason());
            final StringBuilder output = new StringBuilder();
            for (final ObjectInfo o : store.list(layout.bucket(), layout.partsPrefix())) {
                output.append(text(store, layout.bucket(), o.key()));
            }
            for (final ObjectInfo o : store.list(layout.bucket(), layout.documentsPrefix())) {
                output.append(text(store, layout.bucket(), o.key()));
            }
            final String all = output.toString();
            assertFalse(all.contains("@example.com") || all.contains("123-45-") || all.contains("Example Person"));
            // The segmented file was composed into one document of the same lines, and the staging area cleared.
            final String bigDoc = store.list(layout.bucket(), layout.documentsPrefix()).stream()
                    .map(o -> text(store, layout.bucket(), o.key())).filter(s -> s.startsWith("row 0 "))
                    .findFirst().orElseThrow();
            assertEquals(big.toString().replaceAll("123-45-\\d{4}", "{{{REDACTED-ssn}}}"), bigDoc);
            assertTrue(store.list(layout.bucket(), layout.stagingPrefix()).isEmpty());
        }
    }

}
