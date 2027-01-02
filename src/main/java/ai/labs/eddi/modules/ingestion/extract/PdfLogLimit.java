/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.jboss.logging.Logger;

/**
 * Caps what PDFBox may log about one document.
 *
 * <p>
 * PDFBox logs a line for every part of a page it does not understand, and a
 * page of a few compressed kilobytes can hold a million of them. Only the
 * thread that reads a document is counted, from the time its
 * {@link PdfDecodeBudget} opens until it closes. The log filter asks
 * {@link #allows} for each record ({@code LogCaptureFilter}), so a line over
 * the cap reaches neither the console nor the stored log.
 */
public final class PdfLogLimit {

    private static final Logger LOGGER = Logger.getLogger(PdfLogLimit.class);

    /** Lines PDFBox may log about one document; the rest is only counted. */
    static final int MAX_LINES = 50;

    private static final ThreadLocal<PdfLogLimit> CURRENT = new ThreadLocal<>();

    private long lines;

    private PdfLogLimit() {
    }

    static void begin() {
        CURRENT.set(new PdfLogLimit());
    }

    static void end() {
        PdfLogLimit limit = CURRENT.get();
        CURRENT.remove();
        if (limit != null && limit.lines > MAX_LINES) {
            LOGGER.warnf("PDFBox logged %d more messages about one document; they were left out", limit.lines - MAX_LINES);
        }
    }

    /** Whether a record of this logger may be written on this thread. */
    public static boolean allows(String logger) {
        if (logger == null || !logger.startsWith("org.apache.pdfbox") && !logger.startsWith("org.apache.fontbox")) {
            return true;
        }
        PdfLogLimit limit = CURRENT.get();
        return limit == null || ++limit.lines <= MAX_LINES;
    }
}
