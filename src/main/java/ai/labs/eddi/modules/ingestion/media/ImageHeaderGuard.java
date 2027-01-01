/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Reads an image's headers before the JDK's reader does, and refuses the ones
 * that would make it allocate or work by a number the file merely claims.
 *
 * <p>
 * The pixel and memory caps of {@link ImageSegmenter} are computed from the
 * size a reader reports. Some readers allocate from other header fields too,
 * with no look at how long the file is:
 * <ul>
 * <li><b>TIFF</b> — a Deflate strip is read into an array of the length
 * {@code StripByteCounts} states, so a 400-byte file took 2 GiB; a sample depth
 * of 17 to 31 bits sizes a lookup table of up to 2<sup>31</sup> entries; a
 * JPEG-compressed strip is handed to the JPEG reader with a size of its
 * own.</li>
 * <li><b>BMP</b> — a JPEG or PNG wrapped in a BMP is read into an array of the
 * length the header states, and then has a size of its own.</li>
 * <li><b>JPEG</b> — every scan of a progressive file goes over the whole image
 * again, inside native code nothing can interrupt, and a scan is a few
 * bytes.</li>
 * </ul>
 * PNG and GIF read by the chunk or block and check its length against the file;
 * the rows they keep are counted by {@link ImageSegmenter}.
 *
 * <p>
 * A TIFF field the reader uses must be there once, of a known type and inside
 * the file; the JDK skips one that is not, and would then decode by something
 * this class did not see.
 */
final class ImageHeaderGuard {

    /**
     * Strips or tiles of one TIFF; 100 megapixels in tiles of 16 × 16 are 390,625.
     */
    static final int MAX_TIFF_SEGMENTS = 1_000_000;

    /** Samples per pixel of a TIFF: colour, alpha and a few extra channels. */
    private static final int MAX_TIFF_SAMPLES = 16;

    /** Scans of one JPEG; encoders write about ten for a progressive one. */
    static final int MAX_JPEG_SCANS = 100;

    /** None, CCITT (2, 3, 4), LZW, Deflate (8 and 32946) and PackBits. */
    private static final Set<Long> TIFF_COMPRESSIONS = Set.of(1L, 2L, 3L, 4L, 5L, 8L, 32773L, 32946L);

    private static final int COLOR_MAP = 320;
    private static final int BITS_PER_SAMPLE = 258;
    private static final int COMPRESSION = 259;
    private static final int PHOTOMETRIC = 262;
    private static final int STRIP_OFFSETS = 273;
    private static final int SAMPLES_PER_PIXEL = 277;
    private static final int STRIP_BYTE_COUNTS = 279;
    private static final int TILE_OFFSETS = 324;
    private static final int TILE_BYTE_COUNTS = 325;

    private static final int PHOTOMETRIC_YCBCR = 6;

    /** The fields the JDK's reader loads when it is told to ignore metadata. */
    private static final Set<Integer> TIFF_FIELDS_READ = Set.of(256, 257, BITS_PER_SAMPLE, COMPRESSION, PHOTOMETRIC, 266, STRIP_OFFSETS,
            SAMPLES_PER_PIXEL, 278, STRIP_BYTE_COUNTS, 284, 292, 293, 317, COLOR_MAP, 322, 323, TILE_OFFSETS, TILE_BYTE_COUNTS, 338, 339, 347, 512,
            513, 514, 515, 519, 520, 521, 529, 530, 532, 34675);

    /** Bytes of one value of each TIFF type, by its number. */
    private static final int[] TIFF_TYPE_SIZES = {0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4};

    private static final int TIFF_SHORT = 3;
    private static final int TIFF_LONG = 4;

    /** Values of eight bytes the reader needs: six reference levels at most. */
    private static final int MAX_WIDE_VALUES = 64;

    private ImageHeaderGuard() {
    }

