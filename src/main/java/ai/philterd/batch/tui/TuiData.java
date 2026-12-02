/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

import ai.philterd.batch.console.RunStatus;
import ai.philterd.batch.console.Workflows.PodLog;
import ai.philterd.batch.gate.Gates.Decision;
import ai.philterd.batch.gate.Gates.Gate;
import ai.philterd.batch.run.Formats.SampleReport;

import java.util.List;
import java.util.Optional;

/** What the terminal UI reads and does, through the same code as the console's commands. */
public interface TuiData {

    /** Where the runs are, for the header, such as {@code s3://bucket/out/runs/}. */
    String where();

    /** The deployment's run IDs. */
    List<String> runIds();

    /** A run's status, as {@code status} reads it. */
    RunStatus status(String runId);

    /** Why the workflows could not be read, or null. */
    String workflowsError();

    /** A run's sample report, if written. */
    Optional<SampleReport> sampleReport(String runId);

    /** Records a gate decision, as {@code approve} and {@code reject} do; false if it was already recorded. */
    boolean decide(String runId, Gate gate, Decision decision, String by, String note, boolean acceptQuarantine);

    /** The logs of a workflow's pods, newest pod first. */
    List<PodLog> logs(String workflow);

}
