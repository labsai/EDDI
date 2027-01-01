/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import org.eclipse.angus.mail.util.BASE64DecoderStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Base64PartStream: all of the content is read, or as much as is intact")
class Base64PartStreamTest {

    /** What a line break of a mail and its blanks may look like. */
    private static final List<String> LINE_BREAKS = List.of("\r\n", "\n", " \r\n", "\r\n\t");

    private static final String NO_BREAK_SPACE = Character.toString(0xA0);

    private record Read(byte[] content, int damage) {
        String text() {
            return new String(content, StandardCharsets.UTF_8);
        }
    }

    private static Read read(String encoded) throws Exception {
        int[] damage = new int[1];
        byte[] bytes = encoded.getBytes(StandardCharsets.ISO_8859_1);
        try (InputStream in = new Base64PartStream(() -> new ByteArrayInputStream(bytes), () -> damage[0]++)) {
            return new Read(in.readAllBytes(), damage[0]);
        }
    }

    /**
     * What the mail library makes of it; it refuses what does not come out even.
     */
    private static byte[] library(String encoded) throws IOException {
        try (InputStream in = new BASE64DecoderStream(new ByteArrayInputStream(encoded.getBytes(StandardCharsets.ISO_8859_1)))) {
            return in.readAllBytes();
        }
    }

    private static void assertReadLikeTheLibrary(byte[] content, String encoded) throws Exception {
        assertArrayEquals(content, library(encoded), encoded);
        Read read = read(encoded);
        assertArrayEquals(content, read.content(), encoded);
        assertEquals(0, read.damage(), encoded);
    }

    private static byte[] random(Random random, int size) {
        byte[] content = new byte[size];
        random.nextBytes(content);
        return content;
    }

    private static String lines(String encoded, int length, String lineBreak) {
        StringBuilder lines = new StringBuilder();
        for (int from = 0; from < encoded.length(); from += length) {
            lines.append(encoded, from, Math.min(encoded.length(), from + length)).append(lineBreak);
        }
        return lines.toString();
    }

    @Test
    @DisplayName("intact content is what the mail library makes of it, however the lines are cut")
    void intact() throws Exception {
        Random random = new Random(64);
        for (int size : new int[]{0, 1, 2, 3, 4, 5, 56, 57, 58, 1_000, 8_191, 8_192, 8_193, 100_000}) {
            byte[] content = random(random, size);
            String encoded = Base64.getEncoder().encodeToString(content);
            for (int length : new int[]{4, 60, 75, 76, 77, 998, 1_000_000}) {
                for (String lineBreak : LINE_BREAKS) {
                    assertReadLikeTheLibrary(content, lines(encoded, length, lineBreak) + "\r\n");
                }
            }
        }
        byte[] content = random(random, 301);
        for (int length = 1; length <= 100; length++) {
            assertReadLikeTheLibrary(content, lines(Base64.getEncoder().encodeToString(content), length, "\r\n"));
        }
    }

