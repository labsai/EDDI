/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SitemapSourceConnectorTest {

    private static final String SITE = "https://docs.example.com";

    private static IngestionSource source(String... sitemaps) {
        var sitemap = new IngestionSource.SitemapSource();
        sitemap.setSitemapUrls(List.of(sitemaps));
        sitemap.setRespectRobots(false);
        sitemap.setRequestDelayMs(0);
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("docs");
        source.setType(IngestionSource.TYPE_SITEMAP);
        source.setSitemap(sitemap);
        return source;
    }

    private static String page(String body, String... links) {
        StringBuilder html = new StringBuilder("<html><head><title>T</title></head><body><main><p>").append(body).append("</p>");
        for (String link : links) {
            html.append("<a href=\"").append(link).append("\">more</a>");
        }
        return html.append("</main></body></html>").toString();
    }

    private static class Recording implements DiscoveryContext {
        final IngestionSource source;
        final List<WorkItem> items = new ArrayList<>();
        final List<SourceError> errors = new ArrayList<>();

        Recording(IngestionSource source) {
            this.source = source;
        }

        @Override
        public SourceContext source() {
            return new SourceContext(source, "kb:src-1", "run-1", false);
        }

        @Override
        public Partition partition() {
            return Partition.IMPLICIT;
        }

        @Override
        public Optional<String> cursor() {
            return Optional.empty();
        }

        @Override
        public Instant deadline() {
            return Instant.MAX;
        }

        @Override
        public Optional<KnownVersion> knownVersion(String documentId) {
            return Optional.empty();
        }

        @Override
        public void accept(WorkItem item) {
            items.add(item);
        }

        @Override
        public void reportFailure(String documentId, String location, SourceError error) {
            errors.add(error);
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        List<String> ids() {
            return items.stream().map(WorkItem::documentId).toList();
        }
    }

    @Test
    @DisplayName("reads exactly the listed pages: not the site root, and no link they lead to")
    void readsOnlyListedPages() {
        var site = new FakeSite()
                .sitemap(SITE + "/sitemap.xml", SITE + "/guide", SITE + "/api")
                .page(SITE + "/", page("Home"))
                .page(SITE + "/guide", page("Guide", SITE + "/linked-only"))
                .page(SITE + "/api", page("API"))
                .page(SITE + "/linked-only", page("Not listed"));
        var context = new Recording(source(SITE + "/sitemap.xml"));

        DiscoveryResult result = new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(List.of(SITE + "/guide", SITE + "/api"), context.ids());
        assertFalse(site.wasRequested(SITE + "/"), "the seed names the site; it is not a page");
        assertFalse(site.wasRequested(SITE + "/linked-only"), "no link is followed");
        assertEquals(Coverage.FULL_TRAVERSAL, result.coverage(),
                "the pages are crawled, so absence counts only when the run learned something about one");
        assertEquals(StopReason.COMPLETED, result.stopReason());
        assertEquals("sitemap", context.items.get(0).prefetched().metadata().get(SourceMetadataKeys.PROVIDER),
                "a page names the source type that read it");
    }

    @Test
    @DisplayName("the site root is read when a sitemap lists it")
    void listedRootIsRead() {
        var site = new FakeSite()
                .sitemap(SITE + "/sitemap.xml", SITE + "/")
                .page(SITE + "/", page("Home"));
        var context = new Recording(source(SITE + "/sitemap.xml"));

        new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(1, context.items.size());
    }

    @Test
    @DisplayName("sitemaps that list nothing conclude nothing: an empty listing is not a deleted site")
    void emptyListingIsPartial() {
        var missing = new FakeSite().status(SITE + "/sitemap.xml", 404);
        assertEquals(Coverage.PARTIAL,
                new SitemapSourceConnector(new WebCrawler(missing)).discover(new Recording(source(SITE + "/sitemap.xml"))).coverage());

        // Read in full, but nothing it lists is in scope: still no listing to believe.
        var outOfScope = new FakeSite().sitemap(SITE + "/sitemap.xml", "https://elsewhere.example.org/page");
        DiscoveryResult result = new SitemapSourceConnector(new WebCrawler(outOfScope))
                .discover(new Recording(source(SITE + "/sitemap.xml")));
        assertEquals(Coverage.PARTIAL, result.coverage());
        assertEquals(SitemapSourceConnector.EMPTY_LISTING, result.incompleteReason());
    }

    @Test
    @DisplayName("a sitemap that could not be read makes the run partial")
    void unreadableSitemapIsPartial() {
        var site = new FakeSite()
                .sitemap(SITE + "/a.xml", SITE + "/guide")
                .status(SITE + "/b.xml", 503)
                .page(SITE + "/guide", page("Guide"));
        var context = new Recording(source(SITE + "/a.xml", SITE + "/b.xml"));

        DiscoveryResult result = new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(Coverage.PARTIAL, result.coverage());
        assertEquals(List.of(SITE + "/guide"), context.ids());
    }

    @Test
    @DisplayName("a sitemap that now answers 404 makes the run partial, so the pages it listed are not deleted")
    void movedSitemapIsPartial() {
        var site = new FakeSite()
                .sitemap(SITE + "/docs.xml", SITE + "/guide")
                .status(SITE + "/blog.xml", 404)
                .page(SITE + "/guide", page("Guide"));
        var context = new Recording(source(SITE + "/docs.xml", SITE + "/blog.xml"));

        DiscoveryResult result = new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(Coverage.PARTIAL, result.coverage(), "for a crawl a 404 sitemap is no sitemap; here it is the listing");
        assertEquals(List.of(SITE + "/guide"), context.ids());
    }

    @Test
    @DisplayName("a listed page is read under its listed URL: its canonical link is not followed")
    void canonicalIsNotFollowed() {
        var site = new FakeSite()
                .sitemap(SITE + "/sitemap.xml", SITE + "/guide?lang=en")
                .page(SITE + "/guide?lang=en", "<html><head><title>T</title><link rel=\"canonical\" href=\"" + SITE
                        + "/guide-canonical\"></head><body><main><p>Guide</p></main></body></html>")
                .page(SITE + "/guide-canonical", page("Not listed"));
        var context = new Recording(source(SITE + "/sitemap.xml"));

        new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertFalse(site.wasRequested(SITE + "/guide-canonical"));
        assertEquals(1, context.items.size());
    }

    @Test
    @DisplayName("maxUrls caps the run, which is then partial")
    void maxUrlsCapsTheRun() {
        var site = new FakeSite()
                .sitemap(SITE + "/sitemap.xml", SITE + "/a", SITE + "/b")
                .page(SITE + "/a", page("A"))
                .page(SITE + "/b", page("B"));
        var source = source(SITE + "/sitemap.xml");
        source.getSitemap().setMaxUrls(1);
        var context = new Recording(source);

        DiscoveryResult result = new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(1, context.items.size());
        assertEquals(Coverage.PARTIAL, result.coverage());
    }

    @Test
    @DisplayName("listed pages answer to the same scope as a crawl's")
    void scopeApplies() {
        var site = new FakeSite()
                .sitemap(SITE + "/sitemap.xml", SITE + "/docs/a", SITE + "/blog/b", "https://other.example.org/x")
                .page(SITE + "/docs/a", page("A"))
                .page(SITE + "/blog/b", page("B"));
        var source = source(SITE + "/sitemap.xml");
        source.getSitemap().setPathPrefix("/docs/");
        var context = new Recording(source);

        new SitemapSourceConnector(new WebCrawler(site)).discover(context);

        assertEquals(List.of(SITE + "/docs/a"), context.ids());
        assertTrue(context.errors.isEmpty());
    }

    @Test
    @DisplayName("serves the sitemap type")
    void type() {
        assertEquals(IngestionSource.TYPE_SITEMAP, new SitemapSourceConnector(new WebCrawler(new FakeSite())).type());
    }
}
