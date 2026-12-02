/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.config.ConfigException;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The Argo workflows of the deployment's WorkflowTemplate: submitting a run and reading where runs are. */
public interface Workflows {

    /**
     * A worker pod stopped: deleted, evicted, or its node replaced (as Spot capacity is), or it exited 3 (SIGTERM, or
     * too many redactions stuck past the file timeout), 137, or 143 without running out of memory.
     */
    String STOPPED = "stopped";
    /** Killed for using more memory than its limit (OOMKilled). */
    String OUT_OF_MEMORY = "out_of_memory";
    /** Exit 4: the remaining shards were claimed by other workers. */
    String NO_SHARD_LEFT = "no_shard_left";
    /** Exit 7: the store kept failing. */
    String STORE_UNAVAILABLE = "store_unavailable";
    /** Any other failure, including exit 1. */
    String OTHER = "other";

    /**
     * One workflow.
     * @param phase Argo's phase: Pending, Running, Succeeded, Failed, or Error; null just after submission.
     * @param interrupted The worker attempts (the sample and work steps) that failed, which Argo retries, by
     *                    reason: {@link #STOPPED}, {@link #OUT_OF_MEMORY}, {@link #NO_SHARD_LEFT},
     *                    {@link #STORE_UNAVAILABLE}, or {@link #OTHER}. Empty when none did; null when the workflow's steps are not known.
     */
    record Info(String name, String runId, String phase, Instant started, Instant finished, String message,
                Map<String, Integer> interrupted) {

        public Info(final String name, final String runId, final String phase, final Instant started,
                    final Instant finished, final String message) {
            this(name, runId, phase, started, finished, message, Map.of());
        }

        public boolean active() {
            return phase == null || phase.isEmpty() || "Pending".equals(phase) || "Running".equals(phase);
        }

        /** Whether the workflow ended without succeeding. */
        public boolean failed() {
            return "Failed".equals(phase) || "Error".equals(phase);
        }
    }

    /** Submits a workflow for the run from the WorkflowTemplate, and returns its name. */
    String submit(String runId);

    /** The namespace's workflows, newest first. */
    List<Info> list();

    /**
     * A pod's log: its last lines.
     * @param pod The pod's name.
     * @param phase The pod's phase: Pending, Running, Succeeded, Failed, or Unknown.
     * @param lines Its main container's last lines, oldest first.
     */
    record PodLog(String pod, String phase, List<String> lines) {
    }

    /**
     * The logs of a workflow's pods, newest pod first: what the run's steps log, which holds no document text and no
     * input key.
     */
    default List<PodLog> logs(final String workflow, final int tailLines) {
        throw new ConfigException("Pod logs are read from the console pod.");
    }

    /** The workflows of one run, newest first. */
    default List<Info> list(final String runId) {
        return list().stream().filter(w -> runId.equals(w.runId())).toList();
    }

}
