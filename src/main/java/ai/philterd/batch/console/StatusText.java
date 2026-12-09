/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.run.Formats.GateDecision;
import ai.philterd.batch.run.Formats.InventorySummary;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** A run's status as text, for {@code status} and the terminal UI. */
public final class StatusText {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'",
            Locale.ROOT).withZone(ZoneOffset.UTC);

    private StatusText() {
    }

    /** The inventory's objects by extension, for the extensions no handled type has, in order. */
    public static Map<String, Long> unhandledExtensions(final InventorySummary inventory) {
        final Map<String, Long> out = new TreeMap<>();
        if (inventory.byExtension() != null) {
            inventory.byExtension().forEach((ext, c) -> {
                if (!c.included()) {
                    out.put(ext, c.objects());
                }
            });
        }
        return out;
    }

    /**
     * The skipped objects as one line, such as {@code 951 (TOO_LARGE 1, UNSUPPORTED_TYPE 950); extensions not
     * handled: doc 50, dwg 900}, or {@code none}.
     */
    public static String skipped(final long files, final Map<String, Long> byReason,
                                 final Map<String, Long> unhandledExtensions) {
        if (files == 0) {
            return "none";
        }
        final StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "%,d", files));
        if (byReason != null && !byReason.isEmpty()) {
            b.append(" (").append(join(byReason)).append(')');
        }
        if (unhandledExtensions != null && !unhandledExtensions.isEmpty()) {
            b.append("; extensions not handled: ").append(join(unhandledExtensions));
        }
        return b.toString();
    }

    private static String join(final Map<String, Long> counts) {
        final StringBuilder b = new StringBuilder();
        new TreeMap<>(counts).forEach((k, n) -> b.append(b.isEmpty() ? "" : ", ").append(k).append(' ')
                .append(String.format(Locale.ROOT, "%,d", n)));
        return b.toString();
    }

    /**
     * The status as {@code Name: value} lines.
     * @param workflowsError Why the workflows could not be read, or null.
     * @param estimate The rate and estimate, or null outside the redacting stages.
     */
    public static List<String> lines(final RunStatus s, final String workflowsError, final Progress.Estimate estimate,
                                     final Instant now) {
        final List<String> out = new ArrayList<>();
        line(out, "Run", s.runId());
        line(out, "Stage", s.stage().text() + (s.waitingOnPerson() ? " (waiting on a person)" : ""));
        if (s.configError() != null) {
            line(out, "Problem", s.configError());
        }
        if (s.next() != null) {
            line(out, "Next", s.next());
        }
        if (s.workflow() != null) {
            final Workflows.Info w = s.workflow();
            line(out, "Workflow", w.name() + ", " + (w.phase() == null ? "Pending" : w.phase())
                    + (w.started() == null ? "" : ", started " + w.started())
                    + (w.finished() == null ? "" : ", ended " + w.finished())
                    + (w.message() == null || w.message().isEmpty() ? "" : ": " + w.message()));
            line(out, "Interrupted", w.interrupted() == null ? "unknown (the workflow's steps are not readable)"
                    : w.interrupted().isEmpty() ? "none" : interrupted(w.interrupted()));
        } else {
            line(out, "Workflow", workflowsError == null ? "none" : "unknown (" + workflowsError + ")");
        }
        if (s.policySha256() != null) {
            line(out, "Policy", "sha256:" + s.policySha256());
        }
        final InventorySummary i = s.inventory();
        if (i != null) {
            line(out, "Inventory", String.format(Locale.ROOT, "%,d documents, %,d bytes, %,d shards (%d in the sample); "
                    + "%,d objects skipped", i.documents(), i.bytes(), i.shards(), i.sampleShards(), i.skippedFiles()));
            if (i.sampleShards() > 0) {
                line(out, "Sample", i.sampleShards() + " shards, " + s.sampleShardsDone() + " done; report "
                        + (s.sampleReport() ? "written" : "not yet written"));
            }
            line(out, "Shards done", String.format(Locale.ROOT, "%,d of %,d", s.shardsDone(), s.shards()));
        }
        if (estimate != null) {
            line(out, "Entries done", String.format(Locale.ROOT, "%,d of %,d%s", estimate.entriesDone(),
                    estimate.entriesTotal(), s.stage() == RunStatus.Stage.SAMPLE ? " in the sample" : ""));
            if (estimate.entriesPerMinute() == null) {
                line(out, "Rate", estimate.note());
            } else {
                line(out, "Rate", String.format(Locale.ROOT, "%,.0f entries a minute over the last %s",
                        estimate.entriesPerMinute(), Progress.minutes(Duration.ofSeconds(estimate.measuredOverSeconds()))));
                line(out, "Finish", "about " + when(now, estimate.finish()) + ", "
                        + String.format(Locale.ROOT, "%,d entries left",
                        Math.max(0, estimate.entriesTotal() - estimate.entriesDone())));
            }
        }
        final RunStatus.Quarantine q = s.quarantine();
        if (q != null && q.entries() > 0) {
            line(out, "Quarantined", String.format(Locale.ROOT, "%,d of %,d entries%s (%.2f%%; limit %s%%)%s",
                    q.quarantined(), q.entries(), q.complete() ? "" : " in completed shards", q.percent(),
                    trim(q.maxPercent()), q.exceeded() ? (q.complete() ? ", ABOVE THE LIMIT" : ", above the limit so far")
                            : ""));
            if (!q.byReason().isEmpty()) {
                final StringBuilder reasons = new StringBuilder();
                q.byReason().forEach((reason, n) -> reasons.append(reasons.isEmpty() ? "" : ", ")
                        .append(reason).append(' ').append(String.format(Locale.ROOT, "%,d", n)));
                line(out, "  by reason", reasons.toString());
            }
        }
        line(out, "Sample gate", gate(s.sampleGate(), s.sampleDecision()));
        line(out, "Finalized", s.finalized() ? "yes" : "no");
        line(out, "Release gate", gate(s.releaseGate(), s.releaseDecision()));
        return out;
    }

    /** "5 worker attempts (stopped 3, no shard left 2)". */
    public static String interrupted(final Map<String, Integer> byReason) {
        final int total = byReason.values().stream().mapToInt(Integer::intValue).sum();
        final StringBuilder b = new StringBuilder();
        new TreeMap<>(byReason).forEach((reason, n) -> b.append(b.isEmpty() ? "" : ", ")
                .append(reason.replace('_', ' '))
                .append(' ').append(n));
        return total + (total == 1 ? " worker attempt (" : " worker attempts (") + b + ")";
    }

    /** A time, with its date when it is not today, and how far off it is. */
    public static String when(final Instant now, final Instant at) {
        final boolean today = now.atZone(ZoneOffset.UTC).toLocalDate().equals(at.atZone(ZoneOffset.UTC).toLocalDate());
        final long minutes = Math.max(0, Duration.between(now, at).toMinutes());
        final String in = minutes < 60 ? minutes + " min" : minutes / 60 + " h " + minutes % 60 + " min";
        return (today ? TIME : DATE_TIME).format(at) + " (in " + in + ")";
    }

    private static String gate(final String state, final GateDecision record) {
        if (state == null) {
            return "not reached";
        }
        if (record == null) {
            return state;
        }
        return state + " " + record.decided() + (record.by() == null ? "" : " by " + record.by())
                + (record.note() == null ? "" : ": " + record.note());
    }

    /** 5.0 as 5, 2.5 as 2.5. */
    private static String trim(final double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    private static void line(final List<String> out, final String name, final String value) {
        out.add(String.format(Locale.ROOT, "%-14s%s", name + ":", value));
    }

}
