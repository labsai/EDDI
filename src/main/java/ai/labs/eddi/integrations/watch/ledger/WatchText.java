/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * The two normalisations every watch store applies on every write and every
 * comparison, so MongoDB (milliseconds), PostgreSQL (microseconds) and the
 * in-memory fakes agree: instants are cut to milliseconds, and free text is cut
 * to its column bound.
 */
final class WatchText {

    private WatchText() {
    }

    static Instant millis(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * {@code value} cut to at most {@code max} characters, never between the two
     * halves of a surrogate pair.
     */
    static String cap(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end);
    }
}
