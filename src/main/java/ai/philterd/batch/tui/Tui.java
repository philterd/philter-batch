/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

import ai.philterd.batch.console.Progress;
import ai.philterd.batch.console.RunStatus;
import ai.philterd.batch.console.StatusText;
import ai.philterd.batch.console.Workflows.PodLog;
import ai.philterd.batch.gate.Gates.Decision;
import ai.philterd.batch.gate.Gates.Gate;
import ai.philterd.batch.run.Formats.InventorySummary;
import ai.philterd.batch.run.Formats.SampleReport;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The terminal UI's state and screens, apart from the terminal: a run list, a run's status, its pods' logs, and a gate
 * decision. It reads and acts through {@link TuiData}, the same code as {@code status}, {@code approve}, and
 * {@code reject}. It shows counts and the steps' logs, never a document's text or an input key.
 */
public final class Tui {

    /** The pod log lines read per pod. */
    public static final int LOG_LINES = 200;

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    /** The screens. */
    public enum View { RUNS, RUN, LOGS, PROMPT }

    /**
     * What to draw.
     * @param lines The screen's lines, each at most its width.
     * @param highlight The line to draw highlighted, or -1.
     */
    public record Screen(List<String> lines, int highlight) {
    }

    /** A row of the run list: its status, or why it could not be read. */
    private record Row(String runId, RunStatus status, String error) {
    }

    /** The steps of a gate decision. */
    private enum Step { NAME, NOTE, ACCEPT_QUARANTINE, CONFIRM }

    private final TuiData data;
    private final Clock clock;
    private final Duration interval;

    private View view = View.RUNS;
    private List<Row> runs = List.of();
    private String runsError;
    private final Map<String, RunStatus> ended = new HashMap<>();
    private final Map<String, Progress> progress = new HashMap<>();
    private int selected;

    private String runId;
    private RunStatus status;
    private Progress.Estimate estimate;
    private SampleReport sample;
    private String runError;
    private int scroll;

    private List<String> logLines = List.of();
    private int logScroll;

    private Decision decision;
    private Gate gate;
    private Step step;
    private final StringBuilder input = new StringBuilder();
    private String by;
    private String note;
    private boolean acceptQuarantine;

    private String message;
    private Instant refreshed;
    private Instant nextRefresh = Instant.MIN;
    private boolean quit;

    public Tui(final TuiData data, final Clock clock, final Duration interval) {
        this.data = data;
        this.clock = clock;
        this.interval = interval;
    }

    public View view() {
        return view;
    }

    public boolean quit() {
        return quit;
    }

    /** How long until the next refresh is due. */
    public Duration untilRefresh() {
        final Duration d = Duration.between(clock.instant(), nextRefresh);
        return d.isNegative() ? Duration.ZERO : d;
    }

    /** Refreshes the screen's data when it is due; true if it did. */
    public boolean tick() {
        if (view == View.PROMPT || clock.instant().isBefore(nextRefresh)) {
            return false;
        }
        refresh();
        return true;
    }

    /** Reads the current screen's data again. */
    public void refresh() {
        switch (view) {
            case RUNS -> refreshRuns();
            case RUN, PROMPT -> refreshRun();
            case LOGS -> refreshLogs();
        }
        refreshed = clock.instant();
        nextRefresh = refreshed.plus(interval);
    }

    private void refreshRuns() {
        final List<String> ids;
        try {
            ids = data.runIds();
        } catch (final RuntimeException e) {
            runsError = "Could not list the runs: " + e.getMessage();
            return;
        }
        runsError = null;
        final List<Row> rows = new ArrayList<>();
        for (final String id : ids) {
            final RunStatus cached = ended.get(id);
            if (cached != null) {
                rows.add(new Row(id, cached, null));
                continue;
            }
            try {
                final RunStatus s = data.status(id);
                // An ended run does not change, so it is read once.
                if (s.stage().ended()) {
                    ended.put(id, s);
                }
                rows.add(new Row(id, s, null));
            } catch (final RuntimeException e) {
                rows.add(new Row(id, null, e.getMessage()));
            }
        }
        final String current = runs.isEmpty() || selected >= runs.size() ? null : runs.get(selected).runId();
        runs = rows;
        selected = 0;
        for (int i = 0; i < runs.size(); i++) {
            if (runs.get(i).runId().equals(current)) {
                selected = i;
            }
        }
    }

