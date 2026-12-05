/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Builds JBIG2 streams as a PDF embeds them (no file header, sequential
 * segments), segment by segment, for the tests of {@link Jbig2Guard} and of
 * decoding.
 */
final class Jbig2Bytes {

    static final int PAGE_INFORMATION = 48;
    static final int IMMEDIATE_GENERIC_REGION = 38;
    static final int END_OF_PAGE = 49;
    static final int END_OF_STRIPE = 50;
    static final int SYMBOL_DICTIONARY = 0;
    static final int IMMEDIATE_TEXT_REGION = 6;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int nextNumber;

    /**
     * A segment with a short header: no referred-to segments, page association in
     * one byte.
     */
    Jbig2Bytes segment(int type, int page, byte[] data) {
        return segment(type, page, data.length, data);
    }

    /**
     * A segment whose header declares {@code declaredLength}, followed by
     * {@code data}.
     */
    Jbig2Bytes segment(int type, int page, long declaredLength, byte[] data) {
        var header = ByteBuffer.allocate(11);
        header.putInt(nextNumber++);
        header.put((byte) type);
        header.put((byte) 0);
        header.put((byte) page);
        header.putInt((int) declaredLength);
        out.writeBytes(header.array());
        out.writeBytes(data);
        return this;
    }

    /** Raw bytes, as they are. */
    Jbig2Bytes raw(byte[] bytes) {
        out.writeBytes(bytes);
        return this;
    }

    /** A page information segment's data, unstriped unless {@code striped}. */
    static byte[] pageInformation(long width, long height, boolean striped) {
        return ByteBuffer.allocate(19).putInt((int) width).putInt((int) height).putInt(0).putInt(0).put((byte) 0)
                .putShort((short) (striped ? 0x8000 : 0)).array();
    }

    /**
     * An immediate generic region's data, MMR-coded, every pixel white: each line
     * is "the same as the line above" (one bit, 1), then the end-of-block code.
     */
    static byte[] whiteGenericRegion(int width, int height, int x, int y) {
        var data = new ByteArrayOutputStream();
        data.writeBytes(ByteBuffer.allocate(17).putInt(width).putInt(height).putInt(x).putInt(y).put((byte) 0).array());
        data.write(0x01); // MMR, no adaptive template pixels
        byte[] lines = new byte[(height + 7) / 8];
        for (int line = 0; line < height; line++) {
            lines[line / 8] |= (byte) (0x80 >>> (line % 8));
        }
        data.writeBytes(lines);
        // EOFB: 000000000001 000000000001, after the lines' bits (byte-aligned here)
        data.writeBytes(new byte[]{0x00, 0x10, 0x01});
        return data.toByteArray();
    }

    /** A region information block alone: width, height, x, y, flags. */
    static byte[] regionInformation(long width, long height, long x, long y) {
        return ByteBuffer.allocate(18).putInt((int) width).putInt((int) height).putInt((int) x).putInt((int) y)
                .put((byte) 0).put((byte) 1).array();
    }

    /** An end-of-stripe segment's data: the last row of the stripe. */
    static byte[] endOfStripe(long row) {
        return ByteBuffer.allocate(4).putInt((int) row).array();
    }

    /** A one-page, one-region all-white image of {@code width} × {@code height}. */
    static byte[] whitePage(int width, int height) {
        return new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(width, height, false))
                .segment(IMMEDIATE_GENERIC_REGION, 1, whiteGenericRegion(width, height, 0, 0))
                .segment(END_OF_PAGE, 1, new byte[0]).bytes();
    }

    byte[] bytes() {
        return out.toByteArray();
    }
}
