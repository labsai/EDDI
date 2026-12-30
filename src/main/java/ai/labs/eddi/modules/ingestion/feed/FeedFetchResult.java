/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import java.time.Duration;

/** The outcome of one poll of one feed. */
public sealed interface FeedFetchResult {

    /**
     * The server answered 304; the caller keeps the validators it sent.
     *
     * @param tdmReservation
     *            from the response header; {@code UNKNOWN} when it had none, and
     *            the caller keeps what it knew
     */
    record NotModified(TdmReservation tdmReservation) implements FeedFetchResult {
    }

    /**
     * The feed was read.
     *
     * @param etag
     *            to send next time; null when the response had none or the feed was
     *            not read completely, so that the next poll reads it again
     * @param lastModified
     *            under the same conditions as {@code etag}
     */
    record Fetched(ParsedFeed feed, String etag, String lastModified, TdmReservation tdmReservation)
            implements
                FeedFetchResult {
    }

    /**
     * Nothing was read.
     *
     * @param httpStatus
     *            0 when no response status applies
     * @param retryAfter
     *            the server's {@code Retry-After}, at most 7 days; null when absent
     * @param reason
     *            a fixed phrase: no URL, header or exception text
     */
    record Failed(Kind kind, int httpStatus, Duration retryAfter, String reason) implements FeedFetchResult {
    }

    enum Kind {
        /** 410: the source is to be stopped until it is edited. */
        GONE,
        /** robots.txt disallows the feed's path. */
        ROBOTS_DISALLOWED,
        /** 429. */
        RATE_LIMITED,
        /** Any other status that is not 200 or 304. */
        HTTP_ERROR,
        /** Not an absolute http or https URL, or one carrying credentials. */
        INVALID_URL,
        /** Refused by the outbound rules (SSRF, redirect). */
        BLOCKED,
        /** No answer: network failure or timeout. */
        TRANSPORT,
        /** The response is not a feed. */
        NOT_A_FEED
    }
}
