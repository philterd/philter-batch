/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.Deployment;
import ai.philterd.batch.console.Progress;
import ai.philterd.batch.console.RunStatus;
import ai.philterd.batch.console.RunStatus.Stage;
import ai.philterd.batch.console.Workflows;
import ai.philterd.batch.run.Formats.GateDecision;
import ai.philterd.batch.run.Formats.InventorySummary;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.store.ObjectStore;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;

@Command(name = "status", mixinStandardHelpOptions = true,
        description = {"Show where a run is and whether it waits on a person.",
                "Reads the run's objects in the bucket and its Argo workflows. Exit code 0 in every stage.",
                "With --watch, refreshes until the run waits on a person (exit 8), its workflow fails (9), it is "
                        + "rejected (10), or it finishes (0)."})
public class StatusCommand implements Callable<Integer> {

    private static final Logger LOGGER = LogManager.getLogger(StatusCommand.class);

    /** Consecutive failed refreshes after which --watch gives up. */
    static final int MAX_FAILED_REFRESHES = 5;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'",
            Locale.ROOT).withZone(ZoneOffset.UTC);

    @Mixin
    Console console;

    @Parameters(index = "0", paramLabel = "RUN_ID", description = "The run.")
    String runId;

    @Option(names = "--json", description = "Print the status as JSON; with --watch, one line a refresh.")
    boolean json;

    @Option(names = "--watch", description = "Refresh until the run waits on a person, ends, or its workflow fails.")
    boolean watch;

    @Option(names = "--interval", paramLabel = "SECONDS", defaultValue = "10",
            description = "Seconds between refreshes with --watch (default: ${DEFAULT-VALUE}).")
    int interval;

    @Override
    public Integer call() {
        if (interval < 2) {
            throw new ConfigException("--interval is at least 2 seconds.");
        }
        final Deployment d = console.deployment();
        Workflows workflows;
        String workflowsError = null;
        try {
            workflows = Console.workflows.get();
            workflows.list();
        } catch (final ConfigException e) {
            workflows = null;
            workflowsError = e.getMessage();
        }
        try (ObjectStore store = console.store(d)) {
            if (!watch) {
                final RunStatus s = RunStatus.read(store, d, runId, workflows);
                if (json) {
                    json(s, Progress.single(s));
                } else {
                    text(s, workflowsError, Progress.single(s));
                }
                return ExitCodes.OK;
            }
            return watch(store, d, workflows, workflowsError);
        }
    }

    private int watch(final ObjectStore store, final Deployment d, final Workflows workflows,
                      final String workflowsError) {
        final boolean terminal = !json && Console.terminal.getAsBoolean();
        final Progress progress = new Progress();
        int failures = 0;
        boolean first = true;
        while (true) {
            final Instant now = Console.clock.instant();
            RunStatus s = null;
            try {
                s = RunStatus.read(store, d, runId, workflows);
                failures = 0;
            } catch (final RuntimeException e) {
                // The first read reports a bad run ID or deployment at once; later ones ride out a passing failure.
                if (first || ++failures >= MAX_FAILED_REFRESHES) {
                    throw e;
                }
                final String failed = "Refresh failed (" + failures + " in a row): " + e.getMessage();
                if (json) {
                    // Standard output stays one JSON object a refresh.
                    LOGGER.warn(failed);
                } else {
                    Console.out.println(DateTimeFormatter.ISO_INSTANT.format(now.truncatedTo(ChronoUnit.SECONDS)) + " "
                            + failed);
                }
            }
            first = false;
            if (s != null) {
                final Progress.Estimate estimate = progress.add(now, s);
                if (json) {
                    json(s, estimate);
                } else if (terminal) {
                    // Clear the screen and redraw from the top.
                    Console.out.print("\033[H\033[2J");
                    Console.out.println("Refreshed " + DateTimeFormatter.ISO_INSTANT.format(now.truncatedTo(ChronoUnit.SECONDS)) + ", every "
                            + interval + " seconds. Ctrl-C stops watching; the run carries on.");
                    Console.out.println();
                    text(s, workflowsError, estimate);
                } else {
                    Console.out.println(summary(now, s, estimate));
                }
                final int exit = exitCode(s, workflowsError == null);
                if (exit >= 0) {
                    if (!json) {
                        Console.out.println("Stopped watching: " + reason(s, exit)
                                + (terminal || s.next() == null ? "" : " Next: " + s.next()));
                    }
                    return exit;
                }
            }
            try {
                Console.sleeper.sleep(Duration.ofSeconds(interval));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return ExitCodes.STOPPED;
            }
        }
    }

    /** The exit code --watch stops with, or -1 to keep watching. */
    static int exitCode(final RunStatus s, final boolean workflowsKnown) {
        if (s.stage() == Stage.FINISHED) {
            return ExitCodes.OK;
        }
        if (s.stage().ended()) {
            return ExitCodes.REJECTED;
        }
        if (s.waitingOnPerson()) {
            return ExitCodes.WAITING_ON_PERSON;
        }
        if (workflowsKnown && s.workflow() != null && !s.workflow().active() && s.workflow().failed()) {
            return ExitCodes.WORKFLOW_FAILED;
        }
        // Nothing is running the run: not submitted, or its workflow was deleted or stopped and needs submitting again.
        if (s.stage() == Stage.READY || workflowsKnown && (s.workflow() == null || !s.workflow().active())) {
            return ExitCodes.WAITING_ON_PERSON;
        }
        return -1;
    }

    private static String reason(final RunStatus s, final int exit) {
        return switch (exit) {
            case ExitCodes.OK -> "the run finished.";
            case ExitCodes.REJECTED -> "the run " + s.stage().text() + ".";
            case ExitCodes.WORKFLOW_FAILED -> "workflow " + s.workflow().name() + " " + s.workflow().phase()
                    + (s.workflow().message() == null || s.workflow().message().isEmpty() ? "" : ": "
                    + s.workflow().message()) + ".";
            default -> s.waitingOnPerson() ? "the run is " + s.stage().text() + ", waiting on a person."
                    : "no workflow is running the run.";
        };
    }

    private static void json(final RunStatus s, final Progress.Estimate estimate) {
        final ObjectNode node = Json.MAPPER.valueToTree(s);
        if (estimate != null) {
            node.set("progress", Json.MAPPER.valueToTree(estimate));
        }
        Console.out.println(new String(Json.write(node), StandardCharsets.UTF_8));
    }

    /** One line a refresh, for --watch without a terminal. */
    static String summary(final Instant now, final RunStatus s, final Progress.Estimate e) {
        final StringBuilder b = new StringBuilder(DateTimeFormatter.ISO_INSTANT.format(now.truncatedTo(ChronoUnit.SECONDS)))
                .append(' ').append(s.stage().text());
        if (s.inventory() != null) {
            b.append(String.format(Locale.ROOT, "; shards %,d of %,d", s.shardsDone(), s.shards()));
        }
        if (e != null) {
            b.append(String.format(Locale.ROOT, "; entries %,d of %,d", e.entriesDone(), e.entriesTotal()));
            if (e.entriesPerMinute() != null) {
                b.append(String.format(Locale.ROOT, "; %,.0f a minute; finish about %s", e.entriesPerMinute(),
                        when(now, e.finish())));
            }
        }
        if (s.quarantine() != null && s.quarantine().quarantined() > 0) {
            b.append(String.format(Locale.ROOT, "; %,d quarantined", s.quarantine().quarantined()));
        }
        if (s.workflow() != null && s.workflow().interrupted() != null && !s.workflow().interrupted().isEmpty()) {
            b.append("; interrupted ").append(interrupted(s.workflow().interrupted()));
        }
        return b.toString();
    }

    private static void text(final RunStatus s, final String workflowsError, final Progress.Estimate estimate) {
        line("Run", s.runId());
        line("Stage", s.stage().text() + (s.waitingOnPerson() ? " (waiting on a person)" : ""));
        if (s.configError() != null) {
            line("Problem", s.configError());
        }
        if (s.next() != null) {
            line("Next", s.next());
        }
        if (s.workflow() != null) {
            final Workflows.Info w = s.workflow();
            line("Workflow", w.name() + ", " + (w.phase() == null ? "Pending" : w.phase())
                    + (w.started() == null ? "" : ", started " + w.started())
                    + (w.finished() == null ? "" : ", ended " + w.finished())
                    + (w.message() == null || w.message().isEmpty() ? "" : ": " + w.message()));
            line("Interrupted", w.interrupted() == null ? "unknown (the workflow's steps are not readable)"
                    : w.interrupted().isEmpty() ? "none" : interrupted(w.interrupted()));
        } else {
            line("Workflow", workflowsError == null ? "none" : "unknown (" + workflowsError + ")");
        }
        if (s.policySha256() != null) {
            line("Policy", "sha256:" + s.policySha256());
        }
        final InventorySummary i = s.inventory();
        if (i != null) {
            line("Inventory", String.format(Locale.ROOT, "%,d documents, %,d bytes, %,d shards (%d in the sample); "
                    + "%,d objects skipped", i.documents(), i.bytes(), i.shards(), i.sampleShards(), i.skippedFiles()));
            if (i.sampleShards() > 0) {
                line("Sample", i.sampleShards() + " shards, " + s.sampleShardsDone() + " done; report "
                        + (s.sampleReport() ? "written" : "not yet written"));
            }
            line("Shards done", String.format(Locale.ROOT, "%,d of %,d", s.shardsDone(), s.shards()));
        }
        if (estimate != null) {
            final Instant now = Console.clock.instant();
            line("Entries done", String.format(Locale.ROOT, "%,d of %,d%s", estimate.entriesDone(),
                    estimate.entriesTotal(), s.stage() == Stage.SAMPLE ? " in the sample" : ""));
            if (estimate.entriesPerMinute() == null) {
                line("Rate", estimate.note());
            } else {
                line("Rate", String.format(Locale.ROOT, "%,.0f entries a minute over the last %s",
                        estimate.entriesPerMinute(), Progress.minutes(Duration.ofSeconds(estimate.measuredOverSeconds()))));
                line("Finish", "about " + when(now, estimate.finish()) + ", "
                        + String.format(Locale.ROOT, "%,d entries left",
                        Math.max(0, estimate.entriesTotal() - estimate.entriesDone())));
            }
        }
        final RunStatus.Quarantine q = s.quarantine();
        if (q != null && q.entries() > 0) {
            line("Quarantined", String.format(Locale.ROOT, "%,d of %,d entries%s (%.2f%%; limit %s%%)%s",
                    q.quarantined(), q.entries(), q.complete() ? "" : " in completed shards", q.percent(),
                    trim(q.maxPercent()), q.exceeded() ? (q.complete() ? ", ABOVE THE LIMIT" : ", above the limit so far")
                            : ""));
            if (!q.byReason().isEmpty()) {
                final StringBuilder reasons = new StringBuilder();
                q.byReason().forEach((reason, n) -> reasons.append(reasons.isEmpty() ? "" : ", ")
                        .append(reason).append(' ').append(String.format(Locale.ROOT, "%,d", n)));
                line("  by reason", reasons.toString());
            }
        }
        line("Sample gate", gate(s.sampleGate(), s.sampleDecision()));
        line("Finalized", s.finalized() ? "yes" : "no");
        line("Release gate", gate(s.releaseGate(), s.releaseDecision()));
    }

    /** "5 worker attempts (stopped 3, no shard left 2)". */
    static String interrupted(final Map<String, Integer> byReason) {
        final int total = byReason.values().stream().mapToInt(Integer::intValue).sum();
        final StringBuilder b = new StringBuilder();
        new TreeMap<>(byReason).forEach((reason, n) -> b.append(b.isEmpty() ? "" : ", ")
                .append(reason.replace('_', ' '))
                .append(' ').append(n));
        return total + (total == 1 ? " worker attempt (" : " worker attempts (") + b + ")";
    }

    /** A time, with its date when it is not today, and how far off it is. */
    static String when(final Instant now, final Instant at) {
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

    private static void line(final String name, final String value) {
        Console.out.printf(Locale.ROOT, "%-14s%s%n", name + ":", value);
    }

}
