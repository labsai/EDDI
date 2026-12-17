/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;

/**
 * One background stage of a {@link DocumentJob} (outline, structure, index,
 * summary), discovered as a CDI bean and called by the job runner for a job it
 * holds the claim on.
 * <p>
 * A stage is stateless, like a lifecycle task: everything about the job is in
 * the {@link Context}. It works in windows and calls {@link Context#heartbeat}
 * after each one; when that returns {@code false} the job was cancelled,
 * deleted, re-queued or its owner restricted, and the stage returns at once
 * without writing anything more. Its outputs must be immutable and keyed
 * (derived blobs with a unit id), so a re-run after a crash skips what exists.
 * <p>
 * A job is claimed only when every one of its stages has an implementation on
 * the claiming instance; a job whose stage no bean implements stays queued.
 *
 * @since 6.8.0
 */
public interface DocumentJobStage {

    /** The stage this bean runs. */
    Stage stage();

    /**
     * Runs the stage for a claimed job.
     *
     * @return the progress after the stage, which the next stage starts from
     * @throws Exception
     *             when the stage cannot complete; the job ends FAILED
     */
    Progress run(Context context) throws Exception;

    /** What a running stage sees of its job. */
    interface Context {

        /** The job as it was claimed. */
        DocumentJob job();

        /** The progress so far (from earlier stages and windows). */
        Progress progress();

        /**
         * Records progress and renews the claim; re-checks that the root still exists
         * and that the user's processing is not restricted.
         *
         * @return false when the stage must stop now and write nothing more
         */
        boolean heartbeat(Progress progress);

        /** Whether a heartbeat already said to stop. */
        boolean stopped();
    }
}
