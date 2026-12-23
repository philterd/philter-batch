/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.run;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The versioned formats of a run's coordination objects. Each carries {@code format}; a reader refuses a newer
 * format than it knows. The specification, with examples, is {@code docs/docs/formats.md}; keep the two in step.
 */
public final class Formats {

    /** The format version this build writes, for every object below. */
    public static final int FORMAT = 1;

    private Formats() {
    }

    /**
     * One file, or one segment of a large file, in a shard.
     * @param documentId The opaque ID used in all output in place of the key.
     * @param key The input object's key.
     * @param etag The input's ETag at inventory; a worker reads only that version.
     * @param size The whole object's size.
     * @param extension The lowercased extension, used to name document output.
     * @param segment This segment's index, from 0. A whole file is segment 0 of 1.
     * @param segments The number of segments of the file.
     * @param start The segment's first byte. The segment is the lines that start in {@code [start, end)}.
     * @param end The byte after the segment's nominal end.
     * @param sourceReason In a retry run, the reason its source run quarantined the entry. Absent in an ordinary run,
     *                     and for an entry retried only because another segment of its document was quarantined
     *                     (document output, which needs every segment).
     */
    public record ShardEntry(String documentId, String key, String etag, long size, String extension, int segment,
                             int segments, long start, long end, String sourceReason) {

        /** This entry, retried for the reason its source run quarantined it (null: for its document's sake). */
        public ShardEntry retriedFor(final String reason) {
            return new ShardEntry(documentId, key, etag, size, extension, segment, segments, start, end, reason);
        }

        public boolean whole() {
            return segments == 1;
        }
    }

    /** {@code shards/NNNNNN.json}: written once by inventory, never changed. */
    public record Shard(int format, String runId, String shard, long bytes, List<ShardEntry> entries) {
    }

    /**
     * {@code claims/NNNNNN}: who holds a shard, until when by the store's clock.
     * @param attempt One more than the number of leases on the shard that expired.
     * @param revision Changes on every write, so the ETag does (S3's ETag of identical bytes is identical).
     * @param leaseSeconds This holder's lease length: the initial lease doubled for each expired one.
     * @param cursorAtAcquire The progress cursor when this holder took the shard, to tell whether it moved.
     * @param stalledAttempts How many holders in a row ended (by expiry) with the cursor where they found it.
     * @param released The holder stopped (on SIGTERM) after saving progress; the shard can be taken at once.
     */
    public record Claim(int format, String shard, String holder, int attempt, long revision, long leaseSeconds,
                        Instant acquired, Instant expires, int cursorAtAcquire, int stalledAttempts, boolean released) {
    }

    /**
     * What happened to one entry.
     * @param status {@code redacted}, {@code quarantined}, or {@code empty}.
     * @param reason The reason code when quarantined.
     * @param piiCounts Values replaced, by filter type.
     * @param leftoverCounts Leftover-check findings, by filter type, when they quarantined the entry.
     * @param leftoverChecked Whether Phileas's leftover check ran on the entry.
     * @param record Whether a JSONL record was written.
     * @param staged The key of the staged redacted document, when one was written.
     * @param micros How long the entry took to read, redact, and check, in microseconds. Absent for an entry
     *               quarantined without being read ({@code POISON}).
     * @param replacements Where the replacements are in the redacted text, by type. Recorded for sample entries
     *                     only, for the sample report. Never holds a value.
     * @param type The type the entry was redacted as, detected from its content, when it is not plain text.
     *             Absent for plain text, and for an entry quarantined before its type was known.
     * @param typeMismatch Whether the content's type differs from the type its extension names.
     * @param sectionsWithoutText Sections (such as pages) Phileas found no text in, such as scanned pages, which
     *                            were not redacted. Absent for plain text and when there were none.
     * @param removedAttachments The attachments Phileas removed from an email message rather than redacting.
     *                           Absent for other types and when none were removed.
     */
    public record DocumentResult(int entry, String documentId, int segment, int segments, String status,
                                 String reason, Map<String, Integer> piiCounts, Map<String, Integer> leftoverCounts,
                                 Boolean leftoverChecked, boolean record, String staged, Long micros,
                                 List<Replacement> replacements, String type, Boolean typeMismatch,
                                 Integer sectionsWithoutText, List<RemovedAttachment> removedAttachments) {

        /** This result with how long the entry took. */
        public DocumentResult withMicros(final long elapsed) {
            return new DocumentResult(entry, documentId, segment, segments, status, reason, piiCounts, leftoverCounts,
                    leftoverChecked, record, staged, elapsed, replacements, type, typeMismatch, sectionsWithoutText,
                    removedAttachments);
        }

        /** This result with the sample's replacement positions. */
        public DocumentResult withReplacements(final List<Replacement> positions) {
            return new DocumentResult(entry, documentId, segment, segments, status, reason, piiCounts, leftoverCounts,
                    leftoverChecked, record, staged, micros, positions, type, typeMismatch, sectionsWithoutText,
                    removedAttachments);
        }

        public static final String REDACTED = "redacted";
        public static final String QUARANTINED = "quarantined";
        public static final String EMPTY = "empty";
    }

