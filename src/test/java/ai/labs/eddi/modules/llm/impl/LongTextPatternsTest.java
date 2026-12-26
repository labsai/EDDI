/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.SelectorText;
import ai.labs.eddi.modules.rag.RagFailures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The patterns that read text EDDI did not write — a model's answer, a
 * provider's error — finish on a long one, and match on ordinary text what the
 * plainer spelling of each matches.
 */
@DisplayName("Patterns over long texts")
class LongTextPatternsTest {

    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final String SCHEME_LIKE = "a.".repeat(200_000);

    private static final Pattern PLAIN_NUMBER = Pattern.compile("(?:(?<![\\p{L}\\p{N}])-)?\\d+(?:[.,]\\d+)*%?");
    private static final Pattern PLAIN_URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://\\S+");
    private static final Pattern PLAIN_USERINFO = Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)[^/\\s]+@");
    private static final Pattern PLAIN_QUERY = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.-]*://[^\\s?#]*)[?#]\\S*");

    @Test
    @DisplayName("numbers: a very long dotted number is one number")
    void longNumber() {
        String number = "1" + ".1".repeat(100_000);
        assertEquals(Set.of(number), assertTimeoutPreemptively(LIMIT, () -> SummaryCitations.numbers("see " + number + " there")));
    }

    @Test
    @DisplayName("document part names: a very long unit label is still a unit")
    void longUnit() {
        String unit = "u1" + ".1".repeat(100_000);
        var parsed = assertTimeoutPreemptively(LIMIT, () -> SelectorText.parse("report.pdf#" + unit, List.of()));
        assertEquals("report.pdf", parsed.name());
        assertEquals(unit, parsed.unit());
    }

    @Test
    @DisplayName("error messages: a long text without a URL is cut in time, and a URL behind it is not shown")
    void longErrorMessage() {
        String shown = assertTimeoutPreemptively(LIMIT, () -> LlmFallbackHandler.sanitizeMessage(SCHEME_LIKE + " https://host.example/x?key=v"));
        assertFalse(shown.contains("host.example"), shown);
        assertEquals("[url]", LlmFallbackHandler.sanitizeMessage("https://host.example/x?key=v"));
        // glued to a longer word than any scheme has
        assertFalse(LlmFallbackHandler.sanitizeMessage("x".repeat(60) + "https://host.example/x").contains("host.example"));
    }

    @Test
    @DisplayName("tool failures: a long text without a URL loses nothing, and userinfo behind it is dropped")
    void longToolFailure() {
        assertEquals(SCHEME_LIKE + " https://host/x",
                assertTimeoutPreemptively(LIMIT, () -> HttpCallToolsProvider.stripUserInfo(SCHEME_LIKE + " https://u:p@host/x")));
    }

    @Test
    @DisplayName("vector store failures: many addresses without a query are scrubbed in time")
    void longVectorStoreFailure() {
        String text = SCHEME_LIKE + "a://".repeat(50_000);
        assertEquals(text + " http://h/x", assertTimeoutPreemptively(LIMIT, () -> RagFailures.scrub(text + " http://u:p@h/x?api_key=1#f")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "plain words only", "Total 1,234.50 or -3% and v1.2.3, 7. Then 8,", "a-5 b -5 (12%) 1..2 3,,4",
            "GET https://user:p@ss@host.example:8443/a/b?q=1#frag failed", "see http://h.example.", "ftp+x.y-z://u@h, HTTPS://H/?x and mailto:a@b",
            "(https://a.example/x) <wss://b.example?y>", "two http://a/b?c http://d@e/f#g", "a.b.http://x@y/z", "://nothing /path?q=1 a@b"})
    @DisplayName("ordinary text: the same matches as the plain patterns")
    void ordinaryTextUnchanged(String text) {
        assertEquals(PLAIN_NUMBER.matcher(text).results().map(m -> m.group()).distinct().toList(), List.copyOf(SummaryCitations.numbers(text)));
        assertEquals(PLAIN_URL.matcher(text).replaceAll("[url]").replaceAll("\\s+", " ").trim(), LlmFallbackHandler.sanitizeMessage(text));
        assertEquals(PLAIN_USERINFO.matcher(text).replaceAll("$1"), HttpCallToolsProvider.stripUserInfo(text));
        String withoutUserinfo = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.-]*://)[^/\\s@?#]*@").matcher(text).replaceAll("$1");
        assertEquals(PLAIN_QUERY.matcher(withoutUserinfo).replaceAll("$1"), RagFailures.scrub(text));
    }
}
