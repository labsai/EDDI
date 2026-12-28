/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import java.time.Instant;
import java.util.List;

/**
 * One entry of a feed. Every text is written by whoever controls the feed: it
 * is reduced to visible text without control and invisible characters, and must
 * be treated as data, never as template source.
 *
 * @param itemKey
 *            identity within one feed (Atom id or RSS guid, else the normalised
 *            link, else a hash of title and date), at most 512 characters
 * @param title
 *            plain text, at most 500 characters; empty when there is none
 * @param url
 *            absolute http or https link, or null
 * @param summary
 *            plain text of the feed's own summary, at most 1000 characters;
 *            empty when there is none. A full article body in the feed is never
 *            used
 * @param publishedAt
 *            null when missing, unparseable or more than a day in the future
 * @param updatedAt
 *            null under the same conditions
 * @param categories
 *            at most 20, each at most 100 characters
 * @param language
 *            the item's or the feed's language tag, or null
 * @param contentHash
 *            covers title, summary and link only, never a date
 */
public record FeedItem(
        String itemKey,
        String title,
        String url,
        String summary,
        Instant publishedAt,
        Instant updatedAt,
        List<String> categories,
        String language,
        String contentHash) {
}