    /**
     * An attachment Phileas removed from an email message rather than redacting, as its email report gives it.
     * @param fileName The attachment's file name, redacted with the policy; absent when it had none.
     * @param contentType Its media type, such as {@code application/vnd.ms-excel}.
     * @param message The message it was in: 0 for the message itself, otherwise the attached message's number,
     *                counting from 1 in document order.
     * @param reason {@code policy} (the policy's {@code attachments} is {@code remove}), {@code unsupportedType} (not
     *               a type {@code attachments: redact} can redact), or {@code redactionFailed} (a supported type that
     *               could not be redacted, such as a damaged file).
     */
    public record RemovedAttachment(String fileName, String contentType, int message, String reason) {
    }

    /**
     * Where one replacement is in a redacted text: characters (UTF-16 code units) {@code start} to {@code end},
     * exclusive, and the Phileas filter type that put it there.
     */
    public record Replacement(int start, int end, String type) {
    }

    /**
     * {@code progress/NNNNNN}: the cursor within a shard, and everything committed before it.
     * @param cursor The next entry to process.
     * @param results The results of entries before the cursor.
     * @param parts The JSONL parts holding those entries' records.
     */
    public record Progress(int format, String shard, String holder, int attempt, long revision, int cursor,
                           List<DocumentResult> results, List<String> parts) {
    }

    /** {@code done/NNNNNN.json}: created once, if absent, when a shard is complete. */
    public record DoneMarker(int format, String runId, String shard, String holder, int attempt, Instant completed,
                             String policySha256, String phileasVersion, String pheyeOnnxVersion,
                             List<ModelInfo> models, String outputMode, List<DocumentResult> results,
                             List<String> parts) {
    }

    /**
     * {@code counts/NNNNNN.json}: a completed shard's counts, written by the worker that created its done marker,
     * after creating it, so that {@code status} can count quarantines during a run without reading every done marker.
     * A shard whose done marker exists without one (the worker stopped in between) is counted from its done marker.
     * @param entries The shard's entries.
     * @param entriesByStatus Entries by {@code redacted}, {@code quarantined}, or {@code empty}.
     * @param quarantinedByReason Quarantined entries by reason code.
     */
    public record ShardCounts(int format, String runId, String shard, long entries, Map<String, Long> entriesByStatus,
                              Map<String, Long> quarantinedByReason) {

        /** The counts of a shard's results. */
        public static ShardCounts of(final String runId, final String shard, final List<DocumentResult> results) {
            final Map<String, Long> byStatus = new TreeMap<>();
            final Map<String, Long> byReason = new TreeMap<>();
            for (final DocumentResult r : results) {
                byStatus.merge(r.status(), 1L, Long::sum);
                if (DocumentResult.QUARANTINED.equals(r.status()) && r.reason() != null) {
                    byReason.merge(r.reason(), 1L, Long::sum);
                }
            }
            return new ShardCounts(FORMAT, runId, shard, results.size(), byStatus, byReason);
        }
    }

