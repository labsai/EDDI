/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.memory.IConversationMemory;

import java.time.Duration;
import java.time.Instant;

/**
 * What the running turn leaves for reading documents. One value serves every
 * read it is handed to, so several reads share the time for renderings rather
 * than each taking a new share of it.
 *
 * @param rendersUntil
 *            when renderings must be done ({@link DocumentTurnTime#share});
 *            null when nothing says how long the turn has
 * @param turnEnds
 *            when the turn is given up on; null when nothing says so
 */
public record ReadTime(Instant rendersUntil, Instant turnEnds) {

    /** A read no turn waits for. */
    public static final ReadTime NO_TURN = new ReadTime(null, null);

    /** What the turn of {@code memory} leaves, now. */
    public static ReadTime of(IConversationMemory memory) {
        // Before the time left is read, so the ends derived from it are never late.
        Instant now = Instant.now();
        Duration left = DocumentTurnTime.left(memory);
        if (left == null) {
            return NO_TURN;
        }
        return new ReadTime(now.plus(left.dividedBy(2)), now.plus(left));
    }

    /** Whether a turn waits for the read and has no time left for it. */
    public boolean turnTimeUsed() {
        return turnEnds != null && !Instant.now().isBefore(turnEnds);
    }

    /** The time left for renderings; null for no limit but their own. */
    public Duration forRenders() {
        return until(rendersUntil);
    }

    /**
     * How long one pass over a file may take: {@code standard}, or as long as the
     * turn still has when that is longer, and never more than {@code deadline}.
     */
    public Duration forPass(Duration standard, Duration deadline) {
        Duration left = until(turnEnds);
        Duration pass = left != null && left.compareTo(standard) > 0 ? left : standard;
        return pass.compareTo(deadline) <= 0 ? pass : deadline;
    }

    private static Duration until(Instant end) {
        if (end == null) {
            return null;
        }
        Duration left = Duration.between(Instant.now(), end);
        return left.isNegative() ? Duration.ZERO : left;
    }
}
