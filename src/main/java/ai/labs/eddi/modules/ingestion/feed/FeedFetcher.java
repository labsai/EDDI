/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.modules.ingestion.crawl.CrawlRequest;
import ai.labs.eddi.modules.ingestion.crawl.CrawlUrls;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchCommand;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchedPage;
import ai.labs.eddi.modules.ingestion.crawl.RobotsPolicy;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Fetches one feed, politely and under the SSRF rules of {@link PageFetcher}:
 * conditional headers, a 1 MB cap, the crawler's user agent, robots.txt, and a
 * record of any TDM reservation.
 *
 * <p>
 * robots.txt and tdmrep.json are cached per origin (scheme, host, port) for an
 * hour. As in the crawler, a robots.txt that cannot be read allows everything.
 * Like the crawler, it checks robots.txt for the URL it asks for, not for each
 * redirect hop.
 */
@ApplicationScoped
public class FeedFetcher {

    static final long MAX_FEED_BYTES = 1024L * 1024;
    private static final long MAX_ROBOTS_BYTES = 1024L * 1024;
    private static final long MAX_TDMREP_BYTES = 256L * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration ORIGIN_TTL = Duration.ofHours(1);
    private static final int MAX_CACHED_ORIGINS = 500;
    private static final Duration MAX_RETRY_AFTER = Duration.ofDays(7);
    private static final String USER_AGENT = CrawlRequest.Politeness.DEFAULT_USER_AGENT;

    private final PageFetcher fetcher;
    private final Clock clock;
    private final Cache<String, RobotsPolicy> robotsByOrigin;
    private final Cache<String, List<TdmRep.Rule>> tdmByOrigin;

    @Inject
    public FeedFetcher(PageFetcher fetcher) {
        this(fetcher, Clock.systemUTC(), Ticker.systemTicker());
    }

    FeedFetcher(PageFetcher fetcher, Clock clock, Ticker ticker) {
        this.fetcher = fetcher;
        this.clock = clock;
        this.robotsByOrigin = cache(ticker);
        this.tdmByOrigin = cache(ticker);
    }

    private static <V> Cache<String, V> cache(Ticker ticker) {
        return Caffeine.newBuilder().expireAfterWrite(ORIGIN_TTL).maximumSize(MAX_CACHED_ORIGINS).ticker(ticker).build();
    }

    /**
     * Polls a feed.
     *
     * @param url
     *            absolute http or https URL without credentials
     * @param etag
     *            from the previous poll, or null
     * @param lastModified
     *            from the previous poll, or null
     */
    public FeedFetchResult fetch(String url, String etag, String lastModified) throws InterruptedException {
        URI target = parse(url);
        if (target == null) {
            return failed(FeedFetchResult.Kind.INVALID_URL, 0, null, "Not an http or https URL without credentials");
        }
        String requestUrl = target.toString();
        RobotsPolicy robots = robotsFor(originOf(target));
        if (!robots.isAllowed(CrawlUrls.pathAndQuery(requestUrl))
                || !robots.isAllowed(CrawlUrls.pathAndQueryWithoutParameters(requestUrl))) {
            return failed(FeedFetchResult.Kind.ROBOTS_DISALLOWED, 0, null, "robots.txt disallows this address");
        }

        FetchedPage page;
        try {
            page = fetcher.fetch(new FetchCommand(requestUrl, USER_AGENT, TIMEOUT, etag, lastModified, MAX_FEED_BYTES));
        } catch (OutboundBlockedException e) {
            return failed(FeedFetchResult.Kind.BLOCKED, 0, null, "The address or a redirect is not allowed");
        } catch (HttpTimeoutException e) {
            return failed(FeedFetchResult.Kind.TRANSPORT, 0, null, "The request timed out");
        } catch (IOException | RuntimeException e) {
            // The exception text can carry the URL, so it is not passed on.
            return failed(FeedFetchResult.Kind.TRANSPORT, 0, null, "The request failed");
        }

        if (page.isNotModified()) {
            return new FeedFetchResult.NotModified(TdmRep.value(page.tdmReservation()));
        }
        int status = page.statusCode();
        if (!page.isOk()) {
            FeedFetchResult.Kind kind = switch (status) {
                case 410 -> FeedFetchResult.Kind.GONE;
                case 429 -> FeedFetchResult.Kind.RATE_LIMITED;
                default -> FeedFetchResult.Kind.HTTP_ERROR;
            };
            return failed(kind, status, retryAfter(page.retryAfter()), "HTTP " + status);
        }

        String finalUrl = page.finalUrl() == null ? requestUrl : page.finalUrl();
        ParsedFeed feed;
        try {
            feed = FeedReader.read(page.body(), page.declaredCharset(), finalUrl, clock.instant());
        } catch (FeedFormatException e) {
            return failed(FeedFetchResult.Kind.NOT_A_FEED, status, null, e.getMessage());
        } catch (RuntimeException e) {
            return failed(FeedFetchResult.Kind.NOT_A_FEED, status, null, "The response could not be parsed");
        }
        if (page.truncated()) {
            List<String> warnings = new ArrayList<>(feed.warnings());
            warnings.add("The response is larger than the limit or arrived too slowly, and was cut");
            feed = new ParsedFeed(feed.title(), feed.language(), feed.items(), false, List.copyOf(warnings));
        }
        // Keeping the validators of a partial read would turn every later poll into a
        // 304 and the rest of the feed would never be seen.
        boolean complete = feed.complete();
        return new FeedFetchResult.Fetched(feed, complete ? page.etag() : null, complete ? page.lastModified() : null,
                reservation(page, parse(finalUrl)));
    }