    /**
     * The settings a run was inventoried with. Every worker checks its own configuration against them.
     * @param types The handled types and their extensions. Absent when the run handles plain text only.
     * @param key The pseudonymization secret's version the run's keys come from. Absent when the policy needs no key.
     * @param retryOf The finished run this run retries the quarantined entries of. Absent for an ordinary run.
     */
    public record RunSettings(int format, String runId, String outputMode, String charset,
                              List<String> extensions, String policySha256, Map<String, List<String>> types,
                              KeyPin key, RetrySource retryOf) {
    }

    /**
     * The run a retry run takes its entries from.
     * @param runId The source run.
     * @param reasons The reason codes whose entries are retried; empty for every reason.
     */
    public record RetrySource(String runId, List<String> reasons) {
    }

    /**
     * The version of the pseudonymization secret a run's keys are derived from, pinned when the run is inventoried so
     * that a rotation cannot give part of a run another key.
     * @param secretArn The Secrets Manager secret, or null.
     * @param kubernetesSecret The Kubernetes Secret, or null.
     * @param versionId The secret's {@code VersionId}, the Kubernetes Secret's key for the version, the Secret
     *                  Manager version's number, or the Key Vault secret's version.
     * @param fingerprint A value derived from the secret with its own HKDF label, so it identifies the key without
     *                    revealing it or any key derived from it. Hex.
     * @param gcpSecret The Secret Manager secret's resource name, or null.
     * @param azureSecret The Key Vault secret's identifier, or null. Exactly one of the four is set.
     */
    public record KeyPin(String secretArn, String kubernetesSecret, String versionId, String fingerprint,
                         String gcpSecret, String azureSecret) {

        /** A Secrets Manager secret's, a Kubernetes Secret's, or a Secret Manager secret's version. */
        public KeyPin(final String secretArn, final String kubernetesSecret, final String versionId,
                      final String fingerprint, final String gcpSecret) {
            this(secretArn, kubernetesSecret, versionId, fingerprint, gcpSecret, null);
        }

        /** A Secrets Manager secret's version. */
        public KeyPin(final String secretArn, final String versionId, final String fingerprint) {
            this(secretArn, null, versionId, fingerprint, null, null);
        }

        /** A Secrets Manager secret's or a Kubernetes Secret's version. */
        public KeyPin(final String secretArn, final String kubernetesSecret, final String versionId,
                      final String fingerprint) {
            this(secretArn, kubernetesSecret, versionId, fingerprint, null, null);
        }

        /** The secret, for messages: its ARN, its Secret Manager name, its Key Vault identifier, or the Kubernetes Secret's name. */
        public String describe() {
            return secretArn != null ? secretArn : gcpSecret != null ? gcpSecret : azureSecret != null ? azureSecret
                    : "Kubernetes Secret " + kubernetesSecret;
        }
    }

    /** Counts and bytes for one extension in the input. */
    public record TypeCount(long objects, long bytes, boolean included) {
    }

    /**
     * {@code inventory.json}: written last by inventory, so its presence means the shards are complete.
     * @param sampleShards The sample's shards, numbered first ({@code 000000} up), one entry each; 0 when the
     *                     sample is turned off. Absent from runs inventoried before the sample existed.
     * @param sampleEntries The entries in the sample.
     * @param sampleBytes The input bytes of the sample's entries.
     */
    public record InventorySummary(int format, String runId, Instant completed, int shards, long documents,
                                   long entries, long bytes, Map<String, TypeCount> byExtension,
                                   Map<String, Long> skippedByReason, int skippedFiles, int sampleShards,
                                   long sampleEntries, long sampleBytes) {
    }

    /** One line of {@code inventory/skipped-NNNNNN.jsonl}. */
    public record SkippedObject(String key, long size, String extension, String reason) {
    }

