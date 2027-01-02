/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import ai.labs.eddi.modules.ingestion.crawl.CrawlSink.ConditionalHeaders;
import ai.labs.eddi.modules.ingestion.crawl.CrawlSink.CrawlError;
import ai.labs.eddi.modules.ingestion.crawl.CrawlSink.CrawledPage;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchCommand;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchedPage;
import ai.labs.eddi.modules.ingestion.extract.BoundedHtml;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBudget;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Breadth-first web crawler for knowledge-base ingestion.
 *
 * <p>
 * Streams pages to a {@link CrawlSink} as it finds them, stays inside a scope
 * and a set of budgets, honours {@code robots.txt}, and identifies each page by
 * its canonical URL after redirects. All the HTTP goes through an injected
 * {@link PageFetcher}, so every decision below is reachable in a unit test
 * without a network.
 *
 * <h2>Blocking</h2>
 * <p>
 * This blocks: it sleeps between requests to be polite and waits on each fetch.
 * Run it on its own thread — a virtual thread is ideal — never on a request
 * thread or a shared pool. A 200-page crawl at the default delay takes minutes
 * by design.
 *
 * <h2>Conditional requests and link discovery</h2>
 * <p>
 * A 304 has no body, so a page revalidated that way contributes no links. That
 * is harmless for a page whose links the crawl would not follow anyway — one at
 * {@code maxDepth} — and destructive for any other: its children are never
 * reached, a crawl that otherwise covered the site calls them missing, and
 * after {@code tombstoneAfterMissedRuns} runs every page below an unchanged
 * parent loses its vectors. So validators are sent only for pages at the depth
 * limit. A page above it is downloaded in full and its links read; whether it
 * is re-embedded is still decided by its content hash, so an unchanged page
 * costs a download, never an embedding.
 *
 * <h2>Identity</h2>
 * <p>
 * A page is stored under the URL that served it (after redirects), never under
 * the URL its {@code <link rel="canonical">} names. The canonical link is a
 * de-duplication hint: a page naming another page as canonical defers to it —
 * that page is fetched and stored under its own URL, with its own content — and
 * is stored itself only when the page it names produced nothing. Using the
 * canonical as the identity let any page on the host write its content under
 * another page's id, and dropped a paginated listing's links along with its
 * content.
 */
@ApplicationScoped
public class WebCrawler {

    /** How long one page or sitemap may take to parse. */
    private static final Duration PARSE_DURATION = Duration.ofSeconds(30);

    /** How long to wait for a thread to parse it on. */
    private static final Duration PARSE_WAIT = Duration.ofMinutes(5);

    private static final Logger LOGGER = Logger.getLogger(WebCrawler.class);

    /**
     * Cap on page URLs taken from sitemaps, across every sitemap one crawl reads,
     * so a huge sitemap (or an index of many) cannot swamp the queue.
     */
    private static final int MAX_SITEMAP_URLS = 5_000;

    /**
     * Longest sitemap entry accepted. The sitemap protocol itself caps a
     * {@code <loc>} at 2,048 characters.
     */
    static final int MAX_SITEMAP_URL_LENGTH = 2_048;

    /**
     * Longest link the crawl will follow. Browsers and servers stop well short of
     * this, and every exclude pattern is matched against the path in time
     * proportional to its length — so a megabyte-long {@code href} on a crawled
     * page is refused here rather than matched.
     */
    static final int MAX_LINK_LENGTH = 8_192;

    /**
     * Cap on sitemaps read per crawl — configured ones, those robots.txt lists, and
     * the children of any sitemap index among them. All three are the site's to
     * write and may run to thousands; each is a request made before the first page
     * is fetched.
     */
    private static final int MAX_SITEMAPS = 20;

    /**
     * Hard ceiling on the frontier. Reached only by a site whose URL space is
     * generated rather than authored; past it, a crawl is collecting URLs it can
     * never fetch within any budget an operator can configure.
     */
    private static final int MAX_QUEUED_URLS = 100_000;

    /**
     * Characters of URL text the link frontier may retain over a crawl, the
     * canonical id and the fetch URL together. {@link #MAX_QUEUED_URLS} bounds the
     * count; this bounds the size, which a long base URL multiplies.
     */
    static final long MAX_FRONTIER_CHARS = 64_000_000L;

    /** Cap on the robots.txt and sitemap bodies. */
    private static final long MAX_METADATA_BYTES = 1024L * 1024;

    /**
     * Cap on a gzipped sitemap once decompressed. Well past what
     * {@link #MAX_SITEMAP_URLS} URLs take, and far short of what a small compressed
     * body can expand to.
     */
    static final int MAX_DECOMPRESSED_SITEMAP_BYTES = 16 * 1024 * 1024;

    /**
     * How much of an XML sitemap is parsed, in tags and in attributes: the parser
     * keeps an object for each, many times the size of a short tag. Several times
     * what {@link #MAX_SITEMAP_URLS} entries take, extensions included.
     */
    static final int MAX_SITEMAP_TAGS = 250_000;
    static final int MAX_SITEMAP_ATTRIBUTES = 1_000_000;

    /**
     * U+FEFF, as a number: the formatter turns a unicode escape into the raw
     * character.
     */
    private static final char BYTE_ORDER_MARK = (char) 0xFEFF;

    private final PageFetcher fetcher;

    @Inject
    public WebCrawler(PageFetcher fetcher) {
        this.fetcher = fetcher;
    }

