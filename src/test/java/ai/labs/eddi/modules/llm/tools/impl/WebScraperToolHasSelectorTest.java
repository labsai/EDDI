/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code :has()} in a model-written selector.
 *
 * <p>
 * jsoup evaluates {@code :has} by walking the candidate's whole subtree and
 * testing the argument on each descendant, and remembers nothing between
 * candidates. Nested, the walks multiply: measured on jsoup 1.24.1, four levels
 * on 200 nested elements ran 49 seconds and on 500 over an hour, on a parser
 * worker the parse timeout cannot interrupt - two such calls took every scraper
 * call on the node down. One {@code :has()} is quadratic only in the nesting
 * depth, which jsoup caps, but on a page of several megabytes of deep elements
 * it still runs past the timeout.
 */
class WebScraperToolHasSelectorTest {

    private final OutboundHttp httpClient = mock(OutboundHttp.class);

    private void serve(String html) throws Exception {
        when(httpClient.send(any(OutboundRequest.class), any()))
                .thenReturn(TestOutbound.response(200, html.getBytes(StandardCharsets.UTF_8), false));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "*:has(*:has(zzz))",
            "*:has(*:has(*:has(*:has(zzz))))",
            "div:has(:not(:has(p)))",
            "div:has(:is(span:has(a)))",
            "div:has(p) span:has(a:has(b))",
            "tr:has(td:contains(Total))",
            "div:has(p:containsWholeText(x))",
            // containsData() copies a subtree's script and style data on every call.
            "*:has(*:containsData(zzzz))",
            "div:has(a) .card",
            "div:has(p:eq(1))",
            "div:has(li:nth-child(2))",
            "div:has(:first-of-type)",
            // Left of a combinator a :has() is evaluated again for every candidate below
            // it.
            "*:has(zzz) > p",
            "*:has(zzz) p",
            "*:has(zzz)   p",
            "ul, *:has(zzz) li",
            "*:is(div:has(x) > p)",
            // Wrapped: the wrapper, and the :has() with it, is still left of the
            // combinator.
            "*:not(:has(zzz)) > p",
            "*:is(:has(zzz)) p",
            "*:is(:has(x), b) p",
            "*:not(:is(:has(zzz))) > p",
            "div:has(p"})
    @DisplayName("a :has() whose argument walks a subtree or siblings itself is refused without fetching the page")
    void walksInsideHasAreRefused(String selector) throws Exception {
        var tool = new WebScraperTool(httpClient, new HtmlToMarkdownConverter());

        String result = tool.extractWithSelector("https://example.com", selector);

        assertTrue(result.startsWith("Error: inside :has() only"), result);
        verify(httpClient, never()).send(any(OutboundRequest.class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "div:has(p)",
            "tr:has(td.price)",
            "div:has(> a[href])",
            "div:has(a, b)",
            "div:has(a):has(b)",
            "div:not(:has(p))",
            "div:has(p:containsOwn(x))",
            // The text of a text pseudo and of an attribute value is not syntax.
            "p:contains(:has(x:has(y)))",
            "div:has(a[title=':has(b:has(c))'])",
            "div:has(a[data-x=\":eq(1)\"])",
            "tr:contains(Total)",
            "div > ul li:has(a)",
            "div:has(a) , p",
            "div:has(a):not(.x)",
            "div:is(:has(a), p)",
            "*:is(:has(x), a > b)",
            "p:not(:has(a))",
            "div:has(a) ",
            // An attribute or class after the :has() is the same compound selector, not a
            // descendant combinator.
            "div:has(a)[data-x].card",
            "div:has(a)[data-x='a b'].card",
            "li:has(a):contains(x).on"})
    @DisplayName("a :has() with a plain argument is not refused")
    void plainHasIsAllowed(String selector) {
        assertNull(WebScraperTool.rejectSelector(selector));
        assertFalse(WebScraperTool.hasWalksInsideHas(selector));
    }

    @Test
    @DisplayName("the :has() of a selector are counted in its syntax only")
    void countsHas() {
        assertEquals(0, WebScraperTool.countHas("div > p.x"));
        assertEquals(0, WebScraperTool.countHas("p:contains(:has(x))"));
        assertEquals(0, WebScraperTool.countHas("a[title=':has(x)']"));
        assertEquals(1, WebScraperTool.countHas("div:has(p)"));
        assertEquals(1, WebScraperTool.countHas("div:not(:has(p))"));
        assertEquals(3, WebScraperTool.countHas("div:has(a):has(b), ul:has(li)"));
        assertEquals(1, WebScraperTool.countHas("div:has(a[title='unterminated)"), "a selector that cannot be read counts as one");
    }

    @Test
    @DisplayName("the work of one :has() is the number of element-descendant pairs")
    void hasScanWorkGrowsWithDepth() {
        long flat = WebScraperTool.hasScanWork(Jsoup.parse("<p>x</p>".repeat(1000)));
        long deep = WebScraperTool.hasScanWork(Jsoup.parse("<div>".repeat(1000)));

        // 1000 siblings under body: each at the same small depth.
        assertTrue(flat < 10_000, "flat: " + flat);
        // Nested as deep as jsoup keeps them, every level adds its depth.
        assertTrue(deep > 100_000, "deep: " + deep);
        assertTrue(deep < WebScraperTool.MAX_HAS_SCAN_WORK);
    }

    @Test
    @DisplayName("comment and text nodes are charged to the work of :has() like elements")
    void hasScanWorkChargesCommentsAndText() {
        String nest = "<div>".repeat(500);
        long withoutComments = WebScraperTool.hasScanWork(Jsoup.parse(nest));
        long withComments = WebScraperTool.hasScanWork(Jsoup.parse(nest + "<!---->".repeat(20_000)));
        assertTrue(withComments > withoutComments + 20_000L * 100, "with: " + withComments + " without: " + withoutComments);
    }

    @Test
    @Timeout(60)
    @DisplayName("one :has() on megabytes of deeply nested elements is refused instead of walked")
    void deepPageIsRefusedForHas() throws Exception {
        // 400,000 elements, all at jsoup's deepest level: 200 million pairs, several
        // seconds of walking for one :has() and far over the ceiling.
        String deepPage = "<div>".repeat(400_000);
        serve(deepPage);
        var tool = new WebScraperTool(httpClient, new HtmlToMarkdownConverter());

        String result = tool.extractWithSelector("https://example.com/deep", "*:has(zzz)");

        assertTrue(result.startsWith("Error: this page is too large and too deeply nested for :has()"), result);

        // The same page without :has() is read, and the worker is free again.
        String plain = tool.extractWithSelector("https://example.com/deep", "zzz");
        assertTrue(plain.startsWith("No elements found"), plain);
    }

    @Test
    @DisplayName("the own-text predicates of a selector are counted in its syntax only")
    void countsOwnTextPredicates() {
        assertEquals(0, WebScraperTool.countOwnTextPredicates("div:has(p)"));
        assertEquals(0, WebScraperTool.countOwnTextPredicates("p:contains(:containsOwn(x))"));
        assertEquals(1, WebScraperTool.countOwnTextPredicates("div:has(p:containsOwn(x))"));
        assertEquals(3, WebScraperTool.countOwnTextPredicates("div:has(p:containsOwn(a):containsWholeOwnText(b):containsOwn(c))"));
    }

    @Test
    @Timeout(60)
    @DisplayName("own-text predicates under :has() on a deep page with a lot of text are refused instead of repeated per ancestor")
    void ownTextWorkIsBudgeted() throws Exception {
        serve("<div>".repeat(500) + "a".repeat(1_200_000));
        var tool = new WebScraperTool(httpClient, new HtmlToMarkdownConverter());

        String result = tool.extractWithSelector("https://example.com/text", "div:has(a:containsOwn(a):containsOwn(a):containsOwn(zzzz))");

        assertTrue(result.startsWith("Error: this page is too large and too deeply nested for :has()"), result);
    }

    @Test
    @DisplayName("an own-text predicate under :has() on an ordinary page works")
    void ownTextPredicateOnAnOrdinaryPage() throws Exception {
        serve("<html><body><div><p>x marks it</p></div><div><p>other</p></div></body></html>");
        var tool = new WebScraperTool(httpClient, new HtmlToMarkdownConverter());

        String result = tool.extractWithSelector("https://example.com", "div:has(p:containsOwn(x))");

        assertTrue(result.startsWith("Found 1 element(s)"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*:has(div:last-child)", "div:has(a:first-child)"})
    @DisplayName(":first-child and :last-child walk siblings, so they are refused inside :has()")
    void firstAndLastChildAreRefusedInsideHas(String selector) {
        assertTrue(WebScraperTool.hasWalksInsideHas(selector), selector);
        assertTrue(WebScraperTool.usesPositionalPseudo("li:last-child"));
        assertFalse(WebScraperTool.hasWalksInsideHas("tr:has(td.price)"));
    }

    @Test
    @DisplayName("one :has() on an ordinary page works")
    void ordinaryPageWithHas() throws Exception {
        serve("<html><body><table><tr><td class=\"price\">9.90</td></tr><tr><td>other</td></tr></table></body></html>");
        var tool = new WebScraperTool(httpClient, new HtmlToMarkdownConverter());

        String result = tool.extractWithSelector("https://example.com", "tr:has(td.price)");

        assertTrue(result.startsWith("Found 1 element(s)"), result);
        assertTrue(result.contains("9.90"), result);
    }
}
