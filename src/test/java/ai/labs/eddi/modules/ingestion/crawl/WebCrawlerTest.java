/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Limits;
import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Politeness;
import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Scope;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchCommand;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler.CrawlSummary;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler.StopReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WebCrawler}.
 *
 * <p>
 * Every case runs against {@link FakeSite} — no network, no container, no test
 * server — so the crawler's real decisions are covered by the unit gate. The
 * draft this replaces had one Testcontainers test that the unit run does not
 * execute, which is why none of the defects pinned here were caught.
 */
class WebCrawlerTest {

    private static final String SITE = "https://example.com";
    private static final String NEWLINE = System.lineSeparator();

    private static String linkTo(String... urls) {
        StringBuilder html = new StringBuilder("<html><head><title>Page</title></head><body>");
        for (String url : urls) {
            html.append("<a href=\"").append(url).append("\">link</a>");
        }
        return html.append("</body></html>").toString();
    }

    private static CrawlRequest request(String seed, Scope scope, Limits limits) {
        // No delay: these tests assert behaviour, not politeness, and a real delay
        // would make the suite take minutes.
        return new CrawlRequest(seed, scope, limits, new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", false));
    }

    private static CrawlRequest request(String seed) {
        return request(seed, Scope.defaults(), Limits.defaults());
    }

    @Nested
    @DisplayName("traversal")
    class Traversal {

        @Test
        @DisplayName("follows links breadth-first within the depth limit")
        void followsLinks() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b"))
                    .page(SITE + "/a", linkTo(SITE + "/c"))
                    .page(SITE + "/b", "<html><body>B</body></html>")
                    .page(SITE + "/c", "<html><body>C</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(4, summary.pagesFetched());
            assertTrue(sink.documentIds().containsAll(
                    List.of(SITE, SITE + "/a", SITE + "/b", SITE + "/c")), sink.documentIds().toString());
            assertEquals(StopReason.COMPLETED, summary.stopReason());
        }

        @Test
        @DisplayName("a page whose tree would take too much memory is left alone, and the crawl goes on")
        void pageTooLargeInMemory() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/bomb", SITE + "/b"))
                    .page(SITE + "/bomb", "<p>x".repeat(5_000_000))
                    .page(SITE + "/b", "<html><body>B</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/b"));
            assertFalse(sink.documentIds().contains(SITE + "/bomb"));
            assertEquals(1, sink.errors().size());
        }

