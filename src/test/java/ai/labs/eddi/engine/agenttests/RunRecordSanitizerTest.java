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
}
