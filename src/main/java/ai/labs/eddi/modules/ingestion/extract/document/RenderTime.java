/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.time.Duration;
import java.util.Objects;

/**
 * How long one read's renderings may take: at most {@code limit} to wait for a
 * render thread and at most {@code limit} to draw, and — in a turn — at most
 * {@code total} for both together.
 * <p>
 * Waiting comes first and may use most of the total, since a server that is
 * only busy frees a thread sooner or later; drawing gets whatever the wait left
 * over. A drawing that got less than {@code limit} is {@link #shortened}: not
 * finishing in that time says nothing about the document.
 *
 * @param limit
 *            the operator's limit
 *            ({@code eddi.documents.render.deadline-seconds})
 * @param total
 *            what the turn gives this read, or null when no turn waits for it
 */
public record RenderTime(Duration limit, Duration total) {

    public RenderTime {
        Objects.requireNonNull(limit, "limit");
        if (total != null && total.isNegative()) {
            total = Duration.ZERO;
        }
    }

    /** Longest wait for a render thread: four fifths of a total. */
    public Duration maxWait() {
        return total == null ? limit : shorter(limit, total.minus(total.dividedBy(5)));
    }

    /** What is left for drawing after {@code waited}. */
    public Duration drawingAfter(Duration waited) {
        if (total == null) {
            return limit;
        }
        Duration left = total.minus(waited);
        return shorter(limit, left.isNegative() ? Duration.ZERO : left);
    }

    /** Whether {@code drawing} is less time than the operator gives a drawing. */
    public boolean shortened(Duration drawing) {
        return drawing.compareTo(limit) < 0;
    }

    /**
     * Whether a page that was drawn for {@code had} had the operator's limit, but
     * for a tenth at most: opening the document is part of a drawing's time, and
     * what it used the page did not have.
     */
    public boolean nearlyWhole(Duration had) {
        return had.multipliedBy(10).compareTo(limit.multipliedBy(9)) >= 0;
    }

    private static Duration shorter(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
