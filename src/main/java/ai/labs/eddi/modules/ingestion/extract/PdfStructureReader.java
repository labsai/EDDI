/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.fontbox.cmap.CMapParser;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadView;

import java.io.IOException;
import java.util.HexFormat;

/**
 * Charges a {@link PdfStructure} for what PDFBox makes of a content stream or a
 * character map while it reads it.
 *
 * <p>
 * It does not parse. What a byte may begin is charged by the byte alone, inside
 * strings, comments and the data of inline images too, where it begins nothing:
 * a second parser that took one of them for closed a byte earlier or later than
 * PDFBox does would let a file hide the rest from it. So the charge can be too
 * high and never too low. Ordinary content is far from the cap either way,
 * because it is let go with every operator.
 *
 * <p>
 * Each byte counts once, however often the parser goes back to it.
 */
final class PdfStructureReader implements RandomAccessRead {

    /** What the characters that begin an object cost, by character. */
    private static final int[] BEGINS = new int[256];

    static {
        BEGINS['['] = PdfStructure.ARRAY;
        // two of them begin a dictionary, one a string
        BEGINS['<'] = PdfStructure.DICTIONARY / 2 + 8;
        BEGINS['('] = PdfStructure.STRING;
        BEGINS['/'] = PdfStructure.NAME + PdfStructure.ENTRY;
        BEGINS['R'] = PdfStructure.INTEGER;
    }

    /**
     * What a string between angle brackets costs in a character map: its bytes, and
     * half of the two entries a pair of them becomes.
     */
    private static final int MAPPED = 120;

    /** What a byte costs by itself: a character of a string, a literal. */
    private static final int BYTE = 2;

    private final RandomAccessRead source;
    private final PdfStructure structure;
    private final boolean characterMap;
    private long counted;
    private boolean inNumber;
    /** Strings read so far of one line of a range: its first and last code. */
    private int codes;
    private int digits;
    private long first;
    private long last;
    private boolean inCode;
    private boolean inList;

    PdfStructureReader(RandomAccessRead source, PdfStructure structure, boolean characterMap) {
        this.source = source;
        this.structure = structure;
        this.characterMap = characterMap;
    }

    private long cost(int b) {
        boolean number = b >= '0' && b <= '9' || b == '.' || b == '-' || b == '+';
        int begins = number && !inNumber ? PdfStructure.FLOAT : BEGINS[b];
        if (characterMap && b == '<') {
            begins = MAPPED;
        }
        inNumber = number;
        return BYTE + (long) begins + (characterMap ? range(b) : 0);
    }

    /**
     * What a line of a range costs: {@code <0000> <FFFF> <0041>} are a few bytes
     * and as many entries as there are codes between the first two. Ranges and
     * single codes are written alike, so the parser is asked which of the two it is
     * reading. It is asked at the third string of a line only: the first may be
     * read ahead, before the method that reads ranges is called. Anything but codes
     * and lists between them ends its reading.
     */
    private long range(int b) {
        if (inCode) {
            if (b == '>') {
                inCode = false;
                codes++;
            } else if (HexFormat.isHexDigit(b)) {
                last = last << 4 | HexFormat.fromHexDigit(b);
                digits++;
            }
            return 0;
        }
        if (b == '[' || b == ']') {
            inList = b == '[';
            codes = 0;
            return 0;
        }
        if (b != '<') {
            if (b > ' ') {
                codes = 0;
            }
            return 0;
        }
        if (inList) {
            codes = 0;
            return 0;
        }
        if (codes >= 2 && !readsRange()) {
            codes = 0; // the next pair of two single codes
        }
        inCode = true;
        long cost = 0;
        if (codes == 1) {
            first = last;
        } else if (codes == 2) {
            // the third string: where the codes of the range begin to point to
            long entries = Math.clamp((last & 0xFFFF_FFFFL) - (first & 0xFFFF_FFFFL) + 1, 0, MAX_RANGE);
            cost = entries * (digits > 4 ? PdfStructure.LONG_CODE : PdfStructure.CODE);
            codes = -1;
        }
        last = 0;
        digits = 0;
        return cost;
    }

    /** More than any range there is, and far past the cap. */
    private static final long MAX_RANGE = 1L << 32;

    private static final StackWalker CALLERS = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** The method of PDFBox's parser that reads ranges; a test pins its name. */
    static final String RANGES = "parseBeginbfrange";

    private static boolean readsRange() {
        return CALLERS.walk(frames -> frames.limit(12)
                .anyMatch(frame -> frame.getDeclaringClass() == CMapParser.class && RANGES.equals(frame.getMethodName())));
    }

    private void charge(long bytes, int read) {
        if (characterMap) {
            structure.page(bytes);
        } else {
            structure.operands(bytes, read);
        }
    }

    @Override
    public int read() throws IOException {
        int b = source.read();
        if (b >= 0) {
            long position = source.getPosition();
            if (position > counted) {
                counted = position;
                charge(cost(b), 1);
            }
        }
        return b;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        int read = source.read(bytes, offset, length);
        if (read > 0) {
            long position = source.getPosition();
            long fresh = Math.min(read, position - counted);
            if (fresh > 0) {
                counted = position;
                long cost = 0;
                for (int i = (int) (offset + read - fresh); i < offset + read; i++) {
                    cost += cost(bytes[i] & 0xFF);
                }
                charge(cost, (int) fresh);
            }
        }
        return read;
    }

    /** Not charged: the byte is read for good later. */
    @Override
    public int peek() throws IOException {
        return source.peek();
    }

    @Override
    public void rewind(int bytes) throws IOException {
        source.rewind(bytes);
    }

    @Override
    public long getPosition() throws IOException {
        return source.getPosition();
    }

    @Override
    public void seek(long position) throws IOException {
        source.seek(position);
    }

    @Override
    public long length() throws IOException {
        return source.length();
    }

    @Override
    public boolean isClosed() {
        return source.isClosed();
    }

    @Override
    public boolean isEOF() throws IOException {
        return source.isEOF();
    }

    @Override
    public int available() throws IOException {
        return source.available();
    }

    @Override
    public void skip(int length) throws IOException {
        source.skip(length);
    }

    @Override
    public RandomAccessReadView createView(long start, long length) throws IOException {
        return source.createView(start, length);
    }

    @Override
    public void close() throws IOException {
        source.close();
    }
}
