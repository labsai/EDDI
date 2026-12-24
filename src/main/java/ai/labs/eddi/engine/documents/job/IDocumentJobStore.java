/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The durable queue and state of {@link DocumentJob}s, on MongoDB
 * ({@code document_jobs} collection) and PostgreSQL ({@code document_jobs}
 * table).
 * <p>
 * <b>Every state change is one conditional write</b> on the database, so it is
 * safe across nodes without a lock: {@link #claim} succeeds for exactly one
 * caller; {@link #heartbeat} and {@link #finish} succeed only for the holder of
 * the current claim ({@code state = RUNNING}, {@code claimedBy},
 * {@code claims}, a counter that is never reset); cancels touch only
 * {@code QUEUED} and {@code RUNNING} jobs, so a cancel never resurrects or
 * rewrites a finished one.
 * <p>
 * Methods throw {@link DocumentJobStoreException} when the database cannot
 * answer.
 *
 * @since 6.8.0
 */
public interface IDocumentJobStore {

    /**
     * The most queued jobs one {@link #queuedRoundRobin} reads before interleaving.
     * The queue is capped well below it
     * ({@code eddi.documents.processing.max-queued}).
     */
    int QUEUE_SCAN = 1_000;

    /**
     * Stores a new job, or returns the job that already has its idempotency key
     * {@code (ownerKey, rootRef, stages, configHash)} — whatever that job's state —
     * and stores nothing. Two concurrent calls with one key return the same job.
     *
     * @param job
     *            a job from {@link DocumentJob#queued}; its id is ignored
     * @return the stored job, with its id
     * @throws DocumentJobStoreException
     *             also when the store cannot guarantee the key is unique (its
     *             unique index could not be created)
     */
    DocumentJob create(DocumentJob job);

    /** A job by id. */
    Optional<DocumentJob> read(String jobId);

    /** The job with this idempotency key, if any. */
    Optional<DocumentJob> findByKey(String ownerKey, String rootRef, Collection<Stage> stages, String configHash);

    /**
     * Puts a {@link State#FAILED} or {@link State#CANCELLED} job back in the queue
     * for a fresh request: attempts and progress reset, the new snapshot and
     * requester recorded. The dollars already spent ({@code costUsd}) are kept: a
     * summary job counts them against its ceiling. Compare-and-set on the terminal
     * state.
     *
     * @param judged
     *            the job as the caller judged it, also compared and set
     *            ({@link DocumentJob#sameEndAs}): a job put back in the queue
     *            since, and ended again, or whose end was corrected, is left alone;
     *            null for any end
     * @return the re-queued job; empty if it does not exist, is not FAILED or
     *         CANCELLED, or is not at the end of {@code judged}
     */
    Optional<DocumentJob> reopen(String jobId, ActingAs actingAs, String requestedBy, Instant now, DocumentJob judged);

    /** Puts an ended job back in the queue, whichever end it is at. */
    default Optional<DocumentJob> reopen(String jobId, ActingAs actingAs, String requestedBy, Instant now) {
        return reopen(jobId, actingAs, requestedBy, now, null);
    }

    /**
     * Claims a queued job: {@code QUEUED → RUNNING}, {@code attempts + 1},
     * {@code claims + 1}, {@code claimedBy = instanceId},
     * {@code heartbeatAt = now}. Exactly one of any number of concurrent callers
     * gets the job.
     *
     * <p>
     * The two limits hold across all nodes and callers: however many claim at once,
     * no more jobs of one user, or of one team library, are {@code RUNNING} than
     * its limit says, and while there is room one of them gets it
     * ({@link ClaimPlaces}). Two things may pass a limit: a running job whose
     * document moves to a team, which does not stop for it, and a node of an
     * earlier release, which only counts. A store whose unique indexes could not be
     * created only counts too.
     *
     * @param maxPerUser
     *            the most running jobs of the user the job acts as
     * @param maxPerTeam
     *            the most running jobs of the team library that owns the document
     * @return the claimed job; empty if it was not {@code QUEUED} (claimed by
     *         someone else, cancelled, deleted) or a limit is reached
     */
    Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam);

    /** {@link #claim(String, String, Instant, int, int)} without a limit. */
    default Optional<DocumentJob> claim(String jobId, String instanceId, Instant now) {
        return claim(jobId, instanceId, now, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    /**
     * Records progress and the heartbeat time, if the caller still holds the claim
     * it got as {@code claim} ({@link DocumentJob#claims()} of the claimed job).
     *
     * @return false when it does not — the job was cancelled, deleted, re-queued or
     *         claimed again — and the caller must stop and write nothing more
     */
    boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now);

    /**
     * Ends a running job in a terminal state, if the caller still holds the claim.
     * A job that {@link #failStale} failed under this very claim is corrected: its
     * runner was cut off from this store, not gone, and knows how the job ended.
     *
     * @param terminal
     *            {@link State#READY}, {@link State#PARTIAL} or {@link State#FAILED}
     * @param reason
     *            for FAILED, a sentence without personal data; else null
     * @return false when the caller no longer holds the claim
     * @throws IllegalArgumentException
     *             for a state that is not one of the three
     */
    boolean finish(String jobId, String instanceId, int claim, State terminal, Progress progress, String reason);

    /**
     * Cancels one job if it is {@code QUEUED} or {@code RUNNING}.
     *
     * @return whether it was cancelled now
     */
    boolean cancel(String jobId, String reason);

    /**
     * Cancels a job only while it is still the {@code QUEUED} row the caller read:
     * same {@code updatedAt}. A cancel followed by a reopen (possibly for another
     * actor) rewrites the row and moves {@code updatedAt}, so a decision made on
     * the earlier snapshot, such as "this actor is restricted", must not cancel the
     * successor, which {@link #cancel} by id alone would.
     *
     * @return whether it was cancelled now
     */
    boolean cancelQueued(String jobId, Instant updatedAt, String reason);

    /**
     * Cancels a job only while the caller still holds the claim it got from
     * {@link #claim}: {@code RUNNING}, same instance, same {@code claims} counter.
     * A runner that lost its claim (the job was re-queued, claimed again or
     * re-opened) must not cancel the successor's run, which {@link #cancel} by id
     * alone would.
     *
     * @return whether it was cancelled now
     */
    boolean cancelClaimed(String jobId, String instanceId, int claim, String reason);

    /**
     * Puts back in the queue every {@code RUNNING} job whose heartbeat is older
     * than {@code staleBefore} and that has been claimed fewer than
     * {@code maxAttempts} times. Its claim is cleared; its attempts are kept; its
     * reason is {@link DocumentJob#REASON_INTERRUPTED}. A job with an owner scope
     * this release does not know is left alone.
     *
     * @return how many were re-queued
     */
    int requeueStale(Instant staleBefore, int maxAttempts);

    /**
     * Fails every {@code RUNNING} job whose heartbeat is older than
     * {@code staleBefore} and that has been claimed {@code maxAttempts} times or
     * more. A job with an owner scope this release does not know is left alone.
     *
     * @return how many were failed
     */
    int failStale(Instant staleBefore, int maxAttempts);

    /**
     * Up to {@code limit} queued jobs, round-robin across owners: each owner's
     * oldest first, then each owner's second oldest, …; owners in the order of
     * their oldest job. Reads at most {@link #QUEUE_SCAN} queued jobs, oldest
     * first. A job this release cannot read (see {@link JobPage}) is left out.
     */
    List<DocumentJob> queuedRoundRobin(int limit);

    /**
     * Cancels every {@code QUEUED} or {@code RUNNING} job of a root; returns how
     * many.
     */
    int cancelByRoot(String rootRef);

    /** Deletes every job of a root; returns how many. */
    long deleteByRoot(String rootRef);

    /**
     * As {@link #deleteByRoot}, but leaves the jobs this release cannot read (see
     * {@link JobPage}): the sweep's cleanup of a root found gone, which must not
     * take what a later release needs for its own.
     */
    long deleteReadableByRoot(String rootRef);

    /**
     * Cancels every {@code QUEUED} or {@code RUNNING} job a user acts as or
     * requested; returns how many.
     */
    int cancelByUser(String userId);

    /**
     * Deletes every job a user acts as or requested, and the user's daily page
     * counts ({@link #chargePages}); returns how many rows of both.
     */
    long deleteByUser(String userId);

    /**
     * Moves every job of a root to the root's new owner: owner key and scope, and
     * with them the idempotency key. A running job keeps running. If the new owner
     * already has a job with the same key, the moved one is deleted instead (the
     * new owner's job covers the same work).
     *
     * @return how many jobs were moved
     */
    int rekeyOwner(String rootRef, String newOwnerKey, OwnerScope newScope);

    /**
     * {@link #rekeyOwner} for one job, only while it still has the owner key the
     * caller read on it, so a decision made on an earlier read never undoes a later
     * move.
     *
     * @return whether it was moved
     */
    boolean rekeyJob(String jobId, String expectedOwnerKey, String newOwnerKey, OwnerScope newScope);

    /**
     * A page of all jobs, in the order of their ids.
     *
     * @param afterJobIdOrNull
     *            {@link JobPage#next} of the page before; {@code null} for the
     *            first page
     */
    JobPage page(String afterJobIdOrNull, int limit);

    /**
     * A page of jobs.
     *
     * @param jobs
     *            the jobs this release can read. A record with a scope or state it
     *            does not know (written by a later release) is left out, so a page
     *            can be empty although others follow
     * @param next
     *            where the next page starts; {@code null} after the last page
     */
    record JobPage(List<DocumentJob> jobs, String next) {
    }

    /**
     * The jobs of a root, newest first, at most {@code max}. A job this release
     * cannot read is left out.
     */
    List<DocumentJob> findByRoot(String rootRef, int max);

    /**
     * As {@link #findByRoot}, leaving out every job that has one of
     * {@code excluded} among its stages. The filter is applied before {@code max},
     * so any number of such jobs cannot push the others out.
     */
    List<DocumentJob> findByRootWithout(String rootRef, Set<Stage> excluded, int max);

    /**
     * The jobs a user acts as or requested, newest first, at most {@code max}.
     * Fails on a job this release cannot read, so that a data export does not leave
     * one out silently.
     */
    List<DocumentJob> findByUser(String userId, int max);

    /** Jobs in a state, deployment-wide. */
    long count(State state);

    /** {@code RUNNING} jobs claimed by one instance. */
    long countRunningOn(String instanceId);

    /** Jobs in a state that act as a user. */
    long countForUser(String userId, State state);

    /**
     * How many places of a user's waiting limit are taken: each document with
     * {@code QUEUED} jobs that read or index it counts <b>once</b>, however many
     * such jobs it has, and each {@code QUEUED} {@link Stage#SUMMARY} job counts by
     * itself (a document can have any number of those, one per focus).
     *
     * @param userId
     *            the user the jobs act as
     * @param exceptRoot
     *            a document whose reading and index jobs are left out, or
     *            {@code null}: what the others take is what a further such job of
     *            that document is measured against
     */
    long countWaitingPlaces(String userId, String exceptRoot);

    /**
     * Jobs in a state on roots a team library owns ({@link OwnerScope#TEAM}, by
     * owner key).
     */
    long countForTeam(String teamOwnerKey, State state);

    // --- WP-4.3b: the runner's writes and the daily page counts ---

    /**
     * Puts a running job back in the queue on its runner's behalf, if the caller
     * still holds the claim: {@code RUNNING → QUEUED}, the claim cleared, the
     * progress and why it waits recorded. Unless {@code countsAsAttempt}, the claim
     * is given back ({@code attempts − 1}), so a job that waits for a limit to free
     * up is not failed for it by {@link #failStale}. {@code claims} is never
     * decremented. A job that {@link #failStale} failed under this very claim goes
     * back too, as in {@link #finish}.
     *
     * @param reason
     *            a clause that says what the job waits for, shown to users and
     *            models; the next {@link #claim} clears it
     * @return false when the caller no longer holds the claim
     */
    boolean postpone(String jobId, String instanceId, int claim, Progress progress, boolean countsAsAttempt, String reason);

    /**
     * Adds {@code pages} to a user's count for {@code day}, if that count is below
     * {@code limit}; one atomic step, so concurrent runners on several nodes never
     * both pass a full count. The count may end above the limit by at most one
     * charge: a window is charged whole.
     *
     * @return whether the pages were counted
     */
    boolean chargePages(String userId, LocalDate day, int pages, long limit);

    /**
     * Takes back a charge that must not stand: {@code pages} off the user's count
     * for {@code day}, the row deleted when it reaches zero. Never creates a row,
     * so it cannot resurrect a count an erasure just deleted. A runner calls it
     * when, after charging, it finds it no longer holds its claim (the user was
     * erased or restricted, the job cancelled): the erasure deletes the user's jobs
     * before the counts, so a charge that lands after the counts were deleted is
     * always followed by a failed claim check, and is undone here.
     */
    void refundPages(String userId, LocalDate day, int pages);

    /** A user's page count for {@code day}; 0 when none. */
    long pagesCharged(String userId, LocalDate day);

    /**
     * Deletes every daily page count of a day before {@code before}; returns how
     * many.
     */
    long prunePageCounts(LocalDate before);

    /** A user's daily page counts, oldest day first (for an export). */
    Map<LocalDate, Long> pageCountsOfUser(String userId);

    /**
     * The round-robin interleave of {@link #queuedRoundRobin}, over jobs already
     * sorted oldest first. Shared by the implementations so both databases order
     * the queue identically.
     */
    static List<DocumentJob> roundRobin(List<DocumentJob> oldestFirst, int limit) {
        if (limit <= 0 || oldestFirst.isEmpty()) {
            return List.of();
        }
        Map<String, Deque<DocumentJob>> byOwner = new LinkedHashMap<>();
        for (DocumentJob job : oldestFirst) {
            byOwner.computeIfAbsent(String.valueOf(job.ownerKey()), owner -> new ArrayDeque<>()).add(job);
        }
        List<DocumentJob> interleaved = new ArrayList<>(Math.min(limit, oldestFirst.size()));
        while (interleaved.size() < limit && !byOwner.isEmpty()) {
            var owners = byOwner.values().iterator();
            while (owners.hasNext() && interleaved.size() < limit) {
                Deque<DocumentJob> next = owners.next();
                interleaved.add(next.poll());
                if (next.isEmpty()) {
                    owners.remove();
                }
            }
        }
        return interleaved;
    }
}
