/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthTurnAggregate;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The Agent Health daily rows — MongoDB {@code healthdaily}, PostgreSQL
 * {@code health_daily}: one {@link HealthTurnAggregate} per ({@code agentId},
 * {@code agentVersion}, {@code origin}, {@code day}).
 * <p>
 * Derived data: every row is recomputed from the turn rows by the rollup and
 * written by {@link #replaceDay}, never incremented. A rollup first
 * {@link #claimDay claims} the day, and only the latest claim may write it, so
 * a rollup that stalled cannot overwrite a newer one's rows. They hold no
 * personal data and are kept longer than the turn rows
 * ({@code eddi.health.daily-retention}). Every method throws
 * {@link HealthStoreException} when the store fails.
 */
public interface IHealthDailyStore {

    /**
     * Claims the agent's day for a rollup: atomically advances the day's generation
     * and returns it. A rollup claims the day <em>before</em> it reads the turn
     * rows and hands the generation to {@link #replaceDay}, so of two rollups of
     * the same day only the one that claimed last can store its result. That result
     * may miss a turn the other rollup saw, but such a turn was written after the
     * dirty entry was read, and its own mark (or, for a mark that never arrives,
     * the rollup's self-heal) makes the day dirty again for a later pass. The
     * generation outlives an empty day; {@link #deleteOlderThan} removes it with
     * the day's rows. A day without a claim starts at a random generation
     * ({@link #newGeneration}), not at 1, so a claim made after retention deleted
     * the day's earlier one does not equal a generation a stalled rollup may still
     * hold.
     *
     * @return the day's new generation, greater than any returned before for it
     *         since the day was last deleted by retention
     */
    long claimDay(String agentId, LocalDate day);

    /**
     * The first generation of a day without a claim: random in {@code [1, 2^62)},
     * so increments never overflow and two claim rows of the same day, one deleted
     * by retention and one created after it, collide with a negligible chance.
     */
    static long newGeneration() {
        return ThreadLocalRandom.current().nextLong(1, 1L << 62);
    }

    /**
     * Makes {@code rows} the daily rows of the agent's day — each is inserted or
     * replaced and the agent-day's rows not among them are deleted, in one atomic
     * write, so a reader never sees the day empty or half replaced — but only while
     * {@code generation} is still the day's latest {@link #claimDay claim}. A
     * rollup that stalled while a newer one claimed the same day stores nothing, so
     * it cannot overwrite the newer rollup's counts.
     *
     * @return whether the rows were stored; {@code false} when a newer claim has
     *         superseded {@code generation}
     */
    boolean replaceDay(String agentId, LocalDate day, long generation, List<HealthTurnAggregate> rows);

    /**
     * An agent's rows of the UTC days {@code from} to {@code to}, both inclusive.
     */
    List<HealthTurnAggregate> find(String agentId, LocalDate from, LocalDate to);

    /** The rows of several agents (the portfolio) over the days given. */
    List<HealthTurnAggregate> findForAgents(Collection<String> agentIds, LocalDate from, LocalDate to);

    /**
     * The first day each version of the agent has a row of one of {@code origins} —
     * what the {@code VERSION_FIRST_TURN} markers and the version compare's windows
     * are derived from. Callers leave out {@code agent-test}, so a test run before
     * a version went live does not count as its first turn.
     */
    Map<Integer, LocalDate> firstDayByVersion(String agentId, Collection<String> origins);

    /**
     * Deletes the rows, and the claimed generations, of every day before
     * {@code day} (retention). A {@link #replaceDay} of such a day either completes
     * before its rows are deleted or finds no claim and stores nothing.
     *
     * @return how many daily rows were deleted
     */
    long deleteOlderThan(LocalDate day);
}
