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
 * the claiming instance that is not {@link #paused}; a job whose stage no bean
 * implements stays queued.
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
     * Whether this node cannot run the stage for now. A job that has the stage is
     * then not claimed here, and waits for another node or for the pause to end.
     */
    default boolean paused() {
        return false;
    }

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

        /**
         * Whether the run was told to stop only because a check could not be made, and
         * still holds its claim. The claim is read once more to answer: false when the
         * job is gone, as after an erasure of its user, or no longer this run's, or
         * cannot be read either.
         */
        default boolean unchecked() {
            return false;
        }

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
         * {@link DocumentJobRunLimits#maxJobDuration()}. Called before each window. The
         * reason says whether a later request continues ({@link #windowStored}).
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
         * Gives back what the last {@link #chargePages} counted, for pages that were
         * not read after all and will be charged again.
         */
        default void refundPages(int pages) {
        }

        /**
         * Told once this run has stored something a later run of the job continues
         * after: only then may a job that ran out of time be continued by a new request
         * ({@link DocumentJob#endedByTime()}).
         */
        default void windowStored() {
        }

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

        /** What could not be reached, and so which other jobs would meet it too. */
        public enum Outage {
            /** Nothing: a limit of the job's own. */
            NONE,
            /** The document index the job names, its vector store or its provider. */
            DOCUMENT_INDEX,
            /** The attachment store, which every job needs. */
            ATTACHMENT_STORE
        }

        private final boolean countsAsAttempt;
        private final String lastReason;
        private final Outage outage;

        /**
         * A postponement that does not use up one of the job's attempts.
         *
         * @param message
         *            what the job waits for, shown to users and models
         */
        public Postponed(String message) {
            this(message, false, message, Outage.NONE);
        }

        /**
         * @param countsAsAttempt
         *            whether the claim counts toward
         *            {@code eddi.documents.processing.max-attempts} (a store that could
         *            not be reached), so that a cause that never goes away does not
         *            postpone forever
         * @param lastReason
         *            what the job's reason names when no attempt is left: a clause
         *            without the final full stop, shown to users and models, so never
         *            text of a store or provider
         * @param outage
         *            what could not be reached
         */
        public Postponed(String message, boolean countsAsAttempt, String lastReason, Outage outage) {
            super(message, null, false, false);
            this.countsAsAttempt = countsAsAttempt;
            this.lastReason = lastReason;
            this.outage = outage;
        }

        public Outage outage() {
            return outage;
        }

        /** What stopped every attempt, for the reason of a job that has none left. */
        public String lastReason() {
            return lastReason;
        }

        /**
         * What the job waits for now, for those who ask while it does: the limit a
         * postponement without an outage names in its message.
         */
        public String waitsFor() {
            return outage == Outage.NONE ? getMessage() : lastReason;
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
