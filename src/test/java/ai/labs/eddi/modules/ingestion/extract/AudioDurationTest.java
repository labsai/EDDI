/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("AudioDuration — playing time from headers")
class AudioDurationTest {

    @Test
    @DisplayName("constant-bit-rate MP3: size over bit rate")
    void mp3Cbr() {
        byte[] mp3 = EmbeddedFileFixtures.mp3(5);
        assertEquals(5.0, AudioDuration.seconds("audio/mpeg", mp3, mp3.length), 0.01);
    }

    @Test
    @DisplayName("MP3 after an ID3 tag, with a Xing frame count")
    void mp3Xing() {
        byte[] frame = new byte[417];
        frame[0] = (byte) 0xFF;
        frame[1] = (byte) 0xFB;
        frame[2] = (byte) 0x90;
        // stereo MPEG-1: 32 bytes of side information, then "Xing", flags, frames
        System.arraycopy("Xing".getBytes(StandardCharsets.US_ASCII), 0, frame, 36, 4);
        frame[43] = 1;
        frame[47] = (byte) 100; // 100 frames x 1152 / 44100
        byte[] id3 = {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 20};
        byte[] file = new byte[id3.length + 20 + frame.length];
        System.arraycopy(id3, 0, file, 0, id3.length);
        System.arraycopy(frame, 0, file, 30, frame.length);
        assertEquals(100 * 1152 / 44100.0, AudioDuration.seconds("audio/mpeg", file, -1), 0.001);
    }

    @Test
    @DisplayName("MP3 with a VBRI frame count uses it, not the first frame's bitrate")
    void mp3Vbri() {
        byte[] frame = new byte[417];
        frame[0] = (byte) 0xFF;
        frame[1] = (byte) 0xFB;
        frame[2] = (byte) 0x10; // 32 kbps first frame, 44.1 kHz
        System.arraycopy("VBRI".getBytes(StandardCharsets.US_ASCII), 0, frame, 36, 4);
        frame[53] = (byte) 200; // frame count, big endian, at +14
        assertEquals(200 * 1152 / 44100.0, AudioDuration.seconds("audio/mpeg", frame, 100_000), 0.001);
    }

    @Test
    @DisplayName("MP3 without a frame count and an unknown size has no duration")
    void mp3UnknownSize() {
        assertNull(AudioDuration.seconds("audio/mpeg", EmbeddedFileFixtures.mp3(1), -1));
    }

    @Test
    @DisplayName("WAV: data length over byte rate")
    void wav() {
        byte[] wav = new byte[44 + 16_000];
        put(wav, 0, "RIFF");
        put(wav, 8, "WAVE");
        put(wav, 12, "fmt ");
        le32(wav, 16, 16);
        le32(wav, 28, 8_000); // byte rate
        put(wav, 36, "data");
        le32(wav, 40, 16_000);
        assertEquals(2.0, AudioDuration.seconds("audio/wav", wav, wav.length), 0.001);
    }

    @Test
    @DisplayName("FLAC: STREAMINFO samples over rate")
    void flac() {
        byte[] flac = new byte[8 + 34];
        put(flac, 0, "fLaC");
        flac[7] = 34;
        // rate 44100 = 0xAC44 in 20 bits at byte 18; 441000 samples (10 s) in 36 bits
        // at byte 21
        int s = 8;
        flac[s + 10] = (byte) 0x0A;
        flac[s + 11] = (byte) 0xC4;
        flac[s + 12] = (byte) 0x40;
        long samples = 441_000;
        flac[s + 14] = (byte) (samples >> 24);
        flac[s + 15] = (byte) (samples >> 16);
        flac[s + 16] = (byte) (samples >> 8);
        flac[s + 17] = (byte) samples;
        assertEquals(10.0, AudioDuration.seconds("audio/flac", flac, flac.length), 0.001);
    }

    @Test
    @DisplayName("Ogg: a chained file (a second beginning-of-stream page) has no trusted duration")
    void oggChained() {
        byte[] ogg = new byte[300];
        put(ogg, 0, "OggS");
        ogg[5] = 0x02;
        put(ogg, 28, "\u0001vorbis");
        le32(ogg, 40, 48_000);
        put(ogg, 100, "OggS");
        le32(ogg, 106, 96_000);
        put(ogg, 200, "OggS");
        ogg[205] = 0x02;
        le32(ogg, 206, 96_000);
        assertNull(AudioDuration.seconds("audio/ogg", ogg, ogg.length));
    }

    @Test
    @DisplayName("Ogg Vorbis: last granule over rate, only with the whole file")
    void ogg() {
        byte[] ogg = new byte[200];
        put(ogg, 0, "OggS");
        put(ogg, 28, "\u0001vorbis");
        le32(ogg, 40, 48_000);
        put(ogg, 100, "OggS");
        le32(ogg, 106, 96_000);
        assertEquals(2.0, AudioDuration.seconds("audio/ogg", ogg, ogg.length), 0.001);
        assertNull(AudioDuration.seconds("audio/ogg", ogg, 10_000));
    }

    @Test
    @DisplayName("truncated, unknown or garbage input has no duration and never throws")
    void unreadable() {
        assertNull(AudioDuration.seconds("audio/wav", new byte[]{'R', 'I', 'F', 'F'}, 4));
        assertNull(AudioDuration.seconds("audio/flac", new byte[]{'f', 'L', 'a', 'C'}, 4));
        assertNull(AudioDuration.seconds("video/mp4", new byte[100], 100));
        byte[] garbage = new byte[1000];
        Arrays.fill(garbage, (byte) 0xFF);
        assertNull(AudioDuration.seconds("audio/mpeg", garbage, garbage.length));
        assertNull(AudioDuration.seconds(null, garbage, garbage.length));
    }

    private static void put(byte[] b, int at, String ascii) {
        byte[] bytes = ascii.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(bytes, 0, b, at, bytes.length);
    }

    private static void le32(byte[] b, int at, long v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
        b[at + 2] = (byte) (v >> 16);
        b[at + 3] = (byte) (v >> 24);
    }
}
