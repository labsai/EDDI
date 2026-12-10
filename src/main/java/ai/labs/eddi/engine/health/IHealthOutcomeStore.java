/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthSessionQuery;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The Agent Health session outcomes — MongoDB {@code healthoutcomes},
 * PostgreSQL {@code health_outcomes}; the deployment's datastore picks one
 * ({@code DataStoreProducers}).
 * <p>
 * One row per ({@code conversationId}, {@code sessionNo}), written by the
 * outcome evaluation by <b>replace</b>: the row is a function of the turn rows
 * (and ratings) it was computed from, so writing it again is harmless — but
 * only from what the evaluation observed: each row carries a store-internal
 * revision, and {@link #upsert} replaces a row only while it is unchanged since
 * then. Every method throws {@link HealthStoreException} when the store fails.
 */
public interface IHealthOutcomeStore {

    /**
     * The store-internal revision of each stored session of a conversation, by
     * session number — what an evaluation observes <em>before</em> it reads the
     * rows, turns and ratings it judges, and hands to {@link #upsert}. Read from
     * what has committed, as {@link #findByConversation}.
     */
    Map<Integer, HealthOutcomeRevision> revisions(String conversationId);

    /**
     * Writes the sessions of <b>one</b> conversation, each only if the stored row
     * is still the one its evaluation observed ({@code observed}, from
     * {@link #revisions} taken before the evaluation read anything): a write fenced
     * at commit time, by the row's revision rather than by any clock.
     * <ul>
     * <li>A session with an observed revision replaces the stored row only while
     * that row still holds the observed revision and rating mark. The replace
     * stores the row's {@code dueAt} as given (none when it has none), clears the
     * rating mark — the evaluation read the ratings after observing it — and moves
     * the revision on.</li>
     * <li>A session without one is inserted only where none is stored, and only
     * while the conversation is still as observed: not when an observed session of
     * the same call lost, and not when a session the evaluation did not observe is
     * stored now (another evaluation drew the session boundaries since — every
     * session of the conversation is then made due at the earliest
     * {@code evaluatedAt}). New sessions go in session order and stop at the first
     * one refused; it and every one after it are not written. A new row starts at a
     * fresh revision, never one a deleted row of the same key held, so a fenced
     * write or delete of an evaluation that observed the deleted row cannot match
     * it. On PostgreSQL this is exact (the call holds a per-conversation lock);
     * MongoDB has no such lock, so it reads the sessions again after inserting and
     * makes the conversation due when one appeared meanwhile — what two inserts
     * from different views at once leave behind is judged again by the due pass,
     * unless the node stops in between.</li>
     * <li>A session that loses — the row changed since it was observed (a rating
     * mark, another evaluation's write, a row inserted meanwhile) — is not written:
     * the stored row becomes due at the earlier of its due time and the session's
     * {@code evaluatedAt}, so the next due pass judges it again with what changed.
     * An observed row deleted meanwhile (an undo, the retention, an erasure) is not
     * written back.</li>
     * </ul>
     * A row written by a node that predates revisions holds none, read as
     * {@code 0}. Such a node's own writes ignore the revision; its rating mark is
     * still caught, because the stored mark is compared too.
     *
     * @return the sessions not written
     * @throws IllegalArgumentException
     *             when the sessions are not all of one conversation
     */
    Set<Integer> upsert(Collection<HealthOutcome> outcomes, Map<Integer, HealthOutcomeRevision> observed);

    /** A conversation's sessions, oldest first. */
    List<HealthOutcome> findByConversation(String conversationId);

    /**
     * Deletes the given sessions of a conversation (an evaluation no longer finds
     * them).
     */
    long deleteSessions(String conversationId, Collection<Integer> sessionNos);

    /**
     * Deletes the given sessions of a conversation an evaluation no longer finds —
     * each only while it still holds the revision and rating mark the evaluation
     * observed before it read anything ({@link #revisions}), as {@link #upsert}
     * writes. A session that was not observed, or changed since (a rating mark,
     * another node's write), stays: the evaluation that would delete it read an
     * outdated view, and the session is due or freshly judged.
     *
     * @return how many were deleted
     */
    long deleteObservedSessions(String conversationId, Collection<Integer> sessionNos, Map<Integer, HealthOutcomeRevision> observed);

    /**
     * Sessions due for another look ({@code dueAt} at or before {@code now}),
     * earliest due first, at most {@code limit}.
     */
    List<HealthOutcome> findDue(Instant now, int limit);

    /**
     * A rating change (saved or withdrawn) that may change sessions of a
     * conversation: marks the given sessions, or every one when {@code sessionNos}
     * is {@code null}, at {@code at} — a time taken after the rating was stored.
     * Each becomes due at the earlier of its due time and {@code at}, its rating
     * mark moves to the later of the stored mark and {@code at} (never back), and
     * its revision moves on — so an evaluation that observed the row before this
     * mark loses its write ({@link #upsert}) whatever the clocks of the two nodes
     * say, and the session stays due.
     *
     * @return the sessions marked (matched, whether or not a value changed)
     */
    long markDue(String conversationId, Collection<Integer> sessionNos, Instant at);

    /**
     * Makes sessions of a conversation due at {@code at} — later or earlier than
     * before — without touching their rating mark: what puts a session whose
     * evaluation failed back in the due order (a back-off), and what makes a
     * session an evaluation is about to delete due first, so a delete that fails
     * leaves it to the due pass. A back-off never replaces a rating change: the
     * mark stays until an evaluation that observed it is stored. The revision does
     * not move.
     *
     * @return the sessions scheduled
     */
    long scheduleDue(String conversationId, Collection<Integer> sessionNos, Instant at);

    /**
     * Sessions of one agent that ended in the query's days, versions and origins,
     * counted per (outcome, evidence, engaged, provisional) — and per end day when
     * {@code perDay}, per version or origin when {@code groupBy} says so
     * ({@code none} or {@code null} for no grouping).
     */
    List<HealthOutcomeCount> counts(HealthUsageQuery query, boolean perDay, String groupBy);

    /**
     * The portfolio's outcome counts in one pass (H4): for each of the agents, the
     * sessions that ended from {@code from} to {@code to} in the given origins,
     * counted per (origin, outcome, evidence, engaged, provisional) — each count's
     * {@code group} is its origin. Agents without sessions are absent.
     */
    Map<String, List<HealthOutcomeCount>> countsForAgents(Collection<String> agentIds, LocalDate from, LocalDate to, Collection<String> origins);

    /** One page of the drill-down, newest end first. */
    List<HealthOutcome> sessions(HealthSessionQuery query);

    /**
     * How often each action was among the last turn's actions of the closed,
     * engaged sessions that have an outcome, over the query's days, versions and
     * origins — mapping suggestions.
     */
    Map<String, Long> endingActions(HealthUsageQuery query);

    /**
     * The portfolio's sessions in one pass: per agent, the sessions that ended in
     * the baseline ({@code baselineFrom} to the day before {@code windowFrom}) and
     * in the window, over the {@code interactive} origins and over all of
     * {@code origins}. Agents without sessions are absent.
     */
    Map<String, HealthPortfolioSessions> portfolioSessions(Collection<String> agentIds, LocalDate baselineFrom, LocalDate windowFrom, LocalDate to,
                                                           Collection<String> interactive, Collection<String> origins);

    /**
     * What an outcome event is matched by: per conversation of one agent, its
     * earliest session that carries any of the given business references (stored
     * forms, {@code HealthRefs}) — the session that set the reference, chosen
     * before any cap so that recency never cuts it off; of those, the ones that
     * started at or before {@code startedBy} ({@code null}: every one; a session
     * without a start counts as started), newest start first, at most
     * {@code limit}.
     */
    List<HealthOutcome> findByRefs(String agentId, Collection<String> refs, Instant startedBy, int limit);

    /** A user's sessions, newest first, at most {@code limit} — GDPR export. */
    List<HealthOutcome> findByUserId(String userId, int limit);

    /** Deletes a user's sessions (GDPR erasure). */
    long deleteByUserId(String userId);

    /**
     * Deletes a conversation's sessions (the conversation was deleted), and its
     * pending rating mark ({@link #savePendingMarks}), if any.
     */
    long deleteByConversationId(String conversationId);

    /**
     * A pending rating mark as stored ({@link #savePendingMarks}): its
     * conversation, its time and its revision — a random value every save sets
     * anew, whatever the time, so a replay can tell whether the entry it read was
     * kept again since ({@link #deletePendingMarks}). {@code revision} is
     * {@code null} for an entry written by a node that predates it.
     */
    record PendingMark(String conversationId, Instant at, String revision) {
    }

    /**
     * Keeps rating marks a graceful shutdown could not store on the sessions
     * ({@link #markDue}) for the next outcome pass, which replays them: one entry
     * per conversation — its id, a time and a revision, nothing else — written in
     * one bulk write. An entry already stored for a conversation keeps the later of
     * the two times, and takes a new revision either way: a save with an older
     * clock still counts as a save. MongoDB {@code healthpendingmarks}, PostgreSQL
     * {@code health_pending_marks}. The table is bounded across shutdowns by
     * {@link #trimPendingMarks}, which the writer calls right after.
     */
    void savePendingMarks(Map<String, Instant> marks);

    /**
     * Keeps at most {@code max} pending rating marks: removes the oldest ones
     * beyond it (ranked by their time, then their conversation id; the newest
     * {@code max} stay), so repeated shutdowns cannot grow the table without bound.
     * A mark kept again while the trim runs is never removed by it. PostgreSQL
     * holds other writers off for the trim, so it is exact. MongoDB has no such
     * lock: trims and replay removals ({@link #deletePendingMarks}) hold an
     * expiring removal lease instead, so two trims never count the same surplus,
     * and it counts the surplus afresh before every delete and removes at most half
     * of it per round (the last one alone), so a conversation delete meanwhile
     * shortens the trim instead of costing a mark — except between the last count
     * and the last delete, where it still can: one mark more than needed per
     * conversation deleted in that window. A trim that does not get the lease
     * within its budget removes nothing. Either store may leave more than
     * {@code max} when a writer keeps marks while it runs; the next trim takes
     * them.
     * <p>
     * {@code budget} bounds the trim's own time ({@code null}: only the store's own
     * bounds): MongoDB starts no round after it, PostgreSQL waits for its lock (5 s
     * at most either way) and runs its delete within it. A trim cut short leaves
     * the rest to the next.
     *
     * @return how many were removed
     */
    long trimPendingMarks(int max, Duration budget);

    /**
     * The pending rating marks, oldest first (by time, then conversation id), at
     * most {@code limit}.
     */
    List<PendingMark> pendingMarks(int limit);

    /**
     * Removes the given pending rating marks once replayed — each only while it is
     * still the entry that was read: its stored revision equals the given one (both
     * {@code null} for an entry of an older node) and its stored time is not after
     * the given one. A mark kept again meanwhile by a node of this version has a
     * new revision, even when its clock was behind and the time stayed; one kept
     * again by an older node, which leaves the revision alone, has a later time.
     * Either way it stays for the next pass. On MongoDB the removal is skipped
     * while a trim holds the removal lease ({@link #trimPendingMarks}); the marks
     * stay, and the next pass replays them again.
     */
    void deletePendingMarks(Collection<PendingMark> marks);

    /**
     * How many sessions of a user are stored — the verification of an erasure (0,
     * or the step fails). Read from what has committed (on MongoDB, the primary at
     * majority read concern): a lagging secondary could answer 0 while a row is
     * still stored.
     */
    long countByUserId(String userId);

    /**
     * How many sessions of a conversation are stored, plus its pending rating mark
     * ({@link #savePendingMarks}) if one is — the verification of a permanent
     * conversation delete, which must leave neither. Read from what has committed,
     * as {@link #countByUserId}.
     */
    long countByConversationId(String conversationId);

    /**
     * Streams the distinct conversations of sessions evaluated at or after
     * {@code since}, at most {@code limit} — what the orphan sweep checks.
     */
    void forEachConversationEvaluatedSince(Instant since, int limit, Consumer<String> consumer);

    /**
     * The distinct conversations of stored sessions, in ascending id order,
     * strictly after {@code afterConversationId} ({@code null}: from the first), at
     * most {@code limit} — one page of the orphan sweep's full scan, which walks
     * every stored conversation however long ago it was evaluated. Read from what
     * has committed, as {@link #countByUserId}.
     */
    List<String> conversationsAfter(String afterConversationId, int limit);

    /**
     * Where the orphan sweep's full scan stands: the last conversation it checked;
     * empty before its first page and after a scan reached the end.
     */
    Optional<String> orphanScanPosition();

    /**
     * Moves where the full scan stands from {@code expected} to {@code next} — only
     * while the stored position still is {@code expected} ({@code null}: none
     * stored), so a node that read a position another node has since moved on
     * cannot set it back. {@code next} {@code null} starts the next scan from the
     * first conversation.
     *
     * @return whether the position was moved; {@code false} when another node moved
     *         it first
     */
    boolean advanceOrphanScanPosition(String expected, String next);

    /** Deletes the sessions that ended before {@code day} (retention). */
    long deleteOlderThan(LocalDate day);

    /**
     * Where the evaluation's incremental feed stands — its forward position and the
     * overlap replay's — if it ever ran.
     */
    Optional<HealthFeedCursor> feedCursor();

    /**
     * Records where the incremental feed stands, both positions at once — only
     * while the stored cursor still is {@code expected} ({@code null}: none
     * stored), so a pass that outlived its schedule claim cannot set the cursor
     * back after another node's pass moved it on.
     *
     * @return whether the cursor was written; {@code false} when another pass moved
     *         it first
     */
    boolean setFeedCursor(HealthFeedCursor expected, HealthFeedCursor next);

    /**
     * How far the incremental feed has read once — the cursor's watermark — if it
     * ever ran.
     */
    default Optional<Instant> watermark() {
        return feedCursor().map(HealthFeedCursor::watermark);
    }
}
