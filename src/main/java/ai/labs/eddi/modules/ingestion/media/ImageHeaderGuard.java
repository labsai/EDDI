/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.modules.ingestion.extract.JpegCoefficients;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stands between an image file and the JDK's reader, which allocates and works
 * by numbers the file merely claims.
 *
 * <p>
 * The pixel and memory caps of {@link ImageSegmenter} are computed from the
 * size a reader reports. What else decides a reader's largest allocation:
 * <ul>
 * <li><b>TIFF</b> — some thirty fields, several standing in for one another. So
 * its reader never sees the file's own directory: {@link #forReader} writes a
 * new one, of the fields named here and no others, each checked against the
 * file's length and against the other fields. What is not named here cannot be
 * acted on, whatever a reader would do with it.</li>
 * <li><b>BMP</b> — a JPEG or PNG wrapped in one is read into an array of the
 * length the header states, and then has a size of its own; both are refused.
 * The palette, the colour profile and run-length data are read in pieces, so
 * they take no more than the file has.</li>
 * <li><b>JPEG</b> — the coefficients of a progressive file, counted by
 * {@link JpegCoefficients}; and every scan goes over the whole image again,
 * inside native code nothing can interrupt, so scans are capped.</li>
 * <li><b>PNG</b> — chunks are checked against the file before they are read;
 * the full-width rows are counted by {@link ImageSegmenter}.</li>
 * <li><b>GIF</b> — at most 65,535 pixels a row and fixed tables.</li>
 * </ul>
 */
final class ImageHeaderGuard {

    /**
     * Strips or tiles of one TIFF; 100 megapixels in tiles of 16 × 16 are 390,625.
     */
    static final int MAX_TIFF_SEGMENTS = 1_000_000;

    /** Samples per pixel of a TIFF: colour, alpha and a few extra channels. */
    private static final int MAX_TIFF_SAMPLES = 16;

    /** None, CCITT (2, 3, 4), LZW, Deflate (8 and 32946) and PackBits. */
    private static final Set<Long> TIFF_COMPRESSIONS = Set.of(1L, 2L, 3L, 4L, 5L, 8L, 32773L, 32946L);

    /** Grey either way, RGB, palette, mask, CMYK, YCbCr and CIELab. */
    private static final Set<Long> TIFF_COLOURS = Set.of(0L, 1L, 2L, 3L, 4L, 5L, 6L, 8L);

    private static final int WIDTH = 256;
    private static final int LENGTH = 257;
    private static final int BITS_PER_SAMPLE = 258;
    private static final int COMPRESSION = 259;
    private static final int PHOTOMETRIC = 262;
    private static final int FILL_ORDER = 266;
    private static final int STRIP_OFFSETS = 273;
    private static final int SAMPLES_PER_PIXEL = 277;
    private static final int ROWS_PER_STRIP = 278;
    private static final int STRIP_BYTE_COUNTS = 279;
    private static final int PLANAR_CONFIGURATION = 284;
    private static final int T4_OPTIONS = 292;
    private static final int T6_OPTIONS = 293;
    private static final int PREDICTOR = 317;
    private static final int COLOR_MAP = 320;
    private static final int TILE_WIDTH = 322;
    private static final int TILE_LENGTH = 323;
    private static final int TILE_OFFSETS = 324;
    private static final int TILE_BYTE_COUNTS = 325;
    private static final int EXTRA_SAMPLES = 338;
    private static final int SAMPLE_FORMAT = 339;
    private static final int YCBCR_SUBSAMPLING = 530;

    private static final int PALETTE = 3;
    private static final int YCBCR = 6;