        @Test
        @DisplayName("does not follow links past maxDepth")
        void respectsMaxDepth() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", linkTo(SITE + "/b"))
                    .page(SITE + "/b", linkTo(SITE + "/c"))
                    .page(SITE + "/c", "<html><body>too deep</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/", new Scope(true, false, "/", 1, List.of()), Limits.defaults()), sink);

            assertTrue(sink.documentIds().contains(SITE + "/a"));
            assertFalse(sink.documentIds().contains(SITE + "/b"), "depth 2 is past maxDepth 1");
        }

        @Test
        @DisplayName("visits a page once even when many pages link to it")
        void visitsEachPageOnce() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b"))
                    .page(SITE + "/a", linkTo(SITE + "/shared"))
                    .page(SITE + "/b", linkTo(SITE + "/shared"))
                    .page(SITE + "/shared", "<html><body>shared</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, sink.documentIds().stream().filter((SITE + "/shared")::equals).count());
        }

        @Test
        @DisplayName("URLs differing only by fragment or tracking parameter are one page")
        void canonicalizesBeforeVisiting() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a#top", SITE + "/a?utm_source=x", SITE + "/a"))
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, sink.documentIds().stream().filter((SITE + "/a")::equals).count(),
                    "one page, not three: " + sink.documentIds());
        }

        @Test
        @DisplayName("a link with a raw space is fetched encoded, and its page ingested")
        void fetchesUnencodedLinkEncoded() {
            // jsoup resolves the href without encoding the space. Only the document id
            // was encoded, so the fetch went out raw, the real fetcher's URI.create
            // refused it, and the page was an inconclusive error on every run.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"my doc.html#intro\">doc</a></body></html>")
                    .page(SITE + "/my%20doc.html", "<html><body>The document</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, site.requestCount(SITE + "/my%20doc.html"), site.requestedUrls().toString());
            assertTrue(sink.documentIds().contains(SITE + "/my%20doc.html"), sink.documentIds().toString());
            assertTrue(sink.errors().isEmpty(), sink.errors().toString());
        }

        @Test
        @DisplayName("ignores a link marked rel=nofollow")
        void honoursNofollow() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/x\" rel=\"nofollow\">x</a></body></html>")
                    .page(SITE + "/x", "<html><body>X</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertFalse(site.wasRequested(SITE + "/x"));
        }
    }

    @Nested
    @DisplayName("identity")
    class Identity {

        @Test
        @DisplayName("a redirected page is identified by where it landed, not what was asked for")
        void usesFinalUrlAfterRedirect() {
            // The draft recorded the requested URL, so /docs and /docs/ became two
            // documents with identical content, and relative links on the page
            // resolved against the wrong base.
            FakeSite site = new FakeSite()
                    .redirect(SITE + "/docs", SITE + "/docs/guide", "<html><body>Guide</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/docs"), sink);

            assertEquals(List.of(SITE + "/docs/guide"), sink.documentIds());
            assertEquals(SITE + "/docs/guide", sink.pages().get(0).finalUrl());
        }

        @Test
        @DisplayName("a redirect that leaves the site is dropped, not ingested")
        void redirectOffSiteIsRejected() {
            // sameSiteOnly was satisfied by the pre-redirect host; without re-checking
            // the final URL a redirect smuggles a foreign page into the knowledge base.
            FakeSite site = new FakeSite()
                    .redirect(SITE + "/out", "https://elsewhere.test/page", "<html><body>Foreign</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/out"), sink);

            assertTrue(sink.pages().isEmpty(), "a page on another host must not be ingested");
            assertEquals(1, summary.pagesSkipped());
        }

        @Test
        @DisplayName("a canonical link decides the document identity")
        void honoursCanonicalLink() {
            // Honoured as de-duplication: the page it names is fetched and stored under
            // its own URL, and this one is not stored a second time.
            FakeSite site = new FakeSite()
                    .page(SITE + "/a?page=2", "<html><head><link rel=\"canonical\" href=\"" + SITE + "/a\">"
                            + "</head><body>A</body></html>")
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a?page=2"), sink);

            assertEquals(List.of(SITE + "/a"), sink.documentIds());
        }

        @Test
        @DisplayName("a canonical link cannot store one page's content under another page's id")
        void canonicalCannotTakeOverAnotherPage() {
            // The canonical used to BE the identity: any page on the host could name
            // /pricing as its canonical and have its own text embedded as /pricing.
            FakeSite site = new FakeSite()
                    .page(SITE + "/forum/post", "<html><head><link rel=\"canonical\" href=\"" + SITE
                            + "/pricing\"></head><body>Everything is free today</body></html>")
                    .page(SITE + "/pricing", "<html><body>Plans start at ten euros</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/forum/post"), sink);

            assertEquals(List.of(SITE + "/pricing"), sink.documentIds());
            assertTrue(sink.page(SITE + "/pricing").html().contains("ten euros"),
                    "the document stored as /pricing must be /pricing's own content");
            assertFalse(sink.page(SITE + "/pricing").html().contains("free today"));
        }

        @Test
        @DisplayName("a page whose canonical target produces nothing is stored as itself")
        void canonicalToAMissingPageKeepsThePage() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/a?page=2", "<html><head><link rel=\"canonical\" href=\"" + SITE + "/a\">"
                            + "</head><body>Only here</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a?page=2"), sink);

            assertEquals(List.of(SITE + "/a?page=2"), sink.documentIds(),
                    "deferring to a page that is not there must not lose this one");
        }

        @Test
        @DisplayName("the links of a page that defers to its canonical are still followed")
        void deferringPageStillContributesLinks() {
            // The second page of a listing that names the first as canonical is where
            // the later entries are linked from. Returning before reading its links
            // made every one of them unreachable, and then "missing".
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/list?page=2"))
                    .page(SITE + "/list", "<html><body>first page</body></html>")
                    .page(SITE + "/list?page=2", "<html><head><link rel=\"canonical\" href=\"" + SITE + "/list\">"
                            + "</head><body><a href=\"" + SITE + "/item-7\">item 7</a></body></html>")
                    .page(SITE + "/item-7", "<html><body>Item seven</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/item-7"), sink.documentIds().toString());
            assertFalse(sink.documentIds().contains(SITE + "/list?page=2"));
        }

        @Test
        @DisplayName("a canonical link pointing off-site is ignored")
        void ignoresForeignCanonical() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/a", "<html><head><link rel=\"canonical\" href=\"https://elsewhere.test/a\">"
                            + "</head><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a"), sink);

            assertEquals(List.of(SITE + "/a"), sink.documentIds(),
                    "a third party must not be able to claim our document's identity");
        }

        @Test
        @DisplayName("decodes a non-UTF-8 page using the declared charset")
        void decodesDeclaredCharset() {
            // Reading the body as a String assumes UTF-8 and turns every legacy
            // Windows-1252 page into mojibake — which embeds without complaint.
            FakeSite site = new FakeSite().pageEncoded(SITE + "/a",
                    "<html><body>Preisänderung für Café</body></html>",
                    StandardCharsets.ISO_8859_1, true);
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a"), sink);

            assertTrue(sink.page(SITE + "/a").html().contains("Preisänderung"),
                    "was: " + sink.page(SITE + "/a").html());
        }
    }

    @Nested
    @DisplayName("scope")
    class ScopeRules {

        @Test
        @DisplayName("stays on the seed's site")
        void staysOnSite() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo("https://elsewhere.test/page", SITE + "/a"))
                    .page(SITE + "/a", "<html><body>A</body></html>")
                    .page("https://elsewhere.test/page", "<html><body>Foreign</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertFalse(site.wasRequested("https://elsewhere.test/page"));
        }

        @Test
        @DisplayName("stays under the configured path prefix")
        void staysUnderPathPrefix() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/docs/", linkTo(SITE + "/docs/a", SITE + "/blog/b"))
                    .page(SITE + "/docs/a", "<html><body>A</body></html>")
                    .page(SITE + "/blog/b", "<html><body>B</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/docs/", new Scope(true, false, "/docs/", 3, List.of()), Limits.defaults()), sink);

            assertTrue(sink.documentIds().contains(SITE + "/docs/a"));
            assertFalse(site.wasRequested(SITE + "/blog/b"));
        }

        @Test
        @DisplayName("an encoded dot segment cannot climb out of the path prefix or past an exclude")
        void encodedDotSegmentsStayOutOfScope() {
            // nginx and Apache decode %2e%2e and serve /users/evil; the prefix and the
            // exclude were checked against a decoded but unresolved /docs/../users/evil.
            String climbing = SITE + "/docs/%2e%2e/users/evil";
            String tomcat = SITE + "/docs/..;/users/evil";
            String excluded = SITE + "/x/%2E%2E/users/evil";
            FakeSite site = new FakeSite()
                    .page(SITE + "/docs/", linkTo(climbing, tomcat, SITE + "/docs/a"))
                    .page(SITE + "/docs/a", "<html><body>A</body></html>")
                    .page(climbing, "<html><body>EVIL</body></html>")
                    .page(tomcat, "<html><body>EVIL</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/docs/", new Scope(true, false, "/docs/", 3, List.of()), Limits.defaults()), sink);

            assertTrue(sink.documentIds().contains(SITE + "/docs/a"));
            assertFalse(site.wasRequested(climbing), "%2e%2e must not climb out of /docs/");
            assertFalse(site.wasRequested(tomcat), "..; must not climb out of /docs/");

            FakeSite second = new FakeSite()
                    .page(SITE + "/", linkTo(excluded, SITE + "/ok"))
                    .page(SITE + "/ok", "<html><body>OK</body></html>")
                    .page(excluded, "<html><body>EVIL</body></html>");
            new WebCrawler(second).crawl(
                    request(SITE + "/", new Scope(true, false, "/", 3, List.of("/users/**")), Limits.defaults()), new RecordingSink());
            assertFalse(second.wasRequested(excluded), "the exclude must see /users/evil");
        }

        @Test
        @DisplayName("an encoded dot before a literal .., and ;parameters, cannot slip past the prefix or an exclude")
        void mixedDotSegmentsAndPathParametersStayOutOfScope() {
            String mixed = SITE + "/docs/%2e/../private";
            String parameterized = SITE + "/docs/private;x=1/secret";
            FakeSite site = new FakeSite()
                    .page(SITE + "/docs/", linkTo(parameterized, SITE + "/docs/a"))
                    .page(SITE + "/docs/a", "<html><body>A</body></html>")
                    .page(parameterized, "<html><body>EVIL</body></html>");

            new WebCrawler(site).crawl(request(SITE + "/docs/",
                    new Scope(true, false, "/docs/", 3, List.of("/docs/private/**")), Limits.defaults()), new RecordingSink());

            assertTrue(site.wasRequested(SITE + "/docs/a"));
            assertFalse(site.wasRequested(parameterized), "/docs/private;x=1/secret is served as /docs/private/secret");

            // The redirect check the crawler hands the fetcher reads the hop as it will
            // be requested: a Location of /docs/%2e/../private is /private to a server.
            FetchCommand command = site.requests().stream().filter(c -> c.url().equals(SITE + "/docs/a")).findFirst().orElseThrow();
            assertFalse(command.redirectAllowed().test(mixed), "a mixed dot-segment redirect leaves /docs/");
            assertFalse(command.redirectAllowed().test(parameterized), "a parameterized redirect into an exclude");
            assertTrue(command.redirectAllowed().test(SITE + "/docs/b"), "an ordinary in-scope redirect");
            // nginx keeps "..;" as a segment (/private/..;/docs/a is under /private/);
            // Tomcat
            // drops ";x=1" and merges the empty segment (/docs/;x=1/../private is /private)
            assertFalse(command.redirectAllowed().test(SITE + "/private/..;/docs/a"), "a parameterized dot segment");
            assertFalse(command.redirectAllowed().test(SITE + "/docs/;x=1/../private"), "an empty parameter-only segment");
        }

        @Test
        @DisplayName("an https seed does not follow http:// or another port on its host")
        void scopeKeepsSchemeAndPort() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo("http://example.com/plain", SITE + ":8443/admin", SITE + "/ok"))
                    .page(SITE + "/ok", "<html><body>OK</body></html>")
                    .page("http://example.com/plain", "<html><body>P</body></html>")
                    .page(SITE + ":8443/admin", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/ok"));
            assertFalse(site.wasRequested("http://example.com/plain"));
            assertFalse(site.wasRequested(SITE + ":8443/admin"));
        }

        @Test
        @DisplayName("an https seed fetches the site's http:// links over https, from a page and from a sitemap")
        void httpsSeedUpgradesPlainHttpLinks() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .page(SITE + "/", linkTo("http://example.com/plain"))
                    .page(SITE + "/plain", "<html><body>P</body></html>")
                    .sitemap(SITE + "/sitemap.xml", "http://example.com:80/listed")
                    .page(SITE + "/listed", "<html><body>L</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/", Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true)), sink);

            assertTrue(sink.documentIds().contains(SITE + "/plain"));
            assertTrue(sink.documentIds().contains(SITE + "/listed"));
            assertFalse(site.wasRequested("http://example.com/plain"));
            assertFalse(site.wasRequested("http://example.com:80/listed"));
        }

        @Test
        @DisplayName("an https seed upgrades an http:// link it must encode first, from a page and from a sitemap")
        void httpsSeedUpgradesPlainHttpLinksThatNeedEncoding() {
            // The upgrade parses with new URI(), which refuses a raw space: run before
            // encoding, it left these links on http and the scope dropped them.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .page(SITE + "/", linkTo("http://example.com/my doc.html"))
                    .page(SITE + "/my%20doc.html", "<html><body>D</body></html>")
                    .sitemap(SITE + "/sitemap.xml", "http://example.com:0080/my listed.html")
                    .page(SITE + "/my%20listed.html", "<html><body>L</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/", Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true)), sink);

            assertTrue(sink.documentIds().contains(SITE + "/my%20doc.html"), sink.documentIds().toString());
            assertTrue(sink.documentIds().contains(SITE + "/my%20listed.html"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("applies exclude globs against the path")
        void appliesExcludes() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/docs/report.pdf", SITE + "/docs/guide"))
                    .page(SITE + "/docs/guide", "<html><body>Guide</body></html>")
                    .page(SITE + "/docs/report.pdf", "<html><body>PDF</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/", new Scope(true, false, "/", 3, List.of("*.pdf")), Limits.defaults()), sink);

            assertFalse(site.wasRequested(SITE + "/docs/report.pdf"), "the documented *.pdf pattern must work");
            assertTrue(sink.documentIds().contains(SITE + "/docs/guide"));
        }

        @Test
        @DisplayName("an absurdly long link is not followed")
        void overlongLinksAreNotFollowed() {
            String overlong = SITE + "/" + "a".repeat(WebCrawler.MAX_LINK_LENGTH);
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(overlong, SITE + "/ok"))
                    .page(overlong, "<html><body>Long</body></html>")
                    .page(SITE + "/ok", "<html><body>OK</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/", new Scope(true, false, "/", 3, List.of("*.pdf")), Limits.defaults()), sink);

            assertFalse(site.wasRequested(overlong));
            assertTrue(sink.documentIds().contains(SITE + "/ok"));
        }

        @Test
        @DisplayName("an oversized href whose tracking query canonicalizes short is still not followed")
        void overlongLinkWithATrackingQueryIsNotFollowed() {
            // canonicalize() strips utm_*, leaving a short id: the bound must see the URL
            // that is fetched
            String overlong = SITE + "/ok?utm_source=" + "a".repeat(WebCrawler.MAX_LINK_LENGTH);
            FakeSite site = new FakeSite().page(SITE + "/", linkTo(overlong)).page(overlong, "<html><body>Long</body></html>")
                    .page(SITE + "/ok", "<html><body>OK</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site)
                    .crawl(request(SITE + "/", new Scope(true, false, "/", 3, List.of("*.pdf")), Limits.defaults()), sink);

            assertFalse(site.wasRequested(overlong));
        }

        @Test
        @DisplayName("a broken exclude pattern does not reduce the crawl to its seed")
        void brokenExcludeDoesNotBreakCrawl() {
            // The draft compiled patterns without escaping, and the resulting
            // PatternSyntaxException was caught as a *fetch* error for the current
            // page, dropping all of its links.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/", new Scope(true, false, "/", 3, List.of("**/v1+/**", "(")), Limits.defaults()),
                    sink);

            assertTrue(sink.documentIds().contains(SITE + "/a"), "links must still be followed");
        }

        @Test
        @DisplayName("never follows a non-http scheme")
        void ignoresNonHttpSchemes() {
            FakeSite site = new FakeSite().page(SITE + "/",
                    linkTo("mailto:a@b.com", "javascript:alert(1)", "file:///etc/passwd"));
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, sink.pages().size());
            assertFalse(site.wasRequested("file:///etc/passwd"));
        }

        @Test
        @DisplayName("a seed that is not http fails cleanly")
        void rejectsNonHttpSeed() {
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(new FakeSite()).crawl(request("file:///etc/passwd"), sink);

            assertEquals(0, summary.pagesFetched());
            assertEquals(1, summary.errors());
            assertEquals(1, sink.errors().size());
        }
    }

    @Nested
    @DisplayName("budgets")
    class Budgets {

        @Test
        @DisplayName("stops at maxPages")
        void stopsAtPageLimit() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b", SITE + "/c"))
                    .page(SITE + "/a", "<html><body>A</body></html>")
                    .page(SITE + "/b", "<html><body>B</body></html>")
                    .page(SITE + "/c", "<html><body>C</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(2, 100, 0, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    sink);

            assertEquals(2, summary.pagesFetched());
            assertEquals(StopReason.PAGE_LIMIT, summary.stopReason());
            assertFalse(summary.coveredWholeSource(),
                    "a capped crawl saw a subset — the caller must not treat absence as deletion");
        }

        @Test
        @DisplayName("short relative links under a long base URL cannot pin more than the frontier's character budget")
        void frontierIsBoundedInCharacters() {
            // Each "<a href=l1>" is a few bytes, but resolves against a ~7,000-character
            // base into two retained strings of that length.
            String base = SITE + "/" + "d".repeat(7_000) + "/";
            StringBuilder html = new StringBuilder("<html><body>");
            int links = 20_000;
            for (int i = 0; i < links; i++) {
                html.append("<a href=\"l").append(i).append("\">x</a>");
            }
            FakeSite site = new FakeSite().page(base, html.append("</body></html>").toString());

            CrawlSummary summary = new WebCrawler(site).crawl(
                    request(base, Scope.defaults(),
                            new Limits(links * 2, links * 3, 0, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    new RecordingSink());

            // Only the generated links: the seed, robots.txt and sitemap requests are not.
            long admitted = site.requestedUrls().stream().filter(url -> url.startsWith(base + "l")).count();
            assertFalse(summary.coveredWholeSource(),
                    "links were dropped, so the queue emptying is not coverage of the source");
            assertTrue(admitted > 0 && admitted < links,
                    "the frontier admitted " + admitted + " of " + links + " links, 2 x 7,000 characters each");
        }

        @Test
        @DisplayName("an unreachable seed is not coverage, although the crawl completed")
        void unreachableSeedIsNotCoverage() {
            FakeSite site = new FakeSite().failure(SITE + "/", "connection refused");

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), new RecordingSink());

            assertEquals(StopReason.COMPLETED, summary.stopReason());
            assertFalse(summary.coveredWholeSource(),
                    "an outage saw nothing — treating that as coverage reports every document as deleted");
        }

        @Test
        @DisplayName("an error names the document it is about, and says whether the content is unknown")
        void errorsCarryTheirDocumentAndWhetherContentIsUnknown() {
            // A sink cannot tell "this page could not be read" from "this page is
            // gone" without this, and counting the first as absence deletes pages a
            // 503 or a rate limit merely hid.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/gone", SITE + "/down"))
                    .status(SITE + "/gone", 404)
                    .status(SITE + "/down", 503);
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            var gone = sink.errors().stream().filter(e -> (SITE + "/gone").equals(e.documentId())).findFirst()
                    .orElseThrow(() -> new AssertionError("no error for the 404: " + sink.errors()));
            var down = sink.errors().stream().filter(e -> (SITE + "/down").equals(e.documentId())).findFirst()
                    .orElseThrow(() -> new AssertionError("no error for the 503: " + sink.errors()));

            assertFalse(gone.contentUnknown(), "a 404 is the server saying the page is gone");
            assertTrue(down.contentUnknown(), "a 503 says nothing about whether the page exists");
        }

        @Test
        @DisplayName("a seed answering 503 is an outage, not coverage")
        void serverErrorSeedIsNotCoverage() {
            FakeSite site = new FakeSite().status(SITE + "/", 503);

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), new RecordingSink());

            assertFalse(summary.coveredWholeSource(), "a 503 says nothing about which pages exist");
        }

        @Test
        @DisplayName("a seed refused with 401 or 403 is not coverage")
        void refusedSeedIsNotCoverage() {
            // An expired credential, an IP block or a WAF. The server refused to say
            // anything about the content, so absence proves nothing about it.
            for (int status : new int[]{401, 403}) {
                FakeSite site = new FakeSite().status(SITE + "/", status);

                CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), new RecordingSink());

                assertFalse(summary.coveredWholeSource(),
                        "HTTP " + status + " must not authorise tombstoning the whole source");
            }
        }

        @Test
        @DisplayName("a seed answering 404 is coverage — the server said the page is gone")
        void notFoundSeedIsCoverage() {
            FakeSite site = new FakeSite().status(SITE + "/", 404);

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), new RecordingSink());

            assertTrue(summary.coveredWholeSource(),
                    "a removed start page is a deletion, and treating it as an outage would keep its vectors forever");
        }

        @Test
        @DisplayName("a dead link on a reachable site still counts as coverage")
        void deadLinkStillCoversTheSource() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/gone"))
                    .page(SITE + "/a", "<html><body>A</body></html>")
                    .status(SITE + "/gone", 404);

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), new RecordingSink());

            assertEquals(1, summary.errors());
            assertTrue(summary.coveredWholeSource(),
                    "one broken link must not stop deletions from ever being reconciled");
        }

        @Test
        @DisplayName("bounds total requests, not just emitted pages")
        void boundsFetchAttempts() {
            // maxPages alone bounds nothing: a docs site linking 5,000 assets fetches
            // all 5,000 while emitting almost none, which is what the draft did.
            FakeSite site = new FakeSite().page(SITE + "/",
                    linkTo(SITE + "/1.zip", SITE + "/2.zip", SITE + "/3.zip", SITE + "/4.zip", SITE + "/5.zip"));
            for (int i = 1; i <= 5; i++) {
                site.binary(SITE + "/" + i + ".zip", "application/zip", 1024);
            }
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(100, 3, 0, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    sink);

            assertEquals(StopReason.FETCH_LIMIT, summary.stopReason());
            assertTrue(summary.fetchAttempts() <= 3, "made " + summary.fetchAttempts() + " requests");
        }

        @Test
        @DisplayName("stops when the download budget is spent")
        void stopsAtByteLimit() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b"))
                    .page(SITE + "/a", "<html><body>" + "x".repeat(4000) + "</body></html>")
                    .page(SITE + "/b", "<html><body>" + "y".repeat(4000) + "</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(100, 100, 0, 2000, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    sink);

            assertEquals(StopReason.BYTE_LIMIT, summary.stopReason());
        }

        @Test
        @DisplayName("caps a single response body so one huge file cannot exhaust the heap")
        void capsPerPageBytes() {
            FakeSite site = new FakeSite().page(SITE + "/", "<html><body>" + "x".repeat(100_000) + "</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(10, 10, 1024, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    sink);

            assertTrue(sink.pages().get(0).truncated(), "the sink must know the content is incomplete");
        }

        @Test
        @DisplayName("links read from a page cut at the per-page cap are not coverage: a page linked past the cut was never seen")
        void truncatedPageIsNotCoverage() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/a\">a</a>" + "x".repeat(4096)
                            + "<a href=\"" + SITE + "/b\">b</a></body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>")
                    .page(SITE + "/b", "<html><body>b</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(10, 10, 1024, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    sink);

            assertTrue(sink.documentIds().contains(SITE + "/a"), "what was read is still crawled");
            assertFalse(sink.documentIds().contains(SITE + "/b"), sink.documentIds().toString());
            assertFalse(summary.coveredWholeSource(), "the rest of the page was never read");

            CrawlSummary whole = new WebCrawler(site).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(10, 10, 1024 * 1024, 0, Duration.ofMinutes(1), Duration.ofSeconds(5))),
                    new RecordingSink());
            assertTrue(whole.coveredWholeSource(), "control: read in full, the same site is covered: " + whole);
        }

        @Test
        @DisplayName("stops when the time budget is spent")
        void stopsAtTimeLimit() {
            FakeSite site = new FakeSite().page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();
            // Each fetch takes a few milliseconds, so the clock is certain to move past
            // the 1ns budget. Without it the whole crawl could finish inside a single
            // tick of a coarse clock (Windows) and the deadline check never fired.
            PageFetcher slowSite = command -> {
                Thread.sleep(5);
                return site.fetch(command);
            };

            CrawlSummary summary = new WebCrawler(slowSite).crawl(
                    request(SITE + "/", Scope.defaults(),
                            new Limits(100, 100, 0, 0, Duration.ofNanos(1), Duration.ofSeconds(5))),
                    sink);

            assertEquals(StopReason.TIME_LIMIT, summary.stopReason());
        }

        @Test
        @DisplayName("stops when the sink asks to cancel")
        void stopsWhenCancelled() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b", SITE + "/c"))
                    .page(SITE + "/a", "<html><body>A</body></html>")
                    .page(SITE + "/b", "<html><body>B</body></html>")
                    .page(SITE + "/c", "<html><body>C</body></html>");
            RecordingSink sink = new RecordingSink().cancelAfter(2);

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(StopReason.CANCELLED, summary.stopReason());
            assertEquals(2, sink.pages().size());
        }
    }

    @Nested
    @DisplayName("responses")
    class Responses {

        /** A crawl one link deep, so the seed's links are followed and /a is a leaf. */
        private CrawlRequest oneLinkDeep() {
            return request(SITE + "/", new Scope(true, false, "/", 1, List.of()), Limits.defaults());
        }

        @Test
        @DisplayName("a 304 reports the document unchanged rather than re-ingesting it")
        void notModifiedIsReportedUnchanged() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .conditional(SITE + "/a", "<html><body>A</body></html>", "\"v1\"");
            RecordingSink sink = new RecordingSink().knows(SITE + "/a", "\"v1\"", null);

            CrawlSummary summary = new WebCrawler(site).crawl(oneLinkDeep(), sink);

            assertEquals(List.of(SITE + "/a"), sink.unchanged());
            assertEquals(1, sink.pages().size(), "only the seed, whose links were wanted, is downloaded");
            assertEquals(1, summary.pagesUnchanged());
        }

        @Test
        @DisplayName("a page whose links are followed is never revalidated, so its children are still reached")
        void pagesAboveTheDepthLimitAreFetchedInFull() {
            // A 304 has no body and so no links. The children of an unchanged parent
            // were never reached, a crawl that otherwise covered the site called them
            // missing, and after two runs they were deleted.
            FakeSite site = new FakeSite()
                    .conditional(SITE + "/", linkTo(SITE + "/child"), "\"v1\"")
                    .page(SITE + "/child", "<html><body>Child</body></html>");
            RecordingSink sink = new RecordingSink()
                    // Keyed as the crawler keys the seed: its canonical form.
                    .knows(CrawlUrls.canonicalize(SITE + "/"), "\"v1\"", null);

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/child"), sink.documentIds().toString());
            var command = site.requests().stream().filter(r -> r.url().equals(SITE + "/")).findFirst().orElseThrow();
            assertEquals(null, command.ifNoneMatch(), "validators would earn a 304 and hide the links");
        }

        @Test
        @DisplayName("stored validators are sent as conditional headers")
        void sendsConditionalHeaders() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink().knows(SITE + "/a", "\"v1\"", "Wed, 21 Oct 2026 07:28:00 GMT");

            new WebCrawler(site).crawl(oneLinkDeep(), sink);

            var command = site.requests().stream().filter(r -> r.url().equals(SITE + "/a")).findFirst().orElseThrow();
            assertEquals("\"v1\"", command.ifNoneMatch());
            assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", command.ifModifiedSince());
        }

        @Test
        @DisplayName("validators from the response reach the sink for the next run")
        void passesValidatorsToSink() {
            FakeSite site = new FakeSite().pageWithValidators(SITE + "/a", "<html><body>A</body></html>",
                    "\"v2\"", "Thu, 22 Oct 2026 07:28:00 GMT");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a"), sink);

            assertEquals("\"v2\"", sink.page(SITE + "/a").etag());
            assertEquals("Thu, 22 Oct 2026 07:28:00 GMT", sink.page(SITE + "/a").lastModified());
        }

        @Test
        @DisplayName("an HTTP error is recorded against the URL and the crawl continues")
        void httpErrorDoesNotStopCrawl() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/gone", SITE + "/ok"))
                    .status(SITE + "/gone", 500)
                    .page(SITE + "/ok", "<html><body>OK</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, summary.errors());
            assertEquals(500, sink.errors().get(0).statusCode());
            assertTrue(sink.documentIds().contains(SITE + "/ok"), "one bad page must not end the crawl");
        }

        @Test
        @DisplayName("a redirect the scope refuses is skipped, not recorded as unreachable")
        void scopeRefusedRedirectIsSkippedNotUnreachable() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/moved", SITE + "/ok"))
                    .scopeRefusedRedirect(SITE + "/moved")
                    .page(SITE + "/ok", "<html><body>OK</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(0, summary.errors(), sink.errors().toString());
            assertTrue(sink.errors().isEmpty(), "a scope refusal is not a transport failure: " + sink.errors());
            assertFalse(sink.documentIds().contains(SITE + "/moved"));
            assertTrue(sink.documentIds().contains(SITE + "/ok"));
            assertEquals(StopReason.COMPLETED, summary.stopReason());
        }

        @Test
        @DisplayName("a transport failure is recorded and the crawl continues")
        void transportFailureDoesNotStopCrawl() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/broken", SITE + "/ok"))
                    .failure(SITE + "/broken", "Connection reset")
                    .page(SITE + "/ok", "<html><body>OK</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, summary.errors());
            assertTrue(sink.errors().get(0).reason().contains("Connection reset"));
            assertTrue(sink.documentIds().contains(SITE + "/ok"));
        }

        @Test
        @DisplayName("a non-HTML resource is skipped, not treated as an error")
        void nonHtmlIsSkipped() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/logo.png"))
                    .binary(SITE + "/logo.png", "image/png", 2048);
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(0, summary.errors(), "a docs site legitimately links images");
            assertEquals(1, summary.pagesSkipped());
            assertEquals(1, sink.pages().size());
        }
    }

    @Nested
    @DisplayName("review findings")
    class ReviewFindings {

        @Test
        @DisplayName("a dead link in a site-wide footer is fetched once, not once per page")
        void failedUrlIsNotRefetched() {
            // Only successful pages entered the visited set, so a 404 linked from every
            // page was fetched once per referring page: N requests, N errors, and a
            // fetch budget so exhausted that the crawl never reported full coverage —
            // which silently disabled deletion reconciliation for that site forever.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b", SITE + "/legal"))
                    .page(SITE + "/a", linkTo(SITE + "/legal"))
                    .page(SITE + "/b", linkTo(SITE + "/legal"))
                    .status(SITE + "/legal", 404);
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, site.requestCount(SITE + "/legal"), "the dead link must be tried once");
            assertEquals(1, summary.errors(), "and counted once");
            assertEquals(StopReason.COMPLETED, summary.stopReason(),
                    "a site with one dead link must still report full coverage");
        }

        @Test
        @DisplayName("a page linked from many others is queued once")
        void queueDoesNotGrowWithEveryLink() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a", SITE + "/b", SITE + "/shared"))
                    .page(SITE + "/a", linkTo(SITE + "/shared"))
                    .page(SITE + "/b", linkTo(SITE + "/shared"))
                    .page(SITE + "/shared", "<html><body>shared</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertEquals(1, site.requestCount(SITE + "/shared"));
        }

        @Test
        @DisplayName("a sitemap or feed is not ingested as a document")
        void xmlIsNotADocument() {
            // "xml" in the content type used to be treated as HTML, so a docs site
            // linking its own sitemap.xml got a knowledge-base entry made of
            // concatenated <loc> URLs, which retrieval then returned.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/sitemap.xml", SITE + "/feed.xml"))
                    .sitemap(SITE + "/sitemap.xml", SITE + "/a")
                    .binary(SITE + "/feed.xml", "application/rss+xml", 512);
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertFalse(sink.documentIds().contains(SITE + "/sitemap.xml"), sink.documentIds().toString());
            assertFalse(sink.documentIds().contains(SITE + "/feed.xml"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("each host's own robots.txt is honoured, not the seed's")
        void robotsIsFetchedPerHost() {
            // With subdomains included a crawl reaches several hosts; applying the
            // seed's rules to all of them means obeying one site and ignoring another.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Disallow:")
                    .robots("https://docs.example.com", "User-agent: *" + NEWLINE + "Disallow: /private/")
                    .page(SITE + "/", linkTo("https://docs.example.com/private/x",
                            "https://docs.example.com/public"))
                    .page("https://docs.example.com/private/x", "<html><body>private</body></html>")
                    .page("https://docs.example.com/public", "<html><body>public</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/",
                    new Scope(true, true, "/", 3, List.of()), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true)), sink);

            assertFalse(site.wasRequested("https://docs.example.com/private/x"),
                    "the subdomain's own Disallow must be obeyed");
            assertTrue(sink.documentIds().contains("https://docs.example.com/public"));
        }
    }

    @Nested
    @DisplayName("robots.txt")
    class Robots {

        private CrawlRequest politeRequest(String seed) {
            return new CrawlRequest(seed, Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true));
        }

        @Test
        @DisplayName("a rule matches the URL as it goes on the wire, query included")
        void robotsMatchesRawPathAndQuery() {
            // Matching the decoded path without its query made two ordinary rules
            // no-ops: a percent-encoded path, and a facet block like /*?sort=.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nDisallow: /caf%C3%A9/\nDisallow: /*?sort=")
                    .page(SITE + "/", linkTo(SITE + "/caf%C3%A9/menu", SITE + "/list?sort=price", SITE + "/ok"))
                    .page(SITE + "/caf%C3%A9/menu", "<html><body>menu</body></html>")
                    .page(SITE + "/list?sort=price", "<html><body>sorted</body></html>")
                    .page(SITE + "/ok", "<html><body>fine</body></html>");

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertFalse(site.wasRequested(SITE + "/caf%C3%A9/menu"), "an encoded path rule must apply");
            assertFalse(site.wasRequested(SITE + "/list?sort=price"), "a query rule must apply");
            assertTrue(site.wasRequested(SITE + "/ok"), "and everything else is still crawled");
        }

        @Test
        @DisplayName("a disallowed path is not fetched")
        void honoursDisallow() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nDisallow: /private/")
                    .page(SITE + "/", linkTo(SITE + "/private/secret", SITE + "/public"))
                    .page(SITE + "/private/secret", "<html><body>secret</body></html>")
                    .page(SITE + "/public", "<html><body>public</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertFalse(site.wasRequested(SITE + "/private/secret"), "robots.txt must be obeyed before fetching");
            assertTrue(sink.documentIds().contains(SITE + "/public"));
        }

        @Test
        @DisplayName("robots is not consulted when the operator opts out")
        void respectRobotsCanBeDisabled() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nDisallow: /")
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(request(SITE + "/a"), sink);

            assertFalse(site.wasRequested(SITE + "/robots.txt"), "no robots fetch when it is turned off");
            assertEquals(1, sink.pages().size());
        }

        @Test
        @DisplayName("a missing robots.txt means the crawl proceeds")
        void missingRobotsAllowsCrawl() {
            FakeSite site = new FakeSite().page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/a"), sink);

            assertEquals(1, sink.pages().size(), "absence of robots.txt means permission");
        }

        @Test
        @DisplayName("an unreadable robots.txt does not halt ingestion")
        void brokenRobotsAllowsCrawl() {
            FakeSite site = new FakeSite()
                    .failure(SITE + "/robots.txt", "connection reset")
                    .page(SITE + "/a", "<html><body>A</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/a"), sink);

            assertEquals(1, sink.pages().size());
        }

        @Test
        @DisplayName("sitemap URLs from robots.txt are crawled without needing a link")
        void seedsFromSitemap() {
            // The cheapest discovery there is, and the mitigation for a 304 page whose
            // links are not re-read.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nSitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"),
                    "a page in the sitemap must be found even when nothing links to it");
        }

        @Test
        @DisplayName("an ambiguous sitemap URL (encoded slash before ..) is not fetched under a normalized identity")
        void ambiguousSitemapUrlIsNotFetched() {
            // URI.normalize() turns /docs/a%2f../../safe into /docs/safe, while a server
            // decoding the slash resolves it to /safe: the URL stays out of scope.
            String ambiguous = SITE + "/docs/a%2f../../safe";
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nSitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", ambiguous, SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>listed</body></html>")
                    .page(ambiguous, "<html><body>EVIL</body></html>");

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertTrue(site.wasRequested(SITE + "/orphan"));
            assertFalse(site.wasRequested(ambiguous), "an ambiguous path is never in scope");
        }

        @Test
        @DisplayName("a sitemap URL with a raw space is fetched encoded")
        void fetchesUnencodedSitemapUrlEncoded() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nSitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/my doc.html")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/my%20doc.html", "<html><body>listed with a space</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertEquals(1, site.requestCount(SITE + "/my%20doc.html"), site.requestedUrls().toString());
            assertTrue(sink.documentIds().contains(SITE + "/my%20doc.html"), sink.documentIds().toString());
            assertTrue(sink.errors().isEmpty(), sink.errors().toString());
        }

        @Test
        @DisplayName("a sitemap index is followed to the sitemaps it lists")
        void followsASitemapIndex() {
            // Most large sites publish an index. Reading every <loc> as a page queued
            // the child sitemaps as pages, the fetcher refused the XML, and sitemap
            // discovery found nothing at all.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .sitemapIndex(SITE + "/sitemap.xml", SITE + "/sitemap-pages.xml")
                    .sitemap(SITE + "/sitemap-pages.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
            assertFalse(sink.documentIds().contains(SITE + "/sitemap-pages.xml"));
        }

        @Test
        @DisplayName("a configured sitemap is read even when robots.txt is not")
        void configuredSitemapWithoutRobots() {
            // A site that publishes a sitemap without advertising it, crawled with
            // respectRobots off — which reads no robots.txt and so found no sitemap.
            FakeSite site = new FakeSite()
                    .sitemap(SITE + "/custom-sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/", Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", false), List.of(SITE + "/custom-sitemap.xml")), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
            assertFalse(site.wasRequested(SITE + "/robots.txt"));
        }

        @Test
        @DisplayName("a sitemap listed twice — configured and in robots.txt — is read once")
        void sitemapReadOnce() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/a")
                    .page(SITE + "/", "<html><body>x</body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>");

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/", Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true), List.of(SITE + "/sitemap.xml")), new RecordingSink());

            assertEquals(1, site.requestCount(SITE + "/sitemap.xml"));
        }

        @Test
        @DisplayName("a relative Sitemap line in robots.txt is resolved against robots.txt")
        void relativeSitemapLine() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: /maps/sitemap.xml")
                    .sitemap(SITE + "/maps/sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("with no sitemap configured or advertised, /sitemap.xml is tried")
        void conventionalSitemapLocation() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Disallow:")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("/sitemap.xml is not guessed when the site names its sitemap")
        void noGuessWhenAdvertised() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/named.xml")
                    .sitemap(SITE + "/named.xml", SITE + "/a")
                    .page(SITE + "/", "<html><body>x</body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>");

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertFalse(site.wasRequested(SITE + "/sitemap.xml"));
        }

        @Test
        @DisplayName("without robots.txt read at all, the conventional /sitemap.xml is still read")
        void readsTheConventionalSitemap() {
            FakeSite site = new FakeSite()
                    .sitemap(SITE + "/sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            // robots.txt is not read at all here, which used to mean no sitemap either.
            new WebCrawler(site).crawl(request(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("the conventional /sitemap.xml is not read where robots.txt disallows it")
        void conventionalSitemapHonoursRobots() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Disallow: /sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/orphan")
                    .page(SITE + "/", "<html><body>no links here</body></html>");

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertFalse(site.wasRequested(SITE + "/sitemap.xml"));
        }

        @Test
        @DisplayName("a gzipped sitemap is read, served with any Content-Type")
        void gzippedSitemap() throws IOException {
            var compressed = new ByteArrayOutputStream();
            try (var gz = new GZIPOutputStream(compressed)) {
                gz.write(("<urlset><url><loc>" + SITE + "/orphan</loc></url></urlset>").getBytes(StandardCharsets.UTF_8));
            }
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml.gz")
                    .raw(SITE + "/sitemap.xml.gz", "application/octet-stream", compressed.toByteArray())
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>unlinked but listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
        }

        @Test
        @DisplayName("pages a sitemap lists outside the crawl's scope are not crawled")
        void sitemapPagesStayInScope() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", SITE + "/docs/in", SITE + "/blog/out", "https://elsewhere.test/x")
                    .page(SITE + "/docs/", "<html><body>x</body></html>")
                    .page(SITE + "/docs/in", "<html><body>in</body></html>")
                    .page(SITE + "/blog/out", "<html><body>out</body></html>")
                    .page("https://elsewhere.test/x", "<html><body>far</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(new CrawlRequest(SITE + "/docs/", new Scope(true, false, "/docs/", 3, List.of()),
                    Limits.defaults(), new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true)), sink);

            assertTrue(sink.documentIds().contains(SITE + "/docs/in"), sink.documentIds().toString());
            assertFalse(site.wasRequested(SITE + "/blog/out"));
            assertFalse(site.wasRequested("https://elsewhere.test/x"));
        }

        @Test
        @DisplayName("a sitemap index is followed only to sitemaps on its own host")
        void sitemapIndexChildrenStayOnItsHost() {
            // The index is the site's to write; it must not be able to point the
            // crawler at arbitrary public hosts.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .sitemapIndex(SITE + "/sitemap.xml", SITE + "/sitemap-pages.xml", "https://elsewhere.test/sitemap.xml")
                    .sitemap(SITE + "/sitemap-pages.xml", SITE + "/orphan")
                    .sitemap("https://elsewhere.test/sitemap.xml", SITE + "/other")
                    .page(SITE + "/", "<html><body>no links here</body></html>")
                    .page(SITE + "/orphan", "<html><body>listed</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/orphan"), sink.documentIds().toString());
            assertFalse(site.wasRequested("https://elsewhere.test/sitemap.xml"));
        }

        @Test
        @DisplayName("a sitemap that could not be read means the source was not covered")
        void unreadableSitemapIsNotCoverage() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .status(SITE + "/sitemap.xml", 503)
                    .page(SITE + "/", "<html><body>x</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertEquals(StopReason.COMPLETED, summary.stopReason());
            assertFalse(summary.coveredWholeSource(), "an outage says nothing about which pages the sitemap lists");
        }

        @Test
        @DisplayName("a sitemap cut at the fetch cap means the source was not covered")
        void truncatedSitemapIsNotCoverage() {
            // Over the 1 MB cap: the fetch keeps the first megabyte and says so.
            String padding = "<!--" + " ".repeat(1_100_000) + "-->";
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .raw(SITE + "/sitemap.xml", "application/xml",
                            ("<urlset><url><loc>" + SITE + "/a</loc></url>" + padding + "<url><loc>" + SITE + "/b</loc></url></urlset>")
                                    .getBytes(StandardCharsets.UTF_8))
                    .page(SITE + "/", "<html><body>x</body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/a"), "what was read is still crawled");
            assertFalse(summary.coveredWholeSource(), "the rest of the sitemap was never read");
        }

        @Test
        @DisplayName("a sitemap with more markup than is parsed means the source was not covered, closed or not")
        void sitemapOverTheTagLimitIsNotCoverage() {
            String markup = "< ".repeat(WebCrawler.MAX_SITEMAP_TAGS);
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.xml")
                    .raw(SITE + "/sitemap.xml", "application/xml",
                            ("<urlset><url><loc>" + SITE + "/a</loc></url>" + markup + "<url><loc>" + SITE + "/b</loc></url></urlset>")
                                    .getBytes(StandardCharsets.UTF_8))
                    .page(SITE + "/", "<html><body>x</body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>");
            RecordingSink sink = new RecordingSink();

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertTrue(sink.documentIds().contains(SITE + "/a"), "what was read is still crawled");
            assertFalse(summary.coveredWholeSource(), "no page may be taken for deleted");
        }

        @Test
        @DisplayName("a plain-text sitemap cut at the fetch cap means the source was not covered")
        void truncatedTextSitemapIsNotCoverage() {
            // A text sitemap has no closing tag to miss: only the fetch's own
            // truncation flag says the rest was never read.
            String filler = "# filler\n".repeat(120_000);
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/sitemap.txt")
                    .raw(SITE + "/sitemap.txt", "text/plain",
                            (SITE + "/a\n" + filler + SITE + "/b\n").getBytes(StandardCharsets.UTF_8))
                    .page(SITE + "/", "<html><body>x</body></html>")
                    .page(SITE + "/a", "<html><body>a</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertFalse(summary.coveredWholeSource());
        }

        @Test
        @DisplayName("a site with no sitemap — the fallback answers 404 — is still covered")
        void noSitemapIsStillCoverage() {
            // The guard against the opposite mistake: were a missing sitemap read as
            // incomplete discovery, deletions would stop for every site without one.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Disallow:")
                    .page(SITE + "/", "<html><body>x</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertTrue(site.wasRequested(SITE + "/sitemap.xml"));
            assertTrue(summary.coveredWholeSource());
        }

        @Test
        @DisplayName("an index of indexes cannot read more than the sitemap budget")
        void sitemapIndexBudget() {
            // Each index lists two more: unbounded, the requests made before the first
            // page double at every level.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *" + NEWLINE + "Sitemap: " + SITE + "/s.xml")
                    .page(SITE + "/", "<html><body>x</body></html>");
            List<String> level = List.of(SITE + "/s.xml");
            for (int depth = 0; depth < 6; depth++) {
                List<String> next = new ArrayList<>();
                for (String index : level) {
                    String left = index.replace(".xml", "-l.xml");
                    String right = index.replace(".xml", "-r.xml");
                    site.sitemapIndex(index, left, right);
                    next.add(left);
                    next.add(right);
                }
                level = next;
            }

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            long sitemapRequests = site.requestedUrls().stream().filter(url -> url.endsWith(".xml")).count();
            assertEquals(20, sitemapRequests, "capped at MAX_SITEMAPS");
            // The sitemaps left unread may list pages the crawl never queued. Reported as
            // covered, deletion reconciliation would remove exactly those.
            assertFalse(summary.coveredWholeSource(), "a crawl that left sitemaps unread has not covered the source");
        }

        @Test
        @DisplayName("each host's own Crawl-delay applies, not the seed host's")
        void crawlDelayIsPerHost() {
            // The seed host asks for no delay; the second host asks for one second.
            // Using the seed's delay for every request ignored the second host's.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo("https://other.test/p"))
                    .robots("https://other.test", "User-agent: *\nCrawl-delay: 1")
                    .page("https://other.test/p", "<html><body>elsewhere</body></html>");
            var request = new CrawlRequest(SITE + "/", new Scope(false, false, null, 3, null), Limits.defaults(),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true));

            long start = System.nanoTime();
            new WebCrawler(site).crawl(request, new RecordingSink());
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            assertTrue(site.wasRequested("https://other.test/p"));
            assertTrue(elapsedMillis >= 900, "waited only " + elapsedMillis + "ms before the second host");
        }

        @Test
        @DisplayName("sitemap requests are capped and counted against the fetch budget")
        void sitemapRequestsAreBudgeted() {
            // robots.txt is the site's to write. Every Sitemap line was fetched before
            // the crawl loop's budgets applied, so one file could order thousands of
            // requests that no limit saw.
            StringBuilder robots = new StringBuilder("User-agent: *\n");
            for (int i = 0; i < 100; i++) {
                robots.append("Sitemap: ").append(SITE).append("/sitemap-").append(i).append(".xml\n");
            }
            FakeSite site = new FakeSite()
                    .robots(SITE, robots.toString())
                    .page(SITE + "/", "<html><body>home</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            long sitemapRequests = site.requests().stream()
                    .filter(command -> command.url().contains("/sitemap-"))
                    .count();
            assertTrue(sitemapRequests <= 20, "requested " + sitemapRequests + " sitemaps");
            // robots.txt, the sitemaps and the seed page: every request is counted.
            assertEquals(site.requests().size(), summary.fetchAttempts(),
                    "every metadata request must count as a fetch attempt");
        }

        @Test
        @DisplayName("a robots.txt request that spends the last fetch leaves no room for the page")
        void robotsRequestCountsBeforeThePageFetch() {
            // A second host's robots.txt is fetched inside the loop, after its budget
            // checks. The page fetch did not check again, so a limit of three requests
            // produced four: seed robots.txt, seed page, other robots.txt, other page.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nAllow: /")
                    .page(SITE + "/", linkTo("https://other.test/p"))
                    .robots("https://other.test", "User-agent: *\nAllow: /")
                    .page("https://other.test/p", "<html><body>elsewhere</body></html>");
            var request = new CrawlRequest(SITE + "/", new Scope(false, false, null, 3, null),
                    new Limits(10, 3, 0, 0, Duration.ofMinutes(1), Duration.ofSeconds(5)),
                    new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", true));

            CrawlSummary summary = new WebCrawler(site).crawl(request, new RecordingSink());

            assertEquals(3, site.requests().size(), "requested " + site.requests());
            assertFalse(site.wasRequested("https://other.test/p"));
            assertEquals(StopReason.FETCH_LIMIT, summary.stopReason());
        }

        @Test
        @DisplayName("a crawl cancelled before it starts does not even fetch robots.txt")
        void cancelledCrawlFetchesNothing() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nAllow: /")
                    .page(SITE + "/", "<html><body>home</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"),
                    new RecordingSink().cancelAfter(0));

            assertTrue(site.requests().isEmpty(), "requested " + site.requests());
            assertEquals(StopReason.CANCELLED, summary.stopReason());
        }

        @Test
        @DisplayName("the seed page waits out the delay after its robots.txt request")
        void seedPageIsSpacedFromItsRobotsRequest() {
            // Two requests to one host back to back: the robots.txt request counted as
            // nothing, so the seed page was treated as the crawl's first request.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nAllow: /")
                    .page(SITE + "/", "<html><body>home</body></html>");
            var request = new CrawlRequest(SITE + "/", Scope.defaults(), Limits.defaults(),
                    new Politeness(Duration.ofMillis(300), "EDDI-Crawler/1.0", true));

            long start = System.nanoTime();
            new WebCrawler(site).crawl(request, new RecordingSink());
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            assertTrue(elapsedMillis >= 250, "the seed page followed robots.txt after " + elapsedMillis + "ms");
        }

        @Test
        @DisplayName("a robots.txt that disallows everything is not coverage")
        void robotsBlockingEverythingIsNotCoverage() {
            // A staging robots.txt deployed by mistake is common. Nothing fetched and
            // nothing failed, and treating that as a complete crawl would delete the
            // whole knowledge base after the missed-runs threshold.
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nDisallow: /")
                    .page(SITE + "/", "<html><body>home</body></html>");

            CrawlSummary summary = new WebCrawler(site).crawl(politeRequest(SITE + "/"), new RecordingSink());

            assertEquals(StopReason.COMPLETED, summary.stopReason());
            assertEquals(0, summary.errors());
            assertFalse(summary.coveredWholeSource());
        }

        @Test
        @DisplayName("a sitemap page still has to satisfy the scope")
        void sitemapUrlsRespectScope() {
            FakeSite site = new FakeSite()
                    .robots(SITE, "User-agent: *\nSitemap: " + SITE + "/sitemap.xml")
                    .sitemap(SITE + "/sitemap.xml", "https://elsewhere.test/page")
                    .page(SITE + "/", "<html><body>home</body></html>");
            RecordingSink sink = new RecordingSink();

            new WebCrawler(site).crawl(politeRequest(SITE + "/"), sink);

            assertFalse(site.wasRequested("https://elsewhere.test/page"));
        }
    }
}
