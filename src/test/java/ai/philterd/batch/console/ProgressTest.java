/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.console.RunStatus.Quarantine;
import ai.philterd.batch.console.RunStatus.Stage;
import ai.philterd.batch.run.Formats.InventorySummary;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProgressTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    /** A run in a stage with {@code done} entries in its completed shards: 10,000 entries, 400 in the sample. */
    static RunStatus status(final Stage stage, final long done) {
        final InventorySummary inventory = new InventorySummary(1, "r", T0, 100, 10_000, 10_000, 1_000_000,
                Map.of(), Map.of(), 0, 4, 400, 40_000);
        return new RunStatus("r", stage, false, null, null, null, null, inventory, 100, 0, 0, false, null, null,
                null, false, null, null, new Quarantine(done, 0, Map.of(), 0, 5, false, false));
    }

    private static Instant at(final int minutes) {
        return T0.plus(Duration.ofMinutes(minutes));
    }

    @Test
    void measuresTheRateFromTheFirstRefreshThatSawAShardComplete() {
        final Progress p = new Progress();
        Progress.Estimate e = p.add(at(0), status(Stage.WORKING, 1_000));
        assertNull(e.entriesPerMinute());
        assertEquals("measuring: needs shards completed at two refreshes", e.note());
        assertEquals(1_000, e.entriesDone());
        assertEquals(10_000, e.entriesTotal());

        // The watch began mid-shard: measured from here, a shard done a minute later would look like 1,000 a minute.
        e = p.add(at(1), status(Stage.WORKING, 2_000));
        assertNull(e.entriesPerMinute(), "one refresh has seen progress");

        e = p.add(at(3), status(Stage.WORKING, 2_000));
        assertNull(e.entriesPerMinute());

        e = p.add(at(5), status(Stage.WORKING, 3_000));
        assertEquals(250.0, e.entriesPerMinute(), "1,000 entries in the 4 minutes since the refresh at 1");
        assertEquals(240L, e.measuredOverSeconds());
        assertEquals(at(5 + 28), e.finish(), "7,000 left at 250 a minute");
        assertNull(e.note());
    }

    @Test
    void measuresOverTheLastFifteenMinutes() {
        final Progress p = new Progress();
        p.add(at(0), status(Stage.WORKING, 0));
        p.add(at(1), status(Stage.WORKING, 1_000));
        p.add(at(10), status(Stage.WORKING, 5_000));
        // The refreshes at 0 and 1 are past the window: 1,000 entries in the 10 minutes since the refresh at 10.
        final Progress.Estimate e = p.add(at(20), status(Stage.WORKING, 6_000));
        assertEquals(100.0, e.entriesPerMinute());
        assertEquals(at(20 + 40), e.finish());
    }

    @Test
    void saysWhenNoShardCompletesForAWhile() {
        final Progress p = new Progress();
        for (int m = 0; m <= 20; m++) {
            final Progress.Estimate e = p.add(at(m), status(Stage.WORKING, 1_000));
            assertNull(e.entriesPerMinute());
            assertEquals(m < 5 ? "measuring: needs shards completed at two refreshes"
                    : "no shard completed in the last " + Math.min(m, 15) + " minutes", e.note());
        }
    }

    @Test
    void theSampleIsMeasuredAgainstTheSampleAndANewStageStartsOver() {
        final Progress p = new Progress();
        p.add(at(0), status(Stage.SAMPLE, 0));
        p.add(at(1), status(Stage.SAMPLE, 100));
        Progress.Estimate e = p.add(at(2), status(Stage.SAMPLE, 200));
        assertEquals(400, e.entriesTotal());
        assertEquals(at(2 + 2), e.finish(), "100 a minute, 200 left");

        e = p.add(at(3), status(Stage.WORKING, 400));
        assertNull(e.entriesPerMinute(), "the sample's rate does not carry over");
        assertEquals(10_000, e.entriesTotal());

        assertNull(p.add(at(4), status(Stage.FINALIZING, 10_000)), "not redacting");
        assertNull(Progress.single(status(Stage.FINALIZING, 10_000)));
        assertEquals("measured only by status --watch", Progress.single(status(Stage.WORKING, 10)).note());
    }

}
