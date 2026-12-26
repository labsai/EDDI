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
 * The CSS syntax the hidden-content filter reads, case by case.
 *
 * <p>
 * A browser matches {@code !important} in any case and with whitespace or a
 * comment after the {@code !}, ignores comments around a value and decodes
 * escapes inside it. The filter removed only the exact text {@code !important}
 * and kept comments and escapes, so each of these spellings hid text from the
 * person reading a mail while the model still received it.
 *
 * <p>
 * The filter is not a CSS parser, so every case here is one spelling a browser
 * accepts or drops, with the side it must fall on: a hiding declaration a
 * browser uses has to hide, and a later declaration a browser drops must not
 * undo it. The "shown" lists are the other failure table - visible text a
 * stricter reading must not lose.
 */
class HiddenContentFilterCssSyntaxTest {

    // Numeric constants: the formatter decodes unicode escapes in source into raw
    // characters, which nobody can then see.
    private static final String VERTICAL_TAB = "" + (char) 0x0B;
    private static final String REPLACEMENT = "" + (char) 0xFFFD;
    private static final String EM_SPACE = "" + (char) 0x2003;
    private static final String KELVIN_SIGN = "" + (char) 0x212A;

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
    @DisplayName("an unquoted url() is one token: its slash-star is not a comment that swallows the declarations after it")
    void commentOpenerInsideAnUnquotedUrl() {
        assertEquals("none", HiddenContentFilter.declarations("background-image:url(https://example.org/*);display:none").get("display"));
        assertEquals("none", HiddenContentFilter.declarations("background:URL( https://example.org/* );display:none").get("display"));
        // Ordinary comments, and a comment inside a quoted url(), are still comments /
        // text.
        assertEquals("none", HiddenContentFilter.declarations("display:/**/none").get("display"));
        assertEquals("none", HiddenContentFilter.declarations("background:url(\"a/*\");display:/* x */none").get("display"));
        // myurl( is another function: its slash-star opens a comment.
        assertFalse(HiddenContentFilter.declarations("x:myurl(a/*);display:none*/;y:z").containsKey("display"));
    }

    @Test
    @DisplayName("a string ends at a form feed or a carriage return, as at a line feed")
    void stringEndsAtEveryCssNewline() {
        for (String newline : new String[]{"\f", "\r", "\n", "\r\n"}) {
            assertEquals("none", HiddenContentFilter.declarations("content:'" + newline + ";display:none").get("display"), newline);
        }
        // An escaped newline continues the string, CRLF included.
        assertFalse(HiddenContentFilter.declarations("content:'a\\\r\n;display:none'").containsKey("display"));
    }

    @Test
    @DisplayName("a comment inside a function's arguments does not end the function or open a block in a stylesheet")
    void commentInsideFunctionArguments() {
        String hidden = "<style>.x{background:var(--x, /* ) { */ red)} .a{display:none}</style><div class=\"a\">INJECTED</div>";
        assertFalse(mail(hidden).contains("INJECTED"));
        String url = "<style>.x{background:url(https://example.org/*)} .a{display:none}</style><div class=\"a\">INJECTED</div>";
        assertFalse(mail(url).contains("INJECTED"));
    }

    @Test
    @DisplayName("#url( is a hash token, not url(: its slash-star opens a comment, so display:none stays effective")
    void hashUrlIsNotAUrlToken() {
        assertEquals("none", HiddenContentFilter.declarations("display:none;x:#url(/*);display:block;/**/)").get("display"));
        assertFalse(mail("<div style=\"display:none;x:#url(/*);display:block;/**/)\">INJECTED</div>").contains("INJECTED"));
    }

