/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * A {@code sitemap} source: exactly the pages a site's sitemaps list (phase F,
 * ingestion source plan §4).
 *
 * <p>
 * The web crawler in sitemap-only mode — the same sitemap formats, scope rules,
 * robots.txt, politeness, conditional requests and page conversion — with no
 * seed page and no link followed. On a site with generated or faceted
 * navigation, following links is how a crawl explodes; a sitemap is the site's
 * own list of what it holds.
 *
 * <h2>Coverage</h2>
 * <p>
 * The sitemaps list the pages, but each page is still crawled, so a run that
 * read every sitemap completely and fetched within its limits is
 * {@link Coverage#FULL_TRAVERSAL}, not a listing: a page no longer listed is
 * missing, and is tombstoned after {@code tombstoneAfterMissedRuns} such runs,
 * but only when the run learned something about a page. A listing that still
 * names every page while robots.txt now disallows them all, every page
 * redirects off the site, or a challenge page answers for each one yields no
 * document; trusted as a listing, that run would delete the whole knowledge
 * base. Three things make a run {@link Coverage#PARTIAL} instead:
 * <ul>
 * <li>a sitemap that could not be read, or was cut short or capped — the unread
 * part may list pages the run never saw;</li>
 * <li>a crawl limit reached;</li>
 * <li>sitemaps that listed no page at all. An empty listing from a site whose
 * sitemap answered 404 or changed address is far likelier than a site with no
 * pages, and believing it would delete the whole knowledge base.</li>
 * </ul>
 * <p>
 * A page that answers 5xx, 429, 401 or 403 is "could not look", as for a crawl:
 * it keeps its chunks.
 */
@ApplicationScoped
public class SitemapSourceConnector implements SourceConnector {

    static final String EMPTY_LISTING = "the sitemaps listed no page";

    private final WebCrawler crawler;

    @Inject
    public SitemapSourceConnector(WebCrawler crawler) {
        this.crawler = crawler;
    }

    @Override
    public String type() {
        return IngestionSource.TYPE_SITEMAP;
    }

    @Override
    public DiscoveryResult discover(DiscoveryContext context) {
        IngestionSource source = context.source().source();
        CrawlRequest request = WebSourceConnector.toCrawlRequest(source.getSitemap().toWebSource(), source.settings(), true);
        WebCrawler.CrawlSummary summary = crawler.crawl(request, new WebSourceConnector.ContextSink(context, context.partition()));

        StopReason stopReason = StopReason.valueOf(summary.stopReason().name());
        if (summary.discoveryIncomplete()) {
            return new DiscoveryResult(stopReason, Coverage.PARTIAL, WebSourceConnector.INCOMPLETE_SITEMAPS, null);
        }
        if (summary.sitemapPages() == 0) {
            return new DiscoveryResult(stopReason, Coverage.PARTIAL, EMPTY_LISTING, null);
        }
        return new DiscoveryResult(stopReason, stopReason == StopReason.COMPLETED ? Coverage.FULL_TRAVERSAL : Coverage.PARTIAL, null, null);
    }

    @Override
    public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
        throw new SourceException(new SourceError.Rejected(
                "A sitemap source delivers every page while crawling; there is nothing to fetch separately"));
    }
}
