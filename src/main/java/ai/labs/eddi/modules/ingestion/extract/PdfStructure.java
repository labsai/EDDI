/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSString;
import org.jboss.logging.Logger;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What PDFBox builds out of one open PDF, in estimated bytes of heap, and the
 * cap on it.
 *
 * <p>
 * {@link PdfDecodeBudget} bounds the bytes a file expands to. That is not the
 * memory it takes: the two bytes {@code []} become an array object of about 90,
 * so 62 MB of them, which compress to 64 KB, took gigabytes. Here every object
 * is charged what it costs while PDFBox reads it, so the file is refused before
 * the heap is in danger. Nothing here depends on the kind of thread, unlike an
 * allocation counter, which counts nothing on a virtual one.
 *
 * <p>
 * Four amounts make up the sum:
 * <ul>
 * <li><b>kept</b>: objects of the file's body, its trailers and its object
 * streams. The document holds on to them until it is closed;</li>
 * <li><b>page</b>: what the fonts of the page being read expand to;</li>
 * <li><b>operands</b>: what a content stream holds since its last operator. It
 * is let go with the next one ({@link #operatorEnds});</li>
 * <li><b>held</b>: the operands of operators still being carried out, such as
 * the one drawing a form whose own content is being read.</li>
 * </ul>
 * The estimates are at or above what was measured on a 64-bit JVM. Once the cap
 * is passed every further charge fails, and
 * {@link BoundedPdfLoader#requireWithinCap} refuses the document even where
 * PDFBox caught the first failure.
 *
 * <p>
 * One is open per thread, from the time the document is loaded until it is
 * closed; a document belongs to the thread that reads it.
 */
public final class PdfStructure {

    private static final Logger LOGGER = Logger.getLogger(PdfStructure.class);

    /**
     * Most heap one document's objects may take: 256 MB, and on a small heap an
     * eighth of it. docs/rag.md names the documents measured against it.
     */
    static final long MAX_BYTES = maxBytes(Runtime.getRuntime().maxMemory());

    static long maxBytes(long heap) {
        return Math.clamp(heap / 8, 96L * 1024 * 1024, 256L * 1024 * 1024);
    }

    static final int ARRAY = 96;
    static final int DICTIONARY = 128;
    static final int FLOAT = 88;
    static final int INTEGER = 40;
    static final int STRING = 60;
    /** What a dictionary takes more once it holds something. */
    static final int FILLED = 104;
    /** An entry of a large dictionary; those of a small one take two places. */
    static final int ENTRY = 52;
    private static final int SMALL_DICTIONARY = 64;
    /** A name this document has not used before. */
    static final int NAME = 160;
    static final int SMALL = 8;
    /** The place of a name in a dictionary, and of what it stands for. */
    static final int KEY = 16;
    /** An object number not seen before: its key, its object and their entry. */
    static final int REFERENCE = 128;
    /** One glyph width in the map a CID font keeps. */
    static final int WIDTH = 80;

    /** A code a character map's range stands for; PDFBox shares the short ones. */
    static final int CODE = 80;
    static final int LONG_CODE = 200;

    /** CIDs end at 65,535; a width range past twice that is not a font's. */
    static final long MAX_WIDTH_RANGE = 131_072;

    /** Entries of a simple font's widths or of the changes to its encoding. */
    static final int MAX_CODES = 4_096;

    /** Object numbers up to here are remembered; higher ones always cost. */
    private static final int REMEMBERED_NUMBERS = 8_388_608;

    /** Objects or bytes read between two looks at the clock. */
    private static final int PER_CHECK = 4096;

    /**
     * Names and operators PDFBox may hold in its process-wide tables, which it
     * never empties itself.
     */
    private static final int MAX_CACHED = 50_000;

    private static final ThreadLocal<PdfStructure> CURRENT = new ThreadLocal<>();

    private static final Map<?, ?> NAMES = table(COSName.class, "nameMap");
    private static final Map<?, ?> OPERATORS = table(Operator.class, "operators");

    private final PdfStructure outer = CURRENT.get();
    private final Set<COSName> names = new HashSet<>();
    private final BitSet numbers = new BitSet();
    private final Deque<COSDictionary> widths = new ArrayDeque<>();
    private Map<COSBase, PdfResourceUse.Verdict> usedOnPage = new IdentityHashMap<>();
    private Map<COSArray, PdfResourceUse.Verdict> tintsOnPage = new IdentityHashMap<>();
    private boolean drawn;
    private long longestString;
    private long maxString = Long.MAX_VALUE;
    private long kept;
    private long page;
    private long operands;
    private long held;
    private long peak;
    private int sinceCheck;
    private int operators;
    private boolean checkingWidths;
    private boolean exceeded;

    /** Opens the count of a document on this thread. */
    static PdfStructure open() {
        var structure = new PdfStructure();
        CURRENT.set(structure);
        return structure;
    }

    /** Ends the count; the document around this one, if any, goes on with its. */
    void close() {
        if (CURRENT.get() == this) {
            if (outer == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(outer);
            }
        }
        trimTables();
    }

    boolean exceeded() {
        return exceeded;
    }

    /** The most this document took at once, for tests and measurements. */
    long peak() {
        return peak;
    }

    static UnreadableDocumentException refusal() {
        return new UnreadableDocumentException("This PDF holds more objects than one document may have: they would take more than "
                + MAX_BYTES / (1024 * 1024) + " MB of memory. If the file is genuine, split it into smaller files and upload those.");
    }

    void keep(long bytes) {
        kept += bytes;
        check(1);
    }

    void page(long bytes) {
        page += bytes;
        check(1);
    }

    /** What {@code read} bytes of a content stream turn into. */
    void operands(long bytes, int read) {
        operands += bytes;
        check(read);
    }

    private void check(int steps) {
        long sum = kept + page + operands + held;
        peak = Math.max(peak, sum);
        if (sum > MAX_BYTES) {
            exceeded = true;
        }
        if (exceeded) {
            throw refusal();
        }
        sinceCheck += steps;
        if (sinceCheck >= PER_CHECK) {
            sinceCheck = 0;
            PdfDecodeBudget.requireInTime();
        }
    }

    /**
     * A page begins: what the last one's fonts and operands took is not needed any
     * more.
     */
    static void pageStarts() {
        PdfStructure current = CURRENT.get();
        if (current != null) {
            current.page = 0;
            current.operands = 0;
            current.held = 0;
            current.usedOnPage = new IdentityHashMap<>();
            current.tintsOnPage = new IdentityHashMap<>();
        }
    }

    /** {@link #page(long)} of the document open on this thread, if there is one. */
    static void chargePage(long bytes) {
        PdfStructure current = CURRENT.get();
        if (current != null) {
            current.page(bytes);
        }
    }

    /** The resources the page has used so far. */
    static Map<COSBase, PdfResourceUse.Verdict> usedOnPage() {
        PdfStructure current = CURRENT.get();
        return current == null ? new IdentityHashMap<>() : current.usedOnPage;
    }

    /** The colour spaces of images whose function the page has been charged for. */
    static Map<COSArray, PdfResourceUse.Verdict> tintsOnPage() {
        PdfStructure current = CURRENT.get();
        return current == null ? new IdentityHashMap<>() : current.tintsOnPage;
    }

    /**
     * The document open on this thread is going to be drawn: the outlines of its
     * fonts are needed, not only their codes.
     */
    static void drawn() {
        PdfStructure current = CURRENT.get();
        if (current != null) {
            current.drawn = true;
        }
    }

    boolean isDrawn() {
        return drawn;
    }

    /**
     * An operator was read and is now carried out. Its operands stay until
     * {@link #operatorEnds}: a form it draws has operators of its own.
     *
     * @return what to hand to {@code operatorEnds}
     */
    static long operatorStarts() {
        PdfStructure current = CURRENT.get();
        if (current == null) {
            return 0;
        }
        long operands = current.operands;
        current.held += operands;
        current.operands = 0;
        if (++current.operators % 1024 == 0) {
            trimTables();
        }
        return operands;
    }

    static void operatorEnds(long operands) {
        PdfStructure current = CURRENT.get();
        if (current != null) {
            current.held = Math.max(0, current.held - operands);
            current.operands = 0;
        }
    }

    // --- objects of the file's body and its object streams ---

    /** An object the parser has finished, without what is inside it. */
    void value(COSBase value) {
        switch (value) {
            case COSArray _ -> keep(ARRAY);
            case COSDictionary dictionary -> keep(dictionary.size() == 0
                    ? DICTIONARY
                    : DICTIONARY + FILLED + (dictionary.size() > SMALL_DICTIONARY ? (long) ENTRY * dictionary.size() : 0));
            case COSFloat _ -> keep(FLOAT);
            // PDFBox keeps one object for each of the small numbers
            case COSInteger integer -> keep(integer.longValue() >= -100 && integer.longValue() <= 256 ? SMALL : INTEGER);
            case COSString _ -> keep(0); // charged by string(), from what was read
            case COSObject _ -> keep(INTEGER);
            case null, default -> keep(SMALL);
        }
    }

    /**
     * A string that took this many bytes of the file, which is at least as many as
     * it has. Asking the string itself would copy it.
     */
    void string(long read) {
        keep(STRING + read);
        longestString = Math.max(longestString, read);
        if (longestString > maxString) {
            exceeded = true;
            throw refusal();
        }
    }

    /**
     * Pages of the document open on this thread are going to be copied. PDFBox
     * writes a string as digits, in several pieces of its whole length, so one of
     * more than {@link #MAX_COPIED_STRING} bytes refuses the copy.
     */
    static void copied() {
        PdfStructure current = CURRENT.get();
        if (current != null) {
            current.maxString = MAX_COPIED_STRING;
            current.string(0);
        }
    }

    /** Far above a signature or a script, the longest strings of real files. */
    static final long MAX_COPIED_STRING = 4L * 1024 * 1024;

    void name(COSName name) {
        keep(KEY + (names.add(name) ? NAME + name.getName().length() : 0));
    }

    void reference(long number) {
        if (number < 0 || number >= REMEMBERED_NUMBERS) {
            keep(REFERENCE);
        } else if (!numbers.get((int) number)) {
            numbers.set((int) number);
            keep(REFERENCE);
        }
    }

    /**
     * Remembers a dictionary that may be a CID font's: PDFBox writes a range of its
     * {@code /W} or {@code /W2} out into a map, one entry for each CID, so
     * {@code [0 2000000000 500]} is two billion of them. The range may be given by
     * references, which cannot be followed while the parser is in the middle of an
     * object: {@link #checkWidths} does it afterwards. The lists of a simple font
     * are looked at there too.
     */
    void dictionary(COSDictionary dictionary) {
        if (dictionary != null && (dictionary.containsKey(COSName.W) || dictionary.containsKey(COSName.W2)
                || dictionary.containsKey(COSName.WIDTHS) || dictionary.containsKey(COSName.DIFFERENCES))) {
            widths.add(dictionary);
        }
    }

    /**
     * Charges the widths of the dictionaries read since the last call. Called once
     * the parser is done with an object, before anyone can use it.
     */
    void checkWidths() {
        if (checkingWidths) {
            return; // following a reference below; the outer call gets to it
        }
        checkingWidths = true;
        try {
            for (COSDictionary font = widths.poll(); font != null; font = widths.poll()) {
                chargeWidths(font.getCOSArray(COSName.W), 1);
                chargeWidths(font.getCOSArray(COSName.W2), 3);
                requireFewCodes(font.getCOSArray(COSName.WIDTHS));
                requireFewCodes(font.getCOSArray(COSName.DIFFERENCES));
            }
        } finally {
            checkingWidths = false;
        }
    }

    /** A simple font has 256 codes; PDFBox takes any number of them. */
    private void requireFewCodes(COSArray list) {
        if (list != null && list.size() > MAX_CODES) {
            exceeded = true;
            throw refusal();
        }
    }

    /**
     * Walks the array as PDFBox does: a CID and the list of the widths from it on,
     * or the first and the last CID of a range and its {@code values} numbers.
     */
    private void chargeWidths(COSArray array, int values) {
        int i = 0;
        while (array != null && i < array.size()) {
            if (!(array.getObject(i++) instanceof COSNumber first)) {
                continue;
            }
            if (i >= array.size()) {
                return;
            }
            COSBase next = array.getObject(i++);
            long entries = 0;
            if (next instanceof COSArray list) {
                entries = list.size();
            } else if (next instanceof COSNumber last) {
                entries = Math.max(0, (long) last.intValue() - first.intValue() + 1);
                if (last.intValue() == Integer.MAX_VALUE) {
                    // PDFBox counts up to and including it, and so for ever.
                    exceeded = true;
                }
                i += values;
            }
            if (entries > MAX_WIDTH_RANGE) {
                exceeded = true;
            }
            keep(entries * WIDTH);
        }
    }

    // --- PDFBox's own tables ---

    /**
     * PDFBox keeps every name and every operator any file ever used, for the life
     * of the process. Emptied past {@link #MAX_CACHED}: both are caches, and PDFBox
     * compares names and operators by their text.
     */
    private static void trimTables() {
        if (NAMES != null && NAMES.size() > MAX_CACHED) {
            COSName.clearResources();
        }
        if (OPERATORS != null && OPERATORS.size() > MAX_CACHED) {
            OPERATORS.clear();
        }
    }

    private static Map<?, ?> table(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return (Map<?, ?>) field.get(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.errorf(e, "PDFBox's table %s.%s cannot be reached; it is not emptied", owner.getSimpleName(), name);
            return null;
        }
    }
}