    /**
     * Crawls from the request's seed, handing each page to the sink.
     *
     * @return what happened, including why the crawl stopped
     */
    public CrawlSummary crawl(CrawlRequest request, CrawlSink sink) {
        Instant start = Instant.now();
        Counters counters = new Counters();

        if (!CrawlUrls.isHttpScheme(request.seedUrl())) {
            sink.onError(new CrawlError(null, request.seedUrl(), "Seed URL must be http or https", 0, true));
            counters.errors++;
            counters.unreachable++;
            return counters.summarize(start, StopReason.COMPLETED);
        }

        String seedHost = CrawlUrls.host(request.seedUrl()).orElse(null);
        if (seedHost == null) {
            sink.onError(new CrawlError(null, request.seedUrl(), "Seed URL has no host", 0, true));
            counters.errors++;
            counters.unreachable++;
            return counters.summarize(start, StopReason.COMPLETED);
        }

        List<UrlPattern> excludes = UrlPattern.compileAll(request.scope().excludePatterns());
        // Keyed by host: with sameSiteOnly off or subdomains included a crawl reaches
        // several hosts, and applying the seed's robots.txt to all of them means
        // obeying one site's rules while ignoring another's.
        Map<String, RobotsPolicy> robotsByHost = new HashMap<>();
        Instant deadline = start.plus(request.limits().timeBudget());
        // The seed's robots.txt is a request like any other, so it answers to the
        // same checks — made before it, not only once the loop starts.
        StopReason beforeStart = limitReached(request, sink, counters, deadline);
        if (beforeStart != null) {
            return counters.summarize(start, beforeStart);
        }
        RobotsPolicy robots = request.politeness().respectRobots()
                ? robotsFor(request, request.seedUrl(), robotsByHost, counters)
                : RobotsPolicy.allowAll();
        Duration delay = effectiveDelay(request, robots);

        Frontier frontier = new Frontier();
        enqueueSeeds(request, sink, robots, delay, deadline, counters, frontier, seedHost, excludes);
        Queue<Candidate> queue = frontier.queue;

        StopReason stopReason = StopReason.COMPLETED;
        // robots.txt and sitemap requests count: the seed page waits out the delay
        // after them like any other request to the same host.
        boolean firstRequest = counters.fetchAttempts == 0;

        while (!queue.isEmpty()) {
            StopReason limit = limitReached(request, sink, counters, deadline);
            if (limit != null) {
                stopReason = limit;
                break;
            }

            Candidate candidate = queue.poll();
            RobotsPolicy candidateRobots = request.politeness().respectRobots()
                    ? robotsFor(request, candidate.fetchUrl(), robotsByHost, counters)
                    : robots;
            // Marked before the fetch, not after it. Recording only successes meant a
            // dead link in a site-wide footer was fetched once per referring page:
            // 200 requests, 200 errors, and a fetch budget exhausted so completely
            // that the crawl never reported full coverage — which silently disabled
            // deletion reconciliation for that site on every run.
            //
            // A page released from deferring to its canonical was already polled once,
            // so it is the one candidate the mark must not turn away.
            if (!frontier.visited.add(candidate.canonicalId()) && !candidate.ignoreCanonical()) {
                continue;
            }
            if (request.politeness().respectRobots()
                    && !robotsAllow(candidateRobots, candidate.fetchUrl())) {
                counters.skipped++;
                frontier.releaseDeferred(candidate.canonicalId());
                continue;
            }

            // The candidate host's Crawl-delay, not the seed's: a crawl that reaches a
            // second host would otherwise ignore the one directive that keeps it from
            // being blocked there.
            Duration candidateDelay = effectiveDelay(request, candidateRobots);
            if (!firstRequest && !pause(candidateDelay)) {
                stopReason = StopReason.CANCELLED;
                break;
            }
            firstRequest = false;

            // A new host's robots.txt, fetched above, may have spent the last of a
            // budget, and the wait may have run past the deadline. Checked again so
            // the page fetch cannot overshoot either.
            StopReason spent = limitReached(request, sink, counters, deadline);
            if (spent != null) {
                stopReason = spent;
                break;
            }

            processCandidate(request, sink, candidate, seedHost, excludes, frontier, deadline, counters);
            // Whatever became of this URL, pages that deferred to it as their
            // canonical are owed a decision: if it produced no document of its own,
            // they are stored after all.
            frontier.releaseDeferred(candidate.canonicalId());
        }

        if (stopReason == StopReason.PAGE_LIMIT && counters.sitemapPages > 0) {
            // Sitemap pages are queued at depth 0, so maxDepth does not narrow them. A
            // source that stayed under maxPages by depth alone can now run into it —
            // and a crawl that stops at a limit concludes nothing about deletions.
            LOGGER.warnf("Crawl of %s stopped at maxPages (%d) with %d pages queued from its sitemap; deletions "
                    + "are not reconciled for a crawl that stops at a limit. Raise maxPages, or narrow the scope "
                    + "with pathPrefix or excludePatterns", LogSanitizer.sanitize(request.seedUrl()),
                    request.limits().maxPages(), counters.sitemapPages);
        }
        CrawlSummary summary = counters.summarize(start, stopReason);
        LOGGER.debugf("Crawl of %s finished: %s", LogSanitizer.sanitize(request.seedUrl()), summary);
        return summary;
    }

