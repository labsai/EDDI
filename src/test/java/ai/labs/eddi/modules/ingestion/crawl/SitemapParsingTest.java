/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.modules.ingestion.crawl.WebCrawler.Sitemap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every sitemap form {@link WebCrawler#parseSitemap} reads — and the lookalikes
 * it must not mistake for pages.
 */
class SitemapParsingTest {

    private static final String BASE = "https://docs.example.com";
    private static final String NS = "http://www.sitemaps.org/schemas/sitemap/0.9";

    private static Sitemap parse(String body) throws IOException {
        return WebCrawler.parseSitemap(body.getBytes(StandardCharsets.UTF_8), "UTF-8", BASE + "/sitemap.xml");
    }

    /**
     * Built from bytes: a unicode escape here would be turned into the raw
     * character by the formatter.
     */
    private static byte[] withUtf8Bom(byte[] body) {
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return withBom;
    }

    private static byte[] gzip(byte[] plain) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) {
            gz.write(plain);
        }
        return out.toByteArray();
    }

    private static String urlset(String... locs) {
        var xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><urlset xmlns=\"" + NS + "\">");
        for (String loc : locs) {
            xml.append("<url><loc>").append(loc).append("</loc></url>");
        }
        return xml.append("</urlset>").toString();
    }

    @Nested
    @DisplayName("the sitemap protocol")
    class Protocol {

        @Test
        @DisplayName("a urlset lists pages")
        void urlsetListsPages() throws IOException {
            Sitemap sitemap = parse(urlset(BASE + "/a", BASE + "/b"));

            assertEquals(List.of(BASE + "/a", BASE + "/b"), sitemap.pageUrls());
            assertTrue(sitemap.childSitemaps().isEmpty());
            assertTrue(sitemap.complete());
        }

        @Test
        @DisplayName("a sitemap index lists sitemaps, not pages")
        void sitemapIndex() throws IOException {
            Sitemap sitemap = parse("<?xml version=\"1.0\"?><sitemapindex xmlns=\"" + NS + "\">"
                    + "<sitemap><loc>" + BASE + "/sitemap-pages.xml</loc><lastmod>2026-01-01</lastmod></sitemap>"
                    + "<sitemap><loc>" + BASE + "/sitemap-blog.xml.gz</loc></sitemap>"
                    + "</sitemapindex>");

            assertTrue(sitemap.pageUrls().isEmpty(), sitemap.pageUrls().toString());
            assertEquals(List.of(BASE + "/sitemap-pages.xml", BASE + "/sitemap-blog.xml.gz"), sitemap.childSitemaps());
        }

        @Test
        @DisplayName("image, video and news extension <loc>s are not pages")
        void extensionLocsAreNotPages() throws IOException {
            // Each extension nests its own <loc> (image:loc, video:content_loc ...)
            // inside <url>. Reading every <loc> turned every image into a "page".
            Sitemap sitemap = parse("<urlset xmlns=\"" + NS + "\""
                    + " xmlns:image=\"http://www.google.com/schemas/sitemap-image/1.1\""
                    + " xmlns:video=\"http://www.google.com/schemas/sitemap-video/1.1\""
                    + " xmlns:news=\"http://www.google.com/schemas/sitemap-news/0.9\">"
                    + "<url><loc>" + BASE + "/article</loc>"
                    + "<image:image><image:loc>" + BASE + "/img/hero.png</image:loc></image:image>"
                    + "<video:video><video:content_loc>" + BASE + "/v.mp4</video:content_loc>"
                    + "<video:player_loc>" + BASE + "/player</video:player_loc></video:video>"
                    + "<news:news><news:title>t</news:title></news:news>"
                    + "</url></urlset>");

            assertEquals(List.of(BASE + "/article"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("hreflang alternates are not followed — the scope decides languages, not the sitemap")
        void hreflangAlternatesAreNotPages() throws IOException {
            Sitemap sitemap = parse("<urlset xmlns=\"" + NS + "\" xmlns:xhtml=\"http://www.w3.org/1999/xhtml\">"
                    + "<url><loc>" + BASE + "/en/page</loc>"
                    + "<xhtml:link rel=\"alternate\" hreflang=\"de\" href=\"" + BASE + "/de/page\"/></url></urlset>");

            assertEquals(List.of(BASE + "/en/page"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("a <loc> holding nested markup is not read as one URL per level")
        void nestedLocsAreNotCopiedPerLevel() throws IOException {
            // text() is all descendant text: <loc><url><loc>... copied the whole
            // subtree once per level and kept every copy. Only a <loc> that holds
            // nothing but its URL is one.
            int levels = 50;
            var nested = new StringBuilder();
            for (int i = 0; i < levels; i++) {
                nested.append("<url><loc>").append(BASE).append("/level").append(i).append(' ');
            }
            nested.append("<url><loc>").append(BASE).append("/deepest</loc></url>").append("</loc></url>".repeat(levels));
            Sitemap sitemap = parse("<urlset xmlns=\"" + NS + "\">" + nested + "</urlset>");

            assertEquals(List.of(BASE + "/deepest"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("entries longer than the protocol's 2,048 characters are dropped")
        void overlongLocsAreDropped() throws IOException {
            String overlong = BASE + "/" + "a".repeat(WebCrawler.MAX_SITEMAP_URL_LENGTH);
            Sitemap sitemap = parse(urlset(overlong, BASE + "/ok"));

            assertEquals(List.of(BASE + "/ok"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("a namespace prefix on the sitemap elements is ignored")
        void prefixedElements() throws IOException {
            Sitemap sitemap = parse("<sm:urlset xmlns:sm=\"" + NS + "\">"
                    + "<sm:url><sm:loc>" + BASE + "/a</sm:loc></sm:url></sm:urlset>");

            assertEquals(List.of(BASE + "/a"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("entities, CDATA and surrounding whitespace are decoded")
        void escapingAndWhitespace() throws IOException {
            Sitemap sitemap = parse("<urlset xmlns=\"" + NS + "\">"
                    + "<url><loc>\n   " + BASE + "/search?q=a&amp;page=2   \n</loc></url>"
                    + "<url><loc><![CDATA[" + BASE + "/cdata?x=1&y=2]]></loc></url>"
                    + "</urlset>");

            assertEquals(List.of(BASE + "/search?q=a&page=2", BASE + "/cdata?x=1&y=2"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("a sitemap cut short keeps what it listed but is not complete")
        void cutShortIsIncomplete() throws IOException {
            // Jsoup's XML parser reports no error for this; without the check, the pages
            // past the cut read as deleted.
            Sitemap sitemap = parse("<urlset xmlns=\"" + NS + "\"><url><loc>" + BASE + "/a</loc></url><url><loc>" + BASE + "/b");

            assertTrue(sitemap.pageUrls().contains(BASE + "/a"), sitemap.pageUrls().toString());
            assertFalse(sitemap.complete());
            assertFalse(parse("<sitemapindex><sitemap><loc>" + BASE + "/s1.xml</loc></sitemap>").complete());
        }

        @Test
        @DisplayName("a closing root tag with a prefix or trailing whitespace is complete")
        void closedWithPrefixAndWhitespace() throws IOException {
            assertTrue(parse("<sm:urlset xmlns:sm=\"" + NS + "\"><sm:url><sm:loc>" + BASE + "/a</sm:loc></sm:url></sm:urlset>\n\n")
                    .complete());
        }

        @Test
        @DisplayName("comments, processing instructions and whitespace after the root are complete XML")
        void trailingMiscIsComplete() throws IOException {
            // Generators append these. Flagged as cut short, the site would never
            // reconcile deletions again.
            assertTrue(parse(urlset(BASE + "/a") + "\n<!-- generated by example in 0.2s -->\n").complete());
            assertTrue(parse(urlset(BASE + "/a") + "<?cache hit?>  <!-- a --><!-- b -->").complete());
        }

        @Test
        @DisplayName("a self-closing root is a complete, empty sitemap")
        void selfClosingRoot() throws IOException {
            Sitemap sitemap = parse("<?xml version=\"1.0\"?><urlset xmlns=\"" + NS + "\"/>");

            assertTrue(sitemap.pageUrls().isEmpty());
            assertTrue(sitemap.complete());
        }

        @Test
        @DisplayName("a trailing comment that was itself cut off is still truncation")
        void truncatedInsideTrailingComment() throws IOException {
            assertFalse(parse(urlset(BASE + "/a") + "<!-- generated by").complete());
            assertFalse(parse("<urlset><url><loc>" + BASE + "/a</loc></url><url/>").complete(),
                    "a self-closing child is not the root");
        }

        @Test
        @DisplayName("an HTML page served as a sitemap lists nothing and does not count as cut short")
        void htmlPageIsNotASitemap() throws IOException {
            // Plenty of sites answer /sitemap.xml with a 200 "not found" page. Treated
            // as an unread sitemap, it would stop deletions for every one of them.
            Sitemap sitemap = parse("<html><head><title>Not found</title></head><body><p>Nope<br>here</body></html>");

            assertTrue(sitemap.pageUrls().isEmpty());
            assertTrue(sitemap.complete());
        }

        @Test
        @DisplayName("only absolute http(s) URLs are taken")
        void onlyAbsoluteHttp() throws IOException {
            Sitemap sitemap = parse(urlset("/relative", "ftp://docs.example.com/f", "javascript:alert(1)", "", BASE + "/ok"));

            assertEquals(List.of(BASE + "/ok"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("a URL listed twice is taken once")
        void duplicates() throws IOException {
            assertEquals(List.of(BASE + "/a"), parse(urlset(BASE + "/a", BASE + "/a")).pageUrls());
        }

        @Test
        @DisplayName("no more than MAX_SITEMAP_URLS are taken from one sitemap")
        void urlCap() throws IOException {
            String[] locs = new String[5_100];
            for (int i = 0; i < locs.length; i++) {
                locs[i] = BASE + "/p" + i;
            }
            Sitemap sitemap = parse(urlset(locs));
            assertEquals(5_000, sitemap.pageUrls().size());
            assertFalse(sitemap.complete(), "a sitemap cut at the cap may list pages that were never read");
        }

        @Test
        @DisplayName("only the first part of a sitemap with very many tags is parsed, and it does not count as complete")
        void tagCap() throws IOException {
            String filler = "<a/>".repeat(WebCrawler.MAX_SITEMAP_TAGS);
            String head = "<urlset><url><loc>" + BASE + "/first</loc></url>";
            String tail = "<url><loc>" + BASE + "/last</loc></url></urlset>";

            Sitemap sitemap = parse(head + filler + tail);
            assertEquals(List.of(BASE + "/first"), sitemap.pageUrls());
            assertFalse(sitemap.complete(), "the pages past the cut were never read, so none may be taken for removed");
            assertTrue(parsedLength((head + filler + tail).getBytes(StandardCharsets.UTF_8)) < (head + filler).length());

            Sitemap whole = parse(head + "<a/>".repeat(WebCrawler.MAX_SITEMAP_TAGS - 20) + tail);
            assertEquals(List.of(BASE + "/first", BASE + "/last"), whole.pageUrls());
            assertTrue(whole.complete());
        }

        private static int parsedLength(byte[] xml) throws IOException {
            return WebCrawler.parsedLength(xml, XmlCharset.of(xml, null));
        }

        @Test
        @DisplayName("the same for very many attributes; words between the tags are not attributes")
        void attributeCap() throws IOException {
            byte[] attributes = ("<urlset><url" + " a".repeat(WebCrawler.MAX_SITEMAP_ATTRIBUTES + 1) + "/></urlset>")
                    .getBytes(StandardCharsets.UTF_8);
            assertEquals("<urlset>".length(), parsedLength(attributes));

            byte[] words = ("<urlset>" + " a".repeat(WebCrawler.MAX_SITEMAP_ATTRIBUTES + 1) + "</urlset>").getBytes(StandardCharsets.UTF_8);
            assertEquals(words.length, parsedLength(words));
        }

        @Test
        @DisplayName("text in a CDATA section, a comment or a quoted value is no attribute: what follows it is read")
        void attributeCapSkipsText() throws IOException {
            String words = "a ".repeat(WebCrawler.MAX_SITEMAP_ATTRIBUTES + 1);
            for (String text : List.of("<description><![CDATA[" + words + "]]></description>", "<!-- " + words + "-->",
                    "<media title=\"" + words + "\"/>")) {
                Sitemap feed = parse("<rss><channel><item><link>" + BASE + "/one</link>" + text + "</item><item><link>" + BASE
                        + "/two</link></item></channel></rss>");

                assertEquals(List.of(BASE + "/one", BASE + "/two"), feed.pageUrls());
                assertTrue(feed.complete());
            }
        }

        @Test
        @DisplayName("something that is not a sitemap yields nothing, not an exception")
        void garbage() throws IOException {
            assertTrue(parse("<html><body><a href=\"" + BASE + "/a\">a</a></body></html>").pageUrls().isEmpty());
            assertTrue(parse("").pageUrls().isEmpty());
            assertTrue(parse("<urlset><url><loc>" + BASE + "/unterminated").pageUrls().size() <= 1);
        }
    }

    @Nested
    @DisplayName("encodings")
    class Encodings {

        @Test
        @DisplayName("a UTF-8 byte-order mark before the declaration")
        void utf8Bom() throws IOException {
            byte[] body = withUtf8Bom(urlset(BASE + "/a").getBytes(StandardCharsets.UTF_8));

            assertEquals(List.of(BASE + "/a"), WebCrawler.parseSitemap(body, null, BASE + "/sitemap.xml").pageUrls());
        }

        @ParameterizedTest(name = "{0}")
        @DisplayName("a byte-order mark names the charset, of XML and of a plain list")
        @ValueSource(strings = {"UTF-8", "UTF-16BE", "UTF-16LE", "UTF-32BE", "UTF-32LE"})
        void byteOrderMarks(String charset) throws IOException {
            for (String body : List.of(urlset(BASE + "/a"), BASE + "/a\n")) {
                Sitemap sitemap = WebCrawler.parseSitemap(("\uFEFF" + body).getBytes(Charset.forName(charset)), null, BASE + "/sitemap.xml");
                assertEquals(List.of(BASE + "/a"), sitemap.pageUrls(), body);
                assertTrue(sitemap.complete(), body);
            }
        }

        @Test
        @DisplayName("UTF-16 with a byte-order mark")
        void utf16() throws IOException {
            byte[] body = urlset(BASE + "/a").replace("UTF-8", "UTF-16").getBytes(StandardCharsets.UTF_16);

            Sitemap sitemap = WebCrawler.parseSitemap(body, null, BASE + "/sitemap.xml");
            assertEquals(List.of(BASE + "/a"), sitemap.pageUrls());
            assertTrue(sitemap.complete(), "the closing tag is found in the declared encoding");
        }

        @ParameterizedTest
        @ValueSource(strings = {"IBM037", "IBM1047", "IBM500"})
        @DisplayName("a charset that is not compatible with ASCII is refused with the reason, however it is declared")
        void notAsciiCompatible(String charset) {
            byte[] declaration = ("<?xml version=\"1.0\" encoding=\"" + charset + "\"?>").getBytes(StandardCharsets.US_ASCII);
            byte[] rest = ("<urlset>" + "<x/>".repeat(1000) + "</urlset>").getBytes(Charset.forName(charset));
            byte[] body = Arrays.copyOf(declaration, declaration.length + rest.length);
            System.arraycopy(rest, 0, body, declaration.length, rest.length);

            for (byte[] sent : List.of(body, gzipped(body))) {
                var refused = assertThrows(IOException.class, () -> WebCrawler.parseSitemap(sent, null, BASE + "/sitemap.xml"));
                assertTrue(refused.getMessage().contains(charset) && refused.getMessage().contains("ASCII"), refused.getMessage());
            }
            assertThrows(IOException.class, () -> WebCrawler.parseSitemap("<urlset/>".getBytes(StandardCharsets.UTF_8), charset, BASE + "/s.xml"));
        }

        private static byte[] gzipped(byte[] body) {
            try {
                return gzip(body);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Test
        @DisplayName("the mark at the start decides, then the header, then the declaration; what each leaves open is UTF-8")
        void whichCharset() throws IOException {
            byte[] latin1 = urlset(BASE + "/\u00fcber").replace("UTF-8", "ISO-8859-1").getBytes(StandardCharsets.ISO_8859_1);
            byte[] utf8 = urlset(BASE + "/\u00fcber").replace("UTF-8", "utf-16").getBytes(StandardCharsets.UTF_8);
            byte[] utf16 = urlset(BASE + "/\u00fcber").getBytes(StandardCharsets.UTF_16LE);

            for (Sitemap sitemap : List.of(WebCrawler.parseSitemap(latin1, null, BASE), WebCrawler.parseSitemap(latin1, "no-such-charset", BASE),
                    WebCrawler.parseSitemap(utf8, null, BASE), WebCrawler.parseSitemap(utf8, "UTF-8", BASE),
                    WebCrawler.parseSitemap(withUtf8Bom(utf8), "ISO-8859-1", BASE), WebCrawler.parseSitemap(utf16, "UTF-16LE", BASE))) {
                assertEquals(List.of(BASE + "/\u00fcber"), sitemap.pageUrls());
                assertTrue(sitemap.complete());
            }
        }

        @Test
        @DisplayName("non-ASCII paths survive")
        void nonAsciiPaths() throws IOException {
            assertEquals(List.of(BASE + "/über-uns"), parse(urlset(BASE + "/über-uns")).pageUrls());
        }
    }

    @Nested
    @DisplayName("gzip")
    class Gzip {

        @Test
        @DisplayName("a gzipped urlset is read whatever the Content-Type")
        void gzippedUrlset() throws IOException {
            byte[] body = gzip(urlset(BASE + "/a").getBytes(StandardCharsets.UTF_8));

            assertEquals(List.of(BASE + "/a"), WebCrawler.parseSitemap(body, null, BASE + "/sitemap.xml.gz").pageUrls());
        }

        @Test
        @DisplayName("a gzipped index")
        void gzippedIndex() throws IOException {
            byte[] body = gzip(("<sitemapindex xmlns=\"" + NS + "\"><sitemap><loc>" + BASE + "/s1.xml.gz</loc></sitemap>"
                    + "</sitemapindex>").getBytes(StandardCharsets.UTF_8));

            assertEquals(List.of(BASE + "/s1.xml.gz"),
                    WebCrawler.parseSitemap(body, "ISO-8859-1", BASE + "/sitemap_index.xml.gz").childSitemaps());
        }

        @Test
        @DisplayName("a gzip bomb is read only up to the decompression cap")
        void decompressionIsCapped() throws IOException {
            // ~20 MB of padding compresses to a few kilobytes. The URL before it is
            // still found; the rest is never inflated.
            String head = "<urlset xmlns=\"" + NS + "\"><url><loc>" + BASE + "/first</loc></url><!--";
            byte[] padding = new byte[WebCrawler.MAX_DECOMPRESSED_SITEMAP_BYTES + 4 * 1024 * 1024];
            Arrays.fill(padding, (byte) ' ');
            var plain = new ByteArrayOutputStream();
            plain.write(head.getBytes(StandardCharsets.UTF_8));
            plain.write(padding);
            plain.write(("--><url><loc>" + BASE + "/after-the-cap</loc></url></urlset>").getBytes(StandardCharsets.UTF_8));
            byte[] body = gzip(plain.toByteArray());
            assertTrue(body.length < 1024 * 1024, "the compressed body fits the fetch cap: " + body.length);

            Sitemap sitemap = WebCrawler.parseSitemap(body, null, BASE + "/sitemap.xml.gz");

            assertEquals(List.of(BASE + "/first"), sitemap.pageUrls());
            assertFalse(sitemap.complete(), "what lay past the decompression cap was never read");
        }
    }

    @Nested
    @DisplayName("text sitemaps and feeds")
    class TextAndFeeds {

        @Test
        @DisplayName("a text sitemap is one URL per line; blank lines, CRLF and other lines are skipped")
        void textSitemap() throws IOException {
            Sitemap sitemap = parse(BASE + "/a\r\n\r\n  " + BASE + "/b  \n# a comment\nnot a url\n" + BASE + "/c");

            assertEquals(List.of(BASE + "/a", BASE + "/b", BASE + "/c"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("every character that ends a line ends one here")
        void textSitemapLineEnds() throws IOException {
            for (String end : List.of("\n", "\r", "\r\n", "\u000B", "\f", "\u0085", "\u2028", "\u2029")) {
                Sitemap sitemap = parse("# generated" + end + BASE + "/a" + end + BASE + "/b");

                assertEquals(List.of(BASE + "/a", BASE + "/b"), sitemap.pageUrls(), "U+%04X".formatted((int) end.charAt(0)));
            }
        }

        @Test
        @DisplayName("a text sitemap is read up to MAX_SITEMAP_URLS and then does not count as complete")
        void textUrlCap() throws IOException {
            var lines = new StringBuilder();
            for (int i = 0; i < 5_001; i++) {
                lines.append(BASE).append("/p").append(i).append('\n');
            }
            Sitemap capped = parse(lines.toString());
            assertEquals(5_000, capped.pageUrls().size());
            assertFalse(capped.complete());

            Sitemap whole = parse(BASE + "/a\n" + "x\n".repeat(6_000) + BASE + "/b");
            assertEquals(List.of(BASE + "/a", BASE + "/b"), whole.pageUrls());
            assertTrue(whole.complete());
        }

        @Test
        @DisplayName("a text sitemap with a byte-order mark and a declared charset")
        void textSitemapBomAndCharset() throws IOException {
            byte[] body = withUtf8Bom((BASE + "/café").getBytes(StandardCharsets.UTF_8));
            assertEquals(List.of(BASE + "/café"),
                    WebCrawler.parseSitemap(body, "UTF-8", BASE + "/sitemap.txt").pageUrls());

            byte[] latin1 = (BASE + "/café").getBytes(Charset.forName("ISO-8859-1"));
            assertEquals(List.of(BASE + "/café"),
                    WebCrawler.parseSitemap(latin1, "ISO-8859-1", BASE + "/sitemap.txt").pageUrls());
        }

        @Test
        @DisplayName("an RSS 2.0 feed lists its items' links, not the channel's")
        void rss() throws IOException {
            Sitemap sitemap = parse("<?xml version=\"1.0\"?><rss version=\"2.0\"><channel>"
                    + "<link>" + BASE + "/</link><title>Blog</title>"
                    + "<item><title>One</title><link>" + BASE + "/blog/one</link></item>"
                    + "<item><title>Two</title><link>" + BASE + "/blog/two</link></item>"
                    + "</channel></rss>");

            assertEquals(List.of(BASE + "/blog/one", BASE + "/blog/two"), sitemap.pageUrls());
        }

        @Test
        @DisplayName("an Atom feed lists its entries' alternate links, not self or edit links")
        void atom() throws IOException {
            Sitemap sitemap = parse("<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\">"
                    + "<link rel=\"self\" href=\"" + BASE + "/feed.atom\"/>"
                    + "<entry><link href=\"" + BASE + "/blog/one\"/></entry>"
                    + "<entry><link rel=\"alternate\" href=\"" + BASE + "/blog/two\"/>"
                    + "<link rel=\"edit\" href=\"" + BASE + "/api/edit/2\"/></entry>"
                    + "</feed>");

            assertEquals(List.of(BASE + "/blog/one", BASE + "/blog/two"), sitemap.pageUrls());
        }
    }
}
