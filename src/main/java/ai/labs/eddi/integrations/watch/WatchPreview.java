/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.integrations.watch.WatchViews.Preview;
import ai.labs.eddi.integrations.watch.WatchViews.PreviewItem;
import ai.labs.eddi.integrations.watch.WatchViews.SourcePreview;
import ai.labs.eddi.modules.ingestion.feed.FeedFetchResult;
import ai.labs.eddi.modules.ingestion.feed.FeedFetcher;
import ai.labs.eddi.modules.ingestion.feed.FeedItem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reads the sources of a draft and shows which items would pass its filter. It
 * stores nothing and starts nothing. It fetches addresses the caller chose, so
 * each caller has a limit, per node.
 */
@ApplicationScoped
public class WatchPreview {

    static final int DEFAULT_MAX_PREVIEWS_PER_MINUTE = 10;
    static final int MAX_ITEMS_PER_SOURCE = 50;
    private static final Duration MAX_DURATION = Duration.ofSeconds(60);

    private final FeedFetcher fetcher;
    private final Cache<String, AtomicInteger> calls = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(1)).maximumSize(10_000)
            .build();

    /** Previews a caller may run per minute. */
    @Inject
    @ConfigProperty(name = "eddi.watch.preview.max-per-minute", defaultValue = "10")
    int maxPerMinute = DEFAULT_MAX_PREVIEWS_PER_MINUTE;

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchPreview(FeedFetcher fetcher) {
        this.fetcher = fetcher;
    }

    /** Takes one of the caller's previews of this minute. */
    public boolean tryAcquire(String caller) {
        return calls.get(caller, k -> new AtomicInteger()).incrementAndGet() <= maxPerMinute;
    }

    /**
     * @param settings
     *            already validated
     */
    public Preview preview(WatchSettings settings) throws InterruptedException {
        Instant until = clock.instant().plus(MAX_DURATION);
        List<SourcePreview> sources = new ArrayList<>();
        for (WatchSettings.Source source : settings.effectiveSources()) {
            if (!clock.instant().isBefore(until)) {
                sources.add(failed(source, "Not read: the preview ran out of time; preview fewer sources at once."));
                continue;
            }
            FeedFetchResult result = fetcher.fetch(source.url().strip(), null, null);
            sources.add(switch (result) {
                case FeedFetchResult.Fetched fetched -> read(source, settings, fetched);
                case FeedFetchResult.Failed failure -> failed(source, failure.reason());
                case FeedFetchResult.NotModified ignored -> failed(source, "The server answered 304 to a request without validators.");
            });
        }
        return new Preview(sources);
    }

    private SourcePreview read(WatchSettings.Source source, WatchSettings settings, FeedFetchResult.Fetched fetched) {
        Instant now = clock.instant();
        List<PreviewItem> items = new ArrayList<>();
        for (FeedItem item : fetched.feed().items().stream().limit(MAX_ITEMS_PER_SOURCE).toList()) {
            String rejection = WatchFilter.rejection(settings.effectiveFilter(), item, now);
            items.add(new PreviewItem(item.title(), item.url(), item.summary(), item.publishedAt(), item.categories(), rejection == null,
                    rejection));
        }
        return new SourcePreview(source.id(), source.effectiveLabel(), null, fetched.tdmReservation().name(), fetched.feed().warnings(),
                fetched.feed().items().size(), items);
    }

    private static SourcePreview failed(WatchSettings.Source source, String reason) {
        return new SourcePreview(source.id(), source.effectiveLabel(), reason, null, List.of(), 0, List.of());
    }
}
