/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.console.RunStatus.Stage;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * A run's rate and estimated finish, measured across refreshes of its status. Entries done are those of the
 * completed shards, so they move in steps of a shard. The rate is measured from the first refresh in the last
 * {@link #WINDOW} that saw a shard complete, not from the first refresh, which may fall in the middle of a shard and
 * would overstate it.
 */
public final class Progress {

    /** How far back the rate looks. */
    static final Duration WINDOW = Duration.ofMinutes(15);

    /**
     * The progress of the redacting stage the run is in: the sample, or the whole run.
     * @param entriesDone Entries in the stage's completed shards.
     * @param entriesTotal The stage's entries.
     * @param entriesPerMinute Null until two refreshes have seen a shard complete.
     * @param measuredOverSeconds The span the rate was measured over.
     * @param finish The estimated finish of the stage's remaining entries.
     * @param note Why there is no rate or estimate, if there is none.
     */
    public record Estimate(long entriesDone, long entriesTotal, Double entriesPerMinute, Long measuredOverSeconds,
                           Instant finish, String note) {
    }

    /** A refresh: when, the entries done, and whether more were done than at the refresh before. */
    private record Sample(Instant at, long done, boolean progressed) {
    }

    private final Deque<Sample> samples = new ArrayDeque<>();
    private Stage stage;

    /**
     * Adds a refresh and returns the estimate, or null when the run is not redacting. The measurement restarts when
     * the stage changes.
     */
    public Estimate add(final Instant now, final RunStatus s) {
        final long[] counts = counts(s);
        if (counts == null) {
            samples.clear();
            stage = null;
            return null;
        }
        if (s.stage() != stage) {
            samples.clear();
            stage = s.stage();
        }
        final Sample last = samples.peekLast();
        samples.addLast(new Sample(now, counts[0], last != null && counts[0] > last.done()));
        while (samples.size() > 1 && samples.peekFirst().at().isBefore(now.minus(WINDOW))) {
            samples.removeFirst();
        }
        Sample anchor = null;
        int progressed = 0;
        for (final Sample sample : samples) {
            if (sample.progressed()) {
                anchor = anchor == null ? sample : anchor;
                progressed++;
            }
        }
        if (progressed < 2) {
            final Duration watched = Duration.between(samples.peekFirst().at(), now);
            return new Estimate(counts[0], counts[1], null, null, null,
                    progressed == 0 && watched.compareTo(Duration.ofMinutes(5)) >= 0
                            ? "no shard completed in the last " + minutes(watched)
                            : "measuring: needs shards completed at two refreshes");
        }
        final Duration over = Duration.between(anchor.at(), now);
        final double perMinute = (counts[0] - anchor.done()) * 60_000.0 / over.toMillis();
        final long left = Math.max(0, counts[1] - counts[0]);
        final Instant finish = now.plusMillis((long) Math.ceil(left / perMinute * 60_000));
        return new Estimate(counts[0], counts[1], perMinute, over.toSeconds(), finish, null);
    }

    /** One status read, with nothing to measure from: the counts and a note. */
    public static Estimate single(final RunStatus s) {
        final long[] counts = counts(s);
        return counts == null ? null : new Estimate(counts[0], counts[1], null, null, null,
                "measured only by status --watch");
    }

    /** The stage's entries done and total, or null outside the sample and working stages. */
    private static long[] counts(final RunStatus s) {
        if ((s.stage() != Stage.SAMPLE && s.stage() != Stage.WORKING) || s.inventory() == null
                || s.quarantine() == null) {
            return null;
        }
        // Only the sample's shards are worked before the sample is approved.
        final long total = s.stage() == Stage.SAMPLE ? s.inventory().sampleEntries() : s.inventory().entries();
        return new long[]{s.quarantine().entries(), total};
    }

    public static String minutes(final Duration d) {
        final long m = Math.max(1, Math.round(d.toSeconds() / 60.0));
        return m + (m == 1 ? " minute" : " minutes");
    }

}
