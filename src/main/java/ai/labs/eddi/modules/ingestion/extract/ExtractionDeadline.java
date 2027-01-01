/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import java.time.Duration;

/**
 * When one file's extraction has to end, and whether anybody still waits for
 * it: a thread that was interrupted ({@link ExtractionPool} does that when the
 * caller gave up) is past its deadline too.
 *
 * <p>
 * A parser only ends in time if it asks. So a loop over a file's content calls
 * {@link #check()} as it goes, and the XML readers ask between events and
 * whenever they read on ({@link OpenXmlPackage#readerFor}).
 */
public final class ExtractionDeadline {

    /** Longer than any extraction; keeps the arithmetic from overflowing. */
    private static final Duration LONGEST = Duration.ofDays(1);

    private final long startedAt = System.nanoTime();
    private final long budget;
    private final String what;

    private ExtractionDeadline(Duration duration, String what) {
        this.budget = (duration.compareTo(LONGEST) > 0 ? LONGEST : duration).toNanos();
        this.what = what;
    }

    /**
     * @param duration
     *            how long the extraction may take from now on
     * @param what
     *            what the uploader calls the file ("workbook"), for the message
     */
    public static ExtractionDeadline after(Duration duration, String what) {
        return new ExtractionDeadline(duration, what);
    }

    public boolean passed() {
        return System.nanoTime() - startedAt >= budget || Thread.currentThread().isInterrupted();
    }

    /**
     * @throws UnreadableDocumentException
     *             when the time is up
     */
    public void check() {
        if (passed()) {
            throw new UnreadableDocumentException("This " + what + " took too long to read. Split it into smaller files and upload those.");
        }
    }
}
