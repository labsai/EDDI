/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * A background job over one uploaded document (a root): both the queue entry
 * and the authority for its state.
 * <p>
 * <b>The record is the queue.</b> A job is created {@link State#QUEUED}; the
 * document-job sweeper claims it by compare-and-set ({@code QUEUED → RUNNING},
 * {@link #attempts} and {@link #claims} + 1, {@link #claimedBy} = the claiming
 * instance) and hands it to the runner, which heartbeats after every window. A
 * job whose heartbeat goes stale is put back in the queue, at most
 * {@code eddi.documents.processing.max-attempts} times, then
 * {@link State#FAILED}. Every write by a runner is conditional on
 * {@code state = RUNNING}, {@code claimedBy} and {@code claims} — the claim's
 * fencing token, never reset — so a stalled runner whose job was re-queued (or
 * cancelled and re-opened) and claimed again cannot write over the new claim,
 * not even on the same instance.
 * <p>
 * <b>Idempotency key</b> {@code (ownerKey, rootRef, stages, configHash)},
 * unique in the store: requesting the same work twice returns the same job. The
 * owner is in the key, never the content hash alone, so two users with the same
 * bytes share nothing; when a root changes owner the key changes with it
 * ({@code IDocumentJobStore.rekeyOwner}).
 * <p>
 * <b>Identity.</b> A job acts as {@link #actingAs}, the owner snapshot taken at
 * request time — not as "the system" — so per-user limits and a processing
 * restriction apply to it. The snapshot and {@link #requestedBy} are personal
 * data: a GDPR erasure of either user cancels the job and deletes the row.
 * <p>
 * All instants are kept at millisecond precision, which both databases store
 * exactly.
 *
 * @param id
 *            the store's id
 * @param ownerScope
 *            the scope of the root's owner
 * @param ownerKey
 *            the root's owner key (a conversation id, or a library's space
 *            tenant)
 * @param rootRef
 *            the storage reference of the root the job works on
 * @param stages
 *            the stages to run, in order, without duplicates
 * @param configHash
 *            a hash of the configuration the outputs depend on, chosen by the
 *            requester
 * @param state
 *            where the job is
 * @param actingAs
 *            the owner snapshot the job acts as
 * @param requestedBy
 *            the user who asked for it (often {@code actingAs.userId()}); may
 *            be null
 * @param claimedBy
 *            the instance that holds or last held the claim; null before the
 *            first claim and after a re-queue
 * @param heartbeatAt
 *            the claim time or the last heartbeat; null when never claimed
 * @param attempts
 *            how many times it has been claimed since it was last requested;
 *            the retry budget, reset when a FAILED or CANCELLED job is
 *            re-opened
 * @param claims
 *            how many times it has ever been claimed; never reset, so it is the
 *            fencing token of a claim
 * @param reopens
 *            how many times it was put back in the queue by a request after it
 *            had ended; never reset, so that a job which keeps ending is asked
 *            for less and less often ({@code DocumentJobService.coolDown})
 * @param progress
 *            what the runner has reported
 * @param reason
 *            why it ended {@link State#FAILED} or {@link State#CANCELLED}, in a
 *            sentence without personal data; for a {@link State#QUEUED} job,
 *            the clause that says why its last claim put it back; null
 *            otherwise
 * @param createdAt
 *            when it was first requested
 * @param updatedAt
 *            the last write
 * @since 6.8.0
 */
public record DocumentJob(String id, OwnerScope ownerScope, String ownerKey, String rootRef, List<Stage> stages, String configHash,
        State state, ActingAs actingAs, String requestedBy, String claimedBy, Instant heartbeatAt, int attempts, int claims, int reopens,
        Progress progress, String reason, Instant createdAt, Instant updatedAt) {

    /** The longest {@link #configHash} a job accepts. */
    public static final int MAX_CONFIG_HASH_LENGTH = 128;

    /** {@link #reason} of a job cancelled because its root was deleted. */
    public static final String REASON_ROOT_DELETED = "Its document was deleted.";
    /** {@link #reason} of a job cancelled by a GDPR erasure. */
    public static final String REASON_USER_ERASED = "The data of the user it acts for was erased.";
    /** {@link #reason} of a job cancelled because processing is restricted. */
    public static final String REASON_PROCESSING_RESTRICTED = "Processing of the data of the user it acts for is restricted (GDPR Art. 18).";
    /** {@link #reason} of a job that went stale too often. */
    public static final String REASON_ATTEMPTS_EXHAUSTED = "It stopped reporting progress too many times (eddi.documents.processing.max-attempts).";
    /** {@link #reason} of a job cancelled on request. */
    public static final String REASON_CANCELLED = "It was cancelled.";

    /**
     * How the {@link #reason} of a job begins whose attempts all met an outage;
     * {@link #endedByOutage} reads it back.
     */
    private static final String REASON_OUTAGE = "It could not continue after ";

    /**
     * How the {@link #reason} of a job begins that ran out of time and stored
     * something first; {@link #endedByTime} reads it back.
     */
    private static final String REASON_TIME = "It read a part of the document before its time was up";

    /**
     * As {@link #REASON_TIME}, when the time was up only in a stage after the
     * reading.
     */
    private static final String REASON_TIME_LATER = "It read the document, but its time was up";

    /** {@link #reason} of a queued job whose last run stopped reporting. */
    public static final String REASON_INTERRUPTED = "the last attempt was interrupted";

    /** A job no request has put back in the queue. */
    public DocumentJob(String id, OwnerScope ownerScope, String ownerKey, String rootRef, List<Stage> stages, String configHash,
            State state, ActingAs actingAs, String requestedBy, String claimedBy, Instant heartbeatAt, int attempts, int claims, Progress progress,
            String reason, Instant createdAt, Instant updatedAt) {
        this(id, ownerScope, ownerKey, rootRef, stages, configHash, state, actingAs, requestedBy, claimedBy, heartbeatAt, attempts, claims, 0,
                progress, reason, createdAt, updatedAt);
    }

    public DocumentJob {
        stages = canonical(stages);
        ownerScope = ownerScope == null ? OwnerScope.CONVERSATION : ownerScope;
        progress = progress == null ? Progress.NONE : progress;
        heartbeatAt = millis(heartbeatAt);
        createdAt = millis(createdAt);
        updatedAt = millis(updatedAt);
    }

    /** The background stages a job can run, in their order of execution. */
    public enum Stage {
        /** Page count and outline: an outline manifest (seconds). */
        OUTLINE,
        /** Per window of pages: a manifest part and the window's text. */
        STRUCTURE,
        /** Vector chunks in the document index. */
        INDEX,
        /** A map-reduce summary. */
        SUMMARY
    }

    /** Where a job is. */
    public enum State {
        /** Waiting to be claimed. */
        QUEUED,
        /** Claimed by an instance, which heartbeats while it works. */
        RUNNING,
        /** Every stage finished without a failed window. */
        READY,
        /** Every stage finished, but some windows failed twice. */
        PARTIAL,
        /** A stage failed, or the job went stale too often. */
        FAILED,
        /**
         * Stopped: its root was deleted, its owner erased or restricted, or asked to.
         */
        CANCELLED;

        /** Whether the job will not run again unless it is requested afresh. */
        public boolean terminal() {
            return this != QUEUED && this != RUNNING;
        }
    }

    /**
     * The owner snapshot a job acts as, taken when it was requested.
     *
     * @param userId
     *            the user the job counts against — exactly the id the conversation
     *            carries, which is the id a GDPR erasure names; null when no user
     *            is accountable
     * @param teams
     *            the user's team subjects at request time
     * @param tenantId
     *            the tenant; null means the deployment's default tenant
     */
    public record ActingAs(String userId, List<String> teams, String tenantId) {

        public static final ActingAs NOBODY = new ActingAs(null, List.of(), null);

        public ActingAs {
            teams = teams == null ? List.of() : teams.stream().filter(Objects::nonNull).distinct().toList();
        }
    }

    /**
     * What a runner has reported.
     *
     * @param windowsDone
     *            windows finished
     * @param failedWindows
     *            the unit ids of windows that failed twice
     *            ({@code w<first>-<last>})
     * @param pagesDone
     *            pages finished
     * @param pagesTotal
     *            the document's pages; null while unknown
     * @param costUsd
     *            model spend so far
     */
    public record Progress(int windowsDone, List<String> failedWindows, int pagesDone, Integer pagesTotal, double costUsd) {

        public static final Progress NONE = new Progress(0, List.of(), 0, null, 0.0);

        public Progress {
            failedWindows = failedWindows == null ? List.of() : List.copyOf(failedWindows);
            costUsd = Double.isFinite(costUsd) && costUsd > 0.0 ? costUsd : 0.0;
        }
    }

    /**
     * A new job, {@link State#QUEUED}, with no id yet (the store assigns one).
     */
    public static DocumentJob queued(OwnerScope ownerScope, String ownerKey, String rootRef, Collection<Stage> stages, String configHash,
                                     ActingAs actingAs, String requestedBy, Instant now) {
        return new DocumentJob(null, ownerScope, ownerKey, rootRef, canonical(stages), configHash, State.QUEUED,
                actingAs == null ? ActingAs.NOBODY : actingAs, requestedBy, null, null, 0, 0, Progress.NONE, null, now, now);
    }

    /**
     * The {@link #reason} of a job that met an outage at every attempt.
     *
     * @param what
     *            what could not be reached: a clause without personal data
     */
    static String outageReason(int attempts, String what) {
        return REASON_OUTAGE + attempts + " attempts (" + DocumentJobLimits.MAX_ATTEMPTS + "): " + what + ".";
    }

    /** Whether the job failed only because of an outage, which passes. */
    public boolean endedByOutage() {
        return state == State.FAILED && reason != null && reason.startsWith(REASON_OUTAGE);
    }

    /**
     * The {@link #reason} of a job that ran out of time.
     *
     * @param progressed
     *            whether the run stored something a later one continues after; only
     *            then is the job run again ({@link #endedByTime})
     * @param stage
     *            the stage the time ended in
     */
    static String timeReason(long minutes, boolean progressed, Stage stage) {
        String limit = " (" + minutes + (minutes == 1 ? " minute" : " minutes") + ", eddi.documents.processing.max-job-minutes)";
        if (progressed && stage != Stage.OUTLINE && stage != Stage.STRUCTURE) {
            return REASON_TIME_LATER + " in the " + stage.name().toLowerCase(Locale.ROOT) + " stage" + limit + "; what it read is kept.";
        }
        return progressed
                ? REASON_TIME + limit + "; what it read is kept."
                : "Its time was up" + limit + " before it had stored anything new that another run could continue from.";
    }

    /**
     * Whether the job ran out of time after storing a part of the document that it
     * had not stored before: another run continues after that part.
     */
    public boolean endedByTime() {
        return state == State.FAILED && reason != null && (reason.startsWith(REASON_TIME) || reason.startsWith(REASON_TIME_LATER));
    }

    /**
     * Whether the job waits for another attempt after a claim that put it back in
     * the queue; {@link #waitsFor} says why.
     */
    public boolean delayed() {
        return state == State.QUEUED && (attempts > 0 || reason != null);
    }

    /** Why a {@link #delayed} job waits: a clause without a final full stop. */
    public String waitsFor() {
        if (reason == null || reason.isBlank()) {
            return "an earlier attempt did not finish";
        }
        return reason.endsWith(".") ? reason.substring(0, reason.length() - 1) : reason;
    }

    /** The same job with another id (the store's). */
    public DocumentJob withId(String newId) {
        return new DocumentJob(newId, ownerScope, ownerKey, rootRef, stages, configHash, state, actingAs, requestedBy, claimedBy, heartbeatAt,
                attempts, claims, reopens, progress, reason, createdAt, updatedAt);
    }

    /**
     * The stages as stored in the idempotency key: names in execution order,
     * comma-separated.
     */
    public String stagesKey() {
        return stagesKey(stages);
    }

    /** {@link #stagesKey()} of any stage list. */
    public static String stagesKey(Collection<Stage> stages) {
        return canonical(stages).stream().map(Stage::name).collect(Collectors.joining(","));
    }

    /**
     * A stored {@link #stagesKey()} back to stages. A key naming a stage this
     * release does not know (written by a newer node) reads as no stages at all, so
     * this node never runs part of that job as if it were the whole.
     */
    public static List<Stage> parseStages(String stored) {
        if (stored == null || stored.isBlank()) {
            return List.of();
        }
        List<Stage> parsed = new ArrayList<>();
        for (String name : stored.split(",")) {
            try {
                parsed.add(Stage.valueOf(name.strip().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException unknown) {
                return List.of();
            }
        }
        return canonical(parsed);
    }

    /** Distinct stages in execution order. */
    static List<Stage> canonical(Collection<Stage> stages) {
        if (stages == null || stages.isEmpty()) {
            return List.of();
        }
        return stages.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    /** Whether the job is the same work as {@code other}: same idempotency key. */
    public boolean sameKeyAs(DocumentJob other) {
        return other != null && Objects.equals(ownerKey, other.ownerKey) && Objects.equals(rootRef, other.rootRef)
                && stages.equals(other.stages) && Objects.equals(configHash, other.configHash);
    }

    /**
     * Whether the job failed because its runs stopped reporting. That says nothing
     * about why: a job may keep killing its node, or its node was replaced while
     * the job's true end, such as an outage, was still to be written.
     */
    public boolean endedStale() {
        return state == State.FAILED && REASON_ATTEMPTS_EXHAUSTED.equals(reason);
    }

    /**
     * Whether both are the same end of one job: neither ran since the other was
     * read, nor was its reason corrected.
     */
    public boolean sameEndAs(DocumentJob other) {
        return other != null && Objects.equals(id, other.id) && state.terminal() && state == other.state && claims == other.claims
                && reopens == other.reopens && Objects.equals(reason, other.reason);
    }

    static Instant millis(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
    }

    /** {@link State} values by name, for queries. */
    public static List<String> names(State... states) {
        return Arrays.stream(states).map(State::name).toList();
    }
}