    /**
     * What a TIFF's reader decodes each strip or tile by.
     *
     * @param bytesPerPixel
     *            of the decoded samples, all of a pixel's together
     * @param copies
     *            buffers of a whole strip or tile it holds at once
     * @param fax
     *            whether it is CCITT-coded, which keeps two lists of run ends a row
     */
    record TiffLayout(int bytesPerPixel, int copies, boolean fax) {
    }

    /**
     * @throws UnreadableDocumentException
     *             when a BMP wraps another image, or a JPEG has too many scans
     */
    static void requireBounded(byte[] content, String mimeType) {
        switch (mimeType) {
            case "image/bmp" -> requirePlainBmp(content);
            case "image/jpeg" -> requireFewScans(content);
            case "image/tiff" -> tiffLayout(content);
            default -> {
                // Read by the chunk or block, see above.
            }
        }
    }

    private static void requirePlainBmp(byte[] bmp) {
        // The compression of a BITMAPINFOHEADER or a later one; the old header has
        // none.
        if (bmp.length >= 34 && word32(bmp, 14, true) >= 40 && word32(bmp, 30, true) > 3) {
            throw new UnreadableDocumentException("This BMP holds another image or is compressed in a way EDDI does not read. "
                    + "Convert it to PNG or JPEG.");
        }
    }