    private void processCandidate(CrawlRequest request, CrawlSink sink, Candidate candidate, String seedHost,
                                  List<UrlPattern> excludes, Frontier frontier, Instant deadline, Counters counters) {

        // Revalidated only where a 304 costs nothing but the download: a page whose
        // links this crawl would not follow anyway. Above the depth limit a 304 hides
        // the page's links, and every page reachable only through it is reported
        // missing and, a couple of runs later, deleted.
        boolean linksWanted = !request.sitemapOnly() && candidate.depth() < request.scope().maxDepth();
        ConditionalHeaders conditional = linksWanted
                ? ConditionalHeaders.none()
                : sink.conditionalFor(candidate.canonicalId());
        FetchCommand command = new FetchCommand(
                candidate.fetchUrl(),
                request.politeness().userAgent(),
                request.limits().requestTimeout(),
                conditional.etag(),
                conditional.lastModified(),
                request.limits().maxBytesPerPage(),
                // Each redirect hop is held to the scope before it is requested: the scope
                // check of the final URL below only discards the page, after the fetch.
                // The hop as it will be requested, not a normalized copy of it.
                hop -> isInScope(CrawlUrls.stripFragment(hop), seedHost, request, excludes));

        FetchedPage page;
        try {
            counters.fetchAttempts++;
            page = fetcher.fetch(command);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (IOException | RuntimeException e) {
            if (RedirectOutOfScopeException.isScopeRefusal(e)) {
                // Not a transport failure: the server redirected out of scope, and will
                // again. Counted like a redirect whose final URL lands out of scope (below),
                // so the page is not marked unreachable and kept.
                counters.skipped++;
                return;
            }
            counters.errors++;
            counters.unreachable++;
            linksUnread(linksWanted, candidate, candidate.canonicalId(), sink, counters);
            // A transport failure says nothing about the page: it was never read.
            sink.onError(new CrawlError(candidate.canonicalId(), candidate.fetchUrl(), describe(e), 0, true));
            return;
        }

        counters.bytesDownloaded += page.body() == null ? 0 : page.body().length;

        if (page.isNotModified()) {
            counters.unchanged++;
            frontier.visited.add(candidate.canonicalId());
            frontier.delivered.add(candidate.canonicalId());
            sink.onUnchanged(candidate.canonicalId());
            return;
        }
        if (!page.isOk()) {
            counters.errors++;
            String failedId = storedIdOf(candidate, page, sink);
            if (saysNothingAboutContent(page.statusCode())) {
                counters.unreachable++;
                linksUnread(linksWanted, candidate, failedId, sink, counters);
            }
            sink.onError(new CrawlError(failedId, candidate.fetchUrl(),
                    "HTTP " + page.statusCode(), page.statusCode(), saysNothingAboutContent(page.statusCode())));
            return;
        }
        if (!page.isHtml()) {
            // Not an error: a documentation site legitimately links PDFs and images.
            // Counted so an operator can see why a crawl found fewer pages than links.
            counters.skipped++;
            return;
        }

        // The page's identity is where it ended up, not where we asked. Using the
        // requested URL makes /docs and /docs/ two documents with identical content
        // and resolves relative links against the wrong base.
        String finalUrl = page.finalUrl() == null ? candidate.fetchUrl() : page.finalUrl();
        Document document = parse(page, finalUrl, sink, deadline);
        if (document == null) {
            counters.errors++;
            String failedId = storedIdOf(candidate, page, sink);
            linksUnread(linksWanted, candidate, failedId, sink, counters);
            // The server answered, but nothing could be made of it. That is a fact
            // about this response, not evidence that the page is gone.
            sink.onError(new CrawlError(failedId, candidate.fetchUrl(),
                    "Could not parse response as HTML", page.statusCode(), true));
            return;
        }

        // The page's identity is the URL that served it. Never its canonical link:
        // that is the page's word about another page, and taking it as the identity
        // let any page on the host store its content under someone else's id.
        String documentId = CrawlUrls.canonicalize(finalUrl);

        // A redirect can leave the scope the operator asked for; re-check rather
        // than trusting the pre-redirect decision.
        if (!isInScope(documentId, seedHost, request, excludes)) {
            counters.skipped++;
            return;
        }

        // Links first, whatever the page turns out to be. A duplicate, or a page
        // that defers to its canonical, still links to the rest of the site: the
        // second page of a listing that names the first as canonical is exactly
        // where the listing's later entries are linked from, and returning before
        // this made them unreachable.
        if (linksWanted) {
            enqueueLinks(document, candidate.depth() + 1, seedHost, request, excludes, frontier, counters);
            if (page.truncated()) {
                // Links were read from the prefix the per-page cap kept only: a page linked
                // only past it was never seen, so a run that misses it is not coverage.
                counters.discoveryIncomplete = true;
            }
        }

        // A sitemap-only crawl ingests what the sitemaps list, under the URL they list
        // it as: following a canonical link would fetch a page nobody listed.
        String canonical = candidate.ignoreCanonical() || request.sitemapOnly()
                ? null
                : canonicalTarget(document, finalUrl, documentId, seedHost, request, excludes);
        if (canonical != null) {
            if (frontier.delivered.contains(canonical)) {
                // The page it names is already in: this is its duplicate.
                counters.skipped++;
                return;
            }
            if (!frontier.visited.contains(canonical)) {
                // Let the page it names speak for itself, under its own URL. If that
                // produces nothing, this page is re-queued and stored after all.
                if (frontier.defer(canonical, candidate)) {
                    counters.skipped++;
                    return;
                }
                // No room for its canonical target: stored as itself below.
            }
            // The page it names was fetched and produced no document — gone, broken,
            // or a redirect somewhere else. This page is the content, so it stays.
        }

        // The requested URL was marked visited when it was polled, so only a
        // documentId that DIFFERS from it — a redirect landing on a page another URL
        // already produced — can be a duplicate here.
        if (!frontier.delivered.add(documentId)) {
            counters.skipped++;
            return;
        }
        frontier.visited.add(documentId);

        counters.pagesFetched++;
        sink.onPage(new CrawledPage(documentId, finalUrl, document.title(), document.outerHtml(),
                page.etag(), page.lastModified(), candidate.depth(), page.truncated()));
    }

    private void enqueueLinks(Document document, int depth, String seedHost, CrawlRequest request,
                              List<UrlPattern> excludes, Frontier frontier, Counters counters) {

        Queue<Candidate> queue = frontier.queue;
        Set<String> queued = frontier.queued;
        Set<String> visited = frontier.visited;
        for (Element link : document.select("a[href]")) {
            if (!hasQueueRoom(queue)) {
                // Deduplication bounds repeats, not breadth. Every distinct in-scope
                // URL used to be retained however many could actually be fetched, and
                // a site with sort/filter/page parameters has an unbounded URL space.
                // Nothing past the remaining fetch budget can ever be polled.
                //
                // Links were dropped, so the queue emptying later is not coverage.
                counters.discoveryIncomplete = true;
                break;
            }
            String href = link.attr("abs:href");
            if (href == null || href.isBlank()) {
                continue;
            }
            // rel=nofollow is the site asking not to be crawled through this link.
            if (link.attr("rel").toLowerCase().contains("nofollow")) {
                continue;
            }
            // jsoup resolves href="my doc.html" without encoding the space, and the
            // fetcher's URI.create refuses it: the request goes out encoded. Encoded
            // before the scheme upgrade, whose URI parse refuses the raw space and left
            // such a link on http, which the scope then dropped.
            String fetchUrl = toSeedScheme(CrawlUrls.fetchable(href), request);
            // The bound applies to the URL that will be fetched: canonicalizing drops
            // tracking parameters, so a short canonical id must not let an oversized
            // href through.
            if (fetchUrl.isEmpty() || fetchUrl.length() > MAX_LINK_LENGTH) {
                continue;
            }
            String canonical = CrawlUrls.canonicalize(fetchUrl);
            if (canonical.isEmpty() || visited.contains(canonical) || queued.contains(canonical)) {
                continue;
            }
            // The URL that will be fetched is held to the scope as well as its identity:
            // canonicalizing can remove a reading of the path that the server would use.
            if (!isInScope(canonical, seedHost, request, excludes) || !isInScope(fetchUrl, seedHost, request, excludes)) {
                continue;
            }
            // Both strings are retained, and a short relative link inherits the whole of
            // a long base URL: the count cap alone lets one page pin gigabytes.
            long cost = (long) canonical.length() + fetchUrl.length();
            if (!frontier.admit(cost)) {
                counters.discoveryIncomplete = true;
                break;
            }
            queued.add(canonical);
            queue.add(new Candidate(fetchUrl, canonical, depth, false));
        }
    }

    /**
     * Whether the frontier may still grow.
     *
     * <p>
     * Deduplication bounds repeats, not breadth: every distinct in-scope URL is
     * remembered, and a site with sort, filter and page parameters has an
     * effectively unbounded URL space, so both the queue and the {@code queued} set
     * grow with the site rather than with the budget.
     *
     * <p>
     * Bounded by an absolute cap rather than by the remaining fetch budget: a
     * queued candidate does not always cost a fetch — it may turn out to be a
     * duplicate or robots-disallowed when it is polled — so tying the frontier to
     * the budget starves a crawl that would otherwise finish.
     */
    private static boolean hasQueueRoom(Queue<Candidate> queue) {
        return queue.size() < MAX_QUEUED_URLS;
    }

    /**
     * Queues the seed and whatever the site's sitemaps list.
     *
     * <p>
     * The sitemaps are the configured ones, then the ones robots.txt names or, when
     * there are none, the conventional {@code /sitemap.xml} on the seed's host. A
     * sitemap index is followed to the same-host sitemaps it lists rather than
     * having those queued as pages, which is how a site with more than one sitemap
     * publishes them. Every sitemap read, index or not, counts against the same
     * cap.
     */
    private void enqueueSeeds(CrawlRequest request, CrawlSink sink, RobotsPolicy robots, Duration delay,
                              Instant deadline, Counters counters, Frontier frontier, String seedHost,
                              List<UrlPattern> excludes) {

        String seedId = CrawlUrls.canonicalize(request.seedUrl());
        // A sitemap-only crawl reads the pages the sitemaps list and nothing else: the
        // seed names the site, and is a page only when a sitemap lists it.
        if (!request.sitemapOnly()) {
            frontier.queued.add(seedId);
            frontier.queue.add(new Candidate(CrawlUrls.stripFragment(request.seedUrl()), seedId, 0, false));
        }

        // Sitemaps are the cheapest and most reliable discovery there is: the site
        // lists its own pages, so nothing depends on link structure or on a page
        // having changed since the last run. They are requests all the same, made
        // before the crawl loop's own checks run, so they answer to the same
        // budgets, cancellation and politeness here.
        //
        // Configured sitemaps come first: the operator named them, while robots.txt
        // may list many. A sitemap index lists further sitemaps rather than pages;
        // those join the same queue and the same MAX_SITEMAPS budget, so an index
        // of indexes cannot multiply the requests made before the first page.
        Queue<String> sitemapQueue = new ArrayDeque<>();
        Set<String> sitemapsSeen = new HashSet<>();
        for (String sitemapUrl : request.sitemapUrls()) {
            if (sitemapsSeen.add(sitemapUrl)) {
                sitemapQueue.add(sitemapUrl);
            }
        }
        String robotsUrl = robotsUrlFor(request.seedUrl());
        for (String advertised : robots.sitemaps()) {
            // The protocol asks for absolute URLs, but a relative "Sitemap: /sitemap.xml"
            // is common enough to honour — resolved against robots.txt, as a browser would.
            String sitemapUrl = resolve(robotsUrl, advertised);
            if (sitemapUrl != null && sitemapsSeen.add(sitemapUrl)) {
                sitemapQueue.add(sitemapUrl);
            }
        }
        // Nothing configured and nothing advertised: try the conventional location.
        // Plenty of sites publish /sitemap.xml without listing it in robots.txt, and
        // the cost where there is none is a single 404.
        // A disallowed conventional location is not fetched: nothing named it, so the
        // site's own robots rules are all there is to go on.
        if (sitemapQueue.isEmpty() && robotsUrl != null) {
            String conventional = resolve(robotsUrl, "/sitemap.xml");
            if (conventional != null && (!request.politeness().respectRobots()
                    || robotsAllow(robots, conventional))
                    && sitemapsSeen.add(conventional)) {
                sitemapQueue.add(conventional);
            }
        }

        int sitemapsRead = 0;
        int pagesFromSitemaps = 0;
        while (!sitemapQueue.isEmpty()) {
            if (sitemapsRead >= MAX_SITEMAPS
                    || limitReached(request, sink, counters, deadline) != null
                    || !pause(delay)) {
                break;
            }
            sitemapsRead++;
            String sitemapUrl = sitemapQueue.poll();
            Sitemap sitemap = fetchSitemap(sitemapUrl, request, sink, deadline, counters);
            if (!sitemap.complete()) {
                counters.discoveryIncomplete = true;
            }
            if (request.sitemapOnly() && sitemap.pageUrls().isEmpty() && sitemap.childSitemaps().isEmpty()) {
                // For a crawl, a 404 sitemap is a definite "no sitemap here" and links
                // still find the pages. For a sitemap-only source the sitemaps ARE the
                // listing: one that moved, now answers 404 or came back empty would read
                // as every page it used to list being gone.
                counters.discoveryIncomplete = true;
            }
            String indexHost = CrawlUrls.host(sitemapUrl).orElse(null);
            for (String child : sitemap.childSitemaps()) {
                // The protocol's own rule: an index lists sitemaps on its own host.
                // Without it, any site the crawl reads could have it fetch sitemaps on
                // any public host — SSRF protection stops only private ones. Not the
                // page scope: a source scoped to /docs/ has its sitemaps outside it.
                // Configured and robots.txt sitemaps may be cross-host; the protocol
                // allows that through robots.txt, and the operator chose the others.
                String childHost = CrawlUrls.host(child).orElse(null);
                if (indexHost != null && indexHost.equalsIgnoreCase(childHost) && sitemapsSeen.add(child)) {
                    sitemapQueue.add(child);
                }
            }
            for (String listed : sitemap.pageUrls()) {
                if (pagesFromSitemaps >= MAX_SITEMAP_URLS) {
                    counters.discoveryIncomplete = true;
                    break;
                }
                // Encoded, then upgraded to the seed's scheme, and bounded as fetched,
                // before canonicalization drops tracking parameters (see enqueueLinks)
                String fetchUrl = toSeedScheme(CrawlUrls.fetchable(listed), request);
                if (fetchUrl.isEmpty() || fetchUrl.length() > MAX_LINK_LENGTH) {
                    continue;
                }
                String canonical = CrawlUrls.canonicalize(fetchUrl);
                // A sitemap is written by the site, not by the operator, and may list
                // anything at all — so it earns no exemption from the scope.
                if (!canonical.isEmpty() && isInScope(fetchUrl, seedHost, request, excludes) && frontier.queued.add(canonical)
                        && isInScope(canonical, seedHost, request, excludes)) {
                    frontier.queue.add(new Candidate(fetchUrl, canonical, 0, false));
                    pagesFromSitemaps++;
                    counters.sitemapPages++;
                }
            }
        }
        // Sitemaps left unread — the budget, a limit or a cancellation stopped the
        // loop — list pages the crawl never learned of. Without saying so, a crawl
        // that then finished its queue reported the source covered, and deletion
        // reconciliation removed pages that only the unread sitemaps listed.
        if (!sitemapQueue.isEmpty()) {
            counters.discoveryIncomplete = true;
        }
    }

    /**
     * The limit that stops the crawl before its next request, or null to go on. One
     * definition for every request — pages, robots.txt and sitemaps — so no kind of
     * request can slip past a budget the others respect.
     */
    private static StopReason limitReached(CrawlRequest request, CrawlSink sink, Counters counters,
                                           Instant deadline) {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) {
            return StopReason.CANCELLED;
        }
        if (counters.pagesFetched >= request.limits().maxPages()) {
            return StopReason.PAGE_LIMIT;
        }
        if (counters.fetchAttempts >= request.limits().maxFetchAttempts()) {
            return StopReason.FETCH_LIMIT;
        }
        if (counters.bytesDownloaded >= request.limits().maxTotalBytes()) {
            return StopReason.BYTE_LIMIT;
        }
        if (Instant.now().isAfter(deadline)) {
            return StopReason.TIME_LIMIT;
        }
        return null;
    }

