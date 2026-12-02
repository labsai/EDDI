/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Limits;
import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Politeness;
import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest.Scope;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler.CrawlSummary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A page that links to others and cannot be read.
 *
 * <p>
 * It adds no links, so the pages reachable only through it are never queued.
 * The crawl still ended {@code COMPLETED} and reported full coverage, and the
 * pipeline counted each of those pages as missed: after two runs their vectors
 * were removed while the pages still existed.
 */
class WebCrawlerUnreadLinksTest {

    private static final String SITE = "https://example.com";

    /** A sink that has stored some documents on an earlier run. */
    private static final class KnowingSink implements CrawlSink {
        private final Set<String> known = new HashSet<>();
        private final List<String> pages = new ArrayList<>();

        KnowingSink knowing(String... documentIds) {
            known.addAll(List.of(documentIds));
            return this;
        }

        @Override
        public boolean isKnown(String documentId) {
            return known.contains(documentId);
        }

        private final List<String> errorIds = new ArrayList<>();

        @Override
        public void onPage(CrawledPage page) {
            pages.add(page.documentId());
        }

        @Override
        public void onError(CrawlError error) {
            errorIds.add(error.documentId());
        }
    }

    @Test
    @DisplayName("a hub stored under the URL it redirects to, answering 503 there, is recognised and reported under that URL")
    void redirectedKnownHubIsNotCoverage() {
        // /docs redirects to /docs/latest, where an earlier run stored it; that page
        // now
        // answers 503. Asked under the requested /docs, it was unknown, the run counted
        // as full coverage and the pages behind it were tombstoned.
        FakeSite site = site();
        PageFetcher redirecting = command -> (SITE + "/docs").equals(command.url())
                ? new PageFetcher.FetchedPage(503, SITE + "/docs/latest", "text/html", null, new byte[0], null, null, false)
                : site.fetch(command);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/docs/latest", SITE + "/docs/a", SITE + "/docs/b");

        CrawlSummary summary = new WebCrawler(redirecting).crawl(request(SITE + "/", 3), sink);

        assertFalse(summary.coveredWholeSource(), "the pages behind the redirected hub were not looked for");
        assertTrue(sink.errorIds.contains(SITE + "/docs/latest"), "the hub's own row is under the final URL: " + sink.errorIds);
    }

    @Test
    @DisplayName("a redirect to a page that was never stored stays an unknown page")
    void redirectToAnUnknownPageIsStillCoverage() {
        FakeSite site = site();
        PageFetcher redirecting = command -> (SITE + "/docs").equals(command.url())
                ? new PageFetcher.FetchedPage(403, SITE + "/login", "text/html", null, new byte[0], null, null, false)
                : site.fetch(command);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/docs/a");

        CrawlSummary summary = new WebCrawler(redirecting).crawl(request(SITE + "/", 3), sink);

        assertTrue(summary.coveredWholeSource());
        assertEquals(List.of(SITE + "/docs"), sink.errorIds);
    }

    private static String linkTo(String... urls) {
        StringBuilder html = new StringBuilder("<html><head><title>Page</title></head><body>");
        for (String url : urls) {
            html.append("<a href=\"").append(url).append("\">link</a>");
        }
        return html.append("</body></html>").toString();
    }

    private static CrawlRequest request(String seed, int maxDepth) {
        Scope defaults = Scope.defaults();
        Scope scope = new Scope(defaults.sameSiteOnly(), defaults.includeSubdomains(), defaults.pathPrefix(), maxDepth,
                defaults.excludePatterns());
        return new CrawlRequest(seed, scope, Limits.defaults(), new Politeness(Duration.ZERO, "EDDI-Crawler/1.0", false));
    }

    /** {@code /} links to {@code /docs}, which links to two pages. */
    private static FakeSite site() {
        return new FakeSite()
                .page(SITE + "/", linkTo(SITE + "/docs"))
                .page(SITE + "/docs", linkTo(SITE + "/docs/a", SITE + "/docs/b"))
                .page(SITE + "/docs/a", "<html><body>A</body></html>")
                .page(SITE + "/docs/b", "<html><body>B</body></html>");
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {500, 503, 408, 429, 401, 403})
    @DisplayName("a stored page that links to others and answers without saying anything is not full coverage")
    void unreadableKnownHubIsNotCoverage(int status) {
        FakeSite site = site().status(SITE + "/docs", status);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/", SITE + "/docs", SITE + "/docs/a", SITE + "/docs/b");

        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 3), sink);

        assertEquals(1, sink.pages.size(), "only the start page was read; the pages behind /docs were never queued: " + sink.pages);
        assertTrue(summary.discoveryIncomplete());
        assertFalse(summary.coveredWholeSource(),
                "/docs/a and /docs/b were not looked for; counting them as missed removes their vectors after two runs");
    }

    @Test
    @DisplayName("a stored page that links to others and cannot be fetched at all is not full coverage")
    void transportFailureOnAKnownHubIsNotCoverage() {
        FakeSite site = site().failure(SITE + "/docs", "connection reset");
        KnowingSink sink = new KnowingSink().knowing(SITE + "/docs");

        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 3), sink);

        assertFalse(summary.coveredWholeSource());
    }

    @Test
    @DisplayName("a stored page that links to others and answers with an empty body is not full coverage")
    void unparseableKnownHubIsNotCoverage() {
        FakeSite site = site().raw(SITE + "/docs", "text/html", new byte[0]);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/docs");

        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 3), sink);

        assertFalse(summary.coveredWholeSource());
    }

    @Test
    @DisplayName("a link that has never been stored, such as a login page that always refuses, does not block reconciliation")
    void unreadablePageNeverStoredIsStillCoverage() {
        FakeSite site = site().status(SITE + "/docs", 403);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/");

        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 3), sink);

        assertTrue(summary.coveredWholeSource(),
                "nothing was ever ingested through it, so nothing can be lost, and the source must keep reconciling deletions");
    }

    @Test
    @DisplayName("a stored page at the depth limit links nowhere the crawl would go, so its failure is still coverage")
    void unreadableKnownLeafIsStillCoverage() {
        FakeSite site = site().status(SITE + "/docs", 503);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/", SITE + "/docs");

        // maxDepth 1: /docs is at depth 1 and its links are not followed.
        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 1), sink);

        assertTrue(summary.coveredWholeSource());
    }

    @Test
    @DisplayName("a stored page that is gone (404) says so, and its subtree is reconciled")
    void goneKnownHubIsCoverage() {
        FakeSite site = site().status(SITE + "/docs", 404);
        KnowingSink sink = new KnowingSink().knowing(SITE + "/", SITE + "/docs", SITE + "/docs/a");

        CrawlSummary summary = new WebCrawler(site).crawl(request(SITE + "/", 3), sink);

        assertTrue(summary.coveredWholeSource(), "the server said the page is gone; what hung under it is unreachable for good");
    }
}