    @Test
    @DisplayName("byte by byte the content is the same")
    void byteByByte() throws Exception {
        byte[] content = "Grüße aus Wien, bis morgen!".getBytes(StandardCharsets.UTF_8);
        try (InputStream in = new Base64PartStream(() -> new ByteArrayInputStream(Base64.getEncoder().encode(content)), () -> {
            throw new AssertionError("not damaged");
        })) {
            for (byte expected : content) {
                assertEquals(expected & 0xFF, in.read());
            }
            assertEquals(-1, in.read());
            assertEquals(-1, in.read());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // blanks between groups, within a group, around line breaks
            "SGFs bG8g V2Vs dCE=", "SGFsb G8gV 2VsdCE=", "SGFsbG8gV2 VsdCE=", "SGFsb\\r\\n  G8gV2VsdCE=", "SGFsb \\nG8gV2VsdCE=",
            "  SGFsbG8gV2VsdCE=  ",
            // a non-breaking space, in ISO 8859 and in UTF-8, another character between
            // groups or within one
            "SGFsbG8g\\xA0V2VsdCE=", "SGFsbG8g\\xC2\\xA0V2VsdCE=", "SGFsb\\xC2\\xA0G8gV2VsdCE=", "SGFsbG8g*V2VsdCE=", "SGFsbG8*gV2VsdCE=",
            "SGF*sbG*8gV2V*sdCE=", "SGFsbG8§gV2VsdCE=",
            "SGFsbG8\\xC2\\xA7gV2VsdCE=", "\\xEF\\xBB\\xBFSGFsbG8gV2VsdCE=",
            // at the ends of lines, as some servers mark where they cut a long one, and in
            // front of them
            "SGFsb!\\r\\n G8gV2!\\r\\n VsdCE=", "SA=!\\r\\n =YWxsbyBXZWx0IQ=!\\r\\n =", "> SGFsb\\n> G8gV2\\n> VsdCE=",
            // behind the end: control characters, blanks, signs
            "SGFsbG8gV2VsdCE=\\0\\0", "SGFsbG8gV2VsdCE=\\r\\n.\\r\\n", "SGFsbG8gV2VsdCE=\\n--\\n", "SGFsbG8gV2VsdCE=\\n\\xA0",
            // bits of the last group that no byte uses, not zero
            "SGFsbG8gV2VsdCF=",
            // padding in the middle: content encoded piece by piece
            "SGFsbG8=\\r\\nIFdlbHQh\\r\\n", "SA==YWxsbw==IA==V2VsdCE=", "SGE=\\r\\nbGxv\\r\\nIA==\\r\\nV2Vs\\r\\ndCE=\\r\\n",
            "SGFsbG8=\\0\\0\\nIFdl bHQh\\0"})
    @DisplayName("content with something odd in it is read whole, as the mail library reads it")
    void odd(String encoded) throws Exception {
        assertReadLikeTheLibrary("Hallo Welt!".getBytes(StandardCharsets.US_ASCII), unescape(encoded));
    }

