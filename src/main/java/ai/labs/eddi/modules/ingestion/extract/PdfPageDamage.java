/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Tells a page whose program is damaged from one that is blank.
 * <p>
 * PDFBox reads a broken page as far as it can and reports nothing: compressed
 * data that is none gives an empty program, an unclosed string swallows the
 * rest of it. Such a page has no text and draws as white paper, exactly as a
 * blank page does, so a reader was shown an empty page as if the document had
 * one. Asked only for a page without text, and answers yes only on evidence: a
 * page that draws anything at all, or whose program simply ends, is not
 * damaged.
 */
final class PdfPageDamage {

    /**
     * A program longer than this is not looked at: such a page draws something, and
     * decoding it once more would count against the document's decode budget.
     */
    static final long MAX_PROGRAM_BYTES = 256L * 1024;

    /** Tokens looked at; a page without a painting operator by then is left. */
    private static final int MAX_TOKENS = 50_000;

    /** Operators that put something on the page. */
    private static final Set<String> PAINTS = Set.of("S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "sh", "Do", "BI", "EI", "Tj", "TJ", "'",
            "\"");

    private PdfPageDamage() {
    }

    /** Whether {@code page}, found to have no text, could not be read. */
    static boolean unreadable(PDPage page, Instant deadline) {
        COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        long bytes = 0;
        boolean corrupt = false;
        if (contents instanceof COSStream stream) {
            bytes = stream.getLength();
            corrupt = bytes <= MAX_PROGRAM_BYTES && corrupt(stream);
        } else if (contents instanceof COSArray parts) {
            for (int i = 0; i < parts.size() && bytes <= MAX_PROGRAM_BYTES; i++) {
                if (parts.getObject(i) instanceof COSStream stream) {
                    bytes += stream.getLength();
                    corrupt |= bytes <= MAX_PROGRAM_BYTES && corrupt(stream);
                }
            }
        }
        if (bytes <= 0 || bytes > MAX_PROGRAM_BYTES) {
            return false;
        }
        boolean endsInOperand = false;
        try {
            PdfStructure.pageStarts();
            var parser = new PDFStreamParser(page);
            try {
                int tokens = 0;
                for (Object token = parser.parseNextToken(); token != null; token = parser.parseNextToken()) {
                    if (token instanceof Operator operator) {
                        PdfStructure.operatorEnds(PdfStructure.operatorStarts());
                        if (PAINTS.contains(operator.getName())) {
                            return false;
                        }
                        endsInOperand = false;
                    } else {
                        endsInOperand = true;
                    }
                    if (++tokens > MAX_TOKENS || (tokens % 1024 == 0 && Instant.now().isAfter(deadline))) {
                        return false;
                    }
                }
            } finally {
                parser.close();
            }
        } catch (IOException e) {
            return true;
        }
        return corrupt || endsInOperand;
    }

    /**
     * The size of a page's program once it is inflated, measured without keeping it
     * and without charging the {@link PdfDecodeBudget}; at most {@code max} +
     * {@value #SINK_BYTES} bytes are inflated, so a larger one is reported as a
     * little more than {@code max}. Of a stream with another filter the stored size
     * counts. Stops once {@code deadline} is over, with what it has: a stream can
     * inflate to nothing, and an array can name it any number of times.
     */
    static long programSize(PDPage page, long max, Instant deadline) {
        COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contents instanceof COSStream stream) {
            return inflatedSize(stream, max, deadline);
        }
        long size = 0;
        if (contents instanceof COSArray parts) {
            for (int i = 0; i < parts.size() && size <= max && !Instant.now().isAfter(deadline); i++) {
                if (parts.getObject(i) instanceof COSStream stream) {
                    size += inflatedSize(stream, max - size, deadline);
                }
            }
        }
        return size;
    }

    private static final int SINK_BYTES = 8192;

    private static long inflatedSize(COSStream stream, long max, Instant deadline) {
        COSBase filter = stream.getFilters();
        if (filter instanceof COSArray filters && filters.size() == 1) {
            filter = filters.getObject(0);
        }
        if (!COSName.FLATE_DECODE.equals(filter) && !COSName.FLATE_DECODE_ABBREVIATION.equals(filter)) {
            return stream.getLength();
        }
        long size = 0;
        byte[] sink = new byte[SINK_BYTES];
        Inflater inflater = new Inflater(true);
        try (InputStream raw = stream.createRawInputStream()) {
            raw.skipNBytes(2); // as PDFBox does, and without the checksum
            InputStream inflated = new InflaterInputStream(raw, inflater);
            for (int n = inflated.read(sink); n > 0 && size <= max && !Instant.now().isAfter(deadline); n = inflated.read(sink)) {
                size += n;
            }
        } catch (IOException e) {
            // damaged: what came before counts
        } finally {
            inflater.end();
        }
        return size;
    }

    /**
     * Whether a stream that says it is deflated is not. Read as PDFBox reads it:
     * the two header bytes skipped, the checksum ignored.
     */
    private static boolean corrupt(COSStream stream) {
        COSBase filter = stream.getFilters();
        if (filter instanceof COSArray filters && filters.size() == 1) {
            filter = filters.getObject(0);
        }
        if (!COSName.FLATE_DECODE.equals(filter) && !COSName.FLATE_DECODE_ABBREVIATION.equals(filter)) {
            return false;
        }
        byte[] raw;
        try (InputStream in = stream.createRawInputStream()) {
            raw = in.readNBytes((int) MAX_PROGRAM_BYTES);
        } catch (IOException e) {
            return true;
        }
        if (raw.length <= 2) {
            return raw.length > 0;
        }
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(raw, 2, raw.length - 2);
            byte[] sink = new byte[8192];
            long inflated = 0;
            while (!inflater.finished()) {
                int read = inflater.inflate(sink);
                inflated += read;
                // finished() first: an empty stream (78 9C 03 00) is whole although it gave
                // nothing and needs input.
                if (read == 0 && !inflater.finished() && (inflater.needsInput() || inflater.needsDictionary())) {
                    return true; // the data ends before the compressed stream does
                }
                if (inflated > 32 * MAX_PROGRAM_BYTES) {
                    return false;
                }
            }
            return false;
        } catch (DataFormatException e) {
            return true;
        } finally {
            inflater.end();
        }
    }
}