    /** The fields that are read; any other is not looked at and not passed on. */
    private static final Set<Integer> TIFF_FIELDS = Set.of(WIDTH, LENGTH, BITS_PER_SAMPLE, COMPRESSION, PHOTOMETRIC, FILL_ORDER, STRIP_OFFSETS,
            SAMPLES_PER_PIXEL, ROWS_PER_STRIP, STRIP_BYTE_COUNTS, PLANAR_CONFIGURATION, T4_OPTIONS, T6_OPTIONS, PREDICTOR, COLOR_MAP, TILE_WIDTH,
            TILE_LENGTH, TILE_OFFSETS, TILE_BYTE_COUNTS, EXTRA_SAMPLES, SAMPLE_FORMAT, YCBCR_SUBSAMPLING);

    private static final int TIFF_SHORT = 3;
    private static final int TIFF_LONG = 4;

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
     * @param file
     *            what the JDK's reader may be given in place of the original
     * @param tiff
     *            how a TIFF is decoded; null for the other formats
     */
    record Readable(byte[] file, TiffLayout tiff) {
    }

    /**
     * The file as its reader may see it: a TIFF with a directory of its own, the
     * other formats unchanged.
     *
     * @throws UnreadableDocumentException
     *             when its headers claim more than the file holds, or it is stored
     *             in a way that is not read
     */
    static Readable forReader(byte[] content, String mimeType) {
        switch (mimeType) {
            case "image/tiff" -> {
                return readableTiff(content);
            }
            case "image/bmp" -> requirePlainBmp(content);
            case "image/jpeg" -> {
                if (JpegCoefficients.tooManyScans(content)) {
                    throw new UnreadableDocumentException("This JPEG is stored in more than " + JpegCoefficients.MAX_SCANS
                            + " passes. Save it as a standard (baseline) JPEG and upload it again.");
                }
            }
            default -> {
                // PNG and GIF, see above.
            }
        }
        return new Readable(content, null);
    }

    private static void requirePlainBmp(byte[] bmp) {
        // The compression of a BITMAPINFOHEADER or a later one; the old header has
        // none.
        if (bmp.length >= 34 && word32(bmp, 14, true) >= 40 && word32(bmp, 30, true) > 3) {
            throw new UnreadableDocumentException("This BMP holds another image or is compressed in a way EDDI does not read. "
                    + "Convert it to PNG or JPEG.");
        }
    }

    /** The first image of a TIFF, the only one that is read. */
    private static Readable readableTiff(byte[] tiff) {
        Map<Integer, long[]> fields = tiffFields(tiff);
        long width = one(fields, WIDTH, 0);
        long height = one(fields, LENGTH, 0);
        if (width < 1 || height < 1) {
            throw damaged("it states no size");
        }
        if (width > ImageSegmenter.MAX_PIXELS / height) {
            throw new UnreadableDocumentException("This image is " + width + " × " + height + " pixels, more than the "
                    + (ImageSegmenter.MAX_PIXELS / 1_000_000) + " megapixels EDDI decodes.");
        }
        long compression = one(fields, COMPRESSION, 1);
        if (!TIFF_COMPRESSIONS.contains(compression)) {
            throw new UnreadableDocumentException("This TIFF is compressed in a way EDDI does not read (type " + compression
                    + (compression == 6 || compression == 7 ? ", JPEG" : "") + "). Convert it to PNG or JPEG.");
        }
        long colours = one(fields, PHOTOMETRIC, 1);
        if (!TIFF_COLOURS.contains(colours)) {
            throw new UnreadableDocumentException("This TIFF stores its colours in a way EDDI does not read (type " + colours
                    + "). Convert it to PNG or JPEG.");
        }
        long samples = one(fields, SAMPLES_PER_PIXEL, 1);
        if (samples < 1 || samples > MAX_TIFF_SAMPLES) {
            throw new UnreadableDocumentException("This TIFF has " + samples + " samples a pixel, more than EDDI reads. "
                    + "Convert it to PNG or JPEG.");
        }
        long deepest = 1;
        for (long bits : atMost(fields, BITS_PER_SAMPLE, samples, 1)) {
            if (bits < 1 || bits > 16 && bits != 32 && bits != 64) {
                throw new UnreadableDocumentException("This TIFF has " + bits + " bits a sample, which EDDI does not read. "
                        + "Convert it to PNG or JPEG.");
            }
            deepest = Math.max(deepest, bits);
        }
        atMost(fields, SAMPLE_FORMAT, samples, 1);
        atMost(fields, EXTRA_SAMPLES, samples, 0);
        for (long factor : atMost(fields, YCBCR_SUBSAMPLING, 2, 2)) {
            if (factor != 1 && factor != 2 && factor != 4) {
                throw damaged("its colour is stored at 1/" + factor + " of the size");
            }
        }
        requirePalette(fields, colours, deepest);
        requireSegments(fields, tiff.length, width, height, samples);

        int bytesPerPixel = (int) ((samples * deepest + 7) / 8);
        if (colours == YCBCR) {
            bytesPerPixel += 3; // unpacked to three bytes a pixel on the way
        }
        var layout = new TiffLayout(bytesPerPixel, deepest > 8 ? 2 : 1, compression >= 2 && compression <= 4);
        return new Readable(withDirectory(tiff, fields), layout);
    }