    private static FeedFetchResult.Failed failed(FeedFetchResult.Kind kind, int status, Duration retryAfter, String reason) {
        return new FeedFetchResult.Failed(kind, status, retryAfter, reason);
    }

    /** The response header wins over the origin's file. */
    private TdmReservation reservation(FetchedPage page, URI location) throws InterruptedException {
        TdmReservation header = TdmRep.value(page.tdmReservation());
        if (header != TdmReservation.UNKNOWN || location == null) {
            return header;
        }
        String origin = originOf(location);
        List<TdmRep.Rule> rules = tdmByOrigin.getIfPresent(origin);
        if (rules == null) {
            byte[] body = readIfPresent(origin + "/.well-known/tdmrep.json", MAX_TDMREP_BYTES);
            rules = TdmRep.parse(body);
            tdmByOrigin.put(origin, rules);
        }
        return TdmRep.lookup(rules, location.getRawPath());
    }

    private RobotsPolicy robotsFor(String origin) throws InterruptedException {
        RobotsPolicy policy = robotsByOrigin.getIfPresent(origin);
        if (policy == null) {
            byte[] body = readIfPresent(origin + "/robots.txt", MAX_ROBOTS_BYTES);
            policy = body == null
                    ? RobotsPolicy.allowAll()
                    : RobotsPolicy.parse(new String(body, StandardCharsets.UTF_8), USER_AGENT);
            robotsByOrigin.put(origin, policy);
        }
        return policy;
    }

    /** The body of a 200, or null for anything else. */
    private byte[] readIfPresent(String url, long maxBytes) throws InterruptedException {
        try {
            FetchedPage page = fetcher.fetch(new FetchCommand(url, USER_AGENT, TIMEOUT, null, null, maxBytes));
            return page.isOk() ? page.body() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Duration retryAfter(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.strip();
        Duration wait;
        if (value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            String digits = value.replaceFirst("^0+(?=.)", "");
            try {
                wait = digits.length() > 9 ? MAX_RETRY_AFTER : Duration.ofSeconds(Long.parseLong(digits));
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            Instant until = FeedDates.parse(value);
            if (until == null) {
                return null;
            }
            wait = Duration.between(clock.instant(), until);
        }
        if (wait.isNegative()) {
            return Duration.ZERO;
        }
        return wait.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : wait;
    }

    private static URI parse(String url) {
        if (url == null || !CrawlUrls.isHttpScheme(url.strip())) {
            return null;
        }
        String fetchable = CrawlUrls.fetchable(url.strip());
        try {
            URI uri = new URI(fetchable);
            return uri.getHost() == null || uri.getRawUserInfo() != null ? null : uri;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String originOf(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if ((port == 80 && "http".equals(scheme)) || (port == 443 && "https".equals(scheme))) {
            port = -1;
        }
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port);
    }
}
