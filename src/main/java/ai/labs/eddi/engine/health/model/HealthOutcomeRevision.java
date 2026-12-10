/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.model;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * What an outcome evaluation observed of one stored session before it read
 * anything to judge it, and what its write is fenced on
 * ({@code IHealthOutcomeStore#upsert}). Store-internal: never part of
 * {@link HealthOutcome}, so it reaches no API or export.
 *
 * @param number
 *            the row's revision, moved on by every write of the row and every
 *            rating mark; {@code 0} for a row written before revisions existed
 * @param ratingMarkAt
 *            the row's pending rating mark, {@code null} when none — compared
 *            too, so a mark of a node that predates revisions is caught
 */
public record HealthOutcomeRevision(long number, Instant ratingMarkAt) {

    /**
     * The revision a newly inserted row starts at: a random value, so a session key
     * deleted and inserted again never repeats a revision an evaluation may still
     * hold from before the delete — its fenced write or delete then cannot match
     * the new row. Never {@code 0} (a row that predates revisions), and far enough
     * below {@link Long#MAX_VALUE} that the increments of every later write fit.
     */
    public static long firstOfNewRow() {
        return ThreadLocalRandom.current().nextLong(1L << 32, 1L << 62);
    }
}
