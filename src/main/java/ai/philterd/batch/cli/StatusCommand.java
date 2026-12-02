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
import ai.philterd.batch.console.StatusText;
import ai.philterd.batch.console.Workflows;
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
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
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
                    StatusText.lines(s, workflowsError, Progress.single(s), Console.clock.instant()).forEach(Console.out::println);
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
                    StatusText.lines(s, workflowsError, estimate, now).forEach(Console.out::println);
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
                        StatusText.when(now, e.finish())));
            }
        }
        if (s.quarantine() != null && s.quarantine().quarantined() > 0) {
            b.append(String.format(Locale.ROOT, "; %,d quarantined", s.quarantine().quarantined()));
        }
        if (s.workflow() != null && s.workflow().interrupted() != null && !s.workflow().interrupted().isEmpty()) {
            b.append("; interrupted ").append(StatusText.interrupted(s.workflow().interrupted()));
        }
        return b.toString();
    }

}
