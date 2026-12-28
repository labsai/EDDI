/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.report;

/**
 * The stable codes of the Agent Health reasons and hints: what a client
 * translates by, next to the English {@code text} or {@code hint}. A code and
 * the names of its parameters are part of the REST contract (table in
 * {@code docs/agent-health.md}): add codes, do not rename or reuse them. A
 * client that does not know a code shows the English text.
 * <p>
 * Parameters are raw data, never formatted text: ratios are 0..1, days are
 * {@code YYYY-MM-DD} in UTC, and a value is in the unit named beside it.
 */
public enum HealthMessageCode {

    // ---- reasons -----------------------------------------------------------

    /** A banded measure without a target to name. */
    MEASURE_BAND,
    /** A banded measure with its green limit. */
    MEASURE_TARGET,
    /** A change for the worse since a deployment or version start. */
    MEASURE_CHANGE_SINCE,
    /** A change for the worse against the previous period. */
    MEASURE_CHANGE_PREVIOUS,
    /** More than half of the resolved sessions are assumed from silence. */
    RESOLUTION_MOSTLY_SILENCE,
    /** No counted measure has enough data. */
    NOT_ENOUGH_DATA,

    // ---- hints -------------------------------------------------------------

    NO_DATA, NO_TURNS_IN_WINDOW, FEW_SAMPLES, OUTCOMES_UNAVAILABLE, NO_CLOSED_SESSIONS, LOW_OUTCOME_COVERAGE, RATINGS_UNAVAILABLE, MIXED_APDEX_THRESHOLDS, APDEX_THRESHOLD_CHANGED, USAGE_UNAVAILABLE, NOT_ROLLED_UP, OUTCOMES_PENDING, OUTCOMES_PENDING_THROUGH, OUTCOMES_PROGRESS_UNREADABLE, IGNORED_IN_STATUS, BUSINESS_NO_EVENTS, BUSINESS_EVENTS_UNAVAILABLE, BUSINESS_EVENTS_RETENTION
}
