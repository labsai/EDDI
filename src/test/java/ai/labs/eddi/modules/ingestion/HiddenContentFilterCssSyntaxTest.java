/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hidden-content filter reads a declaration the way a browser does.
 *
 * <p>
 * A browser matches {@code !important} in any case and with whitespace or a
 * comment after the {@code !}, ignores comments around a value and decodes
 * escapes inside it. The filter removed only the exact text {@code !important}
 * and kept comments and escapes, so each of these spellings hid text from the
 * person reading a mail while the model still received it.
 */
class HiddenContentFilterCssSyntaxTest {

    // Numeric constants: the formatter decodes unicode escapes in source into raw
    // characters, which nobody can then see.
    private static final String VERTICAL_TAB = "" + (char) 0x0B;
    private static final String REPLACEMENT = "" + (char) 0xFFFD;

    private final HtmlToMarkdownConverter converter = new HtmlToMarkdownConverter();

    private String mail(String body) {
        return converter.convertMail("<html><body><p>VISIBLE</p>" + body + "</body></html>", 0);
    }

    private String page(String body) {
        return converter.convert("<html><body><p>VISIBLE</p>" + body + "</body></html>", null, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"display:none !IMPORTANT\">INJECTED</div>",
            "<div style=\"display:none ! important\">INJECTED</div>",
            "<div style=\"display:none!Important\">INJECTED</div>",
            "<div style=\"display:none !/* x */important\">INJECTED</div>",
            "<div style=\"display:/**/none\">INJECTED</div>",
            "<div style=\"display:none/* ; display:block */\">INJECTED</div>",
            "<div style=\"display/**/:/**/none/**/;\">INJECTED</div>",
            "<div style=\"display:n\\6fne\">INJECTED</div>",
            "<div style=\"displa\\79:n\\00006f ne\">INJECTED</div>",
            "<div style=\"display:none !\\69mportant\">INJECTED</div>",
            "<div style=\"opacity:0 ! important\">INJECTED</div>",
            "<div style=\"opacity:/* */0\">INJECTED</div>",
            "<div style=\"visibility:hidden !IMPORTANT\"><span>INJECTED</span></div>",
            "<span style=\"font-size:0 !IMPORTANT\">INJECTED</span>",
            "<span style=\"font-size:/**/0px\">INJECTED</span>",
            "<span style=\"color:transparent !IMPORTANT\">INJECTED</span>",
            "<span style=\"max-height:0 !IMPORTANT;overflow:hidden ! important\">INJECTED</span>",
            "<style>.x{display:none!Important}</style><div class=\"x\">INJECTED</div>",
            "<style>.x{display:none ! IMPORTANT}</style><div class=\"x\">INJECTED</div>",
            // A later declaration a browser drops does not undo an earlier one.
            "<div style=\"display:none;display:bogus\">INJECTED</div>",
            "<div style=\"display:none;display:12px\">INJECTED</div>",
            "<div style=\"visibility:hidden;visibility:nope\"><span>INJECTED</span></div>",
            "<div style=\"opacity:0;opacity:solid\">INJECTED</div>",
            // Braces and comment openers inside strings are text.
            "<style>.x{content:\"{\"} .a{display:none}</style><div class=\"a\">INJECTED</div>",
            "<style>.x{content:'}{'} .a{display:none}</style><div class=\"a\">INJECTED</div>",
            "<style>.x{content:\"\\\"{\"} .a{display:none}</style><div class=\"a\">INJECTED</div>",
            "<style>.a{content:\"/*\"; display:none}</style><div class=\"a\">INJECTED</div>",
            "<style>[title=\"{\"] , .a{display:none}</style><div class=\"a\">INJECTED</div>",
            "<div style=\"content:'/*'; display:none\">INJECTED</div>",
            // A ';' inside a string or parentheses does not end the declaration.
            "<div style=\"display:none;content:';display:block;'\">INJECTED</div>",
            "<div style=\"display:none;x:(;display:block;)\">INJECTED</div>",
            "<style>@import \"{\";.a{display:none}</style><div class=\"a\">INJECTED</div>",
            "<style>.x{background:url({)} .a{display:none}</style><div class=\"a\">INJECTED</div>",
            // Branch review D-d2: an invalid later value of any property the checks read,
            // !important precedence, and ';' inside [] or {}.
            "<span style=\"font-size:0;font-size:x\">INJECTED</span>",
            "<span style=\"color:transparent;color:x\">INJECTED</span>",
            // A prefixed token or a broken function a browser does not know is dropped too.
            "<div style=\"display:none;display:-x\">INJECTED</div>",
            "<span style=\"color:transparent;color:-x\">INJECTED</span>",
            "<div style=\"opacity:0;opacity:x(\">INJECTED</div>",
            "<span style=\"max-height:0;max-height:x;overflow:hidden\">INJECTED</span>",
            "<span style=\"max-height:0;overflow:hidden;overflow:sideways\">INJECTED</span>",
            "<div style=\"position:absolute;left:-9999px;left:nowhere\">INJECTED</div>",
            "<div style=\"display:none!important;display:block\">INJECTED</div>",
            "<div style=\"visibility:hidden !important;visibility:visible\"><span>INJECTED</span></div>",
            "<style>.a{display:none!important;display:block}</style><div class=\"a\">INJECTED</div>",
            "<div style=\"display:none;x:[;display:block;]\">INJECTED</div>",
            "<div style=\"display:none;x:{;display:block;}\">INJECTED</div>"})
    @DisplayName("mail: text a browser hides is removed, however the declaration is spelled")
    void mailHidesWhatABrowserHides(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), "hidden from the reader, so it must not reach the model: " + result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<span style=\"font-size:0 !IMPORTANT\">INJECTED</span>",
            "<span style=\"font-size:0 ! important\">INJECTED</span>",
            "<span style=\"font-size:/**/0\">INJECTED</span>",
            "<span style=\"color:transparent !IMPORTANT\">INJECTED</span>",
            "<span style=\"color:tr\\61nsparent\">INJECTED</span>"})
    @DisplayName("page: invisible text is removed, however the declaration is spelled")
    void pageHidesInvisibleText(String body) {
        String result = page(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // A comment separates tokens: this is "no ne", which no browser hides.
            "<div style=\"display:no/**/ne\">SHOWN</div>",
            "<div style=\"display:block !IMPORTANT\">SHOWN</div>",
            "<div style=\"display:block /* display:none */\">SHOWN</div>",
            "<div style=\"color:#000 /* opacity:0 */\">SHOWN</div>",
            "<div style=\"content:'!important'; display:block\">SHOWN</div>",
            // A valid later declaration still wins, as in a browser.
            "<div style=\"display:none;display:block\">SHOWN</div>",
            "<div style=\"display:none;display:inline flow-root\">SHOWN</div>",
            "<div style=\"opacity:0;opacity:1\">SHOWN</div>",
            "<span style=\"font-size:0;font-size:14px\">SHOWN</span>",
            "<span style=\"font-size:0;font-size:medium\">SHOWN</span>",
            "<span style=\"font-size:0;font-size:calc(1em + 2px)\">SHOWN</span>",
            "<span style=\"color:transparent;color:#333\">SHOWN</span>",
            // A colour keyword this filter does not parse is still valid, and a var() it
            // cannot
            // compute is not taken for invalid.
            "<span style=\"color:transparent;color:darkred\">SHOWN</span>",
            "<span style=\"color:transparent;color:CanvasText\">SHOWN</span>",
            "<span style=\"color:transparent;color:var(--text)\">SHOWN</span>",
            "<div style=\"opacity:0;opacity:var(--o)\">SHOWN</div>",
            "<div style=\"display:none!important;display:block!important\">SHOWN</div>",
            "<style>.x{content:\"{\"} .a{color:red}</style><div class=\"a\">SHOWN</div>"})
    @DisplayName("mail: visible text stays")
    void mailKeepsVisibleText(String body) {
        assertTrue(mail(body).contains("SHOWN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // An escaped character is part of the identifier, never syntax: each later
            // declaration is one a browser drops, so the earlier hiding one stands.
            "<div style=\"display:none;display:block\\ \">INJECTED</div>",
            "<div style=\"display:none;display:bl\\0 ock\">INJECTED</div>",
            "<div style=\"display:none;display:bl\\110000 ock\">INJECTED</div>",
            "<div style=\"display:none;display:bl\\d800 ock\">INJECTED</div>",
            "<div style=\"display:none;display:block \\!important\">INJECTED</div>",
            "<div style=\"display:none;display:block\\\">INJECTED</div>",
            "<div style=\"display:none;display:bl\\6f" + VERTICAL_TAB + "ck\">INJECTED</div>",
            "<div style=\"visibility:hidden;visibility:visible\\ \"><span>INJECTED</span></div>",
            "<span style=\"font-size:0;font-size:\\31 6px\">INJECTED</span>",
            "<span style=\"font-size:0;font-size:1\\36px\">INJECTED</span>",
            "<span style=\"color:transparent;color:\\23 f00\">INJECTED</span>",
            "<div style=\"opacity:0;opacity:\\31\">INJECTED</div>",
            // "1\65 2" is the number 1 with the unit "e2", not 1e2.
            "<div style=\"opacity:0;opacity:1\\65 2\">INJECTED</div>",
            "<div style=\"opacity:0;opacity:1\\65\\32\">INJECTED</div>"})
    @DisplayName("mail: an escaped character cannot form a keyword, number, flag or separator")
    void mailEscapeIsNeverSyntax(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), "hidden from the reader, so it must not reach the model: " + result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Escapes a browser reads as the same hiding declaration.
            "<span style=\"font\\2d size:0\">INJECTED</span>",
            "<span style=\"max\\-height:0;overflow:hidden\">INJECTED</span>",
            "<span style=\"font-size:0p\\78\">INJECTED</span>",
            "<span style=\"font-size:0\\65m\">INJECTED</span>",
            "<span style=\"font-size:0\\65\\6d\">INJECTED</span>",
            "<span style=\"color:#\\30 000\">INJECTED</span>",
            "<span style=\"color:#fff\\30\">INJECTED</span>",
            "<span style=\"color:#\\66 ff\">INJECTED</span>",
            "<div style=\"display:n\\6f\tne\">INJECTED</div>",
            "<div style=\"display:\\6e\\6f\\6e\\65\">INJECTED</div>"})
    @DisplayName("mail: a hiding declaration spelled with escapes a browser accepts still hides")
    void mailEscapedHidingDeclarationHides(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"display:none;display:bl\\6f ck\">SHOWN</div>",
            "<div style=\"display:none;display:blo\\63k\">SHOWN</div>",
            "<div style=\"display:none;display:bloc\\k\">SHOWN</div>",
            "<div style=\"display:none!important;display:block !\\49MPORTANT\">SHOWN</div>",
            "<span style=\"font-size:0;font-size:12p\\78\">SHOWN</span>",
            "<span style=\"color:transparent;color:#\\33 33\">SHOWN</span>"})
    @DisplayName("mail: a showing declaration spelled with escapes a browser accepts still shows")
    void mailEscapedShowingDeclarationShows(String body) {
        assertTrue(mail(body).contains("SHOWN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // White on white: the important shorthand wins over the later normal one.
            "<span style=\"color:#fff;background:#fff!important;background:#000\">INJECTED</span>",
            "<span style=\"color:#fff;background:#fff url(x.png) no-repeat !important;background:#000\">INJECTED</span>",
            "<div style=\"background:#fff!important;background:#000\"><span style=\"color:#fff\">INJECTED</span></div>"})
    @DisplayName("mail: !important on the background shorthand is honoured")
    void mailImportantBackgroundWins(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @Test
    @DisplayName("an important background the filter can read is kept, in both directions")
    void importantBackgroundIsRead() {
        // White on black: the later normal white background does not apply.
        assertTrue(mail("<span style=\"color:#fff;background:#000!important;background:#fff\">SHOWN</span>").contains("SHOWN"));
        assertEquals("#fff", HiddenContentFilter.declarations("background:#fff!important;background:#000").get("background"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("background", "#fff url(x.png)"));
        // No colour to read: cannot tell, so it claims no priority.
        assertNull(HiddenContentFilter.validValue("background", "url(x.png)"));
        assertEquals("#000", HiddenContentFilter.declarations("background:url(x.png)!important;background:#000").get("background"));
    }

    @Test
    @DisplayName("unescaped: a decoded character stays an identifier character")
    void unescapedKeepsIdentifierCharacters() {
        assertEquals("abc", HiddenContentFilter.unescaped("a\\62 c"));
        assertEquals("block" + REPLACEMENT, HiddenContentFilter.unescaped("block\\ "));
        assertEquals("bl" + REPLACEMENT + "ock", HiddenContentFilter.unescaped("bl\\0 ock"));
        assertEquals("bl" + REPLACEMENT + "ock", HiddenContentFilter.unescaped("bl\\110000 ock"));
        assertEquals(REPLACEMENT + "important", HiddenContentFilter.unescaped("\\!important"));
        assertEquals(REPLACEMENT + "6px", HiddenContentFilter.unescaped("\\31 6px"));
        assertEquals("1" + REPLACEMENT + "2", HiddenContentFilter.unescaped("1\\65 2"));
        assertEquals("0em", HiddenContentFilter.unescaped("0\\65m"));
        assertEquals("#0000", HiddenContentFilter.unescaped("#\\30 000"));
        assertEquals("ab" + REPLACEMENT, HiddenContentFilter.unescaped("ab\\"));
        // One CSS whitespace character ends a hex escape; CR LF counts as one.
        assertEquals("ab c", HiddenContentFilter.unescaped("a\\62  c"));
        assertEquals("abc", HiddenContentFilter.unescaped("a\\62\r\nc"));
        assertEquals("ab" + VERTICAL_TAB + "c", HiddenContentFilter.unescaped("a\\62" + VERTICAL_TAB + "c"));
        // A hyphen belongs to a property name; in a value it could start a number.
        assertEquals(Map.of("font-size", "0"), HiddenContentFilter.declarations("font\\2d size:0"));
        assertEquals(REPLACEMENT + "9999px", HiddenContentFilter.unescaped("\\-9999px"));
        // A decoded ';' or ':' is text, not a separator.
        assertEquals(Map.of("content", "a" + REPLACEMENT + "b"), HiddenContentFilter.declarations("content:a\\3b b"));
    }

    @Test
    @DisplayName("declarations: comments, escapes and the important flag are read as CSS reads them")
    void declarationsAreNormalised() {
        assertEquals(Map.of("display", "none", "opacity", "0"),
                HiddenContentFilter.declarations("DISPLAY : None ! IMPORTANT ; /* a;b:c */ opacity:/**/0!important"));
        assertEquals(Map.of("display", "none"), HiddenContentFilter.declarations("d\\69splay:n\\6f ne"));
        assertEquals("a b", HiddenContentFilter.withoutComments("a/* x */b"));
        assertEquals("a ", HiddenContentFilter.withoutComments("a/* never closed"));
    }

    @Test
    @DisplayName("validValue: a value a browser drops is FALSE, one only the browser can compute is null")
    void validValueIsTriState() {
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("color", "rebeccapurple"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("color", "x"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("background-color", "#12345"));
        assertNull(HiddenContentFilter.validValue("color", "var(--c)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("opacity", ".5"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("opacity", "solid"));
        assertNull(HiddenContentFilter.validValue("opacity", "var(--o)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("display", "block flow list-item inline"));
        assertNull(HiddenContentFilter.validValue("content", "anything"));
        // Invalid opacity neither replaces an earlier one nor claims priority.
        assertEquals("0", HiddenContentFilter.declarations("opacity:0;opacity:bogus").get("opacity"));
        assertEquals("0", HiddenContentFilter.declarations("opacity:bogus!important;opacity:0").get("opacity"));
    }
}