    private void refreshRun() {
        try {
            status = data.status(runId);
            runError = null;
            if (status.stage().ended()) {
                ended.put(runId, status);
            }
            estimate = progress.computeIfAbsent(runId, id -> new Progress()).add(clock.instant(), status);
            sample = status.sampleReport() ? data.sampleReport(runId).orElse(null) : null;
        } catch (final RuntimeException e) {
            runError = e.getMessage();
        }
    }

    private void refreshLogs() {
        if (status == null || status.workflow() == null) {
            logLines = List.of("No workflow is running or has run this run.");
            return;
        }
        try {
            final List<PodLog> pods = data.logs(status.workflow().name());
            final List<String> lines = new ArrayList<>();
            // Oldest pod first, so the newest lines are at the bottom.
            for (final PodLog pod : pods.reversed()) {
                lines.add("== " + pod.pod() + " (" + pod.phase() + ")");
                lines.addAll(pod.lines().isEmpty() ? List.of("   (no log yet)") : pod.lines());
            }
            logLines = lines.isEmpty() ? List.of("The workflow has no pods.") : lines;
        } catch (final RuntimeException e) {
            logLines = List.of("Could not read the pods' logs: " + e.getMessage());
        }
    }

    /** Acts on a key. */
    public void handle(final Key key) {
        if (key.type() == Key.Type.INTERRUPT || key.type() == Key.Type.END_OF_INPUT) {
            quit = true;
            return;
        }
        if (key.type() == Key.Type.NONE) {
            return;
        }
        if (view == View.PROMPT) {
            prompt(key);
            return;
        }
        message = null;
        if (key.is('q')) {
            quit = true;
        } else if (key.is('r')) {
            refresh();
        } else {
            switch (view) {
                case RUNS -> runsKey(key);
                case RUN -> runKey(key);
                case LOGS -> logsKey(key);
                default -> { }
            }
        }
    }

    private void runsKey(final Key key) {
        switch (key.type()) {
            case UP -> selected = Math.max(0, selected - 1);
            case DOWN -> selected = Math.min(Math.max(0, runs.size() - 1), selected + 1);
            case HOME -> selected = 0;
            case END -> selected = Math.max(0, runs.size() - 1);
            case ENTER, RIGHT -> {
                if (!runs.isEmpty()) {
                    runId = runs.get(selected).runId();
                    status = null;
                    sample = null;
                    estimate = null;
                    scroll = 0;
                    view = View.RUN;
                    refresh();
                }
            }
            case CHAR -> {
                if (key.is('k')) {
                    runsKey(Key.of(Key.Type.UP));
                } else if (key.is('j')) {
                    runsKey(Key.of(Key.Type.DOWN));
                }
            }
            default -> { }
        }
    }

    private void runKey(final Key key) {
        switch (key.type()) {
            case ESCAPE, LEFT -> back();
            case UP -> scroll = Math.max(0, scroll - 1);
            case DOWN -> scroll++;
            case PAGE_UP -> scroll = Math.max(0, scroll - 10);
            case PAGE_DOWN -> scroll += 10;
            case CHAR -> {
                if (key.is('a') || key.is('x')) {
                    startDecision(key.is('a') ? Decision.APPROVED : Decision.REJECTED);
                } else if (key.is('l')) {
                    view = View.LOGS;
                    logScroll = 0;
                    refresh();
                } else if (key.is('b')) {
                    back();
                }
            }
            default -> { }
        }
    }

    private void back() {
        view = View.RUNS;
        refresh();
    }

