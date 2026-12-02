/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.ConfigLoader;
import ai.philterd.batch.config.Deployment;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.gate.Gates;
import ai.philterd.batch.gate.Gates.Decision;
import ai.philterd.batch.gate.Gates.Gate;
import ai.philterd.batch.run.FormatException;
import ai.philterd.batch.run.Formats;
import ai.philterd.batch.run.Formats.DocumentResult;
import ai.philterd.batch.run.Formats.DoneMarker;
import ai.philterd.batch.run.Formats.GateDecision;
import ai.philterd.batch.run.Formats.InventorySummary;
import ai.philterd.batch.run.Formats.Report;
import ai.philterd.batch.run.Formats.SampleReport;
import ai.philterd.batch.run.Formats.ShardCounts;
import ai.philterd.batch.run.Hashes;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.ObjectInfo;
import ai.philterd.batch.store.ObjectStore;
import ai.philterd.batch.store.StoredObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Where a run is, read from its objects in the bucket and from its Argo workflows, and whether it waits on a person.
 * @param stage Where the run is; see {@link Stage}.
 * @param waitingOnPerson Whether nothing moves until a person acts.
 * @param next What to do next, as a command where there is one.
 */
public record RunStatus(String runId, Stage stage, boolean waitingOnPerson, String next, String configError,
                        String policySha256, Workflows.Info workflow, InventorySummary inventory, int shards,
                        int shardsDone, int sampleShardsDone, boolean sampleReport, Gate gateWaiting,
                        GateDecision sampleDecision, String sampleGate, boolean finalized, String releaseGate,
                        GateDecision releaseDecision, Quarantine quarantine) {

    /**
     * Quarantined entries so far: from {@code report.json} once the run is finalized, and before that from the
     * completed shards.
     * @param entries Entries in the counted shards (all of the run's entries once finalized).
     * @param quarantined Of those, the quarantined ones.
     * @param byReason Quarantined entries by reason code.
     * @param percent {@code quarantined} as a percentage of {@code entries}.
     * @param maxPercent The run's {@code quarantine.max_percent}.
     * @param exceeded Whether {@code percent} is above {@code maxPercent}: so far, before the run is finalized.
     * @param complete Whether the counts are the finalized run's, rather than its completed shards' so far.
     */
    public record Quarantine(long entries, long quarantined, Map<String, Long> byReason, double percent,
                             double maxPercent, boolean exceeded, boolean complete) {
    }

    /** Where a run is. */
    public enum Stage {
        NOT_CONFIGURED("not configured"),
        CONFIGURATION_INVALID("configuration not valid"),
        NO_POLICY("configured, without a policy"),
        READY("configured, not started"),
        INVENTORY("taking the inventory"),
        SAMPLE("redacting the sample"),
        SAMPLE_WAITING("waiting for a decision on the sample"),
        SAMPLE_REJECTED("ended: the sample was rejected"),
        WORKING("redacting"),
        FINALIZING("finalizing"),
        RELEASE_WAITING("waiting for a decision on the release"),
        RELEASE_REJECTED("ended: the release was rejected"),
        FINISHED("finished");

        private final String text;

        Stage(final String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }

        /** Whether the run has ended, so there is nothing to submit. */
        public boolean ended() {
            return this == SAMPLE_REJECTED || this == RELEASE_REJECTED || this == FINISHED;
        }
    }

    /** Reads a run's status. {@code workflows} may be null outside a cluster. */
    public static RunStatus read(final ObjectStore store, final Deployment deployment, final String runId,
                                 final Workflows workflows) {
        if (!ConfigLoader.RUN_ID.matcher(runId).matches()) {
            throw new ConfigException("A run ID is letters, digits, '.', '_', and '-', up to 64 characters.");
        }
        final RunLayout layout = new RunLayout(deployment.output().bucket(), deployment.output().prefix(), runId);
        final List<Workflows.Info> runs = workflows == null ? List.of() : workflows.list(runId);
        final Workflows.Info workflow = runs.isEmpty() ? null : runs.getFirst();
        final boolean running = workflow != null && workflow.active();

        final Optional<StoredObject> yaml = store.get(layout.bucket(), layout.storedConfig());
        if (yaml.isEmpty()) {
            return simple(runId, Stage.NOT_CONFIGURED, true, "philter-batch configure --stdin < run.yaml", null,
                    workflow);
        }
        final RunConfig config;
        try {
            config = ConfigLoader.parseStored(new String(yaml.get().data(), StandardCharsets.UTF_8), deployment);
        } catch (final ConfigException e) {
            return simple(runId, Stage.CONFIGURATION_INVALID, true, "philter-batch configure --stdin < run.yaml",
                    e.getMessage(), workflow);
        }
        final Optional<StoredObject> policy = store.get(layout.bucket(), layout.storedPolicy());
        final String policySha = policy.map(p -> Hashes.sha256(p.data())).orElse(null);
        if (policy.isEmpty()) {
            return simple(runId, Stage.NO_POLICY, true, "philter-batch set-policy " + runId + " --stdin < policy.json",
                    null, workflow);
        }

        final Gates gates = new Gates(store, config);
        final Optional<InventorySummary> inventory = gates.inventory();
        final Set<String> shardIds = ids(store, layout.bucket(), layout.shardsPrefix());
        final Set<String> done = ids(store, layout.bucket(), layout.donePrefix());
        done.retainAll(shardIds);
        final int sampleShards = inventory.map(InventorySummary::sampleShards).orElse(0);
        int sampleDone = 0;
        for (int i = 0; i < sampleShards; i++) {
            if (done.contains(RunLayout.shardId(i))) {
                sampleDone++;
            }
        }
        final boolean report = store.get(layout.bucket(), layout.sampleReport()).isPresent();
        final boolean finalized = store.get(layout.bucket(), layout.success()).isPresent();
        final boolean sampleActive = gates.active(Gate.SAMPLE);
        final Optional<Decision> sample = sampleActive ? gates.decision(Gate.SAMPLE) : Optional.empty();
        final boolean releaseActive = gates.active(Gate.RELEASE);
        final Optional<Decision> release = releaseActive ? gates.decision(Gate.RELEASE) : Optional.empty();

        final Stage stage;
        final String next;
        if (inventory.isEmpty()) {
            stage = running || store.get(layout.bucket(), layout.settings()).isPresent() ? Stage.INVENTORY : Stage.READY;
            next = stage == Stage.READY ? "philter-batch submit " + runId : null;
        } else if (sample.orElse(null) == Decision.REJECTED) {
            stage = Stage.SAMPLE_REJECTED;
            next = null;
        } else if (sampleActive && !report) {
            stage = Stage.SAMPLE;
            next = null;
        } else if (sampleActive && sample.isEmpty()) {
            stage = Stage.SAMPLE_WAITING;
            next = "philter-batch sample-report " + runId + " > sample-report.html; then philter-batch approve "
                    + runId + " sample --by \"<name>\", or reject";
        } else if (!done.containsAll(shardIds)) {
            stage = Stage.WORKING;
            next = null;
        } else if (!finalized) {
            stage = Stage.FINALIZING;
            next = null;
        } else if (release.orElse(null) == Decision.REJECTED) {
            stage = Stage.RELEASE_REJECTED;
            next = null;
        } else if (releaseActive && release.isEmpty()) {
            stage = Stage.RELEASE_WAITING;
            next = "review report.json and the output; then philter-batch approve " + runId
                    + " release --by \"<name>\"" + (gates.quarantineLimitExceeded() ? " --accept-quarantine" : "")
                    + ", or reject";
        } else {
            stage = Stage.FINISHED;
            next = null;
        }
        final boolean person = stage == Stage.SAMPLE_WAITING || stage == Stage.RELEASE_WAITING;
        final String resume = !person && !stage.ended() && stage != Stage.READY && !running
                ? "no workflow is running this run: philter-batch submit " + runId + " to resume it" : next;
        return new RunStatus(runId, stage, person, resume, null, policySha, workflow, inventory.orElse(null),
                shardIds.size(), done.size(), sampleDone, report,
                stage == Stage.SAMPLE_WAITING ? Gate.SAMPLE : stage == Stage.RELEASE_WAITING ? Gate.RELEASE : null,
                sampleActive ? gates.record(Gate.SAMPLE).orElse(null) : null,
                !sampleActive ? "none" : sample.map(Decision::id).orElse(report ? "waiting" : "not reached"), finalized,
                !releaseActive ? "none" : release.map(Decision::id).orElse(finalized ? "waiting" : "not reached"),
                releaseActive ? gates.record(Gate.RELEASE).orElse(null) : null,
                quarantine(store, layout, config, gates, finalized, done));
    }

    /** Counts quarantines: from the report once finalized, otherwise from the completed shards. */
    private static Quarantine quarantine(final ObjectStore store, final RunLayout layout, final RunConfig config,
                                         final Gates gates, final boolean finalized, final Set<String> done) {
        final RunConfig.Quarantine limit = config.quarantine();
        final Optional<Report> report = finalized ? gates.report() : Optional.empty();
        if (report.isPresent()) {
            final Report r = report.get();
            final long quarantined = r.entriesByStatus().getOrDefault(DocumentResult.QUARANTINED, 0L);
            return new Quarantine(r.entries(), quarantined, r.quarantinedByReason(),
                    RunConfig.Quarantine.percent(quarantined, r.entries()), limit.maxPercent(),
                    limit.exceeded(quarantined, r.entries()), true);
        }
        final Set<String> counted = ids(store, layout.bucket(), layout.countsPrefix());
        final List<String> shards = new ArrayList<>(done);
        final List<ShardCounts> counts = new ArrayList<>();
        // One small object per completed shard, read in parallel; a shard without one is counted from its done marker.
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(16, shards.size())))) {
            final List<Future<ShardCounts>> reads = new ArrayList<>();
            for (final String id : shards) {
                reads.add(pool.submit(() -> counted.contains(id)
                        ? store.get(layout.bucket(), layout.counts(id)).map(o -> readCounts(o.data(), id))
                                .orElseGet(() -> fromDone(store, layout, config, id))
                        : fromDone(store, layout, config, id)));
            }
            for (final Future<ShardCounts> f : reads) {
                counts.add(f.get());
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while counting quarantines.", e);
        } catch (final ExecutionException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        }
        long entries = 0;
        long quarantined = 0;
        final Map<String, Long> byReason = new TreeMap<>();
        for (final ShardCounts c : counts) {
            entries += c.entries();
            quarantined += c.entriesByStatus().getOrDefault(DocumentResult.QUARANTINED, 0L);
            c.quarantinedByReason().forEach((reason, n) -> byReason.merge(reason, n, Long::sum));
        }
        return new Quarantine(entries, quarantined, byReason, RunConfig.Quarantine.percent(quarantined, entries),
                limit.maxPercent(), limit.exceeded(quarantined, entries), false);
    }

    private static ShardCounts readCounts(final byte[] data, final String id) {
        final ShardCounts counts = Json.read(data, ShardCounts.class);
        FormatException.check("The counts of shard " + id, counts.format(), Formats.FORMAT);
        return counts;
    }

    private static ShardCounts fromDone(final ObjectStore store, final RunLayout layout, final RunConfig config,
                                        final String id) {
        final DoneMarker marker = Json.read(store.get(layout.bucket(), layout.done(id)).orElseThrow().data(),
                DoneMarker.class);
        return ShardCounts.of(config.runId(), id, marker.results());
    }

    private static RunStatus simple(final String runId, final Stage stage, final boolean person, final String next,
                                    final String error, final Workflows.Info workflow) {
        return new RunStatus(runId, stage, person, next, error, null, workflow, null, 0, 0, 0, false, null, null,
                null, false, null, null, null);
    }

    private static Set<String> ids(final ObjectStore store, final String bucket, final String prefix) {
        final Set<String> ids = new HashSet<>();
        for (final ObjectInfo o : store.list(bucket, prefix)) {
            ids.add(RunLayout.shardOf(o.key()));
        }
        return ids;
    }

    /** The deployment's runs: every run ID with objects under the output prefix, in order. */
    public static List<String> runIds(final ObjectStore store, final Deployment deployment) {
        final String runs = RunLayout.runsPrefix(deployment.output().prefix());
        final List<String> ids = new ArrayList<>();
        for (final String p : store.listPrefixes(deployment.output().bucket(), runs)) {
            final String id = p.substring(runs.length(), p.length() - 1);
            if (ConfigLoader.RUN_ID.matcher(id).matches()) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** The sample report, if written. */
    public static Optional<SampleReport> sampleReport(final ObjectStore store, final RunLayout layout) {
        return store.get(layout.bucket(), layout.sampleReport()).map(o -> Json.read(o.data(), SampleReport.class));
    }

}
