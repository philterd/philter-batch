/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.finalize;

import ai.philterd.batch.ExitCodes;
import java.util.Locale;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.run.DocumentType;
import ai.philterd.batch.run.FormatException;
import ai.philterd.batch.run.Formats;
import ai.philterd.batch.run.Formats.DocumentResult;
import ai.philterd.batch.run.Formats.DoneMarker;
import ai.philterd.batch.run.Formats.InventorySummary;
import ai.philterd.batch.run.Formats.ManifestEntry;
import ai.philterd.batch.run.Formats.ModelInfo;
import ai.philterd.batch.run.Formats.Report;
import ai.philterd.batch.run.Formats.RunSettings;
import ai.philterd.batch.run.Formats.Shard;
import ai.philterd.batch.run.Formats.ShardEntry;
import ai.philterd.batch.run.Formats.Success;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;
import ai.philterd.batch.worker.ReasonCode;
import ai.philterd.batch.worker.Worker;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Finishes a run once every shard has a done marker: deletes the parts no done marker names (from workers that
 * lost a shard or finished second), puts each redacted document in place, deletes the staging area, and writes the
 * manifest, the report, and {@code _SUCCESS}. Safe to run again after a crash.
 */
public final class Finalizer {

    private static final Logger LOGGER = LogManager.getLogger(Finalizer.class);

    /** Documents put in place at once. */
    static final int COMPOSE_THREADS = 8;

    private final ObjectStore store;
    private final RunConfig config;
    private final RunLayout layout;
    private final Clock clock;

    public Finalizer(final ObjectStore store, final RunConfig config, final Clock clock) {
        this.store = store;
        this.config = config;
        this.layout = new RunLayout(config);
        this.clock = clock;
    }

    /** A document entry of one done marker, with its shard entry. */
    private record Piece(ShardEntry entry, DocumentResult result) {
    }

