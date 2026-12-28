/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import java.util.List;

/**
 * What a feed document held.
 *
 * @param title
 *            the feed's title, plain text; may be empty
 * @param language
 *            the feed's language tag, or null
 * @param items
 *            in document order, without duplicates
 * @param complete
 *            false when the document may list more than {@code items}: cut off,
 *            capped, or holding entries that could not be read whole
 * @param warnings
 *            fixed, secret-free descriptions of what was wrong
 */
public record ParsedFeed(String title, String language, List<FeedItem> items, boolean complete, List<String> warnings) {
}