    private void logsKey(final Key key) {
        switch (key.type()) {
            case ESCAPE, LEFT -> {
                view = View.RUN;
                refresh();
            }
            case UP -> logScroll++;
            case DOWN -> logScroll = Math.max(0, logScroll - 1);
            case PAGE_UP -> logScroll += 10;
            case PAGE_DOWN -> logScroll = Math.max(0, logScroll - 10);
            case HOME -> logScroll = logLines.size();
            case END -> logScroll = 0;
            default -> { }
        }
    }

    private void startDecision(final Decision d) {
        if (status == null || status.gateWaiting() == null) {
            message = "No gate is waiting for a decision.";
            return;
        }
        decision = d;
        gate = status.gateWaiting();
        by = null;
        note = null;
        acceptQuarantine = false;
        input.setLength(0);
        step = Step.NAME;
        view = View.PROMPT;
    }

    /** Whether approving this release needs the quarantine above the limit accepted, as --accept-quarantine does. */
    private boolean needsAcceptance() {
        return decision == Decision.APPROVED && gate == Gate.RELEASE && status.quarantine() != null
                && status.quarantine().complete() && status.quarantine().exceeded();
    }

    private void prompt(final Key key) {
        if (key.type() == Key.Type.ESCAPE) {
            view = View.RUN;
            message = "Cancelled: nothing was recorded.";
            return;
        }
        if (step == Step.CONFIRM) {
            if (key.is('y') || key.is('Y')) {
                record();
            } else if (key.is('n') || key.is('N')) {
                view = View.RUN;
                message = "Cancelled: nothing was recorded.";
            }
            return;
        }
        switch (key.type()) {
            case CHAR -> {
                if (input.length() < 200) {
                    input.append(key.c());
                }
            }
            case BACKSPACE -> {
                if (!input.isEmpty()) {
                    input.setLength(input.length() - 1);
                }
            }
            case ENTER -> enter();
            default -> { }
        }
    }

    private void enter() {
        final String text = input.toString().strip();
        switch (step) {
            case NAME -> {
                if (text.isEmpty()) {
                    message = "A name is needed: it is recorded with the decision.";
                    return;
                }
                by = text;
                step = Step.NOTE;
            }
            case NOTE -> {
                note = text.isEmpty() ? null : text;
                step = needsAcceptance() ? Step.ACCEPT_QUARANTINE : Step.CONFIRM;
            }
            case ACCEPT_QUARANTINE -> {
                if (!text.equals("yes")) {
                    message = "Type yes to accept the quarantine, or Esc to cancel.";
                    input.setLength(0);
                    return;
                }
                acceptQuarantine = true;
                step = Step.CONFIRM;
            }
            default -> { }
        }
        message = null;
        input.setLength(0);
    }

    private void record() {
        try {
            final boolean recorded = data.decide(runId, gate, decision, by, note, acceptQuarantine);
            message = (recorded ? "Recorded: " : "Already recorded: ") + "the " + gate.id() + " gate of run " + runId
                    + " is " + decision.id() + ".";
        } catch (final RuntimeException e) {
            message = "Not recorded: " + e.getMessage();
        }
        view = View.RUN;
        refresh();
    }

