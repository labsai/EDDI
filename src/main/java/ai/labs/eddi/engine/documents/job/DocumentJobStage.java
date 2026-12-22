/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;

import java.nio.file.Path;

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
 * <p>
 * Besides returning or throwing, a stage ends its job in two named ways:
 * {@link Postponed} puts it back in the queue (a limit that frees up by itself,
 * such as the user's pages for the day), and {@link Refused} ends it FAILED
 * with a reason that names what refused it.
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

        /** The limits this run is held to. */
        DocumentJobRunLimits runLimits();

        /** The attachment store the stage reads and writes the root's views through. */
        IAttachmentStore attachments();

        /**
         * The conversation the stage reads the root and writes its views as: the owning
         * conversation of a conversation-owned root.
         *
         * @throws Refused
         *             for a root owned by a library, which a job cannot read in this
         *             version
         */
        String readingConversation();

        /**
         * The root as a file in this instance's work directory, copied once per run on
         * first use and deleted when the run ends. Never the root's bytes on the heap.
         *
         * @throws Postponed
         *             when the work directory has no room now
         * @throws Refused
         *             when the file could never fit in it
         */
        Path pdf() throws Exception;

        /**
         * The window reader's bounds: scratch space in the work directory, a window's
         * decode budget and deadline.
         */
        PdfWindowReader.Options reading();

        /** Pages per window ({@code eddi.documents.structure.window-pages}). */
        int windowPages();

        /**
         * Throws {@link Refused} once this run has taken longer than
         * {@link DocumentJobRunLimits#maxJobDuration()}. Called before each window.
         */
        void checkTime();

        /**
         * Counts {@code pages} against the user's pages for today, unless the count has
         * reached {@link DocumentJobRunLimits#maxPagesPerUserPerDay()} already. A job
         * that acts for no user is not counted.
         *
         * @return false when the user has none left today (the stage throws
         *         {@link Postponed}), or when the run lost its claim while charging
         *         (the user was erased, the job cancelled; the charge is taken back and
         *         {@link #stopped()} is true: the stage returns and writes nothing)
         */
        boolean chargePages(int pages);

        /**
         * Whether the run may store a derived part of the root now: it still holds its
         * claim and the root and job still have the owner the run started under. False
         * also sets {@link #stopped()}: the stage returns and publishes nothing more.
         * Called before every write of a part.
         */
        boolean mayPublish();

        /**
         * The largest derived file the attachment store accepts
         * ({@code eddi.attachments.max-size-bytes}): a part larger than this cannot be
         * stored.
         */
        long maxPartBytes();
    }

    /**
     * Thrown by a stage to put its job back in the queue, to continue where it
     * stopped once the limit named in the message frees up. Its progress is kept.
     */
    final class Postponed extends RuntimeException {

        private final boolean countsAsAttempt;

        /** A postponement that does not use up one of the job's attempts. */
        public Postponed(String message) {
            this(message, false);
        }

        /**
         * @param countsAsAttempt
         *            whether the claim counts toward
         *            {@code eddi.documents.processing.max-attempts} (a store that could
         *            not be reached), so that a cause that never goes away does not
         *            postpone forever
         */
        public Postponed(String message, boolean countsAsAttempt) {
            super(message, null, false, false);
            this.countsAsAttempt = countsAsAttempt;
        }

        public boolean countsAsAttempt() {
            return countsAsAttempt;
        }
    }

    /**
     * Thrown by a stage to end its job FAILED, with the message — one sentence
     * without personal data or document content, naming the limit or the reason —
     * as the job's reason.
     */
    final class Refused extends RuntimeException {

        public Refused(String message) {
            super(message, null, false, false);
        }
    }
}
