/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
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
    @DisplayName("the token after an authentication scheme is found on its own")
    void schemeAndToken() {
        var index = CredentialValueIndex.of(List.of("Bearer opq7-token-9"));
        assertEquals("k <REDACTED>", CredentialValueIndex.scrub("k opq7-token-9", index));
        assertEquals("k <REDACTED>", CredentialValueIndex.scrub("k Bearer opq7-token-9", index));
    }

    @Test
    @DisplayName("values are evicted to stay within the memory bound, and leave nothing behind in the index")
    void memoryBound() {
        long bound = 1024 * 1024;
        var index = new CredentialValueIndex(bound, null, false);
        String padding = "\"&<>/'".repeat(1_300);
        for (int i = 0; i < 2_000; i++) {
            index.add(i + padding, null);
        }
        assertTrue(index.bytes() <= bound, "in use: " + index.bytes());
        assertTrue(index.bytes() > 0);

        var none = new CredentialValueIndex(0, null, false);
        none.add("value-number-1", null);
        assertEquals("value-number-1", CredentialValueIndex.scrub("value-number-1", none));
        assertEquals(0, none.largestBucket());
    }

    @Test
    @DisplayName("a value is kept until its last owner is forgotten")
    void owners() {
        var index = new CredentialValueIndex(1024 * 1024, null, false);
        index.add("value-number-1", "a");
        index.add("value-number-1", "b");
        index.forget("a");
        assertEquals("<REDACTED>", CredentialValueIndex.scrub("value-number-1", index));
        index.forget("b");
        assertEquals("value-number-1", CredentialValueIndex.scrub("value-number-1", index));
        assertEquals(0, index.largestBucket());
    }

    @Test
    @DisplayName("an idle value expires although nothing touches the set")
    void expiry() throws Exception {
        var index = new CredentialValueIndex(1024 * 1024, Duration.ofMillis(200), false);
        index.add("value-number-1", null);
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!CredentialValueIndex.scrub("value-number-1", index).equals("value-number-1") && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertEquals("value-number-1", CredentialValueIndex.scrub("value-number-1", index));
    }

    @Test
    @DisplayName("the work per character stays bounded, also for values that share their beginning or ending")
    void costIsBounded() {
        for (String shape : List.of("https://hooks.example.com/%s-unique", "%s/the-same-long-ending", "the-same-start/%s/the-same-end")) {
            List<String> values = IntStream.range(0, 5_000).mapToObj(i -> shape.formatted(Integer.toHexString(i * 7_919) + "-" + (100_000 + i)))
                    .toList();
            var many = CredentialValueIndex.of(values);

            assertTrue(many.largestBucket() <= CredentialValueIndex.MAX_BUCKET, "largest bucket: " + many.largestBucket());
            long found = values.stream().filter(value -> CredentialValueIndex.scrub("k " + value, many).equals("k <REDACTED>")).count();
            assertEquals(values.size(), found, "and no value is given up for it: " + shape);
        }
    }
}
