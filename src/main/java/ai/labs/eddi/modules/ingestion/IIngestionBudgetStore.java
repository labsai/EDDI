/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.time.Instant;

/**
 * What an ingestion source has spent of a budget in a window — dollars, or
 * Google Drive quota units — shared by every run on every node.
 *
 * <p>
 * One counter per budget key. The key names the source, the budget and the
 * window ({@code <sourceKey>|usd|day|2026-11-23}), so an expired window is
 * never read again whether or not its row has been removed. Amounts are whole
 * numbers: micro-dollars for a dollar budget, units for a unit budget.
 *
 * <h2>The rule that keeps spend under the ceiling</h2> Spend is reserved
 * <em>before</em> it is incurred, by {@link #reserve}, which adds the amount
 * only if the counter stays within the limit — in one conditional statement
 * that the database evaluates against the committed value. Two runs on two
 * nodes asking for the last of a budget at the same moment cannot both get it:
 * one is granted and the other refused. A read followed by a write would let
 * both through. A reservation that was not spent after all — the call failed
 * before the provider charged for it — is handed back with {@link #release}.
 */
public interface IIngestionBudgetStore {

    /**
     * Adds {@code amount} to the counter of {@code budgetKey} if the result stays
     * at or below {@code limit}, creating the counter if it does not exist.
     *
     * @param expiresAt
     *            when the window is over; the counter may be removed after it
     * @return whether the amount was reserved. An amount above the limit is refused
     *         without a write; a non-positive amount is granted without one.
     */
    boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt);

    /**
     * Hands back {@code amount} reserved under {@code budgetKey}. Never takes the
     * counter below zero; a counter that does not exist is left alone.
     */
    void release(String budgetKey, long amount);

    /** What has been reserved under {@code budgetKey}; zero for no counter. */
    long spent(String budgetKey);
}