    private static void requirePalette(Map<Integer, long[]> fields, long colours, long bits) {
        long[] palette = fields.get(COLOR_MAP);
        if (colours != PALETTE) {
            fields.remove(COLOR_MAP);
        } else if (palette == null || bits > 16 || palette.length != 3 << bits) {
            throw damaged("its palette does not fit its sample size");
        }
    }

    /**
     * Exactly the strips, or the tiles, the image's size calls for, each inside the
     * file. Both their places and their lengths must be stated: a reader that finds
     * no length takes one from elsewhere.
     */
    private static void requireSegments(Map<Integer, long[]> fields, int fileLength, long width, long height, long samples) {
        boolean tiled = fields.containsKey(TILE_WIDTH) || fields.containsKey(TILE_LENGTH) || fields.containsKey(TILE_OFFSETS);
        long across = 1;
        long rows;
        if (tiled) {
            long tileWidth = one(fields, TILE_WIDTH, 0);
            rows = one(fields, TILE_LENGTH, 0);
            if (tileWidth < 1 || rows < 1 || tileWidth > ImageSegmenter.MAX_PIXELS / rows) {
                throw damaged("its tiles have no usable size");
            }
            across = Math.ceilDiv(width, tileWidth);
            fields.keySet().removeAll(Set.of(STRIP_OFFSETS, STRIP_BYTE_COUNTS, ROWS_PER_STRIP));
        } else {
            rows = Math.min(one(fields, ROWS_PER_STRIP, height), height);
            if (rows < 1) {
                throw damaged("its strips have no rows");
            }
            fields.put(ROWS_PER_STRIP, new long[]{rows});
            fields.keySet().removeAll(Set.of(TILE_WIDTH, TILE_LENGTH, TILE_BYTE_COUNTS));
        }
        long planes = one(fields, PLANAR_CONFIGURATION, 1) == 2 ? samples : 1;
        long needed = across * Math.ceilDiv(height, rows) * planes;
        if (needed > MAX_TIFF_SEGMENTS) {
            throw new UnreadableDocumentException("This TIFF is cut into more than " + MAX_TIFF_SEGMENTS
                    + " strips or tiles. Convert it to PNG or JPEG.");
        }
        long[] starts = fields.get(tiled ? TILE_OFFSETS : STRIP_OFFSETS);
        long[] sizes = fields.get(tiled ? TILE_BYTE_COUNTS : STRIP_BYTE_COUNTS);
        if (starts == null || sizes == null || starts.length < needed || sizes.length != starts.length) {
            throw damaged("it does not state where its " + needed + " strips or tiles are and how long");
        }
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] + sizes[i] > fileLength) {
                throw damaged("a strip or tile claims more data than the file holds");
            }
        }
    }

    /** The known fields of the first directory, each a list of whole numbers. */
    private static Map<Integer, long[]> tiffFields(byte[] tiff) {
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
        Map<Integer, long[]> fields = new HashMap<>();
        for (int entry = (int) directory + 2, last = (int) end; entry < last; entry += 12) {
            int tag = word16(tiff, entry, little);
            if (!TIFF_FIELDS.contains(tag)) {
                continue;
            }
            int type = word16(tiff, entry + 2, little);
            long count = word32(tiff, entry + 4, little);
            int size = type == TIFF_SHORT ? 2 : type == TIFF_LONG ? 4 : 0;
            long at = count * size > 4 ? word32(tiff, entry + 8, little) : entry + 8L;
            if (size == 0 || count == 0 || count > MAX_TIFF_SEGMENTS || at + count * size > tiff.length) {
                throw damaged("field " + tag + " claims more than the file holds, or is no whole number");
            }
            long[] values = new long[(int) count];
            for (int i = 0; i < values.length; i++) {
                values[i] = size == 2 ? word16(tiff, (int) at + 2 * i, little) : word32(tiff, (int) at + 4 * i, little);
            }
            if (fields.put(tag, values) != null) {
                throw damaged("it states field " + tag + " twice");
            }
        }
        return fields;
    }

    /**
     * The file with {@code fields} as its only directory, appended; the image data
     * stays where it is, so its offsets hold.
     */
    private static byte[] withDirectory(byte[] tiff, Map<Integer, long[]> fields) {
        List<Integer> tags = new ArrayList<>(fields.keySet());
        tags.sort(null);
        int directory = tiff.length + (tiff.length & 1);
        int values = directory + 2 + 12 * tags.size() + 4;
        long length = values;
        for (int tag : tags) {
            length += Math.max(0, 4L * fields.get(tag).length);
        }
        ByteBuffer file = ByteBuffer.allocate(Math.toIntExact(length)).order(tiff[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        file.put(tiff).putShort(2, (short) 42).putInt(4, directory).position(directory);
        file.putShort((short) tags.size());
        for (int tag : tags) {
            long[] field = fields.get(tag);
            boolean wide = isLong(tag);
            int size = (wide ? 4 : 2) * field.length;
            file.putShort((short) tag).putShort((short) (wide ? TIFF_LONG : TIFF_SHORT)).putInt(field.length);
            int next = file.position() + 4;
            if (size > 4) {
                file.putInt(values);
                file.position(values);
                values += size;
            }
            for (long value : field) {
                if (wide) {
                    file.putInt((int) value);
                } else if (value > 0xFFFF) {
                    throw damaged("field " + tag + " is out of range");
                } else {
                    file.putShort((short) value);
                }
            }
            file.position(next);
        }
        file.putInt(0); // no further image
        return file.array();
    }

    /** Sizes and places; every other field is a small number. */
    private static boolean isLong(int tag) {
        return switch (tag) {
            case WIDTH, LENGTH, STRIP_OFFSETS, ROWS_PER_STRIP, STRIP_BYTE_COUNTS, T4_OPTIONS, T6_OPTIONS, TILE_WIDTH, TILE_LENGTH, TILE_OFFSETS,
                    TILE_BYTE_COUNTS ->
                true;
            default -> false;
        };
    }

    /** The only value of a field that has one. */
    private static long one(Map<Integer, long[]> fields, int tag, long absent) {
        return atMost(fields, tag, 1, absent)[0];
    }

    private static long[] atMost(Map<Integer, long[]> fields, int tag, long most, long absent) {
        long[] values = fields.get(tag);
        if (values == null) {
            return new long[]{absent};
        }
        if (values.length > most) {
            throw damaged("field " + tag + " has " + values.length + " values");
        }
        return values;
    }

    private static UnreadableDocumentException damaged(String why) {
        return new UnreadableDocumentException("This TIFF is damaged: " + why + ".");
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
