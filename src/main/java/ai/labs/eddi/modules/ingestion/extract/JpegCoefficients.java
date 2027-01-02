/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

/**
 * How much memory a JPEG decoder holds besides the pixels: a JPEG whose colour
 * components arrive in more than one scan — every progressive one, and a
 * baseline one that is not interleaved — is decoded only once all of it has
 * been read, so its coefficients are kept for the whole image at full size,
 * whatever the subsampling. They are freed when the read ends.
 * <p>
 * Read from the headers before the first scan, walked the way the decoder walks
 * them, so the answer costs nothing and a thumbnail in the metadata is not
 * mistaken for the image.
 */
public final class JpegCoefficients {

    /** The most such memory one decode may take. */
    public static final long MAX_BYTES = 128L * 1024 * 1024;

    /**
     * The most scans one JPEG may have; encoders write about ten for a progressive
     * one. Each goes over the whole image again, in native code nothing can
     * interrupt, and takes only a few bytes.
     */
    public static final int MAX_SCANS = 100;

    /** The largest unit whole blocks are kept in: four 8-pixel blocks a side. */
    private static final int MAX_UNIT = 32;

    /** Two bytes for each of a block's 64 coefficients. */
    private static final int BYTES_PER_COEFFICIENT = 2;

    private JpegCoefficients() {
    }

    /**
     * The coefficient bytes decoding this JPEG takes; 0 for one decoded row by row.
     * Headers that cannot be followed count as the most a JPEG of the given size
     * may take: four components at full resolution, padded to whole units as the
     * decoder pads them.
     *
     * @param jpeg
     *            the file, or its beginning up to the first scan
     * @param width
     *            the width the decoder reports
     * @param height
     *            the height the decoder reports
     */
    public static long bytes(byte[] jpeg, int width, int height) {
        long most = ceilDiv(width, MAX_UNIT) * MAX_UNIT * ceilDiv(height, MAX_UNIT) * MAX_UNIT * 4 * BYTES_PER_COEFFICIENT;
        int at = jpeg.length > 0 && jpeg[0] == 0x0A ? 1 : 0;
        if (jpeg.length < at + 2 || unsigned(jpeg, at) != 0xFF || unsigned(jpeg, at + 1) != 0xD8) {
            return most;
        }
        at += 2;
        int frameComponents = 0;
        boolean progressive = false;
        long coefficients = 0;
        while (true) {
            // As the decoder looks for the next marker: anything up to 0xFF is skipped, so
            // are fill bytes, and FF 00 is not a marker.
            while (at < jpeg.length && unsigned(jpeg, at) != 0xFF) {
                at++;
            }
            while (at < jpeg.length && unsigned(jpeg, at) == 0xFF) {
                at++;
            }
            if (at >= jpeg.length) {
                return most;
            }
            int marker = unsigned(jpeg, at++);
            if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (marker == 0xD8 || marker == 0xD9 || at + 2 > jpeg.length) {
                return most;
            }
            int length = word(jpeg, at);
            if (length < 2 || at + length > jpeg.length) {
                return most;
            }
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                frameComponents = length < 8 ? 0 : unsigned(jpeg, at + 7);
                if (frameComponents == 0 || length < 8 + 3 * frameComponents) {
                    return most;
                }
                progressive = (marker & 0x03) == 0x02;
                coefficients = coefficients(jpeg, at, frameComponents);
            } else if (marker == 0xDA) {
                if (frameComponents == 0 || length < 3) {
                    return most;
                }
                return progressive || unsigned(jpeg, at + 2) < frameComponents ? coefficients : 0;
            }
            at += length;
        }
    }

    /** Whether a whole JPEG has more than {@link #MAX_SCANS} scans. */
    public static boolean tooManyScans(byte[] jpeg) {
        int scans = 0;
        int at = 0;
        while (at + 1 < jpeg.length) {
            if (unsigned(jpeg, at) != 0xFF) {
                at++;
                continue;
            }
            int marker = unsigned(jpeg, at + 1);
            if (marker == 0xFF) {
                at++; // a fill byte
                continue;
            }
            at += 2;
            if (marker == 0xD9) {
                return false; // the image ends here; a decoder reads nothing behind it
            }
            if (marker == 0xDA && ++scans > MAX_SCANS) {
                return true;
            }
            // What follows a segment's marker is its length. In a scan's data FF comes
            // only before 00 or as a restart marker, which have none.
            boolean standalone = marker <= 0x01 || marker >= 0xD0 && marker <= 0xD8;
            if (!standalone && at + 1 < jpeg.length) {
                at += Math.max(2, word(jpeg, at));
            }
        }
        return false;
    }

    /** Every component's blocks, from the frame header at {@code at}. */
    private static long coefficients(byte[] jpeg, int at, int components) {
        int height = word(jpeg, at + 3);
        int width = word(jpeg, at + 5);
        int maxHorizontal = 1;
        int maxVertical = 1;
        for (int i = 0; i < components; i++) {
            int sampling = unsigned(jpeg, at + 9 + 3 * i);
            maxHorizontal = Math.max(maxHorizontal, sampling >> 4);
            maxVertical = Math.max(maxVertical, sampling & 0x0F);
        }
        long unitsAcross = ceilDiv(width, 8 * maxHorizontal);
        long unitsDown = ceilDiv(height, 8 * maxVertical);
        long blocks = 0;
        for (int i = 0; i < components; i++) {
            int sampling = unsigned(jpeg, at + 9 + 3 * i);
            blocks += unitsAcross * (sampling >> 4) * unitsDown * (sampling & 0x0F);
        }
        return blocks * 64 * BYTES_PER_COEFFICIENT;
    }

    private static long ceilDiv(int value, int divisor) {
        return ((long) value + divisor - 1) / divisor;
    }

    private static int word(byte[] bytes, int at) {
        return unsigned(bytes, at) << 8 | unsigned(bytes, at + 1);
    }

    private static int unsigned(byte[] bytes, int at) {
        return bytes[at] & 0xFF;
    }
}
