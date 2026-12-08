/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("RunRecordSanitizer")
class RunRecordSanitizerTest {

    private static RunRecordSanitizer sanitizer(String... secrets) {
        return new RunRecordSanitizer(List.of(secrets), new AtomicLong(1_000_000));
    }

    @Test
    @DisplayName("a secret that contains another is removed whole, whichever was resolved first")
    void overlappingSecretsAreRemovedWhole() {
        // The shorter one first: replaced first, it would leave "XYZ9" of the longer.
        var sanitizer = sanitizer("abcdefgh1234", "abcdefgh1234XYZ9");

        String result = sanitizer.scrub("before abcdefgh1234XYZ9 after");

        assertEquals("before " + RunRecordSanitizer.REDACTED + " after", result);
    }

    @Test
    @DisplayName("the escaped form of a longer secret that extends a shorter one is removed whole")
    void escapedFormsAreRemovedWhole() {
        var sanitizer = sanitizer("tök-Q7", "tök-Q7-long9");
        String longEscaped = "t\\u00f6k-Q7-long9";
        String shortEscaped = "t\\u00f6k-Q7";

        String result = sanitizer.scrub("a " + longEscaped + " b " + shortEscaped + " c");

        assertEquals("a " + RunRecordSanitizer.REDACTED + " b " + RunRecordSanitizer.REDACTED + " c", result);
        assertFalse(result.contains("long9"));
    }

    private static final String M = RunRecordSanitizer.REDACTED;
    private static final String BACKSLASH = String.valueOf((char) 92);

    @Test
    @DisplayName("secrets that only partly overlap are removed as one span, with nothing of either left")
    void partialOverlapLeavesNothing() {
        var sanitizer = sanitizer("abcd", "bcde");

        assertEquals(M, sanitizer.scrub("abcde"));
        assertEquals("x" + M + "y", sanitizer.scrub("xabcdey"));

        var reversed = sanitizer("bcde", "abcd");
        assertEquals(M, reversed.scrub("abcde"));
        assertEquals("x" + M + "y", reversed.scrub("xabcdey"));
    }

    @Test
    @DisplayName("a chain of overlaps across three secrets is one span")
    void chainedOverlaps() {
        var sanitizer = sanitizer("abcd", "cdef", "efgh");

        assertEquals("<" + M + ">", sanitizer.scrub("<abcdefgh>"));
    }

    @Test
    @DisplayName("touching occurrences are merged, separate ones are not")
    void adjacency() {
        var sanitizer = sanitizer("abcd", "wxyz");

        assertEquals(M, sanitizer.scrub("abcdwxyz"));
        assertEquals(M + "-" + M, sanitizer.scrub("abcd-wxyz"));
    }

    @Test
    @DisplayName("an escaped form that overlaps a raw one leaves nothing of either")
    void escapedOverlapsRaw() {
        var sanitizer = sanitizer("tök-Q7", "-Q7-tail9");
        // The first secret in its backslash-u escaped form (a backslash, then "u00f6"),
        // built from parts so the formatter cannot decode it into a raw character.
        String escaped = "t" + BACKSLASH + "u00f6k-Q7";
        String text = "[" + escaped + "-tail9]";

        String result = sanitizer.scrub(text);

        assertEquals("[" + M + "]", result);
        assertFalse(result.contains("tail9"));
    }
}
