/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeUtility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("HeaderFolding")
class HeaderFoldingTest {

    /** Everything unfolding looks at, and one character it does not. */
    private static final char[] ALPHABET = {'a', ' ', '\t', '\r', '\n', '\\'};

    @Test
    @DisplayName("every value of up to seven characters unfolds as in the mail library")
    void sameAsTheLibraryOnAllShortValues() {
        for (int length = 0; length <= 7; length++) {
            int[] digits = new int[length];
            char[] value = new char[length];
            Arrays.fill(value, ALPHABET[0]);
            while (true) {
                assertSameAsLibrary(new String(value));
                int position = 0;
                while (position < length && ++digits[position] == ALPHABET.length) {
                    digits[position] = 0;
                    value[position++] = ALPHABET[0];
                }
                if (position == length) {
                    break;
                }
                value[position] = ALPHABET[digits[position]];
            }
        }
    }

    @Test
    @DisplayName("generated long values unfold as in the mail library")
    void sameAsTheLibraryOnLongValues() {
        Random random = new Random(20261222);
        String[] pieces = {"\r\n ", "\r\n\t", "\n ", "\r ", "\r\n", "\\\r\n ", "\\\\\r\n ", "\\", " ", "word", "=?utf-8?Q?a?=", "<a@example.com>,",
                "\"q\\\"q\"", "(c)", "; boundary=\"b\""};
        for (int i = 0; i < 5_000; i++) {
            StringBuilder value = new StringBuilder();
            int count = random.nextInt(200);
            for (int j = 0; j < count; j++) {
                value.append(pieces[random.nextInt(pieces.length)]);
            }
            assertSameAsLibrary(value.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain; charset=utf-8", "multipart/mixed;\r\n\tboundary=\"----=_NextPart_000_0001\"",
            "<a@example.com>\r\n <b@example.com>\r\n <c@example.com>", "=?utf-8?B?w4RwZmVs?=\r\n =?utf-8?B?IHVuZA==?=",
            "\"Doe, Jane\" <jane@example.com>,\r\n John <john@example.com>\r\n", "\r\n (a comment)\r\n text"})
    @DisplayName("headers as mailers write them unfold as in the mail library")
    void sameAsTheLibraryOnRealHeaders(String value) {
        assertSameAsLibrary(value);
    }

    private static void assertSameAsLibrary(String value) {
        assertEquals(MimeUtility.unfold(value), HeaderFolding.unfold(value), () -> "for " + escaped(value));
    }

    private static String escaped(String value) {
        return value.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
    }

    @Test
    @DisplayName("a header is unfolded in one pass, however often it is folded")
    void linear() {
        String folded = "a" + "\r\n b".repeat(500_000);

        assertEquals("a" + " b".repeat(500_000), assertTimeoutPreemptively(Duration.ofSeconds(5), () -> HeaderFolding.unfold(folded)));
    }

    @Test
    @DisplayName("a single line reads as the same addresses, and holds no line break")
    void singleLine() throws Exception {
        for (String value : List.of("Jane <jane@example.com>,\r\n john@example.com", "\"Doe,\\\r\n Jane\" <jane@example.com>", "a@example.com\r\n",
                "a@example.com,\r\nb@example.com")) {
            String line = HeaderFolding.toSingleLine(value);

            assertEquals(-1, line.indexOf('\r'));
            assertEquals(-1, line.indexOf('\n'));
            assertEquals(addresses(value), addresses(line));
        }
    }

    private static List<String> addresses(String value) throws Exception {
        return Arrays.stream(InternetAddress.parseHeader(value, false)).map(InternetAddress::getAddress).toList();
    }
}
