/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchCommand;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchedPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FeedFetcherTest {

    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static final String FEED = "https://example.org/news/feed.xml";
    private static final String ROBOTS = "https://example.org/robots.txt";
    private static final String TDMREP = "https://example.org/.well-known/tdmrep.json";
    private static final String XML = "<rss><channel><item><guid>1</guid></item></channel></rss>";

    private final Map<String, Object> answers = new HashMap<>();
    private final List<FetchCommand> requests = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private FeedFetcher fetcher;

    @BeforeEach
    void setUp() {
        PageFetcher pages = command -> {
            requests.add(command);
            Object answer = answers.getOrDefault(command.url(), page(404, ""));
            if (answer instanceof IOException e) {
                throw e;
            }
            if (answer instanceof InterruptedException e) {
                throw e;
            }
            if (answer instanceof RuntimeException e) {
                throw e;
            }
            return (FetchedPage) answer;
        };
        fetcher = new FeedFetcher(pages, Clock.fixed(NOW, ZoneOffset.UTC), nanos::get);
        answers.put(FEED, page(200, XML));
    }

    private static FetchedPage page(int status, String body) {
        return page(status, body, null, null, false);
    }

    private static FetchedPage page(int status, String body, String retryAfter, String tdm, boolean truncated) {
        return new FetchedPage(status, null, "application/rss+xml", "UTF-8", body.getBytes(StandardCharsets.UTF_8), "\"e1\"",
                "Mon, 28 Dec 2026 08:00:00 GMT", truncated, retryAfter, tdm);
    }

    private FeedFetchResult.Fetched fetched() throws InterruptedException {
        return assertInstanceOf(FeedFetchResult.Fetched.class, fetcher.fetch(FEED, null, null));
    }

    private FeedFetchResult.Failed failed() throws InterruptedException {
        return assertInstanceOf(FeedFetchResult.Failed.class, fetcher.fetch(FEED, null, null));
    }

    private long count(String url) {
        return requests.stream().filter(r -> r.url().equals(url)).count();
    }

    @Test
    @DisplayName("sends conditional headers, the crawler's agent and the 1 MB cap; returns the validators")
    void fetches() throws Exception {
        FeedFetchResult result = fetcher.fetch(FEED, "\"old\"", "yesterday");

        FeedFetchResult.Fetched read = assertInstanceOf(FeedFetchResult.Fetched.class, result);
        assertEquals("\"e1\"", read.etag());
        assertEquals("Mon, 28 Dec 2026 08:00:00 GMT", read.lastModified());
        assertEquals(1, read.feed().items().size());
        assertEquals(TdmReservation.UNKNOWN, read.tdmReservation());
        FetchCommand command = requests.stream().filter(r -> r.url().equals(FEED)).findFirst().orElseThrow();
        assertEquals("\"old\"", command.ifNoneMatch());
        assertEquals("yesterday", command.ifModifiedSince());
        assertEquals(1024 * 1024, command.maxBytes());
        assertEquals("EDDI-Crawler/1.0 (+https://eddi.technology)", command.userAgent());
    }

    @Test
    @DisplayName("304 is NotModified and asks for nothing else")
    void notModified() throws Exception {
        answers.put(FEED, page(304, ""));

        assertInstanceOf(FeedFetchResult.NotModified.class, fetcher.fetch(FEED, "\"e1\"", null));
        assertEquals(0, count(TDMREP));
    }

    @Test
    @DisplayName("410, 429 with Retry-After and other statuses")
    void statuses() throws Exception {
        answers.put(FEED, page(410, ""));
        assertEquals(FeedFetchResult.Kind.GONE, failed().kind());

        answers.put(FEED, page(429, "", "120", null, false));
        FeedFetchResult.Failed limited = failed();
        assertEquals(FeedFetchResult.Kind.RATE_LIMITED, limited.kind());
        assertEquals(429, limited.httpStatus());
        assertEquals(Duration.ofSeconds(120), limited.retryAfter());

        answers.put(FEED, page(503, "", "Mon, 28 Dec 2026 12:10:00 GMT", null, false));
        assertEquals(Duration.ofMinutes(10), failed().retryAfter());
        answers.put(FEED, page(503, "", "99999999999999", null, false));
        assertEquals(Duration.ofDays(7), failed().retryAfter());
        answers.put(FEED, page(503, "", "soon", null, false));
        assertNull(failed().retryAfter());
        assertEquals(FeedFetchResult.Kind.HTTP_ERROR, failed().kind());
    }

    @Test
    @DisplayName("HTML served as a feed is NOT_A_FEED")
    void html() throws Exception {
        answers.put(FEED, page(200, "<!DOCTYPE html><html><body>moved</body></html>"));

        assertEquals(FeedFetchResult.Kind.NOT_A_FEED, failed().kind());
    }

    @Test
    @DisplayName("robots.txt disallow is its own kind and the feed is not requested; cached for an hour")
    void robots() throws Exception {
        answers.put(ROBOTS, page(200, "User-agent: *\nDisallow: /news/"));

        assertEquals(FeedFetchResult.Kind.ROBOTS_DISALLOWED, failed().kind());
        assertEquals(FeedFetchResult.Kind.ROBOTS_DISALLOWED, failed().kind());
        assertEquals(0, count(FEED));
        assertEquals(1, count(ROBOTS));

        answers.put(ROBOTS, page(404, ""));
        nanos.addAndGet(Duration.ofHours(2).toNanos());
        fetched();
        assertEquals(2, count(ROBOTS));
    }

    @Test
    @DisplayName("an unreadable robots.txt allows, as in the crawler")
    void robotsUnreadable() throws Exception {
        answers.put(ROBOTS, new IOException("boom"));
        fetched();

        nanos.addAndGet(Duration.ofHours(2).toNanos());
        answers.put(ROBOTS, page(500, "User-agent: *\nDisallow: /"));
        fetched();
    }

    @Test
    @DisplayName("failures carry no exception text")
    void transport() throws Exception {
        answers.put(FEED, new IOException("https://secret@example.org"));
        assertEquals("The request failed", failed().reason());

        answers.put(FEED, new HttpTimeoutException("x"));
        assertEquals("The request timed out", failed().reason());

        answers.put(FEED, new OutboundBlockedException("10.0.0.1 is private"));
        FeedFetchResult.Failed blocked = failed();
        assertEquals(FeedFetchResult.Kind.BLOCKED, blocked.kind());
        assertFalse(blocked.reason().contains("10.0"));

        answers.put(FEED, new InterruptedException());
        assertThrows(InterruptedException.class, () -> fetcher.fetch(FEED, null, null));
    }

    @Test
    @DisplayName("an address that is not http, or carries credentials, is not requested")
    void invalidUrls() throws Exception {
        for (String url : List.of("file:///etc/passwd", "ftp://example.org/f", "https://u:p@example.org/f", "not a url", "")) {
            FeedFetchResult.Failed result = assertInstanceOf(FeedFetchResult.Failed.class, fetcher.fetch(url, null, null));
            assertEquals(FeedFetchResult.Kind.INVALID_URL, result.kind(), url);
        }
        assertEquals(0, requests.size());
    }

    @Test
    @DisplayName("a truncated response is incomplete and keeps no validators")
    void truncated() throws Exception {
        answers.put(FEED, page(200, XML, null, null, true));

        FeedFetchResult.Fetched read = fetched();

        assertFalse(read.feed().complete());
        assertNull(read.etag());
        assertNull(read.lastModified());
    }

    @Test
    @DisplayName("TDM: the header wins, an invalid header falls back to the file, which is cached")
    void tdm() throws Exception {
        answers.put(TDMREP, page(200, "[{\"location\":\"/news/\",\"tdm-reservation\":1}]"));
        answers.put(FEED, page(200, XML, null, "0", false));
        assertEquals(TdmReservation.NOT_RESERVED, fetched().tdmReservation());
        assertEquals(0, count(TDMREP));

        answers.put(FEED, page(200, XML, null, "maybe", false));
        assertEquals(TdmReservation.RESERVED, fetched().tdmReservation());
        assertEquals(TdmReservation.RESERVED, fetched().tdmReservation());
        assertEquals(1, count(TDMREP));
    }

    @Test
    @DisplayName("a tdmrep.json that cannot be read is UNKNOWN and does not fail the poll")
    void tdmUnreadable() throws Exception {
        answers.put(TDMREP, new OutboundBlockedException("redirected to a private address"));

        assertEquals(TdmReservation.UNKNOWN, fetched().tdmReservation());
    }

    @Test
    @DisplayName("304 passes on the reservation header it came with")
    void notModifiedReservation() throws Exception {
        answers.put(FEED, page(304, "", null, "1", false));

        var result = assertInstanceOf(FeedFetchResult.NotModified.class, fetcher.fetch(FEED, "\"e1\"", null));

        assertEquals(TdmReservation.RESERVED, result.tdmReservation());
    }

    @Test
    @DisplayName("leading zeros do not turn a short Retry-After into the maximum")
    void retryAfterLeadingZeros() throws Exception {
        answers.put(FEED, page(429, "", "0000000001", null, false));

        assertEquals(Duration.ofSeconds(1), failed().retryAfter());
    }
}
