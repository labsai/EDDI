/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight.analytics;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The approval-decision facts approval analytics and earned autonomy read: one
 * row per decided HITL unit, keyed so that a unit stored twice is stored once.
 * MongoDB ({@code approval_decisions} collection) and PostgreSQL
 * ({@code approval_decisions} table) implementations, selected by
 * {@code DataStoreProducers}.
 * <p>
 * Not the evidence — the audit ledger is. A row lost to a failed write is
 * repaired by a rebuild from the ledger.
 *
 * @since 6.7.0
 */
public interface IApprovalDecisionStore {

    /**
     * Stores a row unless one with its id exists.
     *
     * @return whether it was inserted
     */
    boolean insertIfAbsent(ApprovalDecision decision);

    /**
     * Stores a row <em>pending</em> unless one with its id exists. A pending row is
     * left out of {@link #query}, {@link #count} and {@link #readByUser} until
     * {@link #updateIdentities} settles it; {@link #pendingCheck} finds it again
     * after an interruption. The projector stores rows this way with their
     * identities masked, so what rests in the store is the erased form.
     *
     * @return whether it was inserted
     */
    default boolean insertPendingIfAbsent(ApprovalDecision decision) {
        return insertPendingIfAbsent(decision, true);
    }

    /**
     * As {@link #insertPendingIfAbsent(ApprovalDecision)}, recording whether
     * settling the row owes earned autonomy a hand-off: true for a live decision,
     * false for one stored by a rebuild of history, which must never reach earned
     * autonomy. {@link #pendingCheck} returns it; clearing the pending mark clears
     * it. A pending row stored without it (before it existed) reads as true.
     *
     * @return whether it was inserted
     */
    default boolean insertPendingIfAbsent(ApprovalDecision decision, boolean handOff) {
        return insertPendingIfAbsent(decision, handOff, INITIAL_VERSION);
    }

    /**
     * As {@link #insertPendingIfAbsent(ApprovalDecision, boolean)}, starting the
     * row at settlement version {@code version}. The projector passes a fresh
     * {@link #newIncarnation()}, so a row deleted (retention) and stored again
     * under the same id does not restart at a version a stale settlement of the
     * deleted row could still hold.
     *
     * @return whether it was inserted
     */
    boolean insertPendingIfAbsent(ApprovalDecision decision, boolean handOff, long version);

    /**
     * The settlement version a row is inserted with unless the caller gives one.
     * Every write of a row's identities ({@link #updateIdentities},
     * {@link #eraseUser}) increments it.
     */
    long INITIAL_VERSION = 0;

    /**
     * A random starting settlement version for a newly stored pending row: a stale
     * compare-and-set bound to a version of an earlier row with the same id cannot
     * match it (increments are small against the range drawn from).
     */
    static long newIncarnation() {
        return ThreadLocalRandom.current().nextLong(1L << 20, 1L << 62);
    }

    /**
     * Sets the two personal fields of one row and sets or clears its pending mark,
     * but only if the row is still at {@code expectedVersion} (compare-and-set),
     * and increments the version. A version, not the identity values, is compared:
     * an erasure can return a row to the very values a stale settlement expects,
     * but never to its version. Only this row is touched.
     *
     * @param pending
     *            whether the row stays pending
     * @return whether the row was updated (its version is then
     *         {@code expectedVersion + 1})
     */
    boolean updateIdentities(String id, long expectedVersion, String userId, String decidedBy, boolean pending);

    /**
     * A pending row, its settlement version, and whether settling it owes earned
     * autonomy a hand-off.
     */
    record Pending(ApprovalDecision row, long version, boolean handOff) {
        /** A pending row of a live decision. */
        public Pending(ApprovalDecision row, long version) {
            this(row, version, true);
        }
    }

    /**
     * Up to {@code limit} pending rows with an id greater than {@code afterId}
     * (null: from the first), in ascending id order — a stable cursor, so a caller
     * can move past rows that stay pending.
     */
    default List<Pending> pendingCheck(String afterId, int limit) {
        return pendingCheck(afterId, limit, null, null);
    }

    /**
     * As {@link #pendingCheck(String, int)}, only rows decided in
     * {@code [from, to)} or without a decision time (null bounds are open); the
     * window is applied before the limit. A row without a decision time is for the
     * caller to place (by its pause time).
     */
    List<Pending> pendingCheck(String afterId, int limit, Instant from, Instant to);

    /**
     * Matching settled rows (pending ones are left out), newest {@code decidedAt}
     * first.
     */
    List<ApprovalDecision> query(DecisionFilter filter, int skip, int limit);

    /**
     * As {@link #query}, pending rows included. For earned autonomy only, which
     * reads outcomes and reason codes, never identities: a rejection still pending
     * its settlement must count against a promotion, or a promotion it should block
     * could open (or be applied). Never for anything that shows or exports rows: a
     * pending row may, for a moment, hold an identity not yet confirmed.
     */
    List<ApprovalDecision> queryIncludingPending(DecisionFilter filter, int skip, int limit);

    /** How many settled rows match. */
    long count(DecisionFilter filter);

    /** Deletes rows decided before the cutoff (retention). */
    long deleteDecidedBefore(Instant cutoff);

    // === GDPR ===

    /**
     * Settled rows of conversations owned by the user, or decided by them. Pending
     * rows are left out: they hold masked identities, or for the moment between the
     * two checks of a settlement, an identity not yet confirmed.
     */
    List<ApprovalDecision> readByUser(String userId, int limit);

    /**
     * Removes the user from every row, pending ones included, and increments the
     * version of each row it changes: their conversations' rows lose the
     * {@code userId}, and their own decisions get {@code decidedBy = pseudonym}.
     * The rows themselves stay — they hold no content, and analytics stay correct.
     *
     * @return rows changed
     */
    long eraseUser(String userId, String pseudonym);

    /**
     * Settled rows decided by exactly {@code decidedBy}, whoever owns the
     * conversation. For the forms a decision made through a channel records its
     * decider in ({@code mcp:<principal>}, {@code slack:<slackUserId>}), which
     * {@link #readByUser} does not match under the user's own id. Pending rows are
     * left out, as there.
     */
    List<ApprovalDecision> readByDecider(String decidedBy, int limit);

    /**
     * Gives the rows decided by exactly {@code decidedBy} the pseudonym as their
     * decider and touches nothing else: unlike {@link #eraseUser}, the conversation
     * owner stays, since {@code decidedBy} here is a channel's form of the decider,
     * not a user id an owner is recorded under. Pending rows too, with their
     * settlement version raised, as {@link #eraseUser} does.
     *
     * @return rows changed
     */
    long eraseDecider(String decidedBy, String pseudonym);
}
