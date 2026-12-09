/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

import ai.philterd.batch.TestClock;
import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.console.RunStatus;
import ai.philterd.batch.console.RunStatus.Quarantine;
import ai.philterd.batch.console.RunStatus.Stage;
import ai.philterd.batch.console.Workflows;
import ai.philterd.batch.console.Workflows.PodLog;
import ai.philterd.batch.gate.Gates.Decision;
import ai.philterd.batch.gate.Gates.Gate;
import ai.philterd.batch.run.Formats.InventorySummary;
import ai.philterd.batch.run.Formats.SampleReport;
import ai.philterd.batch.run.Formats.TypeCount;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    /** Runs by ID, the decisions recorded, and how many times each run was read. */
    static class FakeData implements TuiData {
        final Map<String, RunStatus> runs = new LinkedHashMap<>();
        final List<String> decisions = new ArrayList<>();
        final Map<String, Integer> reads = new java.util.HashMap<>();
        List<PodLog> logs = List.of();
        RuntimeException decideFails;

        @Override
        public String where() {
            return "s3://output-bucket/out/runs/";
        }

        @Override
        public List<String> runIds() {
            return List.copyOf(runs.keySet());
        }

        @Override
        public RunStatus status(final String runId) {
            reads.merge(runId, 1, Integer::sum);
            return runs.get(runId);
        }

        @Override
        public String workflowsError() {
            return null;
        }

        @Override
        public Optional<SampleReport> sampleReport(final String runId) {
            return Optional.empty();
        }

        @Override
        public boolean decide(final String runId, final Gate gate, final Decision decision, final String by,
                              final String note, final boolean acceptQuarantine) {
            if (decideFails != null) {
                throw decideFails;
            }
            decisions.add(runId + " " + gate.id() + " " + decision.id() + " by=" + by + " note=" + note
                    + " accept=" + acceptQuarantine);
            return true;
        }

        @Override
        public List<PodLog> logs(final String workflow) {
            return logs;
        }
    }

    static RunStatus status(final String runId, final Stage stage, final int shardsDone, final Quarantine q) {
        return status(runId, stage, shardsDone, q, new InventorySummary(1, runId, T0, 10, 1_000, 1_000, 100_000,
                Map.of(), Map.of(), 0, 1, 100, 10_000));
    }

    static RunStatus status(final String runId, final Stage stage, final int shardsDone, final Quarantine q,
                            final InventorySummary inventory) {
        final boolean person = stage == Stage.SAMPLE_WAITING || stage == Stage.RELEASE_WAITING;
        return new RunStatus(runId, stage, person, null, null, null,
                new Workflows.Info(runId + "-w0", runId, stage.ended() ? "Succeeded" : "Running", T0, null, null),
                inventory, 10, shardsDone, 1, true,
                stage == Stage.SAMPLE_WAITING ? Gate.SAMPLE : stage == Stage.RELEASE_WAITING ? Gate.RELEASE : null,
                null, stage == Stage.SAMPLE_WAITING ? "waiting" : "approved", stage == Stage.RELEASE_WAITING
                || stage == Stage.FINISHED, stage == Stage.RELEASE_WAITING ? "waiting" : "not reached", null, q);
    }

    private static Quarantine quarantine(final long quarantined, final boolean complete) {
        return new Quarantine(1_000, quarantined, Map.of(), quarantined / 10.0, 5, quarantined / 10.0 > 5, complete);
    }

    private static String text(final Tui.Screen s) {
        return String.join("\n", s.lines());
    }

    private static void type(final Tui tui, final String text) {
        for (final char c : text.toCharArray()) {
            tui.handle(Key.of(c));
        }
    }

    @Test
    void listsTheRunsAndOpensOne() {
        final FakeData data = new FakeData();
        data.runs.put("done-run", status("done-run", Stage.FINISHED, 10, quarantine(0, true)));
        data.runs.put("pilot", status("pilot", Stage.SAMPLE_WAITING, 1, quarantine(0, false)));
        final TestClock clock = new TestClock(T0);
        final Tui tui = new Tui(data, clock, Duration.ofSeconds(5));
        tui.refresh();
        Tui.Screen s = tui.render(100, 24);
        assertEquals(24, s.lines().size());
        assertTrue(s.lines().getFirst().startsWith("Philter Batch: runs in s3://output-bucket/out/runs/"), text(s));
        assertTrue(text(s).contains("done-run    Succeeded   finished"), text(s));
        assertTrue(text(s).contains("pilot       Running     waiting for a decision on the sample  << waits on a person"),
                text(s));
        assertTrue(s.lines().get(s.highlight()).contains("done-run"), "the first run is selected");

        // An ended run is read once; a running one at each refresh.
        clock.advance(Duration.ofSeconds(5));
        assertTrue(tui.tick());
        assertEquals(1, data.reads.get("done-run"));
        assertEquals(2, data.reads.get("pilot"));
        assertFalse(tui.tick(), "not due yet");

        tui.handle(Key.of(Key.Type.DOWN));
        s = tui.render(100, 24);
        assertTrue(s.lines().get(s.highlight()).contains("pilot"));
        tui.handle(Key.of(Key.Type.ENTER));
        assertEquals(Tui.View.RUN, tui.view());
        s = tui.render(100, 24);
        assertTrue(s.lines().getFirst().startsWith("Run pilot"), text(s));
        assertTrue(text(s).contains("Progress:     [###---------------------------] 10%"), text(s));
        assertTrue(text(s).contains("Stage:        waiting for a decision on the sample (waiting on a person)"),
                text(s));
        assertTrue(s.lines().getLast().startsWith("a approve  x reject  l logs"), text(s));

        tui.handle(Key.of(Key.Type.ESCAPE));
        assertEquals(Tui.View.RUNS, tui.view());
        tui.handle(Key.of('q'));
        assertTrue(tui.quit());
    }

    @Test
    void approvingTheSampleShowsTheSkippedFiles() {
        final FakeData data = new FakeData();
        final InventorySummary inventory = new InventorySummary(1, "pilot", T0, 10, 1_000, 1_000, 100_000,
                Map.of("txt", new TypeCount(1_000, 100_000, true), "dwg", new TypeCount(40, 9_000, false),
                        "doc", new TypeCount(2, 100, false)),
                Map.of("UNSUPPORTED_TYPE", 42L, "TOO_LARGE", 1L), 43, 1, 100, 10_000);
        data.runs.put("pilot", status("pilot", Stage.SAMPLE_WAITING, 1, quarantine(0, false), inventory));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('a'));
        final String prompt = text(tui.render(140, 24));
        assertTrue(prompt.contains("Skipped, and neither redacted nor copied to the output: 43 (TOO_LARGE 1, "
                + "UNSUPPORTED_TYPE 42); extensions not handled: doc 2, dwg 40."), prompt);
        // Rejecting says nothing about them: the run ends either way.
        tui.handle(Key.of(Key.Type.ESCAPE));
        tui.handle(Key.of('x'));
        assertFalse(text(tui.render(140, 24)).contains("Skipped"), text(tui.render(140, 24)));
    }

    @Test
    void approvingAsksForANameAndAConfirmation() {
        final FakeData data = new FakeData();
        data.runs.put("pilot", status("pilot", Stage.SAMPLE_WAITING, 1, quarantine(0, false)));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        tui.handle(Key.of(Key.Type.ENTER));

        tui.handle(Key.of('a'));
        assertEquals(Tui.View.PROMPT, tui.view());
        assertTrue(text(tui.render(100, 24)).contains("Your name, recorded with the decision: _"));
        tui.handle(Key.of(Key.Type.ENTER));
        assertEquals("A name is needed: it is recorded with the decision.", tui.message().orElseThrow());
        type(tui, "Avery Examplq");
        tui.handle(Key.of(Key.Type.BACKSPACE));
        type(tui, "e");
        tui.handle(Key.of(Key.Type.ENTER));
        type(tui, "spot-checked");
        tui.handle(Key.of(Key.Type.ENTER));
        final String confirm = text(tui.render(100, 24));
        assertTrue(confirm.contains("Approve the sample gate of run pilot as Avery Example, noting: spot-checked?"),
                confirm);
        assertTrue(confirm.contains("No file in the input was skipped."), confirm);
        assertTrue(data.decisions.isEmpty(), "nothing is recorded before the confirmation");
        tui.handle(Key.of('y'));
        assertEquals(List.of("pilot sample approved by=Avery Example note=spot-checked accept=false"), data.decisions);
        assertEquals(Tui.View.RUN, tui.view());
        assertEquals("Recorded: the sample gate of run pilot is approved.", tui.message().orElseThrow());
    }

    @Test
    void escapeOrNoCancelsAndAFailedDecisionIsShown() {
        final FakeData data = new FakeData();
        data.runs.put("pilot", status("pilot", Stage.SAMPLE_WAITING, 1, quarantine(0, false)));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('x'));
        type(tui, "Avery");
        tui.handle(Key.of(Key.Type.ESCAPE));
        assertEquals(Tui.View.RUN, tui.view());
        assertEquals("Cancelled: nothing was recorded.", tui.message().orElseThrow());

        tui.handle(Key.of('x'));
        type(tui, "Avery");
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('q'));
        assertEquals(Tui.View.PROMPT, tui.view(), "only y and n answer the confirmation");
        assertFalse(tui.quit());
        tui.handle(Key.of('n'));
        assertTrue(data.decisions.isEmpty());

        data.decideFails = new ConfigException("The sample gate of run pilot was already approved.");
        tui.handle(Key.of('x'));
        type(tui, "Avery");
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('y'));
        assertEquals("Not recorded: The sample gate of run pilot was already approved.", tui.message().orElseThrow());

        data.runs.put("pilot", status("pilot", Stage.WORKING, 5, quarantine(0, false)));
        tui.refresh();
        tui.handle(Key.of('a'));
        assertEquals(Tui.View.RUN, tui.view());
        assertEquals("No gate is waiting for a decision.", tui.message().orElseThrow());
    }

    @Test
    void approvingAReleaseAboveTheQuarantineLimitNeedsYes() {
        final FakeData data = new FakeData();
        data.runs.put("pilot", status("pilot", Stage.RELEASE_WAITING, 10, quarantine(80, true)));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('a'));
        type(tui, "Avery");
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of(Key.Type.ENTER));
        assertTrue(text(tui.render(100, 24)).contains("The run quarantined 80 of 1,000 entries (8.00%), above the limit"
                + " of 5.0%."), text(tui.render(100, 24)));
        type(tui, "y");
        tui.handle(Key.of(Key.Type.ENTER));
        assertEquals("Type yes to accept the quarantine, or Esc to cancel.", tui.message().orElseThrow());
        type(tui, "yes");
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('y'));
        assertEquals(List.of("pilot release approved by=Avery note=null accept=true"), data.decisions);

        // Rejecting needs no acceptance.
        data.decisions.clear();
        tui.handle(Key.of('x'));
        type(tui, "Avery");
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('y'));
        assertEquals(List.of("pilot release rejected by=Avery note=null accept=false"), data.decisions);
    }

    @Test
    void showsThePodsLogsNewestAtTheBottomAndScrolls() {
        final FakeData data = new FakeData();
        data.runs.put("pilot", status("pilot", Stage.WORKING, 5, quarantine(0, false)));
        final List<String> many = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            many.add("line " + i);
        }
        data.logs = List.of(new PodLog("pilot-w0-work-2", "Running", many),
                new PodLog("pilot-w0-inventory-1", "Succeeded", List.of("Inventory done.")));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('l'));
        assertEquals(Tui.View.LOGS, tui.view());
        Tui.Screen s = tui.render(100, 24);
        assertEquals("line 49", s.lines().get(21), text(s));
        tui.handle(Key.of(Key.Type.HOME));
        s = tui.render(100, 24);
        assertEquals("== pilot-w0-inventory-1 (Succeeded)", s.lines().get(2), "the oldest pod first: " + text(s));
        tui.handle(Key.of(Key.Type.END));
        assertEquals("line 49", tui.render(100, 24).lines().get(21));
        tui.handle(Key.of(Key.Type.ESCAPE));
        assertEquals(Tui.View.RUN, tui.view());
    }

    @Test
    void aListingErrorClearsWhenTheListingWorksAgainAndLogsCannotDrawOnTheScreen() {
        final boolean[] fail = {true};
        final FakeData data = new FakeData() {
            @Override
            public List<String> runIds() {
                if (fail[0]) {
                    throw new ConfigException("The store could not be reached.");
                }
                return super.runIds();
            }
        };
        data.runs.put("pilot", status("pilot", Stage.WORKING, 5, quarantine(0, false)));
        data.logs = List.of(new PodLog("pilot-w0-work-1", "Running",
                List.of("\u001b[32mINFO\u001b[0m\tShard done.\u0007")));
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        assertTrue(text(tui.render(100, 24)).contains("Could not list the runs: The store could not be reached."));
        fail[0] = false;
        tui.refresh();
        final Tui.Screen s = tui.render(100, 24);
        assertFalse(text(s).contains("Could not list"), text(s));
        assertTrue(s.lines().get(s.highlight()).contains("pilot"), text(s));
        tui.handle(Key.of(Key.Type.ENTER));
        tui.handle(Key.of('l'));
        assertTrue(tui.render(100, 24).lines().contains("INFO    Shard done."), text(tui.render(100, 24)));
    }

    @Test
    void aRunThatCannotBeReadIsShownAndLongLinesAreCut() {
        final FakeData data = new FakeData() {
            @Override
            public RunStatus status(final String runId) {
                throw new ConfigException("The configuration of run broken is not valid.");
            }
        };
        data.runs.put("broken", null);
        final Tui tui = new Tui(data, new TestClock(T0), Duration.ofSeconds(5));
        tui.refresh();
        final Tui.Screen s = tui.render(40, 10);
        assertEquals(10, s.lines().size());
        assertTrue(s.lines().stream().allMatch(l -> l.length() <= 40), text(s));
        assertTrue(text(tui.render(200, 10)).contains("broken      -           could not read: The configuration"),
                text(tui.render(200, 10)));
    }

}
