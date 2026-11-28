/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.inventory;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.run.DocumentType;
import ai.philterd.batch.run.FormatException;
import ai.philterd.batch.run.Formats;
import ai.philterd.batch.run.Formats.DocumentResult;
import ai.philterd.batch.run.Formats.DoneMarker;
import ai.philterd.batch.run.Formats.Shard;
import ai.philterd.batch.run.Formats.ShardEntry;
import ai.philterd.batch.run.Hashes;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * The entries of a retry run: a finished run's quarantined entries, read from its shards and done markers, which it
 * never changes. Each keeps its document ID, so the two runs' output can be combined by ID. With document output,
 * every segment of an affected document is retried, since a document is only written whole; with text output only,
 * just the quarantined segments are.
 */
final class RetrySelection {

    private RetrySelection() {
    }

    /** The source run's layout, in this run's output location. */
    static RunLayout sourceLayout(final RunConfig config) {
        return new RunLayout(config.output().bucket(), config.output().prefix(), config.retryOf().runId());
    }

    /** The source run's secret for document IDs, which the retry run keeps, so its IDs are the source's. */
    static byte[] idSecret(final ObjectStore store, final RunConfig config) {
        final RunLayout source = sourceLayout(config);
        final String id = config.retryOf().runId();
        if (store.get(source.bucket(), source.settings()).isEmpty()) {
            throw new ConfigException("retry_of: there is no run " + id + " in this output location.");
        }
        if (store.get(source.bucket(), source.success()).isEmpty()) {
            throw new ConfigException("retry_of: run " + id + " has not finished (it has no _SUCCESS). Retry its "
                    + "quarantined entries once it is finalized.");
        }
        return store.get(source.bucket(), source.idKey())
                .orElseThrow(() -> new FormatException("Run " + id + " has no manifest/id-key.")).data();
    }

    /** One source entry with what became of it. */
    private record Piece(ShardEntry entry, DocumentResult result) {
    }

    static Inventory.Selection select(final ObjectStore store, final RunConfig config, final byte[] secret) {
        final RunLayout source = sourceLayout(config);
        final RunConfig.RetryOf retry = config.retryOf();

        // Every source entry by document, in shard and entry order, so a rerun selects the same.
        final TreeSet<String> shardIds = new TreeSet<>();
        for (final ObjectInfo o : store.list(source.bucket(), source.shardsPrefix())) {
            shardIds.add(RunLayout.shardOf(o.key()));
        }
        final Map<String, List<Piece>> byDocument = new LinkedHashMap<>();
        for (final String id : shardIds) {
            final Shard shard = Json.read(store.get(source.bucket(), source.shard(id)).orElseThrow().data(), Shard.class);
            FormatException.check("Shard " + id + " of run " + retry.runId(), shard.format(), Formats.FORMAT);
            final DoneMarker done = Json.read(store.get(source.bucket(), source.done(id))
                    .orElseThrow(() -> new FormatException("Shard " + id + " of run " + retry.runId()
                            + " has no done marker.")).data(), DoneMarker.class);
            FormatException.check("Done marker " + id + " of run " + retry.runId(), done.format(), Formats.FORMAT);
            for (final DocumentResult r : done.results()) {
                byDocument.computeIfAbsent(r.documentId(), k -> new ArrayList<>())
                        .add(new Piece(shard.entries().get(r.entry()), r));
            }
        }

        final Classifier classifier = new Classifier(config);
        final boolean splittable = Classifier.splittable(config.plainText().charsetValue());
        final boolean wholeDocuments = config.output().mode().document();
        final Inventory.Selection selection = new Inventory.Selection();
        for (final Map.Entry<String, List<Piece>> e : byDocument.entrySet()) {
            final List<Piece> pieces = e.getValue();
            if (pieces.stream().noneMatch(p -> selected(p.result(), retry))) {
                continue;
            }
            final List<Piece> chosen = wholeDocuments ? pieces
                    : pieces.stream().filter(p -> selected(p.result(), retry)).toList();
            final ShardEntry first = chosen.getFirst().entry();
            checkInput(config, secret, first);

            final Optional<DocumentType> type = classifier.type(first.extension());
            final long[] count = selection.byExtension.computeIfAbsent(first.extension(), x -> new long[2]);
            count[0]++;
            count[1] += first.size();
            if (type.isEmpty()) {
                selection.skip(first.key(), first.size(), first.extension(), SkipReason.UNSUPPORTED_TYPE);
                continue;
            }
            if (first.size() > config.inventory().maxFileBytes() || (type.get() != DocumentType.TEXT
                    && first.size() > config.inputTypes().maxDocumentBytes())) {
                selection.skip(first.key(), first.size(), first.extension(), SkipReason.TOO_LARGE);
                continue;
            }
            if (!first.whole() && (type.get() != DocumentType.TEXT || !splittable)) {
                throw new ConfigException("retry_of: run " + retry.runId() + " split a plain-text file into "
                        + "segments, which this configuration cannot read (plain_text.charset or the file's type "
                        + "differs). Retry it with the source run's plain-text settings.");
            }
            selection.documents++;
            for (final Piece p : chosen) {
                final DocumentResult r = p.result();
                final String reason = DocumentResult.QUARANTINED.equals(r.status()) ? r.reason() : null;
                selection.entries.add(p.entry().retriedFor(reason));
                selection.bytes += p.entry().end() - p.entry().start();
            }
        }
        if (selection.entries.isEmpty()) {
            throw new ConfigException("retry_of: run " + retry.runId() + " has no quarantined entries to retry"
                    + (retry.reasons().isEmpty() ? "" : " for " + String.join(", ", retry.reasons()))
                    + (selection.skipped.isEmpty() ? "." : "; the " + selection.skipped.size()
                    + " documents it has are left out by this configuration (input types or size limits)."));
        }
        return selection;
    }

    /** Whether an entry is one the retry asks for: quarantined, for one of its reasons if it names any. */
    private static boolean selected(final DocumentResult r, final RunConfig.RetryOf retry) {
        return DocumentResult.QUARANTINED.equals(r.status())
                && (retry.reasons().isEmpty() || retry.reasons().contains(r.reason()));
    }

    /**
     * The retry must read the same input as its source. Document IDs are keyed over the input bucket, key, and
     * ETag, so recomputing one with this run's input bucket tells.
     */
    private static void checkInput(final RunConfig config, final byte[] secret, final ShardEntry entry) {
        if (!Hashes.documentId(secret, config.input().bucket(), entry.key(), entry.etag())
                .equals(entry.documentId())) {
            throw new ConfigException("retry_of: run " + config.retryOf().runId() + " did not read input.bucket "
                    + config.input().bucket() + ". A retry reads the same input as the run it retries.");
        }
    }

}
