/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.engine.mail.QuoteStripper;
import com.sun.management.ThreadMXBean;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Comment;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Removing many nodes at once gives what removing them one by one gives, for
 * the time of reading the document.
 */
@DisplayName("HtmlNodes: many nodes removed at once")
class HtmlNodesTest {

    /** Children of one element that are removed, and as many that stay. */
    private static final int SIBLINGS = 200_000;

    /**
     * Many times what one pass takes, a second or two.
     */
    private static final Duration LIMIT = Duration.ofSeconds(20);

    private static final String[] PIECES = {"<div>", "</div>", "<p>", "</p>", "<ul><li>", "</li></ul>", "<table><tr><td>", "</td></tr></table>",
            "<span style='display:none'>", "</span>", "<b>", "</b>", "<br>", "<!-- comment -->", "text ", "\n  ", "&amp; more", "<pre>  a\n b",
            "</pre>",
            "<script>x()</script>", "<h1>", "</h1>", "<img src='a.png' alt='a'>", "<svg><circle/></svg>", "<nav>", "</nav>",
            "<template><p>t</p></template>"};

    /**
     * Removes the nodes that {@code selected} accepts in both ways and compares.
     */
    private static void assertSameAsOneByOne(String html, Predicate<Node> selected) {
        Document oneByOne = Jsoup.parse(html);
        Document atOnce = Jsoup.parse(html);

        nodes(oneByOne, selected).forEach(Node::remove);
        List<Node> removed = nodes(atOnce, selected);
        HtmlNodes.removeAll(removed);

        assertEquals(structure(oneByOne), structure(atOnce));
        assertEquals(oneByOne.outerHtml(), atOnce.outerHtml());
        assertTrue(removed.stream().allMatch(node -> node.parent() == null));
    }

    private static List<Node> nodes(Document doc, Predicate<Node> selected) {
        List<Node> nodes = new ArrayList<>();
        NodeTraversor.traverse((NodeVisitor) (node, depth) -> {
            if (node != doc && selected.test(node)) {
                nodes.add(node);
            }
        }, doc);
        return nodes;
    }

    /**
     * Every node with its place, so a wrong index is seen as well as a wrong order.
     */
    private static String structure(Document doc) {
        StringBuilder out = new StringBuilder();
        NodeTraversor.traverse((NodeVisitor) (node, depth) -> out.append(depth).append(':').append(node.siblingIndex()).append(':')
                .append(node instanceof TextNode text ? text.getWholeText() : node.nodeName()).append('\n'), doc);
        return out.toString();
    }

    @Test
    @DisplayName("on generated documents, for any choice of nodes, nested ones included")
    void generatedDocuments() {
        Random random = new Random(42);
        for (int i = 0; i < 2_000; i++) {
            StringBuilder html = new StringBuilder(
                    random.nextBoolean() ? "<!-- top --><!doctype html><!-- second --><html><head><title>t</title></head><body>" : "");
            for (int piece = random.nextInt(60); piece >= 0; piece--) {
                html.append(PIECES[random.nextInt(PIECES.length)]);
            }
            long seed = random.nextLong();
            double share = random.nextDouble();
            // The same choice in both documents: they are walked in the same order.
            Random[] choice = {null};
            Predicate<Node> selected = node -> choice[0].nextDouble() < share;
            choice[0] = new Random(seed);
            Document oneByOne = Jsoup.parse(html.toString());
            nodes(oneByOne, selected).forEach(Node::remove);
            choice[0] = new Random(seed);
            Document atOnce = Jsoup.parse(html.toString());
            HtmlNodes.removeAll(nodes(atOnce, selected));

            assertEquals(structure(oneByOne), structure(atOnce), html::toString);
            assertEquals(oneByOne.outerHtml(), atOnce.outerHtml(), html::toString);
        }
    }

    @ParameterizedTest
    @EnumSource(HiddenContentFilter.Mode.class)
    @DisplayName("the hidden content filter takes one pass, however many siblings it removes")
    void hiddenContentFilter(HiddenContentFilter.Mode mode) {
        Document doc = Jsoup.parse("<body><p>" + "a<!-- c --><i hidden>b</i>".repeat(SIBLINGS));

        assertTimeoutPreemptively(LIMIT, () -> HiddenContentFilter.removeHidden(doc, mode));

        assertEquals((mode == HiddenContentFilter.Mode.PAGE ? "ab" : "a").repeat(SIBLINGS), doc.text());
    }

    @Test
    @DisplayName("so do the removal of page furniture, of rules' matches in a mail, and of quoted history")
    void otherRemovals() {
        String page = "<body>" + "a<button>b</button>".repeat(SIBLINGS);
        assertEquals("a".repeat(100),
                assertTimeoutPreemptively(LIMIT, () -> new HtmlToMarkdownConverter().convert(page, null, 1_000)).substring(0, 100));

        String mail = "<style>.x{display:none}</style><body>" + "a<i class=x>b</i>".repeat(SIBLINGS);
        assertEquals("a".repeat(100),
                assertTimeoutPreemptively(LIMIT, () -> new HtmlToMarkdownConverter().convertMail(mail, 1_000)).substring(0, 100));

        String reply = "<body><p>Yes.</p><div id=appendonsend></div>" + "a<!-- c -->".repeat(SIBLINGS);
        assertEquals("Yes.", Jsoup.parse(assertTimeoutPreemptively(LIMIT, () -> QuoteStripper.stripHtml(reply)).content()).text());
    }

    @Test
    @DisplayName("headings within headings are not read once for each level")
    void nestedHeadings() {
        String page = "<title>Offer</title><body>" + "<h1><div>".repeat(200) + "word ".repeat(400_000);
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();

        long before = threads.getCurrentThreadAllocatedBytes();
        String markdown = new HtmlToMarkdownConverter().convert(page, null, 1_000);
        long megabytes = (threads.getCurrentThreadAllocatedBytes() - before) / (1024 * 1024);

        assertTrue(markdown.startsWith("# Offer"), markdown);
        assertTrue(megabytes < 900, megabytes + " MB allocated");
    }

    @Test
    @DisplayName("a title that a heading repeats is found, also in a heading within another")
    void titleInAHeading() {
        String page = "<title>Offer</title><body>%s<h1>Offer</h1><p>Text</p>";

        assertEquals("# Offer\n\nText", new HtmlToMarkdownConverter().convert(page.formatted(""), null));
        assertFalse(new HtmlToMarkdownConverter().convert(page.formatted("<h1><div>Shop"), null).startsWith("# Offer"));
    }

    @Test
    @DisplayName("on real pages, for comments, blank text, all text and the elements a page is stripped of")
    void realPages() throws IOException {
        for (String page : List.of("branding/readme-banner/banner.html", "branding/readme-banner/social-preview.html", "ui/manager/welcome.html",
                "ui/workforce/index.html", "src/main/resources/META-INF/resources/index.html")) {
            String html = Files.readString(Path.of(page));
            assertSameAsOneByOne(html, node -> node instanceof Comment);
            assertSameAsOneByOne(html, node -> node instanceof TextNode text && text.isBlank());
            assertSameAsOneByOne(html, node -> node instanceof TextNode);
            assertSameAsOneByOne(html, node -> node instanceof Element element && element.is("script, style, nav, button, li, span, p"));
        }
    }
}