    /**
     * Waits out a politeness delay.
     *
     * @return false if the wait was interrupted, which means the crawl is being
     *         cancelled
     */
    private static boolean pause(Duration delay) {
        if (delay.isZero() || delay.isNegative()) {
            return true;
        }
        try {
            Thread.sleep(delay.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * A same-site crawl from an https seed fetches the site's {@code http://} links
     * over https on its own server ({@link CrawlUrls#upgradeToSeedScheme}): the
     * scope refuses plain http as another server, and dropping them lost every page
     * the site links to that way.
     */
    private static String toSeedScheme(String url, CrawlRequest request) {
        return request.scope().sameSiteOnly() ? CrawlUrls.upgradeToSeedScheme(url, request.seedUrl()) : url;
    }

    private boolean isInScope(String url, String seedHost, CrawlRequest request, List<UrlPattern> excludes) {
        if (url == null || url.length() > MAX_LINK_LENGTH || !CrawlUrls.isHttpScheme(url)) {
            return false;
        }
        if (request.scope().sameSiteOnly()) {
            String host = CrawlUrls.host(url).orElse(null);
            if (!CrawlUrls.isSameSite(host, seedHost, request.scope().includeSubdomains())) {
                return false;
            }
            // The host alone let an https seed follow http:// and :8443 links on it.
            if (!CrawlUrls.isSameSchemeAndPort(url, request.seedUrl())) {
                return false;
            }
        }
        // One canonical path for the prefix and the excludes (robots reads its encoded
        // form): dot segments, encoded ones included, already resolved.
        String path = CrawlUrls.path(url);
        // Both readings of a path with ;parameters: as written, and as Tomcat serves it
        // with them dropped. In scope only when both are; excluded when either is.
        String withoutParameters = CrawlUrls.pathWithoutParameters(url);
        if (path == null || withoutParameters == null || !CrawlUrls.isUnderPathPrefix(path, request.scope().pathPrefix())
                || !CrawlUrls.isUnderPathPrefix(withoutParameters, request.scope().pathPrefix())) {
            return false;
        }
        return !UrlPattern.anyMatches(excludes, path) && !UrlPattern.anyMatches(excludes, withoutParameters);
    }

    /**
     * Whether robots.txt allows both readings of the URL's path (see isInScope).
     */
    private static boolean robotsAllow(RobotsPolicy robots, String url) {
        return robots.isAllowed(CrawlUrls.pathAndQuery(url)) && robots.isAllowed(CrawlUrls.pathAndQueryWithoutParameters(url));
    }

    /**
     * The page this one names as canonical, when it is a different page this crawl
     * could fetch — or null to treat the page as its own.
     *
     * <p>
     * Honoured only on the same host, so a third-party canonical cannot pull the
     * crawl off-site, and only inside the operator's scope: deferring to a page the
     * crawl will never fetch would lose this page's content for nothing.
     */
    private String canonicalTarget(Document document, String finalUrl, String documentId, String seedHost,
                                   CrawlRequest request, List<UrlPattern> excludes) {
        Element canonical = document.selectFirst("link[rel=canonical][href]");
        if (canonical == null) {
            return null;
        }
        String href = canonical.attr("abs:href");
        if (href == null || href.isBlank() || !CrawlUrls.isHttpScheme(href)) {
            return null;
        }
        String canonicalHost = CrawlUrls.host(href).orElse(null);
        String actualHost = CrawlUrls.host(finalUrl).orElse(null);
        if (canonicalHost == null || !canonicalHost.equals(actualHost)) {
            return null;
        }
        String target = CrawlUrls.canonicalize(href);
        if (target.isEmpty() || target.equals(documentId) || !isInScope(target, seedHost, request, excludes)) {
            return null;
        }
        return target;
    }

    /**
     * Parsed from bytes with the declared charset, letting jsoup fall back to the
     * document's own {@code <meta charset>}. Decoding as UTF-8 regardless — which
     * is what reading the body as a String does — turns legacy pages into mojibake,
     * and mojibake embeds without complaint.
     * <p>
     * On the extraction threads and into a tree of bounded size: the crawl is on a
     * virtual thread, which a page written to parse slowly would otherwise keep
     * from everything else.
     */
    private static Document parse(FetchedPage page, String baseUri, CrawlSink sink, Instant deadline) {
        byte[] body = page.body();
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            return ExtractionPool.shared().run(
                    () -> BoundedHtml.parse(body, page.declaredCharset(), baseUri, ExtractionBudget.after(PARSE_DURATION, "page")),
                    PARSE_DURATION, parseWait(deadline), () -> !sink.isCancelled() && Instant.now().isBefore(deadline));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not parse %s: %s", LogSanitizer.sanitize(baseUri), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
            return null;
        }
    }

    /** No longer for a thread than the crawl has left. */
    private static Duration parseWait(Instant deadline) {
        Duration left = Duration.between(Instant.now(), deadline);
        return left.isNegative() ? Duration.ZERO : left.compareTo(PARSE_WAIT) < 0 ? left : PARSE_WAIT;
    }

    /**
     * The robots policy for a URL's host, fetched once per host per crawl.
     */
    private RobotsPolicy robotsFor(CrawlRequest request, String url, Map<String, RobotsPolicy> cache,
                                   Counters counters) {
        String host = CrawlUrls.host(url).orElse(null);
        if (host == null) {
            return RobotsPolicy.allowAll();
        }
        return cache.computeIfAbsent(host, ignored -> fetchRobots(request, url, counters));
    }

    /**
     * Counted against the fetch and byte budgets like any other request. It runs
     * once per host: for the seed before the loop, otherwise inside it after the
     * loop's cancellation, deadline and budget checks.
     */
    private RobotsPolicy fetchRobots(CrawlRequest request, String forUrl, Counters counters) {
        String robotsUrl = robotsUrlFor(forUrl);
        if (robotsUrl == null) {
            return RobotsPolicy.allowAll();
        }
        try {
            counters.fetchAttempts++;
            FetchedPage page = fetcher.fetch(new FetchCommand(robotsUrl, request.politeness().userAgent(),
                    request.limits().requestTimeout(), null, null, MAX_METADATA_BYTES));
            counters.bytesDownloaded += page.body() == null ? 0 : page.body().length;
            if (!page.isOk() || page.body() == null) {
                // No robots.txt, or it could not be read: absence means permission. A
                // 500 from a robots endpoint must not silently halt an operator's
                // ingestion.
                return RobotsPolicy.allowAll();
            }
            return RobotsPolicy.parse(new String(page.body(), StandardCharsets.UTF_8),
                    request.politeness().userAgent());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return RobotsPolicy.allowAll();
        } catch (IOException | RuntimeException e) {
            LOGGER.debugf("Could not read robots.txt from %s: %s",
                    LogSanitizer.sanitize(robotsUrl), LogSanitizer.sanitize(describe(e)));
            return RobotsPolicy.allowAll();
        }
    }

    /**
     * What one sitemap lists: pages, or — for a sitemap index — further sitemaps.
     *
     * @param complete
     *            false when this sitemap may list more than was read — it was cut
     *            at a cap, or could not be read for a reason that says nothing
     *            about what it lists. A crawl that relied on it has not seen the
     *            whole source.
     */
    record Sitemap(List<String> pageUrls, List<String> childSitemaps, boolean complete) {
        /** No sitemap there — a definite answer, as a 404 is. */
        static final Sitemap EMPTY = new Sitemap(List.of(), List.of(), true);
        /**
         * A sitemap that could not be read: an outage, a refusal, a body that would not
         * parse.
         */
        static final Sitemap UNREAD = new Sitemap(List.of(), List.of(), false);
    }

    private Sitemap fetchSitemap(String sitemapUrl, CrawlRequest request, CrawlSink sink, Instant deadline, Counters counters) {
        try {
            counters.fetchAttempts++;
            FetchedPage page = fetcher.fetch(new FetchCommand(sitemapUrl, request.politeness().userAgent(),
                    request.limits().requestTimeout(), null, null, MAX_METADATA_BYTES));
            counters.bytesDownloaded += page.body() == null ? 0 : page.body().length;
            if (!page.isOk()) {
                // A 404 or 410 answers that there is no such sitemap; an outage, a rate
                // limit or a refusal answers nothing about what it lists.
                return saysNothingAboutContent(page.statusCode()) ? Sitemap.UNREAD : Sitemap.EMPTY;
            }
            if (page.body() == null || page.body().length == 0) {
                return Sitemap.EMPTY;
            }
            Sitemap sitemap = ExtractionPool.shared().run(() -> {
                try {
                    return parseSitemap(page.body(), page.declaredCharset(), sitemapUrl);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, PARSE_DURATION, parseWait(deadline), () -> !sink.isCancelled() && Instant.now().isBefore(deadline));
            // Cut at the fetch cap: what was read is still used, but the rest may list
            // pages the crawl never queued.
            return page.truncated() ? new Sitemap(sitemap.pageUrls(), sitemap.childSitemaps(), false) : sitemap;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Sitemap.UNREAD;
        } catch (IOException | RuntimeException e) {
            LOGGER.debugf("Could not read sitemap %s: %s",
                    LogSanitizer.sanitize(sitemapUrl), LogSanitizer.sanitize(describe(e)));
            return Sitemap.UNREAD;
        }
    }

    /**
     * Reads every form the sitemap protocol allows, and the feeds sites commonly
     * publish in its place.
     * <ul>
     * <li>{@code <urlset>} — pages, from {@code url/loc}. The {@code loc} of the
     * image, video and news extensions sits under its own element and is not a
     * page, so only a {@code loc} whose parent is {@code url} counts.</li>
     * <li>{@code <sitemapindex>} — further sitemaps, from {@code sitemap/loc}.
     * Taking every {@code <loc>} as a page — which this did — queued an index's
     * child sitemaps as pages; the fetcher refuses XML, so on a site publishing an
     * index, which is most large ones, sitemap discovery found nothing.</li>
     * <li>RSS 2.0 ({@code item/link}) and Atom ({@code entry/link@href}) — the
     * protocol accepts both as sitemaps.</li>
     * <li>Plain text — one URL per line.</li>
     * <li>Any of the above gzip-compressed, whatever the Content-Type says.</li>
     * </ul>
     * Element names are compared without their namespace prefix, so
     * {@code <sm:urlset>} reads like {@code <urlset>}.
     */
    static Sitemap parseSitemap(byte[] body, String declaredCharset, String sitemapUrl) throws IOException {
        boolean gzipped = isGzip(body);
        byte[] bytes = gzipped ? gunzip(body) : body;
        // A charset from the HTTP header describes the compressed bytes, not what is
        // inside them.
        String declared = gzipped ? null : declaredCharset;
        // Reaching a cap means the sitemap may list more than was read.
        boolean decompressionCapped = gzipped && bytes.length >= MAX_DECOMPRESSED_SITEMAP_BYTES;
        if (!looksLikeXml(bytes)) {
            List<String> lines = textSitemapUrls(bytes, declared);
            return new Sitemap(lines, List.of(), !decompressionCapped && lines.size() < MAX_SITEMAP_URLS);
        }
        // Decided once: the tags are counted in the charset the parser reads.
        XmlCharset charset = XmlCharset.of(bytes, declared);
        int parsed = parsedLength(bytes, charset);
        Document xml = BoundedHtml.parseXml(
                new InputStreamReader(new ByteArrayInputStream(bytes, charset.start(), parsed - charset.start()), charset.charset()), sitemapUrl,
                ExtractionBudget.after(PARSE_DURATION, "sitemap"));
        Set<String> found = new LinkedHashSet<>();
        String root = rootName(xml);
        switch (root) {
            case "sitemapindex" -> collectText(xml, "loc", "sitemap", found);
            case "rss", "rdf" -> collectText(xml, "link", "item", found);
            case "feed" -> {
                for (Element link : xml.getAllElements()) {
                    String rel = link.attr("rel");
                    if ("link".equals(localName(link)) && "entry".equals(localName(link.parent()))
                            && (rel.isEmpty() || "alternate".equals(rel))) {
                        addIfHttp(link.attr("href"), found);
                    }
                }
            }
            default -> collectText(xml, "loc", "url", found);
        }
        List<String> urls = List.copyOf(found);
        // What was not parsed may list more pages: only a sitemap read to its end
        // may say which pages are gone.
        boolean complete = !decompressionCapped && parsed == bytes.length && urls.size() < MAX_SITEMAP_URLS
                && (!SITEMAP_ROOTS.contains(root) || endsWithClosingRoot(bytes, charset.charset(), root));
        return "sitemapindex".equals(root) ? new Sitemap(List.of(), urls, complete) : new Sitemap(urls, List.of(), complete);
    }

    /**
     * How many bytes of an XML body are parsed: all of them, or those before the
     * tag that goes past {@link #MAX_SITEMAP_TAGS} or
     * {@link #MAX_SITEMAP_ATTRIBUTES}. Counted on the bytes, so nothing is built
     * before the limit is known.
     */
    static int parsedLength(byte[] bytes, XmlCharset charset) {
        return XmlStructure.count(bytes, charset, MAX_SITEMAP_TAGS, MAX_SITEMAP_ATTRIBUTES).length();
    }

    /** The document elements of the forms read as sitemaps. */
    private static final Set<String> SITEMAP_ROOTS = Set.of("urlset", "sitemapindex", "rss", "rdf", "feed");

    /**
     * Whether a sitemap body ends with its own closing root tag — the one sign that
     * it arrived whole.
     * <p>
     * Jsoup's XML parser is lenient by design and reports nothing — not a body that
     * stops mid-element, not a mismatched end tag — so a sitemap cut short (a
     * dropped connection, an upstream timeout, a proxy limit) parsed as a smaller
     * but complete one, and the pages past the cut read as deleted. Checked only
     * for sitemap roots: an HTML page served at {@code /sitemap.xml} is not a
     * sitemap, lists nothing, and must not stop deletions for a site that has none.
     */
    private static boolean endsWithClosingRoot(byte[] bytes, Charset charset, String root) {
        // XML allows comments, processing instructions and whitespace after the root
        // element, and generators append them ("<!-- generated in 0.2s -->"), so they
        // are skipped first; a self-closing root (<urlset/>) is complete too. Flagging
        // either stopped deletions for that site on every run. A trailing comment
        // that was itself cut off does not end in "-->", so that truncation is caught.
        String text = new String(bytes, charset);
        int end = text.length();
        while (true) {
            while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
                end--;
            }
            if (end >= 3 && text.startsWith("-->", end - 3)) {
                end = text.lastIndexOf("<!--", end - 3);
            } else if (end >= 2 && text.startsWith("?>", end - 2)) {
                end = text.lastIndexOf("<?", end - 2);
            } else {
                break;
            }
            if (end < 0) {
                return false;
            }
        }
        if (end == 0 || text.charAt(end - 1) != '>') {
            return false;
        }
        int open = text.lastIndexOf('<', end - 1);
        if (open < 0) {
            return false;
        }
        String tag = text.substring(open + 1, end - 1).strip();
        String name;
        if (tag.startsWith("/")) {
            name = tag.substring(1).strip();
        } else if (tag.endsWith("/")) {
            // A self-closing root: its name is the tag's first token.
            name = tag.substring(0, tag.length() - 1).strip().split("\\s+", 2)[0];
        } else {
            return false;
        }
        int colon = name.indexOf(':');
        return (colon >= 0 ? name.substring(colon + 1) : name).equalsIgnoreCase(root);
    }

    private static void collectText(Document xml, String element, String parent, Set<String> into) {
        for (Element candidate : xml.getAllElements()) {
            if (into.size() >= MAX_SITEMAP_URLS) {
                return;
            }
            // Leaf elements only. text() is all descendant text, so a <loc> nested in
            // a <url> nested in a <loc> copied the whole subtree once per level, and
            // up to MAX_SITEMAP_URLS of those copies were kept. A real <loc> holds
            // nothing but its URL.
            if (element.equals(localName(candidate)) && parent.equals(localName(candidate.parent()))
                    && candidate.childrenSize() == 0) {
                addIfHttp(candidate.text(), into);
            }
        }
    }

    private static void addIfHttp(String url, Set<String> into) {
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.length() > MAX_SITEMAP_URL_LENGTH) {
            // No page has a URL this long, and keeping thousands of them would
            // multiply the body's size in memory.
            return;
        }
        if ((trimmed.startsWith("http://") || trimmed.startsWith("https://")) && into.size() < MAX_SITEMAP_URLS) {
            into.add(trimmed);
        }
    }

    /** The document element's name, without prefix, lower-cased. */
    private static String rootName(Document xml) {
        return xml.children().isEmpty() ? "" : localName(xml.child(0));
    }

    private static String localName(Element element) {
        if (element == null) {
            return "";
        }
        String name = element.tagName();
        int colon = name.indexOf(':');
        return (colon >= 0 ? name.substring(colon + 1) : name).toLowerCase(Locale.ROOT);
    }

    private static boolean isGzip(byte[] body) {
        return body.length >= 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b;
    }

    /**
     * Decompresses a gzipped sitemap, stopping at
     * {@link #MAX_DECOMPRESSED_SITEMAP_BYTES}. A megabyte of gzip can expand past a
     * gigabyte; what lies past the cap is never read, and the lenient parse still
     * yields the URLs before it.
     */
    private static byte[] gunzip(byte[] body) throws IOException {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return in.readNBytes(MAX_DECOMPRESSED_SITEMAP_BYTES);
        }
    }

    private static boolean looksLikeXml(byte[] bytes) {
        for (byte value : bytes) {
            int b = value & 0xff;
            // Skip a byte-order mark, the zero bytes of UTF-16 and UTF-32, and whitespace.
            if (b == 0xef || b == 0xbb || b == 0xbf || b == 0xfe || b == 0xff || b == 0 || b == ' ' || b == '\t' || b == '\r' || b == '\n') {
                continue;
            }
            return b == '<';
        }
        return false;
    }

    private static List<String> textSitemapUrls(byte[] bytes, String declaredCharset) throws IOException {
        XmlCharset marked = XmlCharset.marked(bytes);
        Charset charset = marked == null ? StandardCharsets.UTF_8 : marked.charset();
        if (marked == null && declaredCharset != null) {
            try {
                charset = Charset.forName(declaredCharset);
            } catch (RuntimeException e) {
                // An unknown label is the site's mistake; UTF-8 is what the protocol requires.
            }
        }
        Set<String> found = new LinkedHashSet<>();
        // Line by line, and no further than the URLs that are taken: a list of all
        // lines of a large file takes far more memory than the file.
        try (var characters = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes), charset))) {
            StringBuilder line = new StringBuilder();
            boolean first = true;
            int c;
            do {
                c = characters.read();
                if (c >= 0 && !endsLine(c)) {
                    if (!first || c != BYTE_ORDER_MARK) {
                        line.append((char) c);
                    }
                } else {
                    addIfHttp(line.toString(), found);
                    line.setLength(0);
                }
                first = false;
            } while (c >= 0 && found.size() < MAX_SITEMAP_URLS);
        }
        return List.copyOf(found);
    }