    public int run() {
        if (store.get(layout.bucket(), layout.success()).isPresent()) {
            LOGGER.info("Run {} is already finalized.", config.runId());
            return ExitCodes.OK;
        }
        final RunSettings settings = Worker.checkSettings(store, config);
        final InventorySummary inventory = Json.read(store.get(layout.bucket(), layout.inventory()).orElseThrow().data(),
                InventorySummary.class);

        final Set<String> shardIds = new java.util.TreeSet<>();
        for (final ObjectInfo o : store.list(layout.bucket(), layout.shardsPrefix())) {
            shardIds.add(RunLayout.shardOf(o.key()));
        }
        final Set<String> doneIds = new HashSet<>();
        for (final ObjectInfo o : store.list(layout.bucket(), layout.donePrefix())) {
            doneIds.add(RunLayout.shardOf(o.key()));
        }
        final long missing = shardIds.stream().filter(id -> !doneIds.contains(id)).count();
        if (missing > 0) {
            LOGGER.warn("Run {} is not complete: {} of {} shards have no done marker.", config.runId(), missing,
                    shardIds.size());
            return ExitCodes.INCOMPLETE;
        }

        final Map<String, DoneMarker> done = new TreeMap<>();
        final Map<String, Shard> shards = new TreeMap<>();
        String phileasVersion = null;
        String pheyeOnnxVersion = null;
        List<ModelInfo> models = null;
        for (final String id : shardIds) {
            final DoneMarker marker = Json.read(store.get(layout.bucket(), layout.done(id)).orElseThrow().data(),
                    DoneMarker.class);
            FormatException.check("Done marker " + id, marker.format(), Formats.FORMAT);
            if (!settings.policySha256().equals(marker.policySha256())) {
                LOGGER.error("Shard {} was processed with a different policy than the run's.", id);
                return ExitCodes.ERROR;
            }
            if (phileasVersion == null) {
                phileasVersion = marker.phileasVersion();
                pheyeOnnxVersion = marker.pheyeOnnxVersion();
                models = marker.models() == null ? List.of() : marker.models();
            } else if (!phileasVersion.equals(marker.phileasVersion())
                    || !pheyeOnnxVersion.equals(marker.pheyeOnnxVersion())
                    || !models.equals(marker.models() == null ? List.of() : marker.models())) {
                LOGGER.error("Shard {} was processed with a different Phileas version or model than other shards.", id);
                return ExitCodes.ERROR;
            }
            done.put(id, marker);
            final Shard shard = Json.read(store.get(layout.bucket(), layout.shard(id)).orElseThrow().data(), Shard.class);
            shards.put(id, shard);
        }

        // Parts no done marker names: a worker that lost its shard, or one that finished second.
        final Set<String> namedParts = new HashSet<>();
        done.values().forEach(d -> namedParts.addAll(d.parts()));
        long partsDeleted = 0;
        for (final ObjectInfo part : store.list(layout.bucket(), layout.partsPrefix())) {
            if (!namedParts.contains(part.key())) {
                store.delete(layout.bucket(), part.key());
                partsDeleted++;
            }
        }

        // Each document's pieces across shards, for document output.
        final Map<String, List<Piece>> byDocument = new TreeMap<>();
        for (final Map.Entry<String, DoneMarker> e : done.entrySet()) {
            final List<ShardEntry> entries = shards.get(e.getKey()).entries();
            for (final DocumentResult r : e.getValue().results()) {
                byDocument.computeIfAbsent(r.documentId(), k -> new ArrayList<>()).add(new Piece(entries.get(r.entry()), r));
            }
        }
        final Map<String, String> documentKeys = new HashMap<>();
        long withheld = 0;
        if (config.output().mode().document()) {
            final Set<String> existing = new HashSet<>();
            store.list(layout.bucket(), layout.documentsPrefix()).forEach(o -> existing.add(o.key()));
            final Set<String> staging = new HashSet<>();
            store.list(layout.bucket(), layout.stagingPrefix()).forEach(o -> staging.add(o.key()));
            final List<Runnable> composes = new ArrayList<>();
            for (final Map.Entry<String, List<Piece>> e : byDocument.entrySet()) {
                final List<Piece> pieces = new ArrayList<>(e.getValue());
                pieces.sort(Comparator.comparingInt(p -> p.result().segment()));
                if (pieces.stream().anyMatch(p -> DocumentResult.QUARANTINED.equals(p.result().status()))) {
                    if (pieces.stream().anyMatch(p -> DocumentResult.REDACTED.equals(p.result().status()))) {
                        withheld++;
                    }
                    continue;
                }
                final List<String> sources = pieces.stream().map(p -> p.result().staged())
                        .filter(java.util.Objects::nonNull).toList();
                if (sources.isEmpty()) {
                    continue;
                }
                // A document of another type is one piece, named and typed for what it was redacted as.
                final DocumentType type = DocumentType.of(pieces.getFirst().result().type()).orElse(DocumentType.TEXT);
                final String target = layout.document(e.getKey(),
                        type.outputExtension(pieces.getFirst().entry().extension(),
                                Boolean.TRUE.equals(pieces.getFirst().result().typeMismatch())));
                final String contentType = type.contentType(config.plainText().charsetValue());
                documentKeys.put(e.getKey(), target);
                // Put in place by an earlier finalize, which then crashed: composing is atomic, so the target is
                // whole, however much of the staging area that finalize deleted before it stopped.
                if (existing.contains(target)) {
                    continue;
                }
                if (!staging.containsAll(sources)) {
                    LOGGER.error("Document {} has staged pieces missing; the run's output is inconsistent.", e.getKey());
                    return ExitCodes.ERROR;
                }
                composes.add(() -> store.compose(layout.bucket(), target, sources, contentType));
            }
            if (!runAll(composes)) {
                return ExitCodes.ERROR;
            }
        }
        long stagedDeleted = 0;
        for (final ObjectInfo staged : store.list(layout.bucket(), layout.stagingPrefix())) {
            store.delete(layout.bucket(), staged.key());
            stagedDeleted++;
        }

        // The manifest: the only place an output ID meets its input key.
        final Map<String, Long> byStatus = new TreeMap<>();
        final Map<String, Long> byReason = new TreeMap<>();
        final Map<String, Long> pii = new TreeMap<>();
        long records = 0;
        long entries = 0;
        long leftoverChecked = 0;
        final Map<String, Long> byType = new TreeMap<>();
        long mismatches = 0;
        long withoutText = 0;
        long entriesWithoutText = 0;
        final Map<String, Long> removedAttachments = new TreeMap<>();
        long entriesWithRemovedAttachments = 0;
        // Recorded in the report only for a run that handles more than plain text, as its run.json records.
        final boolean beyondText = settings.types() != null;
        // For a retry run: what became of the entries, by the reason the source run quarantined each.
        final Map<String, Map<String, Long>> bySourceReason = new TreeMap<>();
        final Map<String, Long> companions = new TreeMap<>();
        for (final Map.Entry<String, DoneMarker> e : done.entrySet()) {
            final List<ShardEntry> shardEntries = shards.get(e.getKey()).entries();
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (final DocumentResult r : e.getValue().results()) {
                final ShardEntry entry = shardEntries.get(r.entry());
                entries++;
                byStatus.merge(r.status(), 1L, Long::sum);
                if (r.reason() != null) {
                    byReason.merge(r.reason(), 1L, Long::sum);
                }
                if (r.piiCounts() != null) {
                    r.piiCounts().forEach((type, n) -> pii.merge(type, (long) n, Long::sum));
                }
                if (r.record()) {
                    records++;
                }
                if (Boolean.TRUE.equals(r.leftoverChecked())) {
                    leftoverChecked++;
                }
                if (DocumentResult.REDACTED.equals(r.status())) {
                    byType.merge(r.type() == null ? DocumentType.TEXT.json() : r.type(), 1L, Long::sum);
                }
                if (Boolean.TRUE.equals(r.typeMismatch())) {
                    mismatches++;
                }
                if (r.sectionsWithoutText() != null) {
                    withoutText += r.sectionsWithoutText();
                    entriesWithoutText++;
                }
                if (r.removedAttachments() != null && !r.removedAttachments().isEmpty()) {
                    for (final Formats.RemovedAttachment a : r.removedAttachments()) {
                        removedAttachments.merge(a.reason() == null ? "unknown" : a.reason(), 1L, Long::sum);
                    }
                    entriesWithRemovedAttachments++;
                }
                if (settings.retryOf() != null) {
                    if (entry.sourceReason() != null) {
                        bySourceReason.computeIfAbsent(entry.sourceReason(), k -> new TreeMap<>())
                                .merge(r.status(), 1L, Long::sum);
                    } else {
                        companions.merge(r.status(), 1L, Long::sum);
                    }
                }
                String reason = r.reason();
                if (reason == null && config.output().mode().document() && DocumentResult.REDACTED.equals(r.status())
                        && !documentKeys.containsKey(r.documentId())) {
                    reason = ReasonCode.SEGMENT_QUARANTINED.name();
                }
                out.writeBytes(Json.write(new ManifestEntry(r.documentId(), entry.key(), entry.etag(), entry.size(),
                        r.segment(), r.segments(), r.status(), reason, documentKeys.get(r.documentId()), r.type(),
                        r.typeMismatch(), entry.sourceReason(), r.removedAttachments())));
                out.write('\n');
            }
            store.put(layout.bucket(), layout.manifestDocuments(e.getKey()), out.toByteArray(), "application/x-ndjson");
        }
        final ByteArrayOutputStream skipped = new ByteArrayOutputStream();
        for (final ObjectInfo o : store.list(layout.bucket(), layout.skippedPrefix())) {
            skipped.writeBytes(store.get(layout.bucket(), o.key()).orElseThrow().data());
        }
        store.put(layout.bucket(), layout.manifestSkipped(), skipped.toByteArray(), "application/x-ndjson");

        final long quarantined = byStatus.getOrDefault(DocumentResult.QUARANTINED, 0L);
        final RunConfig.Quarantine limit = config.quarantine();
        final Report report = new Report(Formats.FORMAT, config.runId(), clock.instant(), settings.outputMode(),
                shardIds.size(), inventory.documents(), entries, byStatus, byReason, inventory.skippedByReason(), pii,
                leftoverChecked, records, documentKeys.size(), withheld, partsDeleted, stagedDeleted,
                RunConfig.Quarantine.percent(quarantined, entries), limit.maxPercent(),
                limit.exceeded(quarantined, entries), beyondText ? byType : null, beyondText ? mismatches : null,
                beyondText ? withoutText : null, beyondText ? entriesWithoutText : null,
                settings.retryOf() == null ? null : new Formats.RetryReport(settings.retryOf().runId(),
                        settings.retryOf().reasons(), bySourceReason, companions),
                beyondText ? removedAttachments : null, beyondText ? entriesWithRemovedAttachments : null);
        store.put(layout.bucket(), layout.report(), Json.write(report), "application/json");
        final Success success = new Success(Formats.FORMAT, config.runId(), clock.instant(), settings.policySha256(),
                phileasVersion, pheyeOnnxVersion, models, System.getenv("PHILTER_BATCH_IMAGE_DIGEST"),
                settings.outputMode(), report);
        store.put(layout.bucket(), layout.success(), Json.write(success), "application/json");
        LOGGER.info("Finalized run {}: {} entries {}, {} records, {} documents, quarantined {}.", config.runId(),
                entries, byStatus, records, documentKeys.size(), byReason);
        if (Boolean.TRUE.equals(report.quarantineLimitExceeded())) {
            LOGGER.warn("Run {} quarantined {} of {} entries ({}%), above quarantine.max_percent ({}%).",
                    config.runId(), quarantined, entries, String.format(Locale.ROOT, "%.2f", report.quarantinedPercent()),
                    limit.maxPercent());
        }
        return ExitCodes.OK;
    }

    private boolean runAll(final List<Runnable> tasks) {
        if (tasks.isEmpty()) {
            return true;
        }
        final ExecutorService pool = Executors.newFixedThreadPool(Math.min(COMPOSE_THREADS, tasks.size()));
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (final Runnable task : tasks) {
                futures.add(pool.submit(task));
            }
            for (final Future<?> f : futures) {
                f.get();
            }
            return true;
        } catch (final ExecutionException e) {
            LOGGER.error("Putting a document in place failed: {}", e.getCause().getClass().getName());
            return false;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pool.shutdownNow();
        }
    }

}
