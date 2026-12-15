/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthDirtyDay;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * The queue of (agent, day) pairs whose daily rows are stale — MongoDB
 * {@code healthdirty}, PostgreSQL {@code health_dirty}. Every writer of turn
 * rows marks the days it touched; the rollup job drains the queue.
 * <p>
 * One entry per (agent, day): marking an entry again only gives it a new
 * {@code token}. The rollup reads an entry, recomputes the day, and
 * {@link #clear clears} the entry only if its token is still the one it read —
 * a mark that arrived while the day was being recomputed (rows the rollup may
 * not have seen) keeps the day dirty for the next pass. Every method throws
 * {@link HealthStoreException} when the store fails.
 */
public interface IHealthDirtyDayStore {

    /**
     * Marks the agent's days dirty (an existing entry gets a fresh token, and its
     * failed attempts are reset).
     */
    void mark(String agentId, Collection<LocalDate> days);

    /** The entries marked longest ago, at most {@code limit}. */
    List<HealthDirtyDay> oldest(int limit);

    /**
     * Removes the entry if it still carries {@code entry.token()}.
     *
     * @return whether it was removed
     */
    boolean clear(HealthDirtyDay entry);

    /**
     * After a rollup of the entry's day that began at {@code rolledFrom} could not
     * {@link #clear} it because the day was marked again meanwhile: what is still
     * dirty dates from {@code rolledFrom} at the earliest, so the entry's
     * {@code dirtySince} moves up to it. Without this a busy agent's today,
     * re-marked during most passes, would keep the first mark of the day as its
     * {@code dirtySince} and always look behind. Only an entry that no longer
     * carries {@code entry.token()} is touched.
     */
    void rolledUpFrom(HealthDirtyDay entry, Instant rolledFrom);

    /**
     * Moves an entry whose rollup failed to the back of the queue (its
     * {@code markedAt} becomes {@code now}) and counts the attempt — only while it
     * still carries {@code entry.token()}.
     *
     * @return the failed attempts now recorded, or 0 when the entry was marked
     *         again meanwhile (or is gone)
     */
    int defer(HealthDirtyDay entry, Instant now);

    /**
     * The earliest day of the agent that is waiting for the rollup and has been
     * waiting since before {@code markedBefore} — a day that became dirty more
     * recently is merely waiting for the next pass, not behind.
     * <p>
     * Judged on when the entry was first marked ({@code dirtySince}), not on
     * {@code markedAt}: every re-mark and every deferral of a failed rollup moves
     * {@code markedAt} to now, so a day whose rollup keeps failing, or an active
     * agent's today while the rollup is not running, would never count as behind.
     */
    Optional<LocalDate> earliestPending(String agentId, Instant markedBefore);

    /**
     * The earliest day of the agent, on or after {@code from}, that is waiting for
     * the rollup and has been waiting since before {@code markedBefore} (judged on
     * {@code dirtySince}, as {@link #earliestPending}) or has failed a rollup at
     * least once — a failed day is {@link #defer deferred}, which moves its
     * {@code markedAt} forward, yet its daily rows are still stale; the attempts
     * also cover an entry written before {@code dirtySince} existed. Bounded below
     * so that an older pending day outside the window cannot hide a newer one
     * inside it.
     */
    Optional<LocalDate> earliestPendingFrom(String agentId, LocalDate from, Instant markedBefore);

    /**
     * When the longest-waiting entry first became dirty, or empty when the queue is
     * empty — for the rollup lag gauge. Unlike {@link #oldest}, a re-mark or a
     * deferral does not make an entry look younger.
     */
    default Optional<Instant> oldestDirtySince() {
        return oldest(1).stream().map(HealthDirtyDay::markedAt).filter(at -> at != null).findFirst();
    }

    /** Where the rollup's self-heal pass stopped last, if it ever ran. */
    Optional<Instant> selfHealWatermark();

    /** Records where the self-heal pass stopped. */
    void setSelfHealWatermark(Instant at);

    /** How many entries are waiting. */
    long count();
}
