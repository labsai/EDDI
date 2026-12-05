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
     * the day's rows, after which a claim of that day starts again.
     *
     * @return the day's new generation, greater than any returned before for it
     *         since the day was last deleted by retention
     */
    long claimDay(String agentId, LocalDate day);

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
     * {@code day} (retention).
     *
     * @return how many daily rows were deleted
     */
    long deleteOlderThan(LocalDate day);
}
