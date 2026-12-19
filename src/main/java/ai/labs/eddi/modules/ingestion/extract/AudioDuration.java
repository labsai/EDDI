/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

/**
 * The playing time of an audio file, read from its own headers: MP3, WAV, FLAC
 * and Ogg (Vorbis and Opus). Pure parsing of bytes in hand, no decoding.
 *
 * <p>
 * Every figure comes from the file, so it is a claim, not a measurement: a
 * header may say one second over sixty megabytes. What bounds a file is its
 * byte count; the duration is for the designer's {@code maxDurationSeconds} and
 * the token estimate. A value that cannot be read — a header cut off, a rate of
 * zero, a format not listed — is {@code null}, never a guess.
 */
final class AudioDuration {

    /** MPEG audio frames looked for after the ID3 tag, at most this far in. */
    private static final int MP3_SYNC_SEARCH = 64 * 1024;

    private AudioDuration() {
    }

    /**
     * @param mimeType
     *            the type {@code MimeValidator} recognised in the bytes
     * @param bytes
     *            the file, or its first bytes
     * @param totalBytes
     *            the file's whole size when known, else -1. MP3 without a frame
     *            count, and WAV with an open-ended data chunk, need it; Ogg needs
     *            the whole file in {@code bytes}
     * @return seconds, or {@code null} when they cannot be read
     */
    static Double seconds(String mimeType, byte[] bytes, long totalBytes) {
        if (mimeType == null || bytes == null) {
            return null;
        }
        try {
            Double seconds = switch (mimeType) {
                case "audio/mpeg" -> mp3(bytes, totalBytes);
                case "audio/wav" -> wav(bytes, totalBytes);
                case "audio/flac" -> flac(bytes);
                case "audio/ogg" -> totalBytes == bytes.length ? ogg(bytes) : null;
                default -> null;
            };
            return seconds != null && Double.isFinite(seconds) && seconds >= 0 ? seconds : null;
        } catch (IndexOutOfBoundsException truncated) {
            return null;
        }
    }

    // --- WAV: RIFF chunks, "fmt " gives the byte rate, "data" the length ---

    private static Double wav(byte[] b, long total) {
        long byteRate = -1;
        long offset = 12;
        while (offset + 8 <= b.length) {
            int o = (int) offset;
            long size = le32(b, o + 4);
            if (matches(b, o, "fmt ")) {
                byteRate = le32(b, o + 16);
            } else if (matches(b, o, "data")) {
                if (byteRate <= 0) {
                    return null;
                }
                long available = total > 0 ? total - (offset + 8) : -1;
                // An open-ended or oversized data chunk is measured by the file.
                long data = size == 0xFFFFFFFFL || (available >= 0 && size > available) ? available : size;
                return data < 0 ? null : (double) data / byteRate;
            }
            offset += 8 + size + (size & 1);
        }
        return null;
    }

    // --- FLAC: STREAMINFO is the first metadata block ---

    private static Double flac(byte[] b) {
        // "fLaC", a 4-byte block header (type 0 = STREAMINFO), then the block: the
        // sample rate in its bits 80..99, the total samples in bits 108..143.
        int s = 8;
        if (b.length < s + 18 || (b[4] & 0x7F) != 0) {
            return null;
        }
        long rate = ((b[s + 10] & 0xFFL) << 12) | ((b[s + 11] & 0xFFL) << 4) | ((b[s + 12] & 0xF0L) >> 4);
        long samples = ((b[s + 13] & 0x0FL) << 32) | ((b[s + 14] & 0xFFL) << 24) | ((b[s + 15] & 0xFFL) << 16)
                | ((b[s + 16] & 0xFFL) << 8) | (b[s + 17] & 0xFFL);
        return rate <= 0 || samples <= 0 ? null : (double) samples / rate;
    }

    // --- Ogg: the last page's granule position over the stream's rate ---

