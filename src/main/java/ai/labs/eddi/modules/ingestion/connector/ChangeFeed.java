/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.connector;

import java.util.Objects;

/**
 * What one discovery did with its source's change feed — recorded on the run,
 * so the run history can say whether a run read changes or listed everything,
 * and why.
 *
 * @param status
 *            what happened
 * @param changes
 *            the feed entries read
 */
public record ChangeFeed(Status status, int changes) {

    public ChangeFeed {
        Objects.requireNonNull(status, "status");
        changes = Math.max(0, changes);
    }

    /** What a discovery did with the change feed. */
    public enum Status {
        /**
         * No cursor yet: the feed's starting point was taken, then the source was
         * listed in full.
         */
        STARTED,
        /**
         * The source was listed in full, but the new starting point the run needed
         * could not be taken: the next run tries again.
         */
        NOT_STARTED,
        /** Only the changes since the cursor were read; nothing was listed. */
        APPLIED,
        /**
         * The changes were read, then the source was listed in full — a listing was
         * still owed, or the periodic full listing was due.
         */
        APPLIED_THEN_LISTED,
        /**
         * The cursor was not usable — expired, or taken for another scope — so the
         * source was listed in full from a new starting point.
         */
        RESET,
        /**
         * Reading the changes stopped before the end (an error, a throttle, the time
         * budget); the cursor stays where the last complete page left it, and the next
         * run reads on from there.
         */
        STOPPED
    }
}