    /**
     * One line of {@code manifest/documents-NNNNNN.jsonl}: the only place an output ID meets its key.
     * @param removedAttachments The attachments removed from an email message rather than redacted. Absent when
     *                           none were.
     */
    public record ManifestEntry(String documentId, String key, String etag, long size, int segment, int segments,
                                String status, String reason, String document, String type, Boolean typeMismatch,
                                String sourceReason, List<RemovedAttachment> removedAttachments) {
    }

    /**
     * {@code report.json} and the counts in {@code _SUCCESS}.
     * @param quarantinedPercent Quarantined entries as a percentage of all entries.
     * @param quarantineMaxPercent The run's {@code quarantine.max_percent}. Absent from reports written before it
     *                             existed, as are the other two.
     * @param quarantineLimitExceeded Whether {@code quarantinedPercent} is above {@code quarantineMaxPercent}.
     * @param entriesByType Entries redacted, by the type they were redacted as. Absent for a plain-text-only run.
     * @param typeMismatches Entries whose content's type differed from their extension's. Absent likewise.
     * @param sectionsWithoutText Sections Phileas found no text in, which were not redacted. Absent likewise.
     * @param entriesWithSectionsWithoutText Entries with at least one such section. Absent likewise.
     * @param retryOf For a retry run, the source run and what became of the entries it retried. Absent otherwise.
     * @param removedAttachments Attachments removed from email messages rather than redacted, by reason. Absent
     *                           for a plain-text-only run.
     * @param entriesWithRemovedAttachments Email messages with at least one removed attachment. Absent likewise.
     */
    public record Report(int format, String runId, Instant completed, String outputMode, int shards,
                         long documents, long entries, Map<String, Long> entriesByStatus,
                         Map<String, Long> quarantinedByReason, Map<String, Long> skippedByReason,
                         Map<String, Long> piiCounts, long leftoverChecked, long records, long documentsWritten,
                         long documentsWithheld, long partsDeleted, long stagedDeleted, Double quarantinedPercent,
                         Double quarantineMaxPercent, Boolean quarantineLimitExceeded,
                         Map<String, Long> entriesByType, Long typeMismatches, Long sectionsWithoutText,
                         Long entriesWithSectionsWithoutText, RetryReport retryOf,
                         Map<String, Long> removedAttachments, Long entriesWithRemovedAttachments) {
    }

    /**
     * What a retry run did with its source run's quarantined entries.
     * @param runId The source run.
     * @param reasons The reason codes retried; empty for every reason.
     * @param entriesBySourceReason For each reason the source run quarantined entries for, this run's entries by
     *                              status, such as {@code {"TIMEOUT": {"redacted": 9, "quarantined": 1}}}.
     * @param companionEntries Entries retried only because another segment of their document was (document
     *                         output), by status. Empty when there were none.
     */
    public record RetryReport(String runId, List<String> reasons, Map<String, Map<String, Long>> entriesBySourceReason,
                              Map<String, Long> companionEntries) {
    }

    /** {@code _SUCCESS}: what produced the output. */
    public record Success(int format, String runId, Instant completed, String policySha256, String phileasVersion,
                          String pheyeOnnxVersion, List<ModelInfo> models, String imageDigest, String outputMode,
                          Report counts) {
    }

    /**
     * {@code gates/<gate>-approved.json} or {@code gates/<gate>-rejected.json}: a person's decision at a gate. The
     * object's presence is the decision; its content is a record of it, and a marker written by hand (for example
     * with {@code aws s3 cp}) need not be this JSON.
     * @param sampleReportSha256 For the sample gate, the SHA-256 of the {@code sample/report.html} that was approved
     *                           or rejected.
     * @param quarantineAccepted For a release approved although the run's quarantines exceeded
     *                           {@code quarantine.max_percent}: true. Absent otherwise.
     */
    public record GateDecision(int format, String runId, String gate, String decision, Instant decided, String by,
                               String note, String sampleReportSha256, Boolean quarantineAccepted) {
    }