    private static void requireFewScans(byte[] jpeg) {
        int scans = 0;
        int at = 2;
        while (at + 1 < jpeg.length) {
            if ((jpeg[at] & 0xFF) != 0xFF) {
                at++;
                continue;
            }
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xFF) {
                at++; // a fill byte
                continue;
            }
            at += 2;
            if (marker == 0xDA && ++scans > MAX_JPEG_SCANS) {
                throw new UnreadableDocumentException("This JPEG is stored in more than " + MAX_JPEG_SCANS
                        + " passes. Save it as a standard (baseline) JPEG and upload it again.");
            }
            // What follows a segment's marker is its length. Only a scan's data comes
            // without one, and 00 or a restart marker in it is no segment.
            boolean standalone = marker == 0x00 || marker == 0x01 || marker >= 0xD0 && marker <= 0xD9;
            if (!standalone && at + 1 < jpeg.length) {
                at += Math.max(2, (jpeg[at] & 0xFF) << 8 | jpeg[at + 1] & 0xFF);
            }
        }
    }

    /**
     * Checks the first image of a TIFF, the only one that is read.
     *
     * @throws UnreadableDocumentException
     *             when it claims more than the file holds, or is stored in a way
     *             that is not read
     */
    static TiffLayout tiffLayout(byte[] tiff) {
        if (tiff.length < 8 || tiff[0] != tiff[1] || tiff[0] != 'I' && tiff[0] != 'M') {
            throw damaged("it has no header");
        }
        boolean little = tiff[0] == 'I';
        long directory = word32(tiff, 4, little);
        if (directory + 2 > tiff.length) {
            throw damaged("its directory lies outside the file");
        }
        int entries = word16(tiff, (int) directory, little);
        long end = directory + 2 + 12L * entries;
        if (end > tiff.length) {
            throw damaged("its directory lies outside the file");
        }
        Map<Integer, Field> fields = new HashMap<>();
        long total = 0;
        for (int entry = (int) directory + 2; entry < end; entry += 12) {
            int tag = word16(tiff, entry, little);
            if (!TIFF_FIELDS_READ.contains(tag)) {
                continue;
            }
            int type = word16(tiff, entry + 2, little);
            long count = word32(tiff, entry + 4, little);
            int width = type < TIFF_TYPE_SIZES.length ? TIFF_TYPE_SIZES[type] : 0;
            long size = count * width;
            long at = size > 4 ? word32(tiff, entry + 8, little) : entry + 8L;
            total += size;
            if (width == 0 || count == 0 || at + size > tiff.length || total > tiff.length || width == 8 && count > MAX_WIDE_VALUES) {
                throw damaged("field " + tag + " claims more than the file holds");
            }
            if (fields.put(tag, new Field(tiff, little, type, (int) count, (int) at)) != null) {
                throw damaged("it states field " + tag + " twice");
            }
        }
        requireSegmentsInside(fields, STRIP_BYTE_COUNTS, STRIP_OFFSETS, tiff.length);
        requireSegmentsInside(fields, TILE_BYTE_COUNTS, TILE_OFFSETS, tiff.length);

        long compression = first(fields, COMPRESSION, 1);
        if (!TIFF_COMPRESSIONS.contains(compression)) {
            throw new UnreadableDocumentException("This TIFF is compressed in a way EDDI does not read (type " + compression
                    + (compression == 6 || compression == 7 ? ", JPEG" : "") + "). Convert it to PNG or JPEG.");
        }
        long samples = first(fields, SAMPLES_PER_PIXEL, 1);
        if (samples < 1 || samples > MAX_TIFF_SAMPLES) {
            throw new UnreadableDocumentException("This TIFF has " + samples + " samples a pixel, more than EDDI reads. "
                    + "Convert it to PNG or JPEG.");
        }
        long deepest = 1;
        Field depths = fields.get(BITS_PER_SAMPLE);
        for (int i = 0; depths != null && i < depths.count; i++) {
            long bits = depths.value(i);
            if (bits < 1 || bits > 16 && bits != 32 && bits != 64) {
                throw new UnreadableDocumentException("This TIFF has " + bits + " bits a sample, which EDDI does not read. "
                        + "Convert it to PNG or JPEG.");
            }
            deepest = Math.max(deepest, bits);
        }
        int bytesPerPixel = (int) ((samples * deepest + 7) / 8);
        if (first(fields, PHOTOMETRIC, 0) == PHOTOMETRIC_YCBCR) {
            bytesPerPixel += 3; // unpacked to three bytes a pixel on the way
        }
        return new TiffLayout(bytesPerPixel, deepest > 8 ? 2 : 1, compression >= 2 && compression <= 4);
    }

    private static void requireSegmentsInside(Map<Integer, Field> fields, int byteCounts, int offsets, int length) {
        Field sizes = fields.get(byteCounts);
        Field starts = fields.get(offsets);
        if (sizes != null && sizes.count > MAX_TIFF_SEGMENTS || starts != null && starts.count > MAX_TIFF_SEGMENTS) {
            throw new UnreadableDocumentException("This TIFF is cut into more than " + MAX_TIFF_SEGMENTS
                    + " strips or tiles. Convert it to PNG or JPEG.");
        }
        for (int i = 0; sizes != null && i < sizes.count; i++) {
            long start = starts != null && i < starts.count ? starts.value(i) : 0;
            if (start + sizes.value(i) > length) {
                throw damaged("a strip or tile claims more data than the file holds");
            }
        }
    }

    private static long first(Map<Integer, Field> fields, int tag, long absent) {
        Field field = fields.get(tag);
        return field == null ? absent : field.value(0);
    }

    private static UnreadableDocumentException damaged(String why) {
        return new UnreadableDocumentException("This TIFF is damaged: " + why + ".");
    }

    /** A field's values, where they stand in the file. */
    private record Field(byte[] tiff, boolean little, int type, int count, int at) {

        /** The value, which a field of sizes or depths has as an integer. */
        private long value(int index) {
            return switch (type) {
                case TIFF_SHORT -> word16(tiff, at + 2 * index, little);
                case TIFF_LONG -> word32(tiff, at + 4 * index, little);
                default -> throw damaged("a size in it is not a whole number");
            };
        }
    }

    private static int word16(byte[] bytes, int at, boolean little) {
        int a = bytes[at] & 0xFF;
        int b = bytes[at + 1] & 0xFF;
        return little ? b << 8 | a : a << 8 | b;
    }

    private static long word32(byte[] bytes, int at, boolean little) {
        long first = word16(bytes, at, little);
        long second = word16(bytes, at + 2, little);
        return little ? second << 16 | first : first << 16 | second;
    }
}
