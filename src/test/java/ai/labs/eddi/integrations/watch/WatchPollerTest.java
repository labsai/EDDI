/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import java.util.concurrent.atomic.AtomicBoolean;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.alerts.AlertDispatcher;
import ai.labs.eddi.engine.alerts.AlertEngine;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.EventDispatcher;
import ai.labs.eddi.integrations.channels.EventDispatcher.AgentTurn;
import ai.labs.eddi.integrations.channels.EventDispatcher.Outcome;
import ai.labs.eddi.integrations.channels.EventDispatcher.Refusal;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.ItemQuery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.State;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Payload;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import ai.labs.eddi.modules.ingestion.feed.FeedFetchResult;
import ai.labs.eddi.modules.ingestion.feed.FeedFetcher;
import ai.labs.eddi.modules.ingestion.feed.FeedItem;
import ai.labs.eddi.modules.ingestion.feed.ParsedFeed;
import ai.labs.eddi.modules.ingestion.feed.TdmReservation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import java.time.LocalDate;
import java.util.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Source watch — polling and delivery")
class WatchPollerTest {

    private static final String ID = "watch-1";
    private static final String URL = "https://example.org/feed.xml";
    private static final Instant T0 = Instant.parse("2026-12-28T10:00:00Z");

    /** A clock the test moves. */
    private static final class MutableClock extends Clock {
        Instant now = T0;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Fails the next write of a source row, like a node dying before it. */
    private static final class CrashingStateStore extends InMemoryWatchStateStore {
        boolean crashOnSave;

        @Override
        public synchronized void saveSource(SourceState state) {
            if (crashOnSave) {
                crashOnSave = false;
                throw new IllegalStateException("crash before the validators are saved");
            }
            super.saveSource(state);
        }
    }

    private final MutableClock clock = new MutableClock();
    private final CrashingStateStore stateStore = new CrashingStateStore();
    /** Fails the next redelivery, like a store that drops one write. */
    private boolean dropNextRedelivery;
    /** Fails the next claim. */
    private boolean failNextClaim;
    private final InMemoryWatchItemLedger ledger = new InMemoryWatchItemLedger() {
        @Override
        public synchronized Optional<IWatchItemLedger.Delivery> claim(String integrationId, int maxItems, Instant now, Instant claimDeadline) {
            if (failNextClaim) {
                failNextClaim = false;
                throw new IllegalStateException("claim failed");
            }
            return super.claim(integrationId, maxItems, now, claimDeadline);
        }

        @Override
        public synchronized boolean redeliver(String integrationId, String sourceId, String itemKey, Instant now) {
            if (dropNextRedelivery) {
                dropNextRedelivery = false;
                throw new IllegalStateException("write failed");
            }
            return super.redeliver(integrationId, sourceId, itemKey, now);
        }
    };
    private final FeedFetcher fetcher = mock(FeedFetcher.class);
    private final EventDispatcher dispatcher = mock(EventDispatcher.class);
    private final ChannelTargetRouter router = mock(ChannelTargetRouter.class);
    private final WatchIntegrationDirectory directory = mock(WatchIntegrationDirectory.class);
    private final WatchPollScheduler scheduler = mock(WatchPollScheduler.class);

    private final IConversationMemoryStore conversationStore = mock(IConversationMemoryStore.class);
    private final IGroupConversationStore groupStore = mock(IGroupConversationStore.class);
    private WatchCostSettlement costs;
    private WatchDelivery delivery;

    private final ChannelTarget target = new ChannelTarget();
    private WatchPoller poller;
    private int conversations;

    @BeforeEach
    void setUp() {
        var metrics = new WatchMetrics(new SimpleMeterRegistry(), ledger);
        costs = new WatchCostSettlement(stateStore, conversationStore, groupStore);
        costs.clock = clock;
        delivery = new WatchDelivery(ledger, stateStore, dispatcher, router, metrics, mock(TeamHandoffService.class), costs);
        delivery.clock = clock;
        poller = new WatchPoller(directory, stateStore, ledger, fetcher, delivery, scheduler, metrics, Duration.ofMinutes(2),
                Duration.ofDays(90));
        poller.clock = clock;
        target.setName("desk");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-1");
        when(router.resolveEventTarget(any(), anyString()))
                .thenAnswer(a -> new ChannelTargetRouter.ResolvedTarget(target, null, a.getArgument(0), null, null));
        when(dispatcher.renderInput(any(), any(), anyString(), any())).thenAnswer(a -> a.getArgument(2));
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> new Outcome("conv-" + ++conversations, null, null, null));
        settings(settings(null, null, null, null, null));
    }

    // --- helpers ---

    private static WatchSettings settings(WatchSettings.Filter filter, List<String> events, String firstRun,
                                          WatchSettings.DeliveryOptions delivery, WatchSettings.Limits limits) {
        return new WatchSettings(900, List.of(new WatchSettings.Source("src", null, URL, "Source", List.of("primary"))), filter, events,
                firstRun, delivery, limits, null);
    }

    private void settings(WatchSettings settings) {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Wire");
        configuration.setChannelType("watch");
        configuration.setWatch(settings);
        when(directory.find(ID)).thenReturn(Optional.of(new WatchIntegration(ID, configuration)));
    }

