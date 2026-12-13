/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The indent of a list item is output too.
 *
 * <p>
 * Every item was written behind four spaces per nesting level, up to about 198
 * levels, and the indent was charged to no budget: an empty list item of four
 * input bytes cost about 800 output characters, so a few megabytes of nested
 * lists built several hundred megabytes (the mail parser converts with no
 * character cap) before anything was truncated.
 */
class HtmlToMarkdownConverterListIndentTest {

    private final HtmlToMarkdownConverter converter = new HtmlToMarkdownConverter();

    @Test
    @DisplayName("items deep in nested lists cost a small multiple of their input, not 800 characters each")
    void deepItemsDoNotAmplify() {
        String html = "<ul><li>a".repeat(198) + "<li>x".repeat(20_000);

        String out = converter.convertMail(html, Integer.MAX_VALUE);

        assertTrue(out.length() < 10L * html.length(), "output " + out.length() + " for " + html.length() + " input characters");
        assertEquals(20_000, out.split("x", -1).length - 1, "the items themselves are all still there");
    }

    @Test
    @DisplayName("empty items render nothing")
    void emptyItemsAreDropped() {
        String html = "<ul><li>".repeat(198) + "<li>".repeat(20_000);

        String out = converter.convertMail(html, Integer.MAX_VALUE);

        assertTrue(out.length() < html.length(), "output " + out.length() + " for " + html.length() + " input characters");
        assertEquals(
                "- first\n- third",
                converter.convert("<html><body><ul><li>first</li><li></li><li> </li><li>third</li></ul></body></html>", null, 0).trim());
    }

    @Test
    @DisplayName("ordinary nesting keeps its indentation, and numbering skips nothing")
    void ordinaryNestingIsKept() {
        String html = "<html><body><ol><li>one<ul><li>a<ul><li>deep</li></ul></li></ul></li><li></li><li>three</li></ol></body></html>";

        String out = converter.convert(html, null, 0);

        assertTrue(out.contains("1. one\n    - a\n        - deep"), out);
        assertTrue(out.contains("3. three"), "an empty item keeps its number, as a browser shows it: " + out);
    }

    @Test
    @DisplayName("dropped empty items spend no budget: the content after them is still reached under a small cap")
    void emptyItemsDoNotSpendTheBudget() {
        // 20,000 empty items: their prefixes alone are far past what a cap of 1,000
        // allows.
        String html = "<html><body><ul>" + "<li></li>".repeat(20_000) + "</ul><p>The answer is here.</p></body></html>";

        String out = converter.convert(html, null, 1_000);

        assertTrue(out.contains("The answer is here."), out);
    }

    @Test
    @DisplayName("a definition list whose terms are grouped in div keeps its terms and definitions")
    void groupedDefinitionListIsKept() {
        String out = converter.convert("<main><dl><div><dt>SLA</dt><dd>99.9% uptime</dd></div><dt>RPO</dt><dd>1 hour</dd></dl></main>", null, 0);

        assertTrue(out.contains("**SLA**") && out.contains("uptime"), out);
        assertTrue(out.contains("**RPO**") && out.contains(": 1 hour"), out);
    }
}
