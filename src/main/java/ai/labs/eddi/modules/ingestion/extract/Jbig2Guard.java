/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Reason;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;

import javax.imageio.ImageIO;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Admits a JBIG2 image to the decoder only when every bitmap the decoder will
 * allocate is known, and bounded, before it runs.
 *
 * <p>
 * The JBIG2 decoder ({@code jbig2-imageio}) does not size its bitmaps from the
 * PDF dictionary that {@link ImageDecodeGuard} checks. It sizes them from the
 * stream's own segment headers: the page information segment's width and
 * height, each region's width and height, and — for a page of unknown height —
 * its last end-of-stripe row. A dozen bytes of stream can therefore ask for a
 * bitmap of gigabytes while the dictionary declares 16 × 16. So the segment
 * headers are walked here, exactly as the decoder walks them — the
 * {@code /JBIG2Globals} stream first, then the image stream, as PDFBox
 * concatenates them — and the image is admitted only when:
 * <ul>
 * <li>it is an XObject whose only filter is {@code JBIG2Decode} (an inline
 * image and a filter chain are not admitted);</li>
 * <li>the stream has no JBIG2 file header (embedded streams never do) and at
 * most {@value #MAX_SEGMENTS} segments, every one with a known data length that
 * lies within the stream, and with at most {@value #MAX_REFERRED} referred-to
 * segments;</li>
 * <li>every segment is of a type whose allocations its header bounds — page
 * information, generic and generic refinement regions, end of stripe, end of
 * page, end of file, profiles and extensions. Symbol dictionaries, text
 * regions, pattern dictionaries, halftone regions and custom Huffman tables are
 * refused: the bitmaps they build are sized inside their arithmetic- or
 * Huffman-coded data, which cannot be read without running the decoder;</li>
 * <li>there is exactly one page, page 1, whose width is the dictionary's and
 * whose height is the dictionary's, or unknown on a striped page whose every
 * end-of-stripe row lies above the dictionary's height;</li>
 * <li>every region lies within that page;</li>
 * <li>the page and all its regions together — the decoder keeps every region's
 * bitmap until the page is done — fit what the decode budget has left and at
 * most {@value #MAX_PAGES_OF_REGIONS} pages' worth of pixels.</li>
 * </ul>
 *
 * <p>
 * Lossless generic-region JBIG2, what scanners and {@code jbig2enc} in its
 * default mode write, passes; symbol-coded JBIG2 stays a placeholder.
 */
final class Jbig2Guard {

    /** Most segments one image may have, globals included. */
    static final int MAX_SEGMENTS = 256;

    /** Most referred-to segments one segment may name. */
    static final int MAX_REFERRED = 64;

    /** Most pixels of regions, in multiples of the page's pixels. */
    static final int MAX_PAGES_OF_REGIONS = 4;

    /** Unknown height or data length. */
    static final long UNKNOWN = 0xFFFFFFFFL;

    private static final byte[] FILE_HEADER = {(byte) 0x97, 0x4A, 0x42, 0x32, 0x0D, 0x0A, 0x1A, 0x0A};

    private static final int PAGE_INFORMATION = 48;
    private static final int END_OF_STRIPE = 50;
    private static final int END_OF_FILE = 51;
    private static final int PAGE_INFORMATION_BYTES = 19;
    private static final int REGION_INFORMATION_BYTES = 17;
    private static final int STRIPED = 0x8000;

    private static volatile boolean rescanned;

    private Jbig2Guard() {
    }

    /**
     * Whether a JBIG2 reader is registered with Image I/O. When none is found the
     * plugins are looked for again once — the reader may sit in a class loader the
     * registry had not searched when it was first used — and if there is still
     * none, JBIG2 images are refused as unsupported rather than failing inside
     * PDFBox.
     */
    static boolean readerAvailable() {
        if (ImageIO.getImageReadersByFormatName("JBIG2").hasNext()) {
            return true;
        }
        synchronized (Jbig2Guard.class) {
            if (!rescanned) {
                rescanned = true;
                ImageIO.scanForPlugins();
            }
        }
        return ImageIO.getImageReadersByFormatName("JBIG2").hasNext();
    }

    /**
     * Checks a JBIG2 image XObject whose only filter is {@code JBIG2Decode}.
     *
     * @param image
     *            the image XObject
     * @param width
     *            the width its dictionary declares
     * @param height
     *            the height its dictionary declares
     * @param maxPixels
     *            the per-image pixel cap
     * @param remainingBudget
     *            what the decode budget has left
     * @return why the image is refused, or empty when it may be decoded
     * @throws IOException
     *             when the globals stream cannot be read
     */
    static Optional<Reason> check(COSStream image, long width, long height, long maxPixels, long remainingBudget)
            throws IOException {
        COSDictionary parameters = ImageDecodeGuard.decodeParams(image, 0);
        COSStream globals = parameters == null ? null : parameters.getCOSStream(COSName.JBIG2_GLOBALS);
        // As PDFBox's JBIG2Filter feeds the decoder: the globals decoded, then the
        // image's own bytes
        try (InputStream data = globals == null
                ? image.createRawInputStream()
                : new SequenceInputStream(globals.createInputStream(), image.createRawInputStream())) {
            return check(data, width, height, maxPixels, remainingBudget);
        }
    }

    /** The checks on the bytes the decoder will read. */
    static Optional<Reason> check(InputStream data, long width, long height, long maxPixels, long remainingBudget)
            throws IOException {
        var buffered = new BufferedInputStream(data);
        var in = new DataInputStream(buffered);
        var walk = new Walk();
        try {
            buffered.mark(FILE_HEADER.length);
            if (Arrays.equals(in.readNBytes(FILE_HEADER.length), FILE_HEADER)) {
                return Optional.of(Reason.UNSUPPORTED_FORMAT);
            }
            buffered.reset();
            int type = -1;
            while (type != END_OF_FILE) {
                int first = in.read();
                if (first < 0) {
                    break; // the decoder stops at the end of the stream, too
                }
                if (++walk.segments > MAX_SEGMENTS) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                int segmentNumber = (first << 24) | (in.readUnsignedByte() << 16) | (in.readUnsignedShort());
                int flags = in.readUnsignedByte();
                type = flags & 0x3F;
                boolean longPageAssociation = (flags & 0x40) != 0;
                int referredByte = in.readUnsignedByte();
                long referred = (referredByte >> 5) & 0x7;
                if (referred > 4) {
                    // Long form: 29 bits of count, then one retain bit per referred-to segment
                    // and the segment itself, in whole bytes
                    referred = ((long) (referredByte & 0x1F) << 24) | ((long) in.readUnsignedByte() << 16)
                            | in.readUnsignedShort();
                    if (referred > MAX_REFERRED) {
                        return Optional.of(Reason.UNSUPPORTED_FORMAT);
                    }
                    skip(in, (referred + 8) >> 3);
                }
                // Read as the decoder reads it, signed: a segment number of 2^31 or more
                // names its referred-to segments in one byte each
                int numberBytes = segmentNumber > 65536 ? 4 : segmentNumber > 256 ? 2 : 1;
                skip(in, referred * numberBytes);
                long page = longPageAssociation ? Integer.toUnsignedLong(in.readInt()) : in.readUnsignedByte();
                long length = Integer.toUnsignedLong(in.readInt());
                if (length == UNKNOWN || page > 1) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                Optional<Reason> refusal = segment(in, type, page, length, walk);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
        } catch (EOFException truncated) {
            return Optional.of(Reason.UNDECODABLE);
        }
        try {
            return walk.verdict(width, height, maxPixels, remainingBudget);
        } catch (ArithmeticException overflow) {
            return Optional.of(Reason.BAD_DIMENSIONS);
        }
    }

    /** What the walk has seen so far. */
    private static final class Walk {
        int segments;
        int pages;
        long pageWidth = -1;
        long pageHeight = -1;
        boolean striped;
        long lastStripeRow = -1;
        final List<long[]> regions = new ArrayList<>();

        Optional<Reason> verdict(long width, long height, long maxPixels, long remainingBudget) {
            if (pages != 1) {
                return Optional.of(Reason.UNSUPPORTED_FORMAT);
            }
            if (pageWidth != width) {
                return Optional.of(Reason.BAD_DIMENSIONS);
            }
            if (pageHeight == UNKNOWN) {
                if (!striped || lastStripeRow < 0 || lastStripeRow >= height) {
                    return Optional.of(Reason.BAD_DIMENSIONS);
                }
            } else if (pageHeight != height) {
                return Optional.of(Reason.BAD_DIMENSIONS);
            }
            long pagePixels = Math.multiplyExact(width, height);
            if (pagePixels > maxPixels) {
                return Optional.of(Reason.TOO_MANY_PIXELS);
            }
            long pixels = 0;
            long bytes = bitmapBytes(width, height);
            for (long[] region : regions) {
                long regionWidth = region[0];
                long regionHeight = region[1];
                if (regionWidth < 1 || regionHeight < 1 || regionWidth > width || regionHeight > height) {
                    return Optional.of(Reason.BAD_DIMENSIONS);
                }
                if (pageHeight != UNKNOWN
                        && (region[2] + regionWidth > width || region[3] + regionHeight > height)) {
                    return Optional.of(Reason.BAD_DIMENSIONS);
                }
                pixels = Math.addExact(pixels, Math.multiplyExact(regionWidth, regionHeight));
                bytes = Math.addExact(bytes, bitmapBytes(regionWidth, regionHeight));
            }
            if (pixels > Math.multiplyExact(pagePixels, (long) MAX_PAGES_OF_REGIONS)) {
                return Optional.of(Reason.TOO_MANY_PIXELS);
            }
            if (bytes > remainingBudget) {
                return Optional.of(Reason.OVER_BUDGET);
            }
            return Optional.empty();
        }
    }

    /** One segment's data: read what bounds an allocation, skip the rest. */
    private static Optional<Reason> segment(DataInputStream in, int type, long page, long length, Walk walk)
            throws IOException {
        switch (type) {
            case PAGE_INFORMATION -> {
                if (length < PAGE_INFORMATION_BYTES || page != 1) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                walk.pages++;
                walk.pageWidth = Integer.toUnsignedLong(in.readInt());
                walk.pageHeight = Integer.toUnsignedLong(in.readInt());
                skip(in, 9); // resolutions and flags
                walk.striped = (in.readUnsignedShort() & STRIPED) != 0;
                skip(in, length - PAGE_INFORMATION_BYTES);
            }
            // generic regions (intermediate, immediate, immediate lossless) and generic
            // refinement regions (intermediate, immediate, immediate lossless)
            case 36, 38, 39, 40, 42, 43 -> {
                if (length < REGION_INFORMATION_BYTES) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                long regionWidth = Integer.toUnsignedLong(in.readInt());
                long regionHeight = Integer.toUnsignedLong(in.readInt());
                long x = Integer.toUnsignedLong(in.readInt());
                long y = Integer.toUnsignedLong(in.readInt());
                if (regionHeight == UNKNOWN) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                walk.regions.add(new long[]{regionWidth, regionHeight, x, y});
                skip(in, length - 16);
            }
            case END_OF_STRIPE -> {
                if (length < 4) {
                    return Optional.of(Reason.UNSUPPORTED_FORMAT);
                }
                walk.lastStripeRow = Math.max(walk.lastStripeRow, Integer.toUnsignedLong(in.readInt()));
                skip(in, length - 4);
            }
            // end of page, end of file, profiles, extension
            case 49, END_OF_FILE, 52, 62 -> skip(in, length);
            default -> {
                return Optional.of(Reason.UNSUPPORTED_FORMAT);
            }
        }
        return Optional.empty();
    }

    private static long bitmapBytes(long width, long height) {
        return Math.multiplyExact((width + 7) / 8, height);
    }

    /** Skips exactly {@code count} bytes, or throws at the end of the stream. */
    private static void skip(InputStream in, long count) throws IOException {
        in.skipNBytes(count);
    }
}