    /** The screen at a size. */
    public Screen render(final int width, final int height) {
        final List<String> body = new ArrayList<>();
        int highlight = -1;
        final String title;
        final String keys;
        switch (view) {
            case RUNS -> {
                title = "Philter Batch: runs in " + data.where();
                keys = "Up/Down select  Enter open  r refresh  q quit";
                highlight = runsBody(body);
            }
            case RUN -> {
                title = "Run " + runId;
                keys = (status != null && status.gateWaiting() != null ? "a approve  x reject  " : "")
                        + "l logs  Up/Down scroll  r refresh  Esc back  q quit";
                runBody(body);
            }
            case LOGS -> {
                title = "Run " + runId + ": its pods' logs, last " + LOG_LINES + " lines each";
                keys = "Up/Down/PgUp/PgDn scroll  End newest  r refresh  Esc back  q quit";
            }
            default -> {
                title = "Run " + runId + ": " + (decision == Decision.APPROVED ? "approve" : "reject") + " the "
                        + gate.id() + " gate";
                keys = step == Step.CONFIRM ? "y record  n or Esc cancel" : "Enter next  Esc cancel";
                promptBody(body);
            }
        }
        final List<String> lines = new ArrayList<>();
        lines.add(fit(title + (refreshed == null ? "" : "   (refreshed " + CLOCK.format(refreshed) + ")"), width));
        lines.add("");
        final int room = Math.max(1, height - 4);
        if (view == View.LOGS) {
            logScroll = Math.min(logScroll, Math.max(0, logLines.size() - room));
            final int end = logLines.size() - logScroll;
            for (final String l : logLines.subList(Math.max(0, end - room), end)) {
                lines.add(fit(l, width));
            }
        } else {
            // Scroll the run list to keep the selection in view; the run view scrolls by itself.
            int from = view == View.RUN ? Math.min(scroll, Math.max(0, body.size() - room)) : 0;
            if (view == View.RUN) {
                scroll = from;
            }
            if (highlight >= room) {
                from = highlight - room + 1;
            }
            for (int i = from; i < Math.min(body.size(), from + room); i++) {
                lines.add(fit(body.get(i), width));
            }
            highlight = highlight < 0 ? -1 : highlight - from + 2;
        }
        while (lines.size() < height - 2) {
            lines.add("");
        }
        lines.add(fit(message == null ? "" : message, width));
        lines.add(fit(keys, width));
        return new Screen(lines.subList(Math.max(0, lines.size() - height), lines.size()), highlight);
    }

    /** The run list; returns the selected row's index in {@code body}, or -1. */
    private int runsBody(final List<String> body) {
        if (runsError != null) {
            body.add(runsError);
        }
        if (runs.isEmpty()) {
            body.add("No runs yet. Configure one with: philter-batch configure --stdin < run.yaml");
            return -1;
        }
        int idWidth = 10;
        for (final Row r : runs) {
            idWidth = Math.max(idWidth, Math.min(32, r.runId().length()));
        }
        body.add(String.format(Locale.ROOT, "  %-" + idWidth + "s  %-10s  %s", "RUN", "WORKFLOW", "STAGE"));
        for (final Row r : runs) {
            final String phase = r.status() == null || r.status().workflow() == null ? "-"
                    : r.status().workflow().phase() == null ? "Pending" : r.status().workflow().phase();
            final String stage = r.status() == null ? "could not read: " + r.error()
                    : r.status().stage().text() + (r.status().waitingOnPerson() ? "  << waits on a person" : "");
            body.add(String.format(Locale.ROOT, "  %-" + idWidth + "s  %-10s  %s", r.runId(), phase, stage));
        }
        return selected + 1 + (runsError == null ? 0 : 1);
    }

    private void runBody(final List<String> body) {
        if (runError != null) {
            body.add("Could not read the run: " + runError);
        }
        if (status == null) {
            return;
        }
        if (status.inventory() != null && status.shards() > 0) {
            final int pct = (int) (100L * status.shardsDone() / status.shards());
            body.add(String.format(Locale.ROOT, "%-14s%s %d%%", "Progress:", bar(status.shardsDone(), status.shards()),
                    pct));
        }
        body.addAll(StatusText.lines(status, data.workflowsError(), estimate, clock.instant()));
        if (sample != null) {
            body.add("");
            body.addAll(sampleSummary(sample));
        }
    }

