/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CredentialValueIndex")
class CredentialValueIndexTest {

    @Test
    @DisplayName("a text without any value is returned as it is")
    void untouched() {
        String text = "nothing to see";
        assertSame(text, CredentialValueIndex.scrub(text, CredentialValueIndex.of(List.of("secret-value-1"))));
        assertSame(text, CredentialValueIndex.scrub(text, CredentialValueIndex.of(List.of())));
    }

    @Test
    @DisplayName("contained and overlapping values leave no fragment, also across two indexes")
    void overlapping() {
        var inner = CredentialValueIndex.of(List.of("middle-part-1"));
        var outer = CredentialValueIndex.of(List.of("start-middle-part-1-end"));
        assertEquals("a <REDACTED> b", CredentialValueIndex.scrub("a start-middle-part-1-end b", inner, outer));

        var overlapping = CredentialValueIndex.of(List.of("abcdefgh12", "gh12ijklmn"));
        assertEquals("<REDACTED>", CredentialValueIndex.scrub("abcdefgh12ijklmn", overlapping));
    }

    @Test
    @DisplayName("every occurrence goes, at the edges and next to each other")
    void everyOccurrence() {
        var index = CredentialValueIndex.of(List.of("value-123"));
        assertEquals("<REDACTED><REDACTED> x <REDACTED>", CredentialValueIndex.scrub("value-123value-123 x value-123", index));
    }

    @Test
    @DisplayName("a value is found as a call site's sanitize() leaves it, and without its surrounding whitespace")
    void sanitizedAndStripped() {
        var index = CredentialValueIndex.of(List.of("line-one-1\nline-two-2", "pasted-key-3\n"));
        assertEquals("k <REDACTED>", CredentialValueIndex.scrub("k line-one-1_line-two-2", index));
        assertEquals("k <REDACTED>!", CredentialValueIndex.scrub("k pasted-key-3!", index));
    }

    @Test
    @DisplayName("an evicted value is dropped without taking along what another value shares with it")
    void eviction() {
        var index = new CredentialValueIndex(1, null);
        for (int i = 0; i < 50; i++) {
            index.add("value-number-" + (1000 + i));
        }
        long kept = 0;
        for (int i = 0; i < 50; i++) {
            String value = "value-number-" + (1000 + i);
            kept += CredentialValueIndex.scrub(value, index).equals(value) ? 0 : 1;
        }
        assertEquals(1, kept, "bounded to one value, and nothing of the evicted ones is left in the index");
    }

    @Test
    @DisplayName("the work per character does not grow with the number of secrets")
    void costIsBounded() {
        var many = CredentialValueIndex.of(IntStream.range(0, 5_000)
                .mapToObj(i -> "https://hooks.example.com/" + Integer.toHexString(i * 7_919) + "-" + (100_000 + i)).toList());
        String text = "see https://hooks.example.com/ for details. ".repeat(5_000);

        assertSame(text, CredentialValueIndex.scrub(text, many));
        // One lookup per character, then at most this many comparisons: the spellings
        // of a secret, not the secrets, even though all of them start alike.
        assertTrue(many.largestBucket() < 100, "largest bucket: " + many.largestBucket());
    }
}