    private static FeedItem item(String key, String title, String hash) {
        return new FeedItem(key, title, "https://example.org/" + key, "summary", null, null, List.of(), "en", hash);
    }

    private static FeedItem item(String key) {
        return item(key, "Title " + key, "h-" + key);
    }

    private void feed(FeedItem... items) throws InterruptedException {
        feed("etag", items);
    }

    private void feed(String etag, FeedItem... items) throws InterruptedException {
        when(fetcher.fetch(anyString(), any(), any())).thenReturn(new FeedFetchResult.Fetched(
                new ParsedFeed("Feed", "en", List.of(items), true, List.of()), etag, null, TdmReservation.UNKNOWN));
    }

    private void result(FeedFetchResult result) throws InterruptedException {
        when(fetcher.fetch(anyString(), any(), any())).thenReturn(result);
    }

    private void poll() {
        clock.now = clock.now.plusSeconds(900);
        poller.poll(ID);
    }

    /** A baseline of one item, so later polls have something new. */
    private void baselined() throws InterruptedException {
        feed(item("old"));
        poll();
    }

    private WatchItem row(String key) {
        return ledger.findKnown(ID, "src", List.of(key)).get(key);
    }

    private List<AgentTurn> turns() {
        var captor = ArgumentCaptor.forClass(AgentTurn.class);
        verify(dispatcher, atLeastOnce()).startAgentTurn(captor.capture());
        return captor.getAllValues();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(AgentTurn turn) {
        return (List<Map<String, Object>>) ((Map<String, Object>) turn.event().get("data")).get("items");
    }

    // --- first run, new items ---

    @Test
    @DisplayName("the first run records a baseline and delivers nothing; a later item is delivered once")
    void baselineThenNew() throws Exception {
        baselined();
        verify(dispatcher, never()).startAgentTurn(any());
        assertEquals(State.BASELINE, row("old").state());

        feed(item("new"), item("old"));
        poll();
        poll();

        verify(dispatcher, times(1)).startAgentTurn(any());
        AgentTurn turn = turns().get(0);
        assertEquals("watch:watch-1", turn.userId());
        assertEquals(TurnOrigin.FEED, turn.origin().turnOrigin(), "a feed's text starts a tainted turn");
        assertEquals("agent-1", turn.agentId());
        assertEquals(WatchDelivery.TYPE_ITEMS, turn.event().get("type"));
        assertEquals("watch:watch-1", turn.event().get("source"));
        assertNull(turn.correlationIntent());
        Map<String, Object> delivered = items(turn).get(0);
        assertEquals("NEW", delivered.get("change"));
        assertEquals("Source", delivered.get("sourceLabel"));
        assertEquals(List.of("primary"), delivered.get("tags"));
        assertEquals(turn.event().get("id"), row("new").deliveryId());
        assertEquals(State.DELIVERED, row("new").state());
        assertEquals("conv-1", row("new").conversationId());
    }

    @Test
    @DisplayName("firstRun LATEST delivers the newest maxItems and records the rest")
    void latestOnFirstRun() throws Exception {
        settings(settings(null, null, "LATEST", new WatchSettings.DeliveryOptions(null, 2), null));
        feed(item("a"), item("b"), item("c"));

        poll();

        assertEquals(List.of("a", "b"), items(turns().get(0)).stream().map(i -> i.get("itemId")).sorted().toList());
        assertEquals(State.BASELINE, row("c").state());
    }

    @Test
    @DisplayName("a changed url starts a new baseline instead of flooding the target")
    void changedUrl() throws Exception {
        settings(settings(null, null, "LATEST", null, null));
        feed(item("old"));
        poll();
        var changed = new WatchSettings(900, List.of(new WatchSettings.Source("src", null, URL + "?v=2", null, null)), null, null,
                "LATEST", null, null, null);
        settings(changed);
        feed(item("other-1"), item("other-2"));

        poll();

        verify(dispatcher, times(1)).startAgentTurn(any());
        assertEquals(State.BASELINE, row("other-1").state());
        assertEquals(URL + "?v=2", stateStore.readSource(ID, "src").orElseThrow().sourceUrl());
        verify(fetcher).fetch(eq(URL + "?v=2"), isNull(), isNull());
    }

    @Test
    @DisplayName("what still waits from the old address leaves the queue when the url changes, listed by the new feed or not")
    void changedUrlDropsWhatWaits() throws Exception {
        changedUrlWithItemsWaiting(new FeedFetchResult.Fetched(
                new ParsedFeed("Feed", "en", List.of(item("a", "From the new address", "h-new")), true, List.of()), "etag", null,
                TdmReservation.UNKNOWN));
    }

    @Test
    @DisplayName("and also when the new address cannot be read")
    void changedUrlDropsWhatWaitsWhenTheReadFails() throws Exception {
        changedUrlWithItemsWaiting(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));
    }

