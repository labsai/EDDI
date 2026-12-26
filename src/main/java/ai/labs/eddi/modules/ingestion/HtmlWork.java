/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

/**
 * What finding the hidden text of one document, or of all HTML parts of one
 * mail, may cost. The work is counted, not timed, so the answer for a document
 * is the same on every machine and under any load. Not thread-safe.
 */
public final class HtmlWork {

    /**
     * Comparisons of an element with a rule, and characters converted. A large
     * newsletter needs about a tenth.
     */
    static final long MAX_STEPS = 50_000_000;

    private long left;

    public HtmlWork() {
        this(MAX_STEPS);
    }

    HtmlWork(long steps) {
        left = steps;
    }

    /**
     * @throws HiddenContentUndecidedException
     *             when that is more than was left
     */
    public void spend(long steps) {
        left -= steps;
        if (left < 0) {
            throw new HiddenContentUndecidedException("Telling hidden text from visible text would take too much work.");
        }
    }

    long left() {
        return left;
    }
}
