/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.Deployment;
import ai.philterd.batch.console.RunStatus;
import ai.philterd.batch.console.Workflows;
import ai.philterd.batch.gate.Gates;
import ai.philterd.batch.gate.Gates.Decision;
import ai.philterd.batch.gate.Gates.Gate;
import ai.philterd.batch.run.Formats.SampleReport;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.ObjectStore;
import ai.philterd.batch.store.ObjectStores;
import ai.philterd.batch.tui.Key;
import ai.philterd.batch.tui.KeyReader;
import ai.philterd.batch.tui.Tui;
import ai.philterd.batch.tui.TuiData;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.jline.terminal.Attributes;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.jline.utils.ClosedException;
import org.jline.utils.Display;
import org.jline.utils.InfoCmp.Capability;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

@Command(name = "tui", mixinStandardHelpOptions = true,
        description = {"A terminal UI for the console: the runs, a run's status and progress, its pods' logs, and its",
                "gate decisions. Needs a terminal: kubectl exec -it. The other commands stay the scriptable path."})
public class TuiCommand implements Callable<Integer> {

    /** Opens the terminal; replaced by tests. */
    interface Terminals {
        Terminal open() throws IOException;
    }

    static Terminals terminals = () -> TerminalBuilder.builder().system(true).build();

    @Mixin
    Console console;

    @Option(names = "--interval", paramLabel = "SECONDS", defaultValue = "5",
            description = "Seconds between refreshes (default: ${DEFAULT-VALUE}).")
    int interval;

    @Override
    public Integer call() throws IOException {
        if (interval < 2) {
            throw new ConfigException("--interval is at least 2 seconds.");
        }
        if (!Console.terminal.getAsBoolean()) {
            throw new ConfigException("philter-batch tui needs a terminal: run it with kubectl exec -it, such as "
                    + "kubectl exec -it -n philter-batch philter-batch-console-0 -- philter-batch tui");
        }
        final Deployment d = console.deployment();
        try (ObjectStore store = console.store(d); Terminal terminal = terminals.open()) {
            final Tui tui = new Tui(new StoreData(store, d), Console.clock, Duration.ofSeconds(interval));
            // Log lines would write over the screen: silence them while it is up.
            final Level level = LogManager.getRootLogger().getLevel();
            Configurator.setRootLevel(Level.OFF);
            try {
                run(terminal, tui);
            } finally {
                Configurator.setRootLevel(level);
            }
        }
        return ExitCodes.OK;
    }

    /** Draws the UI and acts on keys until it quits, then gives the terminal back as it was. */
    static void run(final Terminal t, final Tui tui) throws IOException {
        final Attributes saved = t.enterRawMode();
        final AtomicBoolean resized = new AtomicBoolean(true);
        final AtomicBoolean interrupted = new AtomicBoolean();
        final Terminal.SignalHandler winch = t.handle(Terminal.Signal.WINCH, s -> resized.set(true));
        final Terminal.SignalHandler intr = t.handle(Terminal.Signal.INT, s -> interrupted.set(true));
        t.puts(Capability.enter_ca_mode);
        t.puts(Capability.keypad_xmit);
        t.puts(Capability.cursor_invisible);
        t.flush();
        final Display display = new Display(t, true);
        final KeyReader keys = new KeyReader(timeout -> {
            try {
                return t.reader().read(timeout);
            } catch (final ClosedException e) {
                // The terminal went away, as when the kubectl session ends: quit.
                return -1;
            }
        });
        Size size = new Size(80, 24);
        try {
            tui.refresh();
            while (!tui.quit() && !interrupted.get()) {
                if (resized.getAndSet(false)) {
                    size = size(t);
                    display.clear();
                    display.resize(size.getRows(), size.getColumns());
                }
                draw(display, tui, size);
                // Short reads, so a resize or an interrupt is seen soon.
                final Key key = keys.next(Math.min(500, Math.max(1, tui.untilRefresh().toMillis())));
                tui.handle(key);
                tui.tick();
            }
        } catch (final UncheckedIOException e) {
            throw e.getCause();
        } finally {
            t.handle(Terminal.Signal.WINCH, winch);
            t.handle(Terminal.Signal.INT, intr);
            t.puts(Capability.cursor_normal);
            t.puts(Capability.keypad_local);
            t.puts(Capability.exit_ca_mode);
            t.setAttributes(saved);
            t.flush();
        }
    }

    /** The terminal's size, or 80 by 24 when it does not know it. */
    private static Size size(final Terminal t) {
        final Size s = t.getSize();
        return s == null || s.getRows() <= 0 || s.getColumns() <= 0 ? new Size(80, 24) : s;
    }

    private static void draw(final Display display, final Tui tui, final Size size) {
        // One column short of the width, so no line wraps at the edge.
        final Tui.Screen screen = tui.render(Math.max(20, size.getColumns() - 1), size.getRows());
        final List<AttributedString> lines = new ArrayList<>();
        for (int i = 0; i < screen.lines().size(); i++) {
            final String line = screen.lines().get(i);
            lines.add(i == screen.highlight() ? new AttributedString(line, AttributedStyle.INVERSE)
                    : i == 0 ? new AttributedString(line, AttributedStyle.BOLD) : new AttributedString(line));
        }
        display.update(lines, size.cursorPos(Math.max(0, lines.size() - 1), 0));
    }

    /** The TUI's reads and actions, through the code the console's commands use. */
    static final class StoreData implements TuiData {

        private final ObjectStore store;
        private final Deployment deployment;
        private final Workflows workflows;
        private final String workflowsError;

        StoreData(final ObjectStore store, final Deployment deployment) {
            this.store = store;
            this.deployment = deployment;
            Workflows w;
            String error = null;
            try {
                w = Console.workflows.get();
                w.list();
            } catch (final ConfigException e) {
                w = null;
                error = e.getMessage();
            }
            this.workflows = w;
            this.workflowsError = error;
        }

        @Override
        public String where() {
            return ObjectStores.uri(deployment.store(), deployment.output().bucket(),
                    RunLayout.runsPrefix(deployment.output().prefix()));
        }

        @Override
        public List<String> runIds() {
            return RunStatus.runIds(store, deployment);
        }

        @Override
        public RunStatus status(final String runId) {
            return RunStatus.read(store, deployment, runId, workflows);
        }

        @Override
        public String workflowsError() {
            return workflowsError;
        }

        @Override
        public Optional<SampleReport> sampleReport(final String runId) {
            return RunStatus.sampleReport(store, new RunLayout(deployment.output().bucket(),
                    deployment.output().prefix(), runId));
        }

        @Override
        public boolean decide(final String runId, final Gate gate, final Decision decision, final String by,
                              final String note, final boolean acceptQuarantine) {
            return new Gates(store, Common.stored(store, deployment, runId)).decide(gate, decision, by, note,
                    acceptQuarantine, Console.clock);
        }

        @Override
        public List<Workflows.PodLog> logs(final String workflow) {
            if (workflows == null) {
                throw new ConfigException(workflowsError);
            }
            return workflows.logs(workflow, Tui.LOG_LINES);
        }
    }

}
