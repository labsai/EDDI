/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.EventDispatcher;
import ai.labs.eddi.integrations.channels.EventDispatcher.AgentTurn;
import ai.labs.eddi.integrations.channels.EventDispatcher.Outcome;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchedPage;
import ai.labs.eddi.modules.ingestion.feed.FeedFetcher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Feed bytes through the real fetcher, reader and poller to the dispatcher.
 * Only the HTTP exchange is stubbed: a watch refuses loopback addresses, so
 * there is no local server to point one at.
 */
class WatchFeedToDeliveryTest {

    private static final String FEED = "https://example.org/feed.xml";

    private static String rss(String... titles) {
        var items = new StringBuilder();
        for (String title : titles) {
            items.append("<item><guid>").append(title.hashCode()).append("</guid><title>").append(title)
                    .append("</title><link>https://example.org/a</link><description>{#if true}x{/if}</description></item>");
        }
        return "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>T</title>" + items + "</channel></rss>";
    }

    @Test
    @SuppressWarnings("unchecked")
    void aNewEntryOfAFeedReachesTheTargetAsData() {
        var body = new AtomicReference<>(rss("First"));
        PageFetcher pages = command -> new FetchedPage(command.url().equals(FEED) ? 200 : 404, null, "application/rss+xml", "UTF-8",
                body.get().getBytes(StandardCharsets.UTF_8), null, null, false);
        var ledger = new InMemoryWatchItemLedger();
        var stateStore = new InMemoryWatchStateStore();
        var dispatcher = mock(EventDispatcher.class);
        var router = mock(ChannelTargetRouter.class);
        var directory = mock(WatchIntegrationDirectory.class);
        var target = new ChannelTarget();
        target.setName("desk");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-1");
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setChannelType("watch");
        configuration.setWatch(new WatchSettings(null, List.of(new WatchSettings.Source("src", null, FEED, null, null)), null, null,
                null, null, null, null));
        when(directory.find("w")).thenReturn(Optional.of(new WatchIntegration("w", configuration)));
        when(router.resolveEventTarget(any(), anyString()))
                .thenReturn(new ChannelTargetRouter.ResolvedTarget(target, null, configuration, null, null));
        when(dispatcher.renderInput(any(), any(), anyString(), any())).thenAnswer(a -> a.getArgument(2));
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome("conv", null, null, null));
        var metrics = new WatchMetrics(new SimpleMeterRegistry(), ledger);
        var delivery = new WatchDelivery(ledger, stateStore, dispatcher, router, metrics, mock(TeamHandoffService.class),
                mock(WatchCostSettlement.class));
        var poller = new WatchPoller(directory, stateStore, ledger, new FeedFetcher(pages), delivery,
                new WatchPollScheduler(mock(IScheduleStore.class), stateStore, ledger), metrics, Duration.ofMinutes(2),
                Duration.ofDays(90));

        assertFalse(poller.poll("w").failed());
        body.set(rss("Second &#x202E;headline", "First"));
        poller.poll("w");

        var turn = ArgumentCaptor.forClass(AgentTurn.class);
        verify(dispatcher).startAgentTurn(turn.capture());
        var items = (List<Map<String, Object>>) ((Map<String, Object>) turn.getValue().event().get("data")).get("items");
        assertEquals(1, items.size());
        // Invisible characters are gone; template syntax is carried as text.
        assertEquals("Second headline", items.get(0).get("title"));
        assertEquals("{#if true}x{/if}", items.get(0).get("summary"));
        // Without a template the model still sees the item, not only an event name.
        assertTrue(turn.getValue().input().contains("] Second headline http"), turn.getValue().input());
    }
}
