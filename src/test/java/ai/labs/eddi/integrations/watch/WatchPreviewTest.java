/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.modules.ingestion.feed.FeedFetchResult;
import ai.labs.eddi.modules.ingestion.feed.FeedFetcher;
import ai.labs.eddi.modules.ingestion.feed.FeedItem;
import ai.labs.eddi.modules.ingestion.feed.ParsedFeed;
import ai.labs.eddi.modules.ingestion.feed.TdmReservation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class WatchPreviewTest {

    private final FeedFetcher fetcher = mock(FeedFetcher.class);
    /** Its only collaborator is the fetcher: it cannot store or start anything. */
    private final WatchPreview preview = new WatchPreview(fetcher);

    @Test
    void showsWhatPassesTheFilterAndWhyNot() throws Exception {
        var settings = new WatchSettings(null,
                List.of(new WatchSettings.Source("a", null, "https://example.org/a", null, null),
                        new WatchSettings.Source("b", null, "https://example.org/b", null, null)),
                new WatchSettings.Filter(List.of("budget"), null, null), null, null, null, null, null);
        var items = List.of(new FeedItem("1", "Budget", null, "s", null, null, List.of(), null, "h"),
                new FeedItem("2", "Sport", null, "s", null, null, List.of(), null, "h"));
        when(fetcher.fetch("https://example.org/a", null, null)).thenReturn(new FeedFetchResult.Fetched(
                new ParsedFeed("A", null, items, true, List.of()), "etag", null, TdmReservation.RESERVED));
        when(fetcher.fetch("https://example.org/b", null, null))
                .thenReturn(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));

        var result = preview.preview(settings);

        var first = result.sources().get(0);
        assertNull(first.error());
        assertEquals("RESERVED", first.tdmReservation());
        assertTrue(first.items().get(0).wouldDeliver());
        assertFalse(first.items().get(1).wouldDeliver());
        assertEquals("include", first.items().get(1).filteredBy());
        assertEquals("HTTP 500", result.sources().get(1).error());
        verify(fetcher).fetch(eq("https://example.org/a"), isNull(), isNull());
        verify(fetcher).fetch(eq("https://example.org/b"), isNull(), isNull());
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void limitsEachCaller() {
        for (int i = 0; i < WatchPreview.DEFAULT_MAX_PREVIEWS_PER_MINUTE; i++) {
            assertTrue(preview.tryAcquire("alice"));
        }
        assertFalse(preview.tryAcquire("alice"));
        assertTrue(preview.tryAcquire("bob"));
    }

    @Test
    void theDeploymentSetsThePreviewRate() {
        preview.maxPerMinute = 2;

        assertTrue(preview.tryAcquire("alice"));
        assertTrue(preview.tryAcquire("alice"));
        assertFalse(preview.tryAcquire("alice"));
    }
}