    /** The sample report's counts and estimate, without its redacted text. */
    static List<String> sampleSummary(final SampleReport r) {
        final List<String> out = new ArrayList<>();
        out.add("Sample report (the report itself: philter-batch sample-report " + r.runId() + " > sample-report.html)");
        out.add(String.format(Locale.ROOT, "  %-14s%,d entries in %,d documents, %,d bytes", "Sampled:", r.entries(),
                r.documents(), r.bytes()));
        out.add(String.format(Locale.ROOT, "  %-14s%s", "By status:", counts(r.entriesByStatus())));
        out.add(String.format(Locale.ROOT, "  %-14s%s", "By type:", counts(r.piiCounts())));
        if (r.quarantinedByReason() != null && !r.quarantinedByReason().isEmpty()) {
            out.add(String.format(Locale.ROOT, "  %-14s%s", "Quarantined:", counts(r.quarantinedByReason())));
        }
        if (r.skippedFiles() != null) {
            out.add(String.format(Locale.ROOT, "  %-14s%s", "Skipped:", StatusText.skipped(r.skippedFiles(),
                    r.skippedByReason(), r.unhandledExtensions())));
        }
        if (r.estimate() != null) {
            out.add(String.format(Locale.ROOT, "  %-14sabout %.1f hours on %d worker pods (%.1f worker hours)%s",
                    "Estimate:", r.estimate().hours(), r.estimate().workerPods(), r.estimate().workerHours(),
                    r.estimate().cost() == null ? "" : String.format(Locale.ROOT, ", %.2f %s", r.estimate().cost(),
                            r.estimate().currency())));
        }
        if (r.policyWarnings() != null) {
            for (final var w : r.policyWarnings()) {
                out.add(String.format(Locale.ROOT, "  %-14s%s %s: %s", "Warning:", w.where(), w.strategy(),
                        w.message()));
            }
        }
        return out;
    }

    private static String counts(final Map<String, Long> counts) {
        if (counts == null || counts.isEmpty()) {
            return "none";
        }
        final StringBuilder b = new StringBuilder();
        new TreeMap<>(counts).forEach((k, n) -> b.append(b.isEmpty() ? "" : ", ").append(k).append(' ')
                .append(String.format(Locale.ROOT, "%,d", n)));
        return b.toString();
    }

    private void promptBody(final List<String> body) {
        final String what = (decision == Decision.APPROVED ? "Approve" : "Reject") + " the " + gate.id()
                + " gate of run " + runId;
        body.add(what + ".");
        body.add(decision == Decision.REJECTED ? "A rejected run ends and cannot be resumed."
                : gate == Gate.SAMPLE ? "The workers start on the rest of the input."
                : "The run is released.");
        if (decision == Decision.APPROVED && gate == Gate.SAMPLE && status != null && status.inventory() != null) {
            final InventorySummary i = status.inventory();
            body.add(i.skippedFiles() == 0 ? "No file in the input was skipped."
                    : "Skipped, and neither redacted nor copied to the output: " + StatusText.skipped(i.skippedFiles(),
                    i.skippedByReason(), StatusText.unhandledExtensions(i)) + ".");
        }
        body.add("");
        switch (step) {
            case NAME -> body.add("Your name, recorded with the decision: " + input + "_");
            case NOTE -> body.add("A note, recorded with it (optional): " + input + "_");
            case ACCEPT_QUARANTINE -> {
                final RunStatus.Quarantine q = status.quarantine();
                body.add(String.format(Locale.ROOT, "The run quarantined %,d of %,d entries (%.2f%%), above the "
                        + "limit of %s%%.", q.quarantined(), q.entries(), q.percent(), q.maxPercent()));
                body.add("Type yes to approve the release anyway: " + input + "_");
            }
            default -> {
                body.add(what + " as " + by + (note == null ? "" : ", noting: " + note)
                        + (acceptQuarantine ? ", accepting the quarantine" : "") + "?");
                body.add("y records it; n cancels.");
            }
        }
    }

    private static String bar(final int done, final int total) {
        final int width = 30;
        final int filled = total == 0 ? 0 : (int) ((long) width * done / total);
        return "[" + "#".repeat(filled) + "-".repeat(width - filled) + "]";
    }

    /** The line cut to the width, with tabs as spaces and other control characters, such as a log's colors, removed. */
    private static String fit(final String s, final int width) {
        final String clean = s.replace("\t", "    ").replaceAll("\u001b\\[[0-9;?]*[ -/]*[@-~]|\\p{Cntrl}", "");
        return clean.length() <= width ? clean : clean.substring(0, Math.max(0, width));
    }

    /** For tests: the message line. */
    Optional<String> message() {
        return Optional.ofNullable(message);
    }

}