    @Test
    @DisplayName("generated: pieces of any size, blanks anywhere in the first one, stray characters between groups")
    void generatedOdd() throws Exception {
        Random random = new Random(4648);
        for (int i = 0; i < 3_000; i++) {
            byte[] content = random(random, 1 + random.nextInt(400));
            StringBuilder encoded = new StringBuilder();
            int from = 0;
            while (from < content.length) {
                int to = random.nextInt(3) == 0 ? content.length : Math.min(content.length, from + 1 + random.nextInt(90));
                String piece = Base64.getEncoder().encodeToString(Arrays.copyOfRange(content, from, to));
                for (int at = 0; at < piece.length(); at++) {
                    if (at % 4 == 0 && random.nextInt(20) == 0) {
                        encoded.append(from == 0 && random.nextBoolean() ? "*" : NO_BREAK_SPACE);
                    } else if (from == 0 && at > 0 && random.nextInt(20) == 0) {
                        encoded.append(' ');
                    }
                    encoded.append(piece.charAt(at));
                    if (at % 76 == 75) {
                        encoded.append(LINE_BREAKS.get(random.nextInt(LINE_BREAKS.size())));
                    }
                }
                encoded.append(LINE_BREAKS.get(random.nextInt(LINE_BREAKS.size())));
                from = to;
            }
            assertReadLikeTheLibrary(content, encoded.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SGFsbG8gV2VsdCE", "SGFsbG8gV2VsdCE==", "SGFsbG8gV2VsdCE=\\n=\\n\\n", "SGFsbG8gV2VsdCE\\0", "SGFsbG8gV2VsdCE\\n-- \\n"})
    @DisplayName("not damaged: padding left out or too much of it, which the mail library refuses")
    void tolerated(String encoded) throws Exception {
        Read read = read(unescape(encoded));

        assertEquals("Hallo Welt!", read.text());
        assertEquals(0, read.damage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', ignoreLeadingAndTrailingWhitespace = false, value = {
            // text behind the padding, whether or not it would come out even
            "SGFsbG8gV2VsdCE=\\n-- \\nThe list|Hallo Welt!", "SGFsbG8gV2VsdCE=\\nThe lists|Hallo Welt!", "SGFsbG8gV2VsdCE=\\nThe list|Hallo Welt!",
            "SGFsbG8gV2VsdCE=\\n____\\nBest\\nJohn|Hallo Welt!", "SGFsbG8gV2VsdCE=\\n\\xCF\\xF0\\xE8|Hallo Welt!",
            // without padding, behind a line of signs
            "SGFsbG8gV2VsdC4u\\n____\\nThe list|Hallo Welt..", "SGFsbG8gV2VsdC4u\\n-- \\nThe lists|Hallo Welt..",
            "SGFs bG8gV2 VsdC4u\\n____\\nThe lists|Hallo Welt..", "SGFs\\xA0bG8gV2VsdC4u\\n-- \\nBest\\nJohn|Hallo Welt..",
            // without a line of signs: a sentence with a comma or a stop within a group,
            // even or not
            "SGFsbG8gV2VsdC4u\\nThe list, as you know, is here.|Hallo Welt..N\\x17",
            "SGFsbG8gV2VsdC4u\\nThe lists, as you know, are here.|Hallo Welt..N\\x17",
            // a damaged second piece
            "SGFsbG8=\\nIFds*HQh|Hallo", "SGFsbG8=\\nIFdlbHQ|Hallo",
            // a character lost, or replaced by another one or by a blank
            "SGFsbG8gV2VsdE=|Hallo Welt", "SGFsbG8gV2VsdA=|Hallo Welt", "SGFsbG8*V2VsdCE=|Hallo", "SGFs*G8gV2VsdCE=|Hal", "SGFsbG8gV2 sdCE=|Hallo W",
            // it breaks off within a group
            "SGFsbG8gV2VsdC4uS|Hallo Welt..", "SGFsbG8gV2VsdCE!|Hallo Welt!", "SGFsbG8gV2VsdC5|Hallo Welt.",
            // it is not base64 at all
            "?|''", "\\xCF\\xF0\\xE8|''", "S=|''"})
    @DisplayName("damaged, or followed by text: read up to there, and reported once")
    void damaged(String encoded, String expected) throws Exception {
        Read read = read(unescape(encoded));

        assertEquals(unescape(expected), read.text());
        assertEquals(1, read.damage());
    }

    @Test
    @DisplayName("whatever character is replaced, nothing behind it is decoded; in place of a line break it does no harm")
    void nothingBehindTheDamage() throws Exception {
        byte[] content = random(new Random(1), 300);
        String encoded = Base64.getMimeEncoder().encodeToString(content);
        for (int at = 0; at < encoded.length(); at++) {
            Read read = read(encoded.substring(0, at) + '%' + encoded.substring(at + 1));

            if (Character.isWhitespace(encoded.charAt(at))) {
                assertEquals(0, read.damage(), "at " + at);
                assertArrayEquals(content, read.content(), "at " + at);
                continue;
            }
            assertEquals(1, read.damage(), "at " + at);
            assertTrue(read.content().length < content.length);
            assertArrayEquals(Arrays.copyOf(content, read.content().length), read.content(), "at " + at);
        }
    }

    @Test
    @DisplayName("each character is read at most twice, however many pieces and stray characters there are")
    void readsAtMostTwice() throws Exception {
        String odd = ("SGFs" + NO_BREAK_SPACE + "bG8g*V2Vs bG 8g\r\n").repeat(20_000);
        for (String encoded : List.of("SGFs bG8*g\n".repeat(20_000), "SA==\r\n".repeat(50_000), "SGFs*bG8=\n".repeat(50_000), odd, odd + "x",
                "SA==\n" + odd, "*".repeat(300_000),
                "SGFs\n*\n".repeat(50_000), "=\n".repeat(150_000), "SGFs\n" + "_".repeat(300_000) + "\nThe list")) {
            byte[] bytes = encoded.getBytes(StandardCharsets.ISO_8859_1);
            long[] taken = new long[2];
            Base64PartStream.Source source = () -> {
                taken[0]++;
                return new FilterInputStream(new ByteArrayInputStream(bytes)) {
                    @Override
                    public int read(byte[] target, int offset, int length) throws IOException {
                        int count = super.read(target, offset, length);
                        taken[1] += Math.max(0, count);
                        return count;
                    }
                };
            };
            try (InputStream in = new Base64PartStream(source, () -> {
            })) {
                in.readAllBytes();
            }
            assertTrue(taken[0] <= 2, "opened " + taken[0]);
            assertTrue(taken[1] <= 2L * bytes.length, "read " + taken[1] + " of " + bytes.length);
        }
    }

    /** {@code \n}, {@code \r}, {@code \0} and {@code \xNN} (one byte). */
    private static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            switch (text.charAt(++i)) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case '0' -> out.append('\0');
                case 'x' -> {
                    out.append((char) Integer.parseInt(text, i + 1, i + 3, 16));
                    i += 2;
                }
                default -> throw new IllegalArgumentException(text);
            }
        }
        return out.toString();
    }
}