    private static Double ogg(byte[] b) {
        long rate;
        long preSkip = 0;
        int head = indexOf(b, "\u0001vorbis", Math.min(b.length, 512));
        if (head >= 0) {
            rate = le32(b, head + 12);
        } else {
            int opus = indexOf(b, "OpusHead", Math.min(b.length, 512));
            if (opus < 0) {
                return null;
            }
            rate = 48_000; // Opus granules always count 48 kHz samples
            preSkip = (b[opus + 10] & 0xFF) | (b[opus + 11] & 0xFF) << 8;
        }
        if (rate <= 0) {
            return null;
        }
        // Chained logical streams: the last granule counts only the last stream, so a
        // file with a second beginning-of-stream page has no duration that can be
        // trusted.
        int starts = 0;
        for (int i = 0; i + 27 <= b.length; i++) {
            if (matches(b, i, "OggS") && (b[i + 5] & 0x02) != 0 && ++starts > 1) {
                return null;
            }
        }
        for (int i = b.length - 27; i >= 0; i--) {
            if (matches(b, i, "OggS")) {
                long granule = le64(b, i + 6);
                return granule <= 0 ? null : (double) Math.max(0, granule - preSkip) / rate;
            }
        }
        return null;
    }

    // --- MP3: frames after an optional ID3v2 tag ---

    private static final int[][] MP3_BITRATES = {
            // MPEG-1 Layer III
            {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0},
            // MPEG-2 and 2.5 Layer III
            {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0}};

    private static final int[][] MP3_RATES = {{44_100, 48_000, 32_000}, {22_050, 24_000, 16_000}, {11_025, 12_000, 8_000}};

    private static Double mp3(byte[] b, long total) {
        long start = 0;
        if (matches(b, 0, "ID3") && b.length >= 10) {
            int size = (b[6] & 0x7F) << 21 | (b[7] & 0x7F) << 14 | (b[8] & 0x7F) << 7 | (b[9] & 0x7F);
            start = 10L + size + ((b[5] & 0x10) != 0 ? 10 : 0);
        }
        long limit = Math.min(b.length - 4L, start + MP3_SYNC_SEARCH);
        for (long p = start; p <= limit; p++) {
            int i = (int) p;
            if ((b[i] & 0xFF) != 0xFF || (b[i + 1] & 0xE0) != 0xE0) {
                continue;
            }
            int versionBits = (b[i + 1] >> 3) & 0x3; // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
            int layerBits = (b[i + 1] >> 1) & 0x3; // 1 = Layer III
            int bitrateIndex = (b[i + 2] >> 4) & 0xF;
            int rateIndex = (b[i + 2] >> 2) & 0x3;
            if (versionBits == 1 || layerBits != 1 || rateIndex == 3 || bitrateIndex == 0 || bitrateIndex == 15) {
                continue;
            }
            boolean mpeg1 = versionBits == 3;
            int rate = MP3_RATES[mpeg1 ? 0 : versionBits == 2 ? 1 : 2][rateIndex];
            int samplesPerFrame = mpeg1 ? 1152 : 576;
            boolean mono = ((b[i + 3] >> 6) & 0x3) == 3;
            int sideInfo = mpeg1 ? (mono ? 17 : 32) : (mono ? 9 : 17);
            int xing = i + 4 + sideInfo;
            if (matches(b, xing, "Xing") || matches(b, xing, "Info")) {
                long flags = be32(b, xing + 4);
                if ((flags & 1) != 0) {
                    long frames = be32(b, xing + 8);
                    return frames <= 0 ? null : (double) frames * samplesPerFrame / rate;
                }
            }
            // VBRI (Fraunhofer) tag: a fixed 32 bytes after the header, frame count at +14.
            int vbri = i + 4 + 32;
            if (matches(b, vbri, "VBRI") && vbri + 18 <= b.length) {
                long frames = be32(b, vbri + 14);
                return frames <= 0 ? null : (double) frames * samplesPerFrame / rate;
            }
            if (total <= 0) {
                return null;
            }
            int kbps = MP3_BITRATES[mpeg1 ? 0 : 1][bitrateIndex];
            return (total - i) * 8.0 / (kbps * 1000.0);
        }
        return null;
    }

    // --- bytes ---

    private static boolean matches(byte[] b, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > b.length) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if (b[offset + i] != (byte) ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] b, String ascii, int to) {
        for (int i = 0; i + ascii.length() <= to; i++) {
            if (matches(b, i, ascii)) {
                return i;
            }
        }
        return -1;
    }

    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFFL) | (b[o + 1] & 0xFFL) << 8 | (b[o + 2] & 0xFFL) << 16 | (b[o + 3] & 0xFFL) << 24;
    }

    private static long be32(byte[] b, int o) {
        return (b[o] & 0xFFL) << 24 | (b[o + 1] & 0xFFL) << 16 | (b[o + 2] & 0xFFL) << 8 | (b[o + 3] & 0xFFL);
    }

    private static long le64(byte[] b, int o) {
        return le32(b, o) | le32(b, o + 4) << 32;
    }
}
