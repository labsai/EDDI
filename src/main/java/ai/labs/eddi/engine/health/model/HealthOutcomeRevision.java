/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.model;

import java.time.Instant;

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
}