    /**
     * The characters the regular expression {@code \R} takes as a line's end. The
     * two of a CRLF count one by one, which only adds an empty line.
     */
    private static boolean endsLine(int c) {
        return c >= '\n' && c <= '\r' || c == 0x85 || c == 0x2028 || c == 0x2029;
    }

    private static String resolve(String base, String reference) {
        if (base == null || reference == null || reference.isBlank()) {
            return null;
        }
        try {
            URI resolved = URI.create(base).resolve(reference.trim());
            String scheme = resolved.getScheme();
            return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme) ? resolved.toString() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String robotsUrlFor(String seedUrl) {
        return rootResourceUrl(seedUrl, "/robots.txt");
    }

    private static String rootResourceUrl(String url, String path) {
        try {
            URI uri = new URI(url);
            if (uri.getHost() == null) {
                return null;
            }
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), path, null, null).toString();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** The site's asked-for rate wins when it is slower than ours. */
    private static Duration effectiveDelay(CrawlRequest request, RobotsPolicy robots) {
        Duration configured = request.politeness().requestDelay();
        return robots.crawlDelay()
                .filter(fromRobots -> fromRobots.compareTo(configured) > 0)
                .orElse(configured);
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * A URL waiting to be crawled.
     *
     * @param fetchUrl
     *            the address as the site published it. Fetching the canonical form
     *            instead would invent a URL the site never offered — dropping a
     *            trailing slash, for example, on a server that does not redirect.
     * @param canonicalId
     *            the identity used for the visited set, so two spellings of one
     *            page are not both crawled
     * @param ignoreCanonical
     *            the page deferred to its canonical once and the page it named
     *            produced nothing, so this time it is stored as itself
     */
    private record Candidate(String fetchUrl, String canonicalId, int depth, boolean ignoreCanonical) {
    }

    /**
     * What one crawl knows about URLs: what is queued, what has been polled, which
     * documents it has handed to the sink, and which pages are waiting on the page
     * they named as canonical.
     */
    private static final class Frontier {
        private final Queue<Candidate> queue = new ArrayDeque<>();
        /**
         * Separate from {@code visited}: a URL is queued long before it is polled, and
         * without this a page linked from 200 others is enqueued 200 times. At maxPages
         * 50,000 with typical navigation that is millions of entries.
         */
        private final Set<String> queued = new HashSet<>();
        private final Set<String> visited = new HashSet<>();
        /** URL characters admitted by link discovery so far; see MAX_FRONTIER_CHARS. */
        private long queuedChars;
        /** Document ids this crawl has reported, as a page or as unchanged. */
        private final Set<String> delivered = new HashSet<>();
        private final Map<String, List<Candidate>> deferredTo = new HashMap<>();

        /** Charges URL text against MAX_FRONTIER_CHARS; false when it does not fit. */
        boolean admit(long chars) {
            if (queuedChars + chars > MAX_FRONTIER_CHARS) {
                return false;
            }
            queuedChars += chars;
            return true;
        }

        /**
         * Holds a page back until the page it names as canonical has been tried.
         *
         * @return false when the canonical target does not fit in the frontier's
         *         character budget, in which case nothing is held back and the page is
         *         stored as itself
         */
        boolean defer(String canonical, Candidate candidate) {
            if (!queued.contains(canonical) && !admit(2L * canonical.length())) {
                return false;
            }
            deferredTo.computeIfAbsent(canonical, ignored -> new ArrayList<>()).add(candidate);
            if (queued.add(canonical)) {
                queue.add(new Candidate(canonical, canonical, candidate.depth(), false));
            }
            return true;
        }

        /**
         * Once a canonical target has been tried: the pages that deferred to it are
         * duplicates if it produced a document, and are re-queued to be stored as
         * themselves if it did not.
         */
        void releaseDeferred(String polledId) {
            List<Candidate> waiting = deferredTo.remove(polledId);
            if (waiting == null || delivered.contains(polledId)) {
                return;
            }
            for (Candidate candidate : waiting) {
                queue.add(new Candidate(candidate.fetchUrl(), candidate.canonicalId(), candidate.depth(), true));
            }
        }
    }

    /** Why a crawl stopped. */
    public enum StopReason {
        /**
         * The queue emptied — the whole scope was covered. Also the reason reported for
         * an unusable seed URL (see {@link CrawlSummary#coveredWholeSource()}).
         */
        COMPLETED, PAGE_LIMIT, FETCH_LIMIT, BYTE_LIMIT, TIME_LIMIT, CANCELLED,
        /**
         * Never set by the crawler: the pipeline reports it when a provider's rate
         * limit stopped the run. Kept here so the two stop-reason enums stay one list.
         */
        THROTTLED,
        /** A cost ceiling — the source's monthly one or the tenant's — was reached. */
        BUDGET_EXHAUSTED
    }

    /**
     * The id a failed page's state is kept under: the URL the response came from
     * after redirects, when an earlier run stored the page there, else the URL it
     * was requested by. Reported under the requested id, a redirected page's own
     * row was not marked unreachable, so it too counted as missed.
     */
    private static String storedIdOf(Candidate candidate, FetchedPage page, CrawlSink sink) {
        if (page.finalUrl() == null) {
            return candidate.canonicalId();
        }
        String finalId;
        try {
            finalId = CrawlUrls.canonicalize(page.finalUrl());
        } catch (RuntimeException e) {
            return candidate.canonicalId();
        }
        return finalId != null && !finalId.equals(candidate.canonicalId()) && sink.isKnown(finalId) ? finalId : candidate.canonicalId();
    }

    /**
     * Records that a page's links stayed unread although the crawl follows them.
     * <p>
     * A page that fails without saying anything about its content adds no links, so
     * every page reachable only through it is never queued. The crawl still ends
     * {@code COMPLETED}, and read as full coverage that reports the whole subtree
     * missing: after {@code tombstoneAfterMissedRuns} runs its vectors are removed
     * although the pages still exist. It is the reason a non-leaf page is not
     * revalidated with a 304 either.
     * <p>
     * Only for a page an earlier run stored. A link that has never answered - a
     * login page that always refuses - has never contributed a page that could now
     * be lost, and counting it would keep the source from ever reconciling a
     * deletion.
     * <p>
     * Asked under the id the page is stored with: after a redirect that is where it
     * ended up, not the URL it was requested by. A page stored only under an id the
     * crawl cannot see at this point - reached by a redirect the failing fetch did
     * not follow, or a page deferring to its canonical - is not recognised; that
     * would take a record of requested ids per source.
     */
    private static void linksUnread(boolean linksWanted, Candidate candidate, String storedId, CrawlSink sink, Counters counters) {
        if (linksWanted && !counters.discoveryIncomplete && (sink.isKnown(storedId) || sink.isKnown(candidate.canonicalId()))) {
            counters.discoveryIncomplete = true;
            LOGGER.warnf("Crawl could not read %s, a page stored by an earlier run whose links it follows; pages reachable "
                    + "only through it were not looked for, so this run reconciles no deletions",
                    LogSanitizer.sanitize(candidate.fetchUrl()));
        }
    }

    /**
     * A status that reports the server's condition rather than the page's: an
     * outage, an overloaded origin, a rate limit, or a refusal to say anything at
     * all (401, 403 — an expired credential, an IP block, a WAF). A 404 or 410 is
     * the opposite: the server answering that the page is gone.
     */
    private static boolean saysNothingAboutContent(int statusCode) {
        return statusCode >= 500 || statusCode == 408 || statusCode == 429
                || statusCode == 401 || statusCode == 403;
    }

    /**
     * What a crawl did.
     *
     * @param unreachableErrors
     *            the errors that say nothing about the source's content — transport
     *            failures, server errors, rate limits, an unusable seed
     * @param stopReason
     *            whether the crawl covered the source or ran out of budget. The
     *            caller needs this before concluding that an unseen document has
     *            been deleted: a crawl that hit its page limit saw an arbitrary
     *            subset.
     * @param discoveryIncomplete
     *            a sitemap was cut at a cap or could not be read, so pages it lists
     *            may never have been queued — the same reason as a limit not to
     *            read absence as deletion
     * @param sitemapPages
     *            page URLs the sitemaps listed that the crawl queued — for a
     *            sitemap-only crawl, the size of the listing
     */
    public record CrawlSummary(
            int pagesFetched,
            int pagesUnchanged,
            int pagesSkipped,
            int errors,
            int unreachableErrors,
            int fetchAttempts,
            long bytesDownloaded,
            Duration duration,
            StopReason stopReason,
            boolean discoveryIncomplete,
            int sitemapPages) {

        /** A summary that does not say how many pages the sitemaps listed. */
        public CrawlSummary(int pagesFetched, int pagesUnchanged, int pagesSkipped, int errors, int unreachableErrors,
                int fetchAttempts, long bytesDownloaded, Duration duration, StopReason stopReason, boolean discoveryIncomplete) {
            this(pagesFetched, pagesUnchanged, pagesSkipped, errors, unreachableErrors, fetchAttempts, bytesDownloaded,
                    duration, stopReason, discoveryIncomplete, 0);
        }

        /**
         * A summary whose discovery was complete — every source that has no sitemaps.
         */
        public CrawlSummary(int pagesFetched, int pagesUnchanged, int pagesSkipped, int errors, int unreachableErrors,
                int fetchAttempts, long bytesDownloaded, Duration duration, StopReason stopReason) {
            this(pagesFetched, pagesUnchanged, pagesSkipped, errors, unreachableErrors, fetchAttempts, bytesDownloaded,
                    duration, stopReason, false);
        }

        /**
         * Whether the crawl covered its whole scope, so absence means deletion.
         *
         * <p>
         * A crawl that reached no page proves nothing about which pages exist, yet it
         * also ends as {@code COMPLETED}: an unreachable seed, or a robots.txt that
         * briefly disallows everything, leaves nothing queued. Counting that as
         * coverage would report every document as gone. So a crawl that fetched nothing
         * is coverage only when the server answered that the content is gone — a 404 on
         * the seed is the deletion of the start page, not an outage. A dead link on a
         * site that otherwise answered still counts too.
         */
        public boolean coveredWholeSource() {
            boolean nothingReached = pagesFetched + pagesUnchanged == 0
                    && (errors == 0 || unreachableErrors == errors);
            return stopReason == StopReason.COMPLETED && !nothingReached && !discoveryIncomplete;
        }
    }

    private static final class Counters {
        private int pagesFetched;
        private int unchanged;
        private int skipped;
        private int errors;
        private int unreachable;
        private int fetchAttempts;
        /** In-scope pages queued from sitemaps, for the page-limit warning. */
        private int sitemapPages;
        private long bytesDownloaded;
        /**
         * A sitemap was cut short or left unread, so the queue was never the whole
         * source.
         */
        private boolean discoveryIncomplete;

        CrawlSummary summarize(Instant start, StopReason stopReason) {
            return new CrawlSummary(pagesFetched, unchanged, skipped, errors, unreachable, fetchAttempts,
                    bytesDownloaded,
                    Duration.between(start, Instant.now()), stopReason, discoveryIncomplete, sitemapPages);
        }
    }
}
