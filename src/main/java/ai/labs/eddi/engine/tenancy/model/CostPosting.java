/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy.model;

/**
 * What happened to a charge posted under its own id into a named month
 * ({@code ITenantQuotaStore.tryAddCostOnce}).
 */
public enum CostPosting {
    /** Added to the month's counter by this call. */
    RECORDED,
    /**
     * As {@link #RECORDED}, and the month's total now meets or exceeds the budget.
     */
    RECORDED_OVER_BUDGET,
    /** An earlier call already added this charge; nothing changed. */
    ALREADY_RECORDED,
    /** The tenant has no enabled quota, so there is no total to add to. */
    NO_COUNTER,
    /**
     * The counter has moved on to a later month, or the charge's month ended too
     * long ago, so that month no longer has a counter. Nothing was added: a closed
     * month's spend must not use up the current month's budget.
     */
    PERIOD_CLOSED,
    /**
     * The store could not answer. Whether the charge was added is unknown; post it
     * again under the same id.
     */
    UNAVAILABLE;

    /** Whether the charge needs no further attempt. */
    public boolean settled() {
        return this != UNAVAILABLE;
    }
}
