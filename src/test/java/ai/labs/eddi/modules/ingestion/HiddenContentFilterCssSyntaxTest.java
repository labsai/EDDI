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

    @Test
    @DisplayName("declarations: comments, escapes and the important flag are read as CSS reads them")
    void declarationsAreNormalised() {
        assertEquals(Map.of("display", "none", "opacity", "0"),
                HiddenContentFilter.declarations("DISPLAY : None ! IMPORTANT ; /* a;b:c */ opacity:/**/0!important"));
        assertEquals(Map.of("display", "none"), HiddenContentFilter.declarations("d\\69splay:n\\6f ne"));
        // A decoded ';' or ':' is text, not a separator.
        assertEquals(Map.of("content", "a;b"), HiddenContentFilter.declarations("content:a\\3b b"));
        assertEquals("a b", HiddenContentFilter.withoutComments("a/* x */b"));
        assertEquals("a ", HiddenContentFilter.withoutComments("a/* never closed"));
        assertEquals("abc", HiddenContentFilter.unescaped("a\\62 c"));
        assertEquals("ab", HiddenContentFilter.unescaped("ab\\"));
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