    private void changedUrlWithItemsWaiting(FeedFetchResult newAddress) throws Exception {
        baselined();
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome(null, null, Refusal.QUOTA_EXCEEDED, new RuntimeException()));
        feed(item("a"), item("gone"));
        poll();
        assertEquals(State.PENDING, row("a").state());
        assertEquals(State.PENDING, row("gone").state());

        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome("conv", null, null, null));
        settings(new WatchSettings(900, List.of(new WatchSettings.Source("src", null, URL + "?v=2", null, null)), null, null, null, null,
                null, null));
        result(newAddress);
        poll();

        assertEquals(State.BASELINE, row("a").state());
        assertEquals(State.BASELINE, row("gone").state());
        verify(dispatcher, times(1)).startAgentTurn(any());
    }

    @Test
    @DisplayName("a claim that fails gives its daily slot back")
    void failedClaimGivesTheSlotBack() throws Exception {
        baselined();
        feed(item("a"));
        failNextClaim = true;

        poll();

        assertEquals(0, stateStore.readUsage(ID).map(u -> u.deliveries()).orElse(0));
        assertEquals(State.PENDING, row("a").state());
    }

    @Test
    @DisplayName("a changed url stays a new baseline when its first read fails")
    void changedUrlWhoseFirstReadFails() throws Exception {
        settings(settings(null, null, "LATEST", null, null));
        feed(item("old"));
        poll();
        var changed = new WatchSettings(900, List.of(new WatchSettings.Source("src", null, URL + "?v=2", null, null)), null, null,
                "LATEST", null, null, null);
        settings(changed);
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));
        poll();
        feed(item("other-1"), item("other-2"));
        clock.now = clock.now.plus(Duration.ofHours(1));

        poll();

        verify(dispatcher, times(1)).startAgentTurn(any());
        assertEquals(State.BASELINE, row("other-1").state());
        assertEquals(State.BASELINE, row("other-2").state());
        // Recorded once: what comes later is news again.
        feed(item("later"), item("other-1"));
        poll();
        assertEquals(State.DELIVERED, row("later").state());
    }

    @Test
    @DisplayName("a waiting item that changes so that the filter excludes it is not delivered")
    void waitingItemNowExcluded() throws Exception {
        var filter = new WatchSettings.Filter(null, List.of("quiz"), null);
        var oneADay = new WatchSettings.Limits(null, 1, null);
        settings(settings(filter, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null), oneADay));
        baselined();
        feed(item("first"), item("second"), item("old"));
        poll();
        String waiting = row("first").state() == State.PENDING ? "first" : "second";
        assertEquals(State.PENDING, row(waiting).state());
        String delivered = waiting.equals("first") ? "second" : "first";

        feed(item(waiting, "Now a quiz", "h2"), item(delivered), item("old"));
        poll();
        clock.now = clock.now.plus(Duration.ofDays(1));
        poll();

        assertEquals(State.FILTERED, row(waiting).state());
        verify(dispatcher, times(1)).startAgentTurn(any());
    }

    @Test
    @DisplayName("a change the filter refuses leaves a claimed item alone and is read again")
    void claimedItemNowExcluded() throws Exception {
        var filter = new WatchSettings.Filter(null, List.of("quiz"), null);
        settings(settings(filter, null, null, null, null));
        baselined();
        ledger.insertIfAbsent(List.of(WatchItem.seen(ID, "src", "held", "h1", new Payload("t", null, null, null, null, null, null),
                State.PENDING, clock.instant())));
        ledger.claim(ID, 1, clock.instant(), clock.instant().plus(Duration.ofDays(1))).orElseThrow();
        feed(item("held", "Now a quiz", "h2"), item("old"));

        poll();

        assertEquals(State.CLAIMED, row("held").state());
        assertEquals("h1", row("held").contentHash());
        var source = stateStore.readSource(ID, "src").orElseThrow();
        assertNull(source.etag());
        assertNull(source.lastModified());
    }

    @Test
    @DisplayName("include, exclude and age filters keep items out, and editing the filter does not bring them back")
    void filters() throws Exception {
        settings(settings(new WatchSettings.Filter(List.of("budget"), List.of("quiz"), 48), null, null, null, null));
        baselined();
        var stale = new FeedItem("stale", "Budget old", null, "", clock.now.minus(Duration.ofDays(5)), null, List.of(), null, "s");
        feed(item("hit", "The BUDGET passed", "1"), item("miss", "Weather", "2"), item("excluded", "Budget quiz", "3"), stale);

        poll();

        assertEquals(State.DELIVERED, row("hit").state());
        assertEquals(State.FILTERED, row("miss").state());
        assertEquals(State.FILTERED, row("excluded").state());
        assertEquals(State.FILTERED, row("stale").state());
        settings(settings(null, null, null, null, null));
        poll();
        verify(dispatcher, times(1)).startAgentTurn(any());
    }

    @Test
    @DisplayName("without CHANGED a change is stored, not queued, and switching CHANGED on later delivers no old change")
    void changesAcceptedQuietly() throws Exception {
        baselined();
        feed(item("old", "Edited", "h2"));
        poll();
        settings(settings(null, List.of("NEW", "CHANGED"), null, null, null));
        poll();

        verify(dispatcher, never()).startAgentTurn(any());
        assertEquals("h2", row("old").contentHash());
    }

    @Test
    @DisplayName("with CHANGED a change is delivered, per item under its own type; a change that fails the filter is not")
    void changesDelivered() throws Exception {
        settings(settings(new WatchSettings.Filter(null, List.of("quiz"), null), List.of("NEW", "CHANGED"), null,
                new WatchSettings.DeliveryOptions("PER_ITEM", null), null));
        feed(item("a"), item("b"));
        poll();

        feed(item("a", "Edited", "h2"), item("b", "Now a quiz", "h3"));
        poll();

        AgentTurn turn = turns().get(0);
        assertEquals(1, turns().size());
        assertEquals(WatchDelivery.TYPE_ITEM_CHANGED, turn.event().get("type"));
        assertEquals("CHANGED", items(turn).get(0).get("change"));
        assertEquals("h3", row("b").contentHash());
        assertEquals(State.BASELINE, row("b").state());
    }

    // --- order of writes, conditional fetch ---

    @Test
    @DisplayName("a crash after recording and before saving the etag re-reads the feed and delivers once")
    void crashBeforeEtag() throws Exception {
        baselined();
        feed("etag-2", item("new"), item("old"));
        stateStore.crashOnSave = true;
        poll();
        // Recorded before the crash, so it is known whatever happens next.
        assertNotNull(row("new"));
        assertEquals("etag", stateStore.readSource(ID, "src").orElseThrow().etag());

        poll();
        poll();

        verify(dispatcher, times(1)).startAgentTurn(any());
        assertEquals("etag-2", stateStore.readSource(ID, "src").orElseThrow().etag());
    }

    @Test
    @DisplayName("the saved etag is sent with the next request, and a 304 changes nothing")
    void notModified() throws Exception {
        baselined();
        result(new FeedFetchResult.NotModified(TdmReservation.UNKNOWN));

        poll();

        verify(fetcher).fetch(URL, "etag", null);
        SourceState state = stateStore.readSource(ID, "src").orElseThrow();
        assertEquals("etag", state.etag());
        assertEquals(T0.plusSeconds(900), state.lastListedAt().plusMillis(1));
    }

    // --- failures ---

    @Test
    @DisplayName("410 stops the source until its url is edited")
    void gone() throws Exception {
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.GONE, 410, null, "HTTP 410"));
        poll();
        clock.now = clock.now.plus(Duration.ofDays(3));
        poll();

        verify(fetcher, times(1)).fetch(anyString(), any(), any());
        assertTrue(stateStore.readSource(ID, "src").orElseThrow().stopped());
    }

    @Test
    @DisplayName("a failing source backs off exponentially, up to 24 hours, and respects Retry-After")
    void backOff() throws Exception {
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));
        poll();
        Instant first = clock.now;
        assertEquals(first.plusSeconds(840), stateStore.readSource(ID, "src").orElseThrow().backoffUntil());
        // The next heartbeat retries: the source is not skipped for a whole interval.
        poll();
        assertEquals(clock.now.plusSeconds(1740), stateStore.readSource(ID, "src").orElseThrow().backoffUntil());

        for (int i = 0; i < 12; i++) {
            clock.now = clock.now.plus(Duration.ofDays(1));
            poll();
        }
        assertEquals(clock.now.plus(Duration.ofHours(24)).minusSeconds(60),
                stateStore.readSource(ID, "src").orElseThrow().backoffUntil());

        clock.now = clock.now.plus(Duration.ofDays(1));
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.RATE_LIMITED, 429, Duration.ofDays(3), "HTTP 429"));
        poll();
        assertEquals(clock.now.plus(Duration.ofDays(3)), stateStore.readSource(ID, "src").orElseThrow().backoffUntil());
    }

    @Test
    @DisplayName("an interrupted fetch saves nothing and keeps the interrupt")
    void interrupted() throws Exception {
        when(fetcher.fetch(anyString(), any(), any())).thenThrow(new InterruptedException());

        WatchPoller.PollReport report = poller.poll(ID);

        assertTrue(Thread.interrupted());
        assertTrue(report.failed());
        assertTrue(stateStore.listSources(ID).isEmpty());
    }

    // --- delivery ---

    @Test
    @DisplayName("a digest holds maxItems; the rest go with the next poll")
    void digestSplit() throws Exception {
        baselined();
        feed(IntStream.range(0, 25).mapToObj(i -> item("n" + i)).toArray(FeedItem[]::new));

        poll();
        assertEquals(1, turns().size());
        assertEquals(20, items(turns().get(0)).size());
        assertEquals(5, ledger.countPending(ID));

        poll();
        assertEquals(2, turns().size());
        assertEquals(5, items(turns().get(1)).size());
    }

    @Test
    @DisplayName("PER_ITEM starts one turn per item, up to maxItemsPerPoll")
    void perItem() throws Exception {
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(2, null, null)));
        baselined();
        feed(item("a"), item("b"), item("c"));

        poll();

        assertEquals(2, turns().size());
        assertEquals(WatchDelivery.TYPE_ITEM_NEW, turns().get(0).event().get("type"));
        assertEquals(1, ledger.countPending(ID));
    }

    @Test
    @DisplayName("a group target gets the items as its question")
    void group() throws Exception {
        target.setType(ChannelTarget.TargetType.GROUP);
        when(dispatcher.startGroupDiscussion(anyString(), anyString(), anyString(), eq(TurnOrigin.FEED)))
                .thenReturn(new Outcome(null, "gc-1", null, null));
        baselined();
        feed(item("a"));

        poll();

        var question = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).startGroupDiscussion(eq("agent-1"), question.capture(), eq("watch:watch-1"), eq(TurnOrigin.FEED));
        assertEquals("New items from Wire:\n- [Source] Title a https://example.org/a", question.getValue());
        assertEquals("gc-1", row("a").groupConversationId());
        assertEquals("agent-1", row("a").groupId(), "the team that ran it, kept when the watch changes its target");
    }

    @Test
    @DisplayName("temporary refusals, a cluster outage included, leave items pending without counting an attempt or a delivery")
    void temporaryRefusal() throws Exception {
        baselined();
        feed(item("a"));
        for (Outcome refusal : List.of(new Outcome(null, null, Refusal.QUOTA_EXCEEDED, new RuntimeException()),
                new Outcome(null, null, Refusal.UNEXPECTED, new ClusterUnavailableException("no cluster")))) {
            when(dispatcher.startAgentTurn(any())).thenReturn(refusal);
            poll();
            assertEquals(State.PENDING, row("a").state());
            assertEquals(0, row("a").attempts());
            assertEquals(0, stateStore.readUsage(ID).orElseThrow().deliveries());
        }
    }

    @Test
    @DisplayName("a permanent refusal fails the items at once")
    void permanentRefusal() throws Exception {
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome(null, null, Refusal.TARGET_UNAVAILABLE, new RuntimeException()));
        baselined();
        feed(item("a"));

        poll();

        assertEquals(State.FAILED, row("a").state());
    }

    @Test
    @DisplayName("an unexpected failure is retried under the same delivery id and given up after five attempts")
    void unexpectedFailure() throws Exception {
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome(null, null, Refusal.UNEXPECTED, new RuntimeException("boom")));
        baselined();
        feed(item("a"));
        poll();
        String deliveryId = row("a").deliveryId();
        for (int i = 0; i < 6; i++) {
            clock.now = clock.now.plus(Duration.ofDays(1));
            poll();
        }

        assertEquals(State.FAILED, row("a").state());
        assertEquals(5, turns().size());
        assertTrue(turns().stream().allMatch(t -> deliveryId.equals(t.event().get("id"))));
    }

    @Test
    @DisplayName("limits.maxAttempts decides when a failing delivery is given up")
    void configuredAttempts() throws Exception {
        settings(settings(null, null, null, null, new WatchSettings.Limits(null, null, null, 2, null)));
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome(null, null, Refusal.UNEXPECTED, new RuntimeException("boom")));
        baselined();
        feed(item("a"));
        for (int i = 0; i < 4; i++) {
            clock.now = clock.now.plus(Duration.ofDays(1));
            poll();
        }

        assertEquals(State.FAILED, row("a").state());
        assertEquals(2, turns().size());
    }

    @Test
    @DisplayName("limits.maxWaitingItems decides how many items may wait")
    void configuredWaitingItems() throws Exception {
        settings(settings(null, null, null, null, new WatchSettings.Limits(null, null, null, null, 50)));
        baselined();
        feed(IntStream.range(0, 60).mapToObj(i -> item("n" + i)).toArray(FeedItem[]::new));

        poll();

        assertEquals(10, ledger.page(ID, new ItemQuery("src", State.FAILED, 200, null)).items().size());
    }

    @Test
    @DisplayName("a claim whose start was never recorded is delivered again under the same id")
    void claimRecovery() throws Exception {
        baselined();
        ledger.insertIfAbsent(List.of(WatchItem.seen(ID, "src", "lost", "h",
                WatchPoller.payload(item("lost")), State.PENDING, clock.now)));
        String deliveryId = ledger.claim(ID, 10, clock.now, clock.now.plusSeconds(600)).orElseThrow().deliveryId();

        poll();

        assertEquals(deliveryId, turns().get(0).event().get("id"));
        assertEquals(State.DELIVERED, row("lost").state());
    }

    @Test
    @DisplayName("the daily delivery limit holds items until the next UTC day")
    void dailyCap() throws Exception {
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(null, 1, null)));
        baselined();
        feed(item("a"), item("b"));
        poll();
        poll();
        assertEquals(1, turns().size());

        clock.now = clock.now.plus(Duration.ofDays(1));
        poll();
        assertEquals(2, turns().size());
    }

    @Test
    @DisplayName("a turn's cost is booked when it completes, even before the start returns, and stops deliveries at the budget")
    void costBudget() throws Exception {
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(null, null, 5.0)));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationCost(6.0);
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            AgentTurn turn = a.getArgument(0);
            turn.callback().onCompleted("conv", snapshot);
            return new Outcome("conv", null, null, null);
        });
        baselined();
        feed(item("a"), item("b"));

        poll();

        assertEquals(1, turns().size());
        assertEquals(6.0, stateStore.spentOn(ID, clock.now.atZone(ZoneOffset.UTC).toLocalDate()));
        assertEquals(1, ledger.countPending(ID));
    }

    private final WatchAlerts alerts = mock(WatchAlerts.class);

    @Test
    @DisplayName("a source is reported from its third failure in a row, and when it is gone")
    void sourceAlerts() throws Exception {
        poller.alerts = alerts;
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));
        for (int i = 0; i < 3; i++) {
            clock.now = clock.now.plus(Duration.ofDays(1));
            poller.poll(ID);
        }
        verify(alerts).report(any(), eq(WatchAlertEvent.SOURCE_FAILING), any(WatchSettings.Source.class), eq(3));

        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.GONE, 410, null, "Gone"));
        clock.now = clock.now.plus(Duration.ofDays(1));
        poller.poll(ID);
        verify(alerts).report(any(), eq(WatchAlertEvent.SOURCE_STOPPED), any(WatchSettings.Source.class), eq(4));
    }

    @Test
    @DisplayName("a reached limit, given-up items and dropped items are reported")
    void limitAlerts() throws Exception {
        delivery.alerts = alerts;
        poller.alerts = alerts;
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(null, 1, null, 1, 50)));
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome(null, null, Refusal.UNEXPECTED, new RuntimeException("boom")));
        baselined();
        feed(IntStream.range(0, 60).mapToObj(i -> item("n" + i)).toArray(FeedItem[]::new));
        poll();
        verify(alerts).report(any(), eq(WatchAlertEvent.WAITING_OVERFLOW), isNull(), eq(10));
        // Fifty deliveries given up in one pass, one report.
        verify(alerts).report(any(), eq(WatchAlertEvent.ITEMS_FAILED), eq(50));

        // A failed start gives its slot back, so the limit is reached only by starts.
        verify(alerts, never()).report(any(), eq(WatchAlertEvent.DAILY_DELIVERY_LIMIT), eq(1));
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome("conv", null, null, null));
        feed(item("later-1"), item("later-2"));
        poll();
        verify(alerts).report(any(), eq(WatchAlertEvent.DAILY_DELIVERY_LIMIT), eq(1));
    }

    @Test
    @DisplayName("a used-up cost budget is reported")
    void budgetAlert() throws Exception {
        delivery.alerts = alerts;
        settings(settings(null, null, null, null, new WatchSettings.Limits(null, null, 1.0)));
        stateStore.trackCost(ID, "old", IWatchStateStore.CostKind.AGENT, clock.now);
        stateStore.bookCost(ID, "old", 0.0, 2.0, today());
        baselined();
        feed(item("a"));

        poll();

        // Reported on each look; the alert rules fire once a day.
        verify(alerts, atLeastOnce()).report(any(), eq(WatchAlertEvent.DAILY_COST_BUDGET), eq(0));
        verify(dispatcher, never()).startAgentTurn(any());
    }

    @Test
    void anAlertNeverFailsTheCaller() {
        var dispatcherThatThrows = mock(AlertDispatcher.class);
        when(dispatcherThatThrows.submit(any())).thenThrow(new IllegalStateException("boom"));
        var configuration = new ChannelIntegrationConfiguration();

        new WatchAlerts(dispatcherThatThrows, mock(AlertEngine.class)).report(new WatchIntegration(ID, configuration),
                WatchAlertEvent.ITEMS_FAILED, 1);
    }

    private LocalDate today() {
        return clock.now.atZone(ZoneOffset.UTC).toLocalDate();
    }

    private void storedConversation(String id, double cost, ConversationState state) throws Exception {
        var step = new ConversationStepSnapshot();
        var workflow = new WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ResultSnapshot("audit:cost", cost, null, new Date(), null, true));
        step.getWorkflows().add(workflow);
        var snapshot = new ConversationMemorySnapshot();
        snapshot.getConversationSteps().add(step);
        snapshot.setConversationState(state);
        when(conversationStore.loadConversationMemorySnapshot(id)).thenReturn(snapshot);
    }

    private void storedDiscussion(String id, double cost, GroupConversation.GroupConversationState state) throws Exception {
        var conversation = new GroupConversation();
        conversation.setTotalCost(cost);
        conversation.setState(state);
        when(groupStore.read(id)).thenReturn(conversation);
    }

    @Test
    @DisplayName("what a conversation spends after an approval is counted on the day it is noticed, and only once")
    void costAfterApproval() throws Exception {
        baselined();
        feed(item("a"));
        poll();
        storedConversation("conv-1", 1.0, ConversationState.AWAITING_HUMAN);
        poll();
        poll();
        assertEquals(1.0, stateStore.spentOn(ID, today()), 1e-9);

        clock.now = clock.now.plus(Duration.ofDays(1));
        storedConversation("conv-1", 3.5, ConversationState.READY);
        poll();
        clock.now = clock.now.plus(Duration.ofMinutes(20));
        poll();

        assertEquals(2.5, stateStore.spentOn(ID, today()), 1e-9);
        assertTrue(stateStore.openCosts(ID, 10).isEmpty(), "finished and read twice");
    }

    @Test
    @DisplayName("a group discussion's cost counts against the budget and stops further starts")
    void groupCostCounts() throws Exception {
        target.setType(ChannelTarget.TargetType.GROUP);
        when(dispatcher.startGroupDiscussion(anyString(), anyString(), anyString(), eq(TurnOrigin.FEED)))
                .thenReturn(new Outcome(null, "talk-1", null, null));
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(null, null, 5.0)));
        baselined();
        feed(item("a"));
        poll();
        storedDiscussion("talk-1", 6.0, GroupConversation.GroupConversationState.IN_PROGRESS);
        feed(item("a"), item("b"));

        poll();

        verify(dispatcher, times(1)).startGroupDiscussion(anyString(), anyString(), anyString(), eq(TurnOrigin.FEED));
        assertEquals(6.0, stateStore.spentOn(ID, today()), 1e-9);
        assertEquals(1, ledger.countPending(ID));
    }

    @Test
    @DisplayName("what the start of a conversation cost counts against the budget when its turn is refused")
    void refusedTurnCounts() throws Exception {
        when(dispatcher.startAgentTurn(any())).thenReturn(new Outcome("greeted", null, Refusal.QUOTA_EXCEEDED, new RuntimeException()));
        settings(settings(null, null, null, new WatchSettings.DeliveryOptions("PER_ITEM", null),
                new WatchSettings.Limits(null, null, 5.0)));
        baselined();
        feed(item("a"));
        poll();
        storedConversation("greeted", 6.0, ConversationState.ENDED);

        poll();

        assertEquals(6.0, stateStore.spentOn(ID, today()), 1e-9);
        verify(dispatcher, times(1)).startAgentTurn(any());
        assertEquals(State.PENDING, row("a").state());
    }

    @Test
    @DisplayName("a turn's own report and the stored cost count the same money once")
    void callbackAndStoreAgree() throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationCost(2.0);
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            AgentTurn turn = a.getArgument(0);
            turn.callback().onCompleted("conv-x", snapshot);
            return new Outcome("conv-x", null, null, null);
        });
        baselined();
        feed(item("a"));
        poll();
        storedConversation("conv-x", 2.0, ConversationState.READY);
        poll();

        assertEquals(2.0, stateStore.spentOn(ID, today()), 1e-9);
    }

    @Test
    @DisplayName("work is not followed for more than seven days")
    void costsAreBounded() throws Exception {
        baselined();
        feed(item("a"));
        poll();
        storedConversation("conv-1", 1.0, ConversationState.AWAITING_HUMAN);
        clock.now = clock.now.plus(Duration.ofDays(8));

        poll();

        assertTrue(stateStore.openCosts(ID, 10).isEmpty());
    }

    @Test
    @DisplayName("a turn reported as not run before the start returns waits like a busy target and counts no attempt")
    void skippedTurn() throws Exception {
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            AgentTurn turn = a.getArgument(0);
            turn.callback().onSkipped("conv", null);
            return new Outcome("conv", null, null, null);
        });
        baselined();
        feed(item("a"));

        poll();

        assertEquals(State.PENDING, row("a").state());
        assertEquals(0, row("a").attempts());
        assertEquals(clock.now.plusSeconds(60), row("a").nextAttemptAt());
        assertEquals(0, stateStore.readUsage(ID).orElseThrow().deliveries());
    }

    @Test
    @DisplayName("under a daily cron a failed source is read again at the next time, however often it failed")
    void dailyCronBackOff() throws Exception {
        settings(new WatchSettings(null, List.of(new WatchSettings.Source("src", null, URL, null, null)), null, null, null, null, null,
                null, "0 10 * * *", null));
        result(new FeedFetchResult.Failed(FeedFetchResult.Kind.HTTP_ERROR, 500, null, "HTTP 500"));
        for (int day = 1; day <= 12; day++) {
            clock.now = T0.plus(Duration.ofDays(day));
            poller.poll(ID);
            // The next fire starts exactly a day later, and reading takes up to 90 s.
            assertFalse(stateStore.readSource(ID, "src").orElseThrow().backoffUntil().isAfter(T0.plus(Duration.ofDays(day + 1))),
                    "day " + day);
        }
        assertEquals(12, stateStore.readSource(ID, "src").orElseThrow().failures());
    }

    // --- gaps, overflow, retention, removal ---

    @Test
    @DisplayName("a read with no known item is marked as a possible gap")
    void possibleGap() throws Exception {
        baselined();
        assertNull(stateStore.readSource(ID, "src").orElseThrow().possibleGapAt());
        feed(item("x"), item("y"));

        poll();

        assertNotNull(stateStore.readSource(ID, "src").orElseThrow().possibleGapAt());
    }

    @Test
    @DisplayName("more than 1000 waiting items drop the oldest as backlog_overflow")
    void overflow() throws Exception {
        baselined();
        feed(IntStream.range(0, 1010).mapToObj(i -> item("n" + i)).toArray(FeedItem[]::new));

        poll();

        var failed = ledger.page(ID, new ItemQuery("src", State.FAILED, 200, null)).items();
        assertEquals(10, failed.size());
        assertEquals("backlog_overflow", failed.get(0).lastError());
        assertEquals(980, ledger.countPending(ID));
    }

    @Test
    @DisplayName("an item still listed behind 90 days of 304 is not forgotten; one that left the feed is")
    void retention() throws Exception {
        baselined();
        result(new FeedFetchResult.NotModified(TdmReservation.UNKNOWN));
        clock.now = clock.now.plus(Duration.ofDays(100));
        poll();
        assertNotNull(row("old"));

        feed(item("newer"));
        clock.now = clock.now.plus(Duration.ofDays(100));
        poll();
        assertNull(row("old"));
    }

    @Test
    @DisplayName("the state of a removed source is deleted, and a deleted integration removes its schedule")
    void removals() throws Exception {
        stateStore.saveSource(SourceState.initial(ID, "gone", URL));
        feed();
        poll();
        assertTrue(stateStore.readSource(ID, "gone").isEmpty());

        when(directory.find(ID)).thenReturn(Optional.empty());
        poll();
        verify(scheduler).remove(ID);
    }

    @Test
    @DisplayName("sources are read longest waiting first, so a slow one cannot starve the others")
    void fairness() throws Exception {
        var sources = List.of(new WatchSettings.Source("a", null, URL + "?a", null, null),
                new WatchSettings.Source("b", null, URL + "?b", null, null));
        settings(new WatchSettings(900, sources, null, null, null, null, null, null));
        var order = new ArrayList<String>();
        when(fetcher.fetch(anyString(), any(), any())).thenAnswer(a -> {
            order.add(a.getArgument(0));
            // Uses up the reading time: the second source waits for the next poll.
            clock.now = clock.now.plusSeconds(100);
            return new FeedFetchResult.NotModified(TdmReservation.UNKNOWN);
        });

        poll();
        poll();

        assertEquals(List.of(URL + "?a", URL + "?b"), order);
        assertFalse(stateStore.listSources(ID).isEmpty());
    }

    @Test
    @DisplayName("an incomplete read delivers what it has but does not count as a listing")
    void incompleteFeed() throws Exception {
        baselined();
        Instant listed = stateStore.readSource(ID, "src").orElseThrow().lastListedAt();
        result(new FeedFetchResult.Fetched(new ParsedFeed("Feed", "en", List.of(item("new")), false, List.of("cut")), "e2", null,
                TdmReservation.UNKNOWN));

        poll();

        assertEquals(listed, stateStore.readSource(ID, "src").orElseThrow().lastListedAt());
        assertEquals("cut", stateStore.readSource(ID, "src").orElseThrow().lastError());
        assertEquals(State.DELIVERED, row("new").state());
    }

    @Test
    @DisplayName("a turn reported as not run after the delivery was recorded queues its items again")
    void lateSkip() throws Exception {
        var callback = new TurnHolder();
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            callback.turn = a.getArgument(0);
            return new Outcome("conv", null, null, null);
        });
        baselined();
        feed(item("a"));
        poll();
        assertEquals(State.DELIVERED, row("a").state());

        callback.turn.callback().onSkipped("conv", null);

        assertEquals(State.PENDING, row("a").state());
        assertEquals(0, row("a").attempts());
        // The same wait as a skip reported before the start returned.
        assertEquals(clock.now.plusSeconds(60), row("a").nextAttemptAt());
    }

    private static final class TurnHolder {
        AgentTurn turn;
    }

    @Test
    @DisplayName("a booking lost to another node leaves the finished row open until its figure is in")
    void lostBookingKeepsTheRowOpen() throws Exception {
        var lose = new AtomicBoolean();
        var racing = new InMemoryWatchStateStore() {
            @Override
            public synchronized boolean bookCost(String integrationId, String refId, double countedUsd, double totalUsd, LocalDate day) {
                return !lose.getAndSet(false) && super.bookCost(integrationId, refId, countedUsd, totalUsd, day);
            }
        };
        var settlement = new WatchCostSettlement(racing, conversationStore, groupStore);
        settlement.clock = clock;
        settlement.track(ID, "conv-9", IWatchStateStore.CostKind.AGENT);
        storedConversation("conv-9", 1.0, ConversationState.ENDED);
        settlement.settle(ID);
        clock.now = clock.now.plus(Duration.ofMinutes(20));
        storedConversation("conv-9", 3.0, ConversationState.ENDED);
        lose.set(true);

        settlement.settle(ID);
        clock.now = clock.now.plus(Duration.ofMinutes(20));
        settlement.settle(ID);

        assertEquals(3.0, racing.spentOn(ID, today()), 1e-9);
    }

    @Test
    @DisplayName("a turn reported as not run after it was recorded gives its daily slot back, once")
    void lateSkipReleasesTheSlot() throws Exception {
        var callback = new TurnHolder();
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            callback.turn = a.getArgument(0);
            return new Outcome("conv", null, null, null);
        });
        baselined();
        feed(item("a"));
        poll();
        assertEquals(1, stateStore.readUsage(ID).orElseThrow().deliveries());

        callback.turn.callback().onSkipped("conv", null);
        callback.turn.callback().onSkipped("conv", null);

        assertEquals(0, stateStore.readUsage(ID).orElseThrow().deliveries());
    }

    @Test
    @DisplayName("an item that cannot be queued again does not strand the others of its turn")
    void oneFailedRequeue() throws Exception {
        var callback = new TurnHolder();
        when(dispatcher.startAgentTurn(any())).thenAnswer(a -> {
            callback.turn = a.getArgument(0);
            return new Outcome("conv", null, null, null);
        });
        baselined();
        feed(item("a"), item("b"));
        poll();
        dropNextRedelivery = true;

        callback.turn.callback().onSkipped("conv", null);

        // The one that failed stays delivered; the other is queued again.
        assertEquals(List.of(State.DELIVERED, State.PENDING),
                Stream.of(row("a").state(), row("b").state()).sorted(Comparator.comparing(State::name)).toList());
    }

    @Test
    @DisplayName("304 with a reservation header updates what is known")
    void notModifiedKeepsTheReservationCurrent() throws Exception {
        baselined();
        result(new FeedFetchResult.NotModified(TdmReservation.RESERVED));

        poll();

        assertEquals("RESERVED", stateStore.readSource(ID, "src").orElseThrow().tdmReservation());

        result(new FeedFetchResult.NotModified(TdmReservation.UNKNOWN));
        poll();

        assertEquals("RESERVED", stateStore.readSource(ID, "src").orElseThrow().tdmReservation());
    }
}
