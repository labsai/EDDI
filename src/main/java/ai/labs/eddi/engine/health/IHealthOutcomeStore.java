/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthSessionQuery;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The Agent Health session outcomes — MongoDB {@code healthoutcomes},
 * PostgreSQL {@code health_outcomes}; the deployment's datastore picks one
 * ({@code DataStoreProducers}).
 * <p>
 * One row per ({@code conversationId}, {@code sessionNo}), written by the
 * outcome evaluation by <b>replace</b>: the row is a function of the turn rows
 * (and ratings) it was computed from, so writing it again is harmless. Every
 * method throws {@link HealthStoreException} when the store fails.
 */
public interface IHealthOutcomeStore {

    /**
     * How far after the <em>write</em> of an evaluation a stored rating mark still
     * counts as one made during it (see {@link #upsert}) — a bound against a node
     * whose clock runs far ahead, whose mark would otherwise outlive every
     * evaluation until the clocks met. Anchored to the write, not to the
     * evaluation's start: an evaluation that runs longer than this window must
     * still keep a rating change that arrived while it ran.
     */
    long MARK_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * Inserts or replaces each row by its key — except the due state. Besides its
     * {@code dueAt}, each row holds a store-internal <em>rating mark</em>
     * ({@link #markDue}): the time of the latest rating change not yet judged. The
     * upsert clears only a mark its evaluation observed — one older than the row's
     * {@code evaluatedAt}: the rating behind it was stored before the evaluation
     * started, so before it read the ratings. A mark at or after
     * {@code evaluatedAt} and at most {@link #MARK_WINDOW_MS} after
     * {@code writtenAt} is kept, and the row is due at the earlier of the mark and
     * its own {@code dueAt}, so a rating change is never lost to an evaluation that
     * read the ratings before it — however long that evaluation ran. Only a mark
     * further ahead of the write than the window (a node whose clock runs far
     * ahead) is cleared. Without a kept mark the row's {@code dueAt} is stored as
     * given (none when it has none).
     *
     * @param writtenAt
     *            when the writer writes the rows, by its clock — the clock that
     *            gave their {@code evaluatedAt}
     */
    void upsert(Collection<HealthOutcome> outcomes, Instant writtenAt);

    /** A conversation's sessions, oldest first. */
    List<HealthOutcome> findByConversation(String conversationId);

    /**
     * Deletes the given sessions of a conversation (an evaluation no longer finds
     * them).
     */
    long deleteSessions(String conversationId, Collection<Integer> sessionNos);

    /**
     * Sessions due for another look ({@code dueAt} at or before {@code now}),
     * earliest due first, at most {@code limit}.
     */
    List<HealthOutcome> findDue(Instant now, int limit);

    /**
     * A rating change (saved or withdrawn) that may change sessions of a
     * conversation: marks the given sessions, or every one when {@code sessionNos}
     * is {@code null}, at {@code at} — a time taken after the rating was stored.
     * Each becomes due at the earlier of its due time and {@code at}, and its
     * rating mark moves to the later of the stored mark and {@code at}, never back:
     * a slow handler storing an older mark after a newer one leaves the newer one,
     * so an evaluation that read the ratings before the newer change cannot clear
     * it ({@link #upsert}).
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
     * mark stays until an evaluation that observed it is stored.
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
     * holds other writers off for the trim, so it is exact; on MongoDB a trim
     * racing another writer can leave a few more than {@code max} (corrected by the
     * next trim) or, when a mark among the newest {@code max} is removed meanwhile,
     * remove up to as many more than needed.
     *
     * @return how many were removed
     */
    long trimPendingMarks(int max);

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
     * Either way it stays for the next pass.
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

    /** Records where the incremental feed stands, both positions at once. */
    void setFeedCursor(HealthFeedCursor cursor);

    /**
     * How far the incremental feed has read once — the cursor's watermark — if it
     * ever ran.
     */
    default Optional<Instant> watermark() {
        return feedCursor().map(HealthFeedCursor::watermark);
    }
}