    /** One sampled entry in {@code sample/report.json}. Carries no input key, file name, or value. */
    public record SampleEntry(String id, String documentId, int segment, int segments, String extension, long bytes,
                              String status, String reason, Map<String, Integer> piiCounts,
                              Map<String, Integer> leftoverCounts, Boolean leftoverChecked, Long micros,
                              String output) {
    }

    /**
     * The measured throughput of the sample.
     * @param bytesPerSecondPerThread Input bytes over the summed processing time of the sampled entries.
     * @param threads Shards processed at once in one worker pod.
     * @param bytesPerSecondPerPod {@code bytesPerSecondPerThread} times {@code threads}.
     */
    public record Throughput(long bytes, double processingSeconds, double bytesPerSecondPerThread, int threads,
                             double bytesPerSecondPerPod) {
    }

    /**
     * The estimated time and cost of the rest of the run.
     * @param workerPods The worker pods the estimate is for.
     * @param hours Wall-clock hours for the remaining bytes at the measured throughput.
     * @param pricePerWorkerHour From the configuration; absent when not given, and then so is {@code cost}.
     */
    public record Estimate(long remainingBytes, long remainingEntries, int workerPods, double hours,
                           double workerHours, Double pricePerWorkerHour, String currency, Double cost) {
    }

    /**
     * {@code sample/report.json}: the sample's results, written last by the sample step.
     * @param skippedFiles The input's objects the inventory skipped, which the run neither redacts nor copies, from
     *                     {@code inventory.json}. Absent from reports written before it was recorded, as are the
     *                     next two.
     * @param skippedByReason The skipped objects by reason code.
     * @param unhandledExtensions Objects by extension, for the extensions no handled type has.
     */
    public record SampleReport(int format, String runId, Instant completed, String policySha256,
                               String phileasVersion, String pheyeOnnxVersion, List<ModelInfo> models,
                               String outputMode, long seed, int entries, long documents, long bytes,
                               Map<String, Long> entriesByExtension, Map<String, Long> entriesByStatus,
                               Map<String, Long> quarantinedByReason, Map<String, Long> piiCounts,
                               Map<String, Long> leftoverCounts, long leftoverChecked, Throughput throughput,
                               Estimate estimate, List<SampleEntry> samples, List<PolicyWarning> policyWarnings,
                               Integer skippedFiles, Map<String, Long> skippedByReason,
                               Map<String, Long> unhandledExtensions) {
    }

    /**
     * A strategy in the policy that weakens the output in a way a reviewer should see before approving the sample.
     * @param where The strategy's place in the policy, such as {@code identifiers.ssn[0]}.
     * @param strategy The strategy, such as {@code LAST_4}.
     * @param message What it means for the output.
     */
    public record PolicyWarning(String where, String strategy, String message) {
    }

    /** A PhEye model the policy names: its directory name and the SHA-256 of its ONNX file. */
    public record ModelInfo(String name, String onnxSha256) {
    }

    /**
     * One line of a JSONL part: a redacted text. See {@code docs/docs/record-schema.md}.
     * @param sections Where each of a document's sections (pages, sheets, body, attachments) is in {@code text}.
     *                 Absent for plain text.
     */
    public record TextRecord(int schemaVersion, String id, String documentId, int segment, int segments, String type,
                             String text, Map<String, Integer> piiCounts, String runId, String policy,
                             List<Section> sections) {
    }

    /**
     * One section of a document's redacted text: characters {@code start} to {@code end} of the record's text,
     * exclusive.
     * @param label Phileas's label, such as {@code page 1}, {@code body}, {@code sheet: People}, or
     *              {@code attachment: report.pdf / page 1}. Labels can hold names from the document, such as a
     *              sheet's or an attachment's, which are not redacted.
     * @param status {@code text}, {@code no_text} (nothing could be read, such as a scanned page; empty and not
     *               redacted), or {@code not_scanned} (left out by the policy).
     */
    public record Section(String label, String status, int start, int end) {
    }

}