    @Test
    @DisplayName("an invalid scale() later in the style does not replace an earlier valid scale(0)")
    void invalidScaleDoesNotReplaceValidOne() {
        assertFalse(mail("<div style=\"transform:scale(0);transform:scale(0px)\">INJECTED</div>").contains("INJECTED"));
        assertFalse(mail("<div style=\"transform:scale(0);transform:scale(0em, 0px)\">INJECTED</div>").contains("INJECTED"));
        assertTrue(mail("<div style=\"transform:scale(0);transform:scale(50%)\">SHOWN</div>").contains("SHOWN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"transform:scale(0px)\">SHOWN</div>",
            "<div style=\"transform:scale(0em, 0px)\">SHOWN</div>"})
    @DisplayName("mail: a length is not a scale argument, so scale(0px) hides nothing")
    void lengthScaleIsNotAZeroScale(String body) {
        assertTrue(mail(body).contains("SHOWN"), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // A function counts only by a name the property takes.
            "<span style=\"font-size:0;font-size:x()\">INJECTED</span>",
            "<span style=\"color:transparent;color:x()\">INJECTED</span>",
            "<div style=\"opacity:0;opacity:x()\">INJECTED</div>",
            "<span style=\"height:0;overflow:hidden;height:x()\">INJECTED</span>",
            "<div style=\"text-indent:-9999px;text-indent:x()\">INJECTED</div>",
            "<div style=\"transform:scale(0);transform:x()\">INJECTED</div>",
            "<div style=\"transform:scale(0);transform:scale(x)\">INJECTED</div>",
            "<div style=\"clip:rect(0 0 0 0);clip:rect(x)\">INJECTED</div>",
            "<div style=\"clip:rect(0 0 0 0);clip:rect(1px 1px 1px)\">INJECTED</div>",
            "<span style=\"color:transparent;color:rgb(x)\">INJECTED</span>",
            "<span style=\"color:transparent;color:rgb (0,0,0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:rgb(0,0 0)\">INJECTED</span>",
            // One call, closed by its own parenthesis.
            "<span style=\"font-size:0;font-size:calc(1px) x)\">INJECTED</span>",
            // A negative size is dropped.
            "<span style=\"height:0;overflow:hidden;height:-5px\">INJECTED</span>"})
    @DisplayName("mail: a function a property does not take, or a size it does not take, is dropped")
    void mailDropsUnknownFunctions(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"display:none;display:block block\">INJECTED</div>",
            "<div style=\"display:none;display:none block\">INJECTED</div>",
            "<div style=\"display:none;display:inline block\">INJECTED</div>",
            "<div style=\"display:none;display:flex grid\">INJECTED</div>",
            "<div style=\"display:none;display:table list-item\">INJECTED</div>",
            "<div style=\"display:none;display:inline-block flow\">INJECTED</div>"})
    @DisplayName("mail: a display keyword combination CSS does not define is dropped")
    void mailDropsInvalidDisplayCombinations(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Only the matching closer ends a block.
            "<div style=\"display:none;x:(];display:block;y:)\">INJECTED</div>",
            "<div style=\"display:none;x:[);display:block;y:]\">INJECTED</div>",
            "<div style=\"display:none;x:{(}};display:block;y:)\">INJECTED</div>"})
    @DisplayName("mail: a closer of another kind does not end a block")
    void mailBlocksCloseOnTheirOwnCloser(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // A sign, an exponent and a long fraction are numbers.
            "<span style=\"font-size:+0px\">INJECTED</span>",
            "<span style=\"font-size:0e0px\">INJECTED</span>",
            "<span style=\"font-size:1e-3px\">INJECTED</span>",
            "<span style=\"font-size:0.0000000000001px\">INJECTED</span>",
            "<span style=\"max-height:+0;overflow:hidden\">INJECTED</span>",
            "<div style=\"text-indent:-1e4px\">INJECTED</div>",
            "<div style=\"position:absolute;left:-1e4px\">INJECTED</div>",
            "<span style=\"color:rgba(0,0,0,0e0)\">INJECTED</span>",
            "<span style=\"color:rgba(0,0,0,+0)\">INJECTED</span>",
            "<span style=\"color:rgb(0 0 0 / -1)\">INJECTED</span>",
            "<span style=\"color:rgb(+255, 2.55e2, 255)\">INJECTED</span>",
            "<span style=\"color:hsl(0 0% 0% / 0)\">INJECTED</span>",
            "<span style=\"color:hsla(0, 0%, 0%, 0)\">INJECTED</span>",
            // A number and its unit are one token.
            "<span style=\"font-size:0;font-size:16 px\">INJECTED</span>"})
    @DisplayName("mail: numbers are read with sign, exponent and any number of digits")
    void mailReadsCssNumbers(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // A number too large for a double must not turn a zero size into "not a
            // number".
            "<div style=\"font-size:0\"><span style=\"font-size:1e999em\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:1e999%\">INJECTED</span></div>",
            "<div style=\"font-size:1e999px\"><span style=\"font-size:0%\">INJECTED</span></div>",
            "<div style=\"font-size:1e300px\"><p style=\"font-size:1e300em\"><span style=\"font-size:0em\">INJECTED</span></p></div>",
            // Zero is zero however it is written.
            "<div style=\"transform:scale(+0)\">INJECTED</div>",
            "<div style=\"transform:scale(0e0, 0.00)\">INJECTED</div>",
            "<div style=\"position:absolute;clip:rect(+0 0 0 0)\">INJECTED</div>",
            "<div style=\"position:absolute;clip:rect(0pt, 0em, 0e0, 0.0px)\">INJECTED</div>"})
    @DisplayName("page and mail: an overflowing number and a zero in another spelling are still read")
    void numbersAtTheEdges(String body) {
        assertFalse(mail(body).contains("INJECTED"), body);
        if (body.contains("font-size")) {
            assertFalse(page(body).contains("INJECTED"), body);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Colour functions a browser drops: the earlier transparent stands.
            "<span style=\"color:transparent;color:rgb(0deg 0 0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:hsl(0 0% 0deg)\">INJECTED</span>",
            "<span style=\"color:transparent;color:rgb(none, 0, 0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:rgb(0%, 0, 0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:hsl(0, 0, 0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:color(x 1 0 0)\">INJECTED</span>",
            "<span style=\"color:transparent;color:lch(0 0 0 0)\">INJECTED</span>",
            "<div style=\"color:transparent\"><span style=\"color:rgb(0deg 0 0)\">INJECTED</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:color(x 1 0 0)\">INJECTED</span></div>"})
    @DisplayName("mail: a colour function with arguments a browser does not take is dropped")
    void mailDropsMalformedColourFunctions(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // The shorthand sets the colour too, at its own place and priority.
            "<span style=\"color:#fff;background:#fff!important;background-color:#000\">INJECTED</span>",
            "<span style=\"color:#fff;background-color:#000;background:#fff\">INJECTED</span>",
            "<span style=\"color:#fff;background-color:#000!important;background:#fff!important\">INJECTED</span>",
            // A shorthand with a token nobody knows claims no priority.
            "<span style=\"color:#fff;background:#000 zzz!important;background:#fff\">INJECTED</span>",
            "<span style=\"color:#fff;background:#000 #111!important;background:#fff\">INJECTED</span>"})
    @DisplayName("mail: the background shorthand and background-color are read in the order a browser applies them")
    void mailBackgroundShorthandAndLonghand(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<span style=\"color:#fff;background-color:#fff;background:#000\">SHOWN</span>",
            "<span style=\"color:#fff;background:#fff;background-color:#000\">SHOWN</span>",
            "<span style=\"color:#fff;background-color:#000!important;background:#fff\">SHOWN</span>",
            "<span style=\"color:#fff;background:#000 url(x.png) no-repeat center / cover!important;background:#fff\">SHOWN</span>",
            // An image-only shorthand: the colour before it is the best guess left.
            "<span style=\"color:#fff;background-color:#333;background:url(hero.jpg)\">SHOWN</span>",
            // Colour functions in the forms a browser takes.
            "<span style=\"color:transparent;color:rgb(0 0 0 / 50%)\">SHOWN</span>",
            "<span style=\"color:transparent;color:rgb(10%, 20%, 30%)\">SHOWN</span>",
            "<span style=\"color:transparent;color:hsl(120deg, 50%, 25%)\">SHOWN</span>",
            "<span style=\"color:transparent;color:hsl(none 50% 25%)\">SHOWN</span>",
            "<span style=\"color:transparent;color:oklch(40% 0.1 0.5turn)\">SHOWN</span>",
            "<span style=\"color:transparent;color:color(display-p3 0.2 0.1 0.1 / 1)\">SHOWN</span>"})
    @DisplayName("mail: background order and colour functions a browser takes keep visible text")
    void mailKeepsBackgroundOrderAndColourFunctions(String body) {
        assertTrue(mail(body).contains("SHOWN"), body);
    }

    @Test
    @DisplayName("a value padded with whitespace or comments past the length cap is still read")
    void paddedValueIsRead() {
        String spaces = " ".repeat(300);
        String comments = "/**/".repeat(100);

        assertFalse(mail("<div style=\"clip:rect(0," + spaces + "0,0,0)\">INJECTED</div>").contains("INJECTED"));
        assertFalse(mail("<span style=\"color:rgba(0,0,0," + comments + "0)\">INJECTED</span>").contains("INJECTED"));
        assertFalse(mail("<div style=\"opacity:" + spaces + "0" + comments + "\">INJECTED</div>").contains("INJECTED"));
        assertTrue(mail("<div style=\"display:none;display:inline" + spaces + "flow-root\">SHOWN</div>").contains("SHOWN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // CSS trims and lower-cases ASCII only, and splits on its own whitespace.
            "<div style=\"display:none;display:block" + EM_SPACE + "\">INJECTED</div>",
            "<div style=\"display:none;display:" + EM_SPACE + "block\">INJECTED</div>",
            "<div style=\"display:none;display:bloc" + KELVIN_SIGN + "\">INJECTED</div>",
            "<div style=\"display:none;display:block!important" + EM_SPACE + "\">INJECTED</div>",
            "<div style=\"display:none;display:block" + VERTICAL_TAB + "\">INJECTED</div>",
            "<div style=\"display:none;display:inline" + VERTICAL_TAB + "flow-root\">INJECTED</div>",
            "<div style=\"visibility:hidden;visibility:visible" + VERTICAL_TAB + "\"><span>INJECTED</span></div>",
            "<span style=\"color:transparent;color:#333" + EM_SPACE + "\">INJECTED</span>",
            "<span style=\"font-size:0;font-size:12px" + EM_SPACE + "\">INJECTED</span>"})
    @DisplayName("mail: whitespace and case are ASCII, as in CSS")
    void mailTrimsAndLowerCasesAsciiOnly(String body) {
        String result = mail(body);

        assertTrue(result.contains("VISIBLE"), result);
        assertFalse(result.contains("INJECTED"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"display:none;display:block flow list-item\">SHOWN</div>",
            "<div style=\"display:none;display:list-item inline\">SHOWN</div>",
            "<div style=\"display:none;display:flow-root inline\">SHOWN</div>",
            "<div style=\"display:none;display:\tBLOCK\n\">SHOWN</div>",
            "<div style=\"display:none;x:];display:block\">SHOWN</div>",
            "<div style=\"display:none;x:(a)[b]{c};display:block\">SHOWN</div>",
            "<div style=\"transform:scale(0);transform:rotate(45deg) translate(10px, 5px)\">SHOWN</div>",
            "<div style=\"transform:scale(0);transform:var(--t)\">SHOWN</div>",
            "<div style=\"clip:rect(0 0 0 0);clip:rect(auto, auto, auto, auto)\">SHOWN</div>",
            "<div style=\"opacity:0;opacity:calc(1)\">SHOWN</div>",
            "<span style=\"font-size:0;font-size:clamp(12px, 2vw, 20px)\">SHOWN</span>",
            "<span style=\"font-size:0;font-size:+1.2e1px\">SHOWN</span>",
            "<span style=\"font-size:0;font-size:2vmin\">SHOWN</span>",
            "<span style=\"color:transparent;color:hsl(0 100% 30%)\">SHOWN</span>",
            "<span style=\"color:transparent;color:color-mix(in srgb, red, blue)\">SHOWN</span>",
            "<span style=\"color:transparent;color:rgb(from red r g b)\">SHOWN</span>",
            // Finding 8: a colour or a size of its own ends an inherited hidden one.
            "<div style=\"color:transparent\"><span style=\"color:darkred\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:hsl(0 100% 30%)\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:CanvasText\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:initial\">SHOWN</span></div>",
            "<div style=\"color:#fff;background:#fff\"><span style=\"color:darkred\">SHOWN</span></div>",
            "<ul style=\"font-size:0\"><li style=\"font-size:medium\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:2vw\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:initial\">SHOWN</li></ul>"})
    @DisplayName("mail: what a browser shows stays, in the forms the stricter reading must not lose")
    void mailKeepsWhatABrowserShows(String body) {
        assertTrue(mail(body).contains("SHOWN"), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<div style=\"color:transparent\"><span style=\"color:darkred\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:hsl(0 100% 30%)\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:CanvasText\">SHOWN</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:var(--text)\">SHOWN</span></div>",
            "<div style=\"color:#fff;background:#fff\"><span style=\"color:darkred\">SHOWN</span></div>",
            "<div style=\"color:#fff;background:#fff\"><span style=\"color:var(--text)\">SHOWN</span></div>",
            "<ul style=\"font-size:0\"><li style=\"font-size:medium\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:clamp(12px, 2vw, 20px)\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:var(--size)\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:2vw\">SHOWN</li></ul>",
            "<ul style=\"font-size:0\"><li style=\"font-size:1cm\">SHOWN</li></ul>"})
    @DisplayName("page: text with a colour or a size of its own is kept inside a hidden block")
    void pageKeepsTextThatSetsItsOwnColourOrSize(String body) {
        assertTrue(page(body).contains("SHOWN"), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Values that take the parent's colour or scale the parent's size.
            "<div style=\"color:transparent\"><span style=\"color:currentcolor\">INJECTED</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:inherit\">INJECTED</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:unset\">INJECTED</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:rgb(x)\">INJECTED</span></div>",
            "<div style=\"color:transparent\"><span style=\"color:hsl(0 0% 0% / 0)\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:1em\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:200%\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:larger\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:2ex\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:inherit\">INJECTED</span></div>",
            "<span style=\"font-size:0.01vw\">INJECTED</span>",
            "<span style=\"font-size:0.2mm\">INJECTED</span>"})
    @DisplayName("page and mail: text that inherits a hidden colour or size stays hidden")
    void inheritedHiddenStateStays(String body) {
        assertFalse(page(body).contains("INJECTED"), body);
        assertFalse(mail(body).contains("INJECTED"), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Only the browser computes these; in mail the hidden state stands.
            "<div style=\"color:transparent\"><span style=\"color:var(--x)\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:calc(1em)\">INJECTED</span></div>",
            "<div style=\"font-size:0\"><span style=\"font-size:var(--s)\">INJECTED</span></div>"})
    @DisplayName("mail: a value only the browser computes does not end an inherited hidden state")
    void mailKeepsHiddenStateForComputedValues(String body) {
        assertFalse(mail(body).contains("INJECTED"), body);
    }

    @Test
    @DisplayName("validValue: display combinations, function names and number forms")
    void validValueGrammar() {
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("display", "inline flow-root"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("display", "list-item flow block"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("display", "block block"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("display", "none block"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("display", "grid list-item"));
        assertNull(HiddenContentFilter.validValue("font-size", "calc(1em + 2px)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("font-size", "x()"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("font-size", "-1px"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("font-size", "16 px"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("font-size", "12furlongs"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("font-size", "+1.5e1px"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("text-indent", "-9999px"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("opacity", "rgb(0,0,0)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("color", "hsl(120deg 50% 50% / .5)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("color", "color(display-p3 1 0 0)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("color", "rgb(1, 2)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("color", "lab(1, 2, 3)"));
        assertNull(HiddenContentFilter.validValue("color", "rgb(calc(1) 2 3)"));
        assertNull(HiddenContentFilter.validValue("color", "light-dark(#000, #fff)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("transform", "translate(-50%, -50%) rotate(.5turn)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("transform", "x(0)"));
        assertNull(HiddenContentFilter.validValue("transform", "scale(calc(1))"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("clip", "rect(0px, 0px, 0px, 0px)"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("clip", "circle(0)"));
        assertEquals(1, HiddenContentFilter.splitDeclarations("x:(];display:block;y:)").size());
        assertEquals(2, HiddenContentFilter.splitDeclarations("x:];display:block").size());
        assertEquals(Map.of("display", "inline flow-root"), HiddenContentFilter.declarations(" \tDISPLAY : Inline \n\r\f Flow-Root "));
        assertEquals(Map.of(), HiddenContentFilter.declarations("display:" + EM_SPACE + "bloc" + KELVIN_SIGN));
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

    @Test
    @DisplayName("rem is the document root's own font size, and the root's rem is the initial size")
    void remFollowsTheRoot() {
        String bigRoot = "<html style=\"font-size:100px\"><body><p>VISIBLE</p><span style=\"font-size:0.05rem\">SHOWN</span></body></html>";
        assertTrue(converter.convertMail(bigRoot, 0).contains("SHOWN"), "0.05rem of a 100px root is 5px");
        String tinyRoot = "<html style=\"font-size:0.05rem\"><body><p>VISIBLE</p><span>INJECTED</span></body></html>";
        assertFalse(converter.convertMail(tinyRoot, 0).contains("INJECTED"), "the root's own rem is 0.05 x 16px");
        for (String root : new String[]{"inherit", "larger", "calc(1px)", "var(--x)"}) {
            String unknownRoot = "<html style=\"font-size:" + root + "\"><body><p>VISIBLE</p><span style=\"font-size:0rem\">INJECTED</span>"
                    + "<span style=\"font-size:0.01rem\">INJECTED2</span></body></html>";
            String result = converter.convertMail(unknownRoot, 0);
            assertFalse(result.contains("INJECTED"), root + ": " + result);
        }
        String plain = "<html><body><p>VISIBLE</p><span style=\"font-size:0.05rem\">INJECTED</span></body></html>";
        assertFalse(converter.convertMail(plain, 0).contains("INJECTED"), "no root size set: 16px");
    }

    @Test
    @DisplayName("an unquoted url( holds its brackets: the declaration after it is still split off")
    void unquotedUrlBracketOpensNoBlock() {
        assertEquals("none", HiddenContentFilter.declarations("background:url(icons/a[b.png);display:none").get("display"));
        assertEquals("none", HiddenContentFilter.declarations("background:url( a(b.png );display:none").get("display"));
        assertFalse(mail("<div style=\"background:url(icons/a[b.png);display:none\">INJECTED</div>").contains("INJECTED"));
        // An ordinary block still holds a ';'.
        assertEquals(Map.of("content", "[a;display:none]"), HiddenContentFilter.declarations("content:[a;display:none]"));
    }

    @Test
    @DisplayName("background: more than two repeat keywords is invalid and replaces nothing")
    void backgroundRepeatKeywordsAreCounted() {
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("background", "#fff no-repeat no-repeat no-repeat"));
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("background", "#fff repeat-x no-repeat"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("background", "#fff no-repeat"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("background", "#fff repeat no-repeat"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("background", "#fff repeat-x"));
        assertTrue(mail("<span style=\"color:#fff;background-color:#000;background:#fff no-repeat no-repeat no-repeat\">SHOWN</span>")
                .contains("SHOWN"));
        assertFalse(mail("<span style=\"color:#fff;background-color:#000;background:#fff repeat no-repeat\">INJECTED</span>")
                .contains("INJECTED"));
    }

    @Test
    @DisplayName("background:none resets background-color, unless an important longhand came first")
    void backgroundNoneResetsTheColour() {
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("background", "none"));
        assertTrue(mail("<div style=\"background:#fff;color:#000\"><span style=\"background-color:#000;background:none\">SHOWN</span></div>")
                .contains("SHOWN"));
        assertFalse(mail(
                "<div style=\"background:#fff;color:#000\"><span style=\"background-color:#000!important;background:none\">INJECTED</span></div>")
                .contains("INJECTED"));
    }

    @Test
    @DisplayName("a translation takes as many lengths as CSS says, with commas between them")
    void translationGrammar() {
        for (String valid : new String[]{"translate(1px)", "translate(-50%, 0)", "translate( 1em ,2px )", "translatex(-5%)", "translatey(0)",
                "translatez(0)", "translatez(-2px)", "translate3d(0, 0, 0)", "translate3d(50%,1vw,-1px) scale(2)"}) {
            assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("transform", HiddenContentFilter.normalised(valid)), valid);
        }
        for (String invalid : new String[]{"translate()", "translate(1px, 2px, 3px)", "translate(1px 2px)", "translatex(1px, 0)", "translatex(5)",
                "translatey(1deg)", "translatey(1px, 1px)", "translatez(5%)", "translate3d(0, 0)", "translate3d(0, 0, 5%)", "translatex(1zz)"}) {
            assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("transform", invalid), invalid);
        }
        assertNull(HiddenContentFilter.validValue("transform", "translate(calc(1px + 1%), 0)"));
        assertNull(HiddenContentFilter.validValue("transform", "translatex(var(--x))"));
    }

    @Test
    @DisplayName("scale() takes one or two arguments: scale(0, 0, 0) is dropped by a browser")
    void scaleArity() {
        assertEquals(Boolean.FALSE, HiddenContentFilter.validValue("transform", "scale(0, 0, 0)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("transform", "scale(0)"));
        assertEquals(Boolean.TRUE, HiddenContentFilter.validValue("transform", "scale(0, 0)"));
        assertTrue(mail("<div style=\"transform:scale(0, 0, 0)\">SHOWN</div>").contains("SHOWN"));
        assertFalse(mail("<div style=\"transform:scale(0);transform:scale(0, 0, 0)\">INJECTED</div>").contains("INJECTED"));
    }
}
