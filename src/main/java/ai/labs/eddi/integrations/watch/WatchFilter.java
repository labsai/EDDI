/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.modules.ingestion.feed.FeedItem;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Which items of a feed count: case-insensitive plain text in title, summary
 * and categories, and an age limit. No regular expressions, so a filter costs
 * what its length says.
 */
final class WatchFilter {

    private WatchFilter() {
    }

    /**
     * Why {@code item} is filtered out ({@code age}, {@code exclude},
     * {@code include}), or null when it passes. An item without a date passes the
     * age limit.
     */
    static String rejection(WatchSettings.Filter filter, FeedItem item, Instant now) {
        if (filter.maxAgeHours() != null && item.publishedAt() != null
                && item.publishedAt().isBefore(now.minus(Duration.ofHours(filter.maxAgeHours())))) {
            return "age";
        }
        boolean excludes = filter.excludeAny() != null && !filter.excludeAny().isEmpty();
        boolean includes = filter.includeAny() != null && !filter.includeAny().isEmpty();
        if (!excludes && !includes) {
            return null;
        }
        String text = lower(String.join("\n", String.valueOf(item.title()), String.valueOf(item.summary()),
                item.categories() == null ? "" : String.join("\n", item.categories())));
        if (excludes && containsAny(text, filter.excludeAny())) {
            return "exclude";
        }
        return includes && !containsAny(text, filter.includeAny()) ? "include" : null;
    }

    private static boolean containsAny(String text, List<String> terms) {
        return terms.stream().anyMatch(term -> text.contains(lower(term)));
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
