/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Change;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Cursor;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Delivery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.DeliveryResult;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.ItemPage;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.ItemQuery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.MarkResult;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Payload;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.State;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour every {@link IWatchItemLedger} shares, run against both
 * databases and the in-memory fake.
 */
interface WatchItemLedgerContract {

    Instant T0 = Instant.parse("2026-12-28T10:00:00.123456789Z");
    Instant LEASE = T0.plusSeconds(600);
    DeliveryResult RESULT = new DeliveryResult("conv-1", null, null);

    IWatchItemLedger ledger();

    /** A second instance on the same data (another node). */
    IWatchItemLedger otherLedger() throws Exception;

    void clear() throws Exception;

    @BeforeEach
    default void reset() throws Exception {
        clear();
    }

    static Payload payload(String title) {
        return new Payload(title, "https://example.org/" + title, "summary of " + title, T0.minusSeconds(60), null, List.of("politics", "a|b"),
                "de");
    }

    static WatchItem item(String source, String key, State state, Instant seen) {
        return WatchItem.seen("int-1", source, key, "h1", payload(key), state, seen);
    }

    default void pending(String... keys) {
        List<WatchItem> items = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) {
            items.add(item("src", keys[i], State.PENDING, T0.plusSeconds(i)));
        }
        ledger().insertIfAbsent(items);
    }

    default WatchItem row(String key) {
        return ledger().findKnown("int-1", "src", List.of(key)).get(key);
    }

    default Delivery claim(int max, Instant now) {
        return ledger().claim("int-1", max, now, now.plusSeconds(600)).orElseThrow();
    }

    static List<String> keys(Delivery delivery) {
        return delivery.items().stream().map(WatchItem::itemKey).toList();
    }

    @Test
    @DisplayName("insert writes what is new, once, and reads it back as written")
    default void insertIfAbsent() {
        WatchItem first = item("src", "one", State.PENDING, T0);
        WatchItem other = item("other", "one", State.PENDING, T0);
        assertEquals(List.of(first, other), ledger().insertIfAbsent(List.of(first, other, item("src", "one", State.FILTERED, T0))));
        assertTrue(ledger().insertIfAbsent(List.of(item("src", "one", State.PENDING, T0.plusSeconds(5)))).isEmpty());

        Map<String, WatchItem> known = ledger().findKnown("int-1", "src", List.of("one", "two"));
        assertEquals(Map.of("one", first), known);
        assertEquals(T0.truncatedTo(ChronoUnit.MILLIS), first.nextAttemptAt());
        assertTrue(ledger().findKnown("int-2", "src", List.of("one")).isEmpty());
        assertTrue(ledger().findKnown("int-1", "src", List.of()).isEmpty());
    }

    @Test
    @DisplayName("baseline and filtered rows keep only title, url and publication date")
    default void strippedPayload() {
        ledger().insertIfAbsent(List.of(item("src", "base", State.BASELINE, T0), item("src", "filtered", State.FILTERED, T0)));
        for (String key : List.of("base", "filtered")) {
            Payload stored = row(key).payload();
            assertEquals(key, stored.title());
            assertEquals("https://example.org/" + key, stored.url());
            assertNull(stored.summary());
            assertNull(stored.language());
            assertTrue(stored.categories().isEmpty());
            assertNull(row(key).nextAttemptAt());
        }
        assertTrue(ledger().claim("int-1", 10, T0, LEASE).isEmpty(), "never delivered");
    }

    @Test
    @DisplayName("long keys and long text are stored bounded and still found by the raw key")
    default void longValues() {
        String longKey = "k".repeat(5000);
        String longText = "x".repeat(20_000) + "😀";
        Payload huge = new Payload(longText, longText, longText, null, null, List.of(longText, "nul\u0000"), longText);
        ledger().insertIfAbsent(List.of(WatchItem.seen("int-1", "src", longKey, "h1", huge, State.PENDING, T0)));

        WatchItem stored = ledger().findKnown("int-1", "src", List.of(longKey)).get(longKey);
        assertTrue(stored.itemKey().startsWith("sha256:"));
        assertEquals(IWatchItemLedger.MAX_TITLE, stored.payload().title().length());
        assertEquals(IWatchItemLedger.MAX_SUMMARY, stored.payload().summary().length());
        Delivery delivery = claim(1, T0);
        ledger().fail("int-1", delivery.claimToken(), longText, T0);
        assertEquals(IWatchItemLedger.MAX_ERROR, ledger().findKnown("int-1", "src", List.of(longKey)).get(longKey).lastError().length());
        assertTrue(ledger().redeliver("int-1", "src", longKey, T0));
    }

    @Test
    @DisplayName("a claim is one delivery of the oldest due rows; rows are not claimed twice")
    default void claimOldestFirst() {
        ledger().insertIfAbsent(List.of(item("src", "new", State.PENDING, T0.plusSeconds(20)), item("src", "old", State.PENDING, T0),
                item("src", "mid", State.PENDING, T0.plusSeconds(10))));
        assertTrue(ledger().claim("int-1", 10, T0.minusSeconds(1), LEASE).isEmpty(), "not due yet");
        assertTrue(ledger().claim("int-1", 0, T0.plusSeconds(60), LEASE).isEmpty());

        Delivery first = claim(2, T0.plusSeconds(60));
        assertEquals(List.of("old", "mid"), keys(first));
        for (WatchItem item : first.items()) {
            assertEquals(State.CLAIMED, item.state());
            assertEquals(first.deliveryId(), item.deliveryId());
            assertEquals(first.claimToken(), item.claimToken());
            assertEquals(0, item.attempts());
        }
        Delivery second = claim(2, T0.plusSeconds(60));
        assertEquals(List.of("new"), keys(second));
        assertNotEquals(first.deliveryId(), second.deliveryId());
        assertTrue(ledger().claim("int-1", 2, T0.plusSeconds(60), LEASE).isEmpty());
        assertTrue(ledger().claim("int-2", 2, T0.plusSeconds(60), LEASE).isEmpty());
    }

    @Test
    @DisplayName("complete records what the delivery started, only for the token that holds it")
    default void complete() {
        pending("a", "b");
        Delivery delivery = claim(10, T0.plusSeconds(60));
        assertEquals(0, ledger().complete("int-1", "other", RESULT, T0));
        assertEquals(0, ledger().complete("int-2", delivery.claimToken(), RESULT, T0));
        assertEquals(2, ledger().complete("int-1", delivery.claimToken(), new DeliveryResult("c", "g", "t"), T0));

        WatchItem done = row("a");
        assertEquals(State.DELIVERED, done.state());
        assertEquals(delivery.deliveryId(), done.deliveryId());
        assertEquals("c", done.conversationId());
        assertEquals("g", done.groupConversationId());
        assertEquals("t", done.taskId());
        assertNull(done.claimToken());
        assertNull(done.claimDeadline());
        assertEquals(0, ledger().complete("int-1", delivery.claimToken(), RESULT, T0), "once");
    }

    @Test
    @DisplayName("release counts no attempt; an untried delivery is forgotten, a tried one keeps its id")
    default void release() {
        pending("a", "b");
        Delivery first = claim(10, T0.plusSeconds(60));
        Instant later = T0.plusSeconds(120);
        assertEquals(2, ledger().release("int-1", first.claimToken(), later, "quota"));
        assertEquals(State.PENDING, row("a").state());
        assertEquals(0, row("a").attempts());
        assertEquals("quota", row("a").lastError());
        assertNull(row("a").deliveryId());
        assertTrue(ledger().claim("int-1", 10, T0.plusSeconds(61), LEASE).isEmpty(), "waits until nextAttemptAt");

        Delivery second = claim(10, later);
        ledger().reschedule("int-1", second.claimToken(), later, "boom");
        Delivery third = claim(10, later);
        ledger().release("int-1", third.claimToken(), later, "quota");
        assertEquals(second.deliveryId(), row("a").deliveryId());
        assertEquals(1, row("a").attempts());
    }

    @Test
    @DisplayName("a retried delivery is claimed again as the same group, never mixed with fresh items")
    default void retryKeepsTheGroup() {
        pending("a", "b");
        Delivery first = claim(10, T0.plusSeconds(60));
        assertEquals(2, ledger().reschedule("int-1", first.claimToken(), T0.plusSeconds(90), "boom"));
        assertEquals(1, row("a").attempts());
        ledger().insertIfAbsent(List.of(item("src", "fresh", State.PENDING, T0.plusSeconds(70))));

        // Before the retry is due, the fresh item goes alone.
        Delivery fresh = claim(10, T0.plusSeconds(80));
        assertEquals(List.of("fresh"), keys(fresh));
        ledger().complete("int-1", fresh.claimToken(), RESULT, T0);

        ledger().insertIfAbsent(List.of(item("src", "later", State.PENDING, T0.plusSeconds(75))));
        Delivery retry = claim(1, T0.plusSeconds(100));
        assertEquals(List.of("a", "b"), keys(retry), "the whole group, even beyond maxItems");
        assertEquals(first.deliveryId(), retry.deliveryId());
        assertNotEquals(first.claimToken(), retry.claimToken());
        assertEquals(List.of("later"), keys(claim(10, T0.plusSeconds(100))));
    }

    @Test
    @DisplayName("fail is final and counts the attempt")
    default void fail() {
        pending("a");
        Delivery delivery = claim(10, T0.plusSeconds(60));
        assertEquals(1, ledger().fail("int-1", delivery.claimToken(), "agent gone", T0));
        assertEquals(State.FAILED, row("a").state());
        assertEquals(1, row("a").attempts());
        assertEquals("agent gone", row("a").lastError());
        assertTrue(ledger().claim("int-1", 10, T0.plusSeconds(3600), LEASE).isEmpty());
    }

    @Test
    @DisplayName("failing one item of a claim leaves the others claimed")
    default void failOneItem() {
        pending("a", "b");
        Delivery delivery = claim(10, T0.plusSeconds(60));
        assertEquals(1, ledger().failItem("int-1", delivery.claimToken(), "src", "a", "declined", T0));
        assertEquals(State.FAILED, row("a").state());
        assertEquals(1, row("a").attempts());
        assertEquals("declined", row("a").lastError());
        assertEquals(State.CLAIMED, row("b").state());
        assertEquals(0, ledger().failItem("int-1", "other-claim", "src", "b", "declined", T0));
    }

    @Test
    @DisplayName("completing one item of a claim records its own result and leaves the others claimed")
    default void completeOneItem() {
        pending("a", "b");
        Delivery delivery = claim(10, T0.plusSeconds(60));

        assertEquals(1,
                ledger().completeItem("int-1", delivery.claimToken(), "src", "a", new DeliveryResult(null, "gc-a", "task-a", "team"), T0));

        assertEquals(State.DELIVERED, row("a").state());
        assertEquals("task-a", row("a").taskId());
        assertEquals("gc-a", row("a").groupConversationId());
        assertEquals("team", row("a").groupId());
        assertEquals(State.CLAIMED, row("b").state());
        assertNull(row("b").taskId());
        assertEquals(0, ledger().completeItem("int-1", "other-claim", "src", "b", RESULT, T0));
        assertEquals(1, ledger().completeItem("int-1", delivery.claimToken(), "src", "b", RESULT, T0));
        assertNull(row("b").groupId());
    }

    @Test
    @DisplayName("an expired claim is retried under the same delivery id until the last attempt")
    default void recoverExpired() {
        pending("a", "b");
        Delivery first = claim(10, T0.plusSeconds(60));
        Instant deadline = first.items().get(0).claimDeadline();
        assertEquals(0, ledger().recoverExpired("int-1", deadline.minusMillis(1), deadline, 3));
        assertEquals(2, ledger().recoverExpired("int-1", deadline, deadline, 3));
        assertEquals(State.PENDING, row("a").state());
        assertEquals(1, row("a").attempts());
        assertEquals(first.deliveryId(), row("a").deliveryId());
        assertEquals(IWatchItemLedger.CLAIM_EXPIRED, row("a").lastError());
        assertEquals(0, ledger().complete("int-1", first.claimToken(), RESULT, T0), "the old owner lost it");

        Delivery second = claim(10, deadline);
        assertEquals(first.deliveryId(), second.deliveryId());
        ledger().recoverExpired("int-1", deadline.plusSeconds(600), deadline, 3);
        Delivery third = claim(10, deadline.plusSeconds(600));
        assertEquals(2, ledger().recoverExpired("int-1", deadline.plusSeconds(1200), deadline, 3));
        assertEquals(State.FAILED, row("a").state());
        assertEquals(3, row("b").attempts());
        assertEquals(third.deliveryId(), row("b").deliveryId());
    }

    @Test
    @DisplayName("a change is recorded only against the expected hash")
    default void markChanged() {
        ledger().insertIfAbsent(List.of(item("src", "base", State.BASELINE, T0), item("src", "filtered", State.FILTERED, T0),
                item("src", "waiting", State.PENDING, T0.plusSeconds(1))));
        Instant now = T0.plusSeconds(60);
        assertEquals(MarkResult.NOT_FOUND, ledger().markChanged("int-1", "src", "nope", "h1", "h2", payload("x"), now));
        assertEquals(MarkResult.STALE, ledger().markChanged("int-1", "src", "base", "wrong", "h2", payload("x"), now));
        assertEquals("h1", row("base").contentHash());

        // Feed text that looks like a database expression is stored as text.
        Payload changed = new Payload("$lastError", "$url", "$$ROOT", null, null, List.of("$state"), "$x");
        assertEquals(MarkResult.UPDATED, ledger().markChanged("int-1", "src", "base", "h1", "h2", changed, now));
        assertEquals(State.PENDING, row("base").state());
        assertEquals(Change.CHANGED, row("base").change());
        assertEquals(changed, row("base").payload());
        assertEquals("h2", row("base").contentHash());
        assertEquals(now.truncatedTo(ChronoUnit.MILLIS), row("base").lastSeenAt());
        assertEquals(MarkResult.STALE, ledger().markChanged("int-1", "src", "base", "h1", "h3", changed, now));

        assertEquals(MarkResult.UPDATED, ledger().markChanged("int-1", "src", "waiting", "h1", "h2", payload("new title"), now));
        assertEquals(Change.NEW, row("waiting").change(), "it was never delivered");
        assertEquals("new title", row("waiting").payload().title());
        assertEquals(T0.plusSeconds(1).truncatedTo(ChronoUnit.MILLIS), row("waiting").nextAttemptAt());

        Delivery delivery = claim(10, now);
        ledger().complete("int-1", delivery.claimToken(), RESULT, now);
        assertEquals(MarkResult.UPDATED, ledger().markChanged("int-1", "src", "waiting", "h2", "h3", payload("again"), now));
        WatchItem again = row("waiting");
        assertEquals(State.PENDING, again.state());
        assertEquals(Change.CHANGED, again.change());
        assertNull(again.deliveryId());

        ledger().fail("int-1", claim(10, now).claimToken(), "no", now);
        assertEquals(MarkResult.UPDATED, ledger().markChanged("int-1", "src", "waiting", "h3", "h4", payload("third"), now));
        assertEquals(State.PENDING, row("waiting").state());
        assertEquals(0, row("waiting").attempts());
    }

    @Test
    @DisplayName("a change while claimed keeps the claim and delivers again afterwards")
    default void markChangedWhileClaimed() {
        pending("a", "b");
        Delivery delivery = claim(10, T0.plusSeconds(60));
        Instant now = T0.plusSeconds(90);
        assertEquals(MarkResult.QUEUED_AFTER_DELIVERY, ledger().markChanged("int-1", "src", "a", "h1", "h2", payload("a2"), now));
        assertEquals(State.CLAIMED, row("a").state());
        assertEquals(delivery.claimToken(), row("a").claimToken());

        assertEquals(2, ledger().complete("int-1", delivery.claimToken(), RESULT, now));
        assertEquals(State.DELIVERED, row("b").state());
        WatchItem again = row("a");
        assertEquals(State.PENDING, again.state());
        assertEquals(Change.CHANGED, again.change());
        assertEquals("a2", again.payload().title());
        assertEquals("conv-1", again.conversationId());
        assertNull(again.deliveryId());

        Delivery second = claim(10, now);
        assertEquals(List.of("a"), keys(second));
        ledger().complete("int-1", second.claimToken(), RESULT, now);
        assertEquals(State.DELIVERED, row("a").state(), "the mark was cleared by the claim");
    }

    @Test
    @DisplayName("a change while claimed also survives a failure and a last expired claim")
    default void markChangedThenFailed() {
        pending("a");
        Delivery first = claim(10, T0.plusSeconds(60));
        ledger().markChanged("int-1", "src", "a", "h1", "h2", payload("a2"), T0);
        assertEquals(1, ledger().fail("int-1", first.claimToken(), "boom", T0.plusSeconds(61)));
        assertEquals(State.PENDING, row("a").state());
        assertEquals(0, row("a").attempts());
        assertNull(row("a").lastError());

        claim(10, T0.plusSeconds(62));
        ledger().markChanged("int-1", "src", "a", "h2", "h3", payload("a3"), T0);
        assertEquals(1, ledger().recoverExpired("int-1", T0.plusSeconds(4000), T0.plusSeconds(4000), 1));
        assertEquals(State.PENDING, row("a").state());
        assertNull(row("a").deliveryId());
        assertEquals(0, row("a").attempts());
    }

    @Test
    @DisplayName("redeliver makes any unclaimed row a fresh pending one")
    default void redeliver() {
        ledger().insertIfAbsent(List.of(item("src", "base", State.BASELINE, T0)));
        pending("a");
        Delivery delivery = claim(10, T0.plusSeconds(60));
        assertFalse(ledger().redeliver("int-1", "src", "a", T0), "claimed");
        ledger().fail("int-1", delivery.claimToken(), "boom", T0);
        assertTrue(ledger().redeliver("int-1", "src", "a", T0.plusSeconds(100)));
        assertEquals(State.PENDING, row("a").state());
        assertEquals(0, row("a").attempts());
        assertNull(row("a").deliveryId());
        assertNull(row("a").lastError());
        assertTrue(ledger().redeliver("int-1", "src", "base", T0.plusSeconds(100)));
        assertFalse(ledger().redeliver("int-1", "src", "missing", T0));
    }

    @Test
    @DisplayName("touch moves lastSeenAt forward only")
    default void touch() {
        pending("a", "b");
        assertEquals(2, ledger().touch("int-1", "src", List.of("a", "b", "missing"), T0.plusSeconds(500)));
        assertEquals(2, ledger().touch("int-1", "src", List.of("a", "b"), T0));
        assertEquals(T0.plusSeconds(500).truncatedTo(ChronoUnit.MILLIS), row("a").lastSeenAt());
        assertEquals(T0.truncatedTo(ChronoUnit.MILLIS), row("a").firstSeenAt());
        assertEquals(0, ledger().touch("int-1", "src", List.of(), T0));
    }

    @Test
    @DisplayName("the oldest pending rows beyond the cap fail; claimed rows are left")
    default void backlogOverflow() {
        pending("a", "b", "c", "d", "e");
        claim(1, T0.plusSeconds(60));
        assertEquals(4, ledger().countPending("int-1"));
        assertEquals(0, ledger().failOverflow("int-1", 4));
        assertEquals(2, ledger().failOverflow("int-1", 2));
        assertEquals(State.CLAIMED, row("a").state());
        assertEquals(State.FAILED, row("b").state());
        assertEquals(IWatchItemLedger.BACKLOG_OVERFLOW, row("c").lastError());
        assertEquals(State.PENDING, row("d").state());
        assertEquals(2, ledger().countPending("int-1"));
        assertEquals(2, ledger().countPending());
    }

    @Test
    @DisplayName("pages run newest first through equal timestamps without repeating or skipping")
    default void paging() {
        List<WatchItem> items = new ArrayList<>();
        for (String key : List.of("a", "a-b", "ab", "B", "z|z", "é")) {
            items.add(item("src", key, State.PENDING, T0));
        }
        items.add(item("other", "newest", State.FILTERED, T0.plusSeconds(5)));
        ledger().insertIfAbsent(items);

        List<String> seen = new ArrayList<>();
        Cursor after = null;
        do {
            ItemPage page = ledger().page("int-1", new ItemQuery(null, null, 2, after));
            page.items().forEach(item -> seen.add(item.itemKey()));
            after = page.nextCursor() == null ? null : Cursor.decode(page.nextCursor());
        } while (after != null);
        // Latest first seen first; then keys descending byte-wise.
        assertEquals(List.of("newest", "é", "z|z", "ab", "a-b", "a", "B"), seen);

        assertEquals(List.of("newest"), keysOf(ledger().page("int-1", new ItemQuery("other", null, 10, null))));
        assertEquals(List.of("newest"), keysOf(ledger().page("int-1", new ItemQuery(null, State.FILTERED, 10, null))));
        assertTrue(ledger().page("int-1", new ItemQuery("other", State.PENDING, 10, null)).items().isEmpty());
        assertTrue(ledger().page("int-2", new ItemQuery(null, null, 10, null)).items().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Cursor.decode("not a cursor"));
    }

    static List<String> keysOf(ItemPage page) {
        return page.items().stream().map(WatchItem::itemKey).toList();
    }

    @Test
    @DisplayName("an item still listed behind 90 days of 304 is kept; one that dropped out expires")
    default void retentionKeepsWhatIsStillListed() {
        pending("listed", "gone");
        ledger().complete("int-1", claim(10, T0.plusSeconds(60)).claimToken(), RESULT, T0);
        Instant lastFullRead = T0.plus(1, ChronoUnit.DAYS).plusNanos(777);
        ledger().touch("int-1", "src", List.of("listed"), lastFullRead);

        // 200 days of 304s: nothing is touched and lastListedAt stands still.
        Instant cutoff = T0.plus(110, ChronoUnit.DAYS);
        assertEquals(1, ledger().deleteExpired("int-1", cutoff, Map.of("src", lastFullRead)));
        assertEquals(Set.of("listed"), ledger().findKnown("int-1", "src", List.of("listed", "gone")).keySet());
    }

    @Test
    @DisplayName("retention needs both conditions; removed sources expire by age; unlisted and claimed rows stay")
    default void retentionRules() {
        ledger().insertIfAbsent(List.of(item("src", "young", State.PENDING, T0.plus(100, ChronoUnit.DAYS)),
                item("src", "old", State.PENDING, T0), item("removed", "old", State.BASELINE, T0),
                item("removed", "young", State.BASELINE, T0.plus(100, ChronoUnit.DAYS)), item("never", "old", State.BASELINE, T0)));
        Instant cutoff = T0.plus(10, ChronoUnit.DAYS);
        Map<String, Instant> sources = new HashMap<>();
        sources.put("src", T0.plus(200, ChronoUnit.DAYS));
        sources.put("never", null);

        assertEquals(2, ledger().deleteExpired("int-1", cutoff, sources));
        assertEquals(Set.of("young"), ledger().findKnown("int-1", "src", List.of("young", "old")).keySet());
        assertEquals(Set.of("young"), ledger().findKnown("int-1", "removed", List.of("young", "old")).keySet());
        assertFalse(ledger().findKnown("int-1", "never", List.of("old")).isEmpty());

        pending("claimed");
        claim(10, T0.plus(300, ChronoUnit.DAYS));
        ledger().deleteExpired("int-1", T0.plus(400, ChronoUnit.DAYS), Map.of());
        assertEquals(State.CLAIMED, row("claimed").state());
        assertTrue(ledger().findKnown("int-1", "never", List.of("old")).isEmpty(), "every source removed");
    }

    @Test
    @DisplayName("delete removes one integration's rows")
    default void delete() {
        pending("a");
        ledger().insertIfAbsent(List.of(WatchItem.seen("int-2", "src", "a", "h1", payload("a"), State.PENDING, T0)));
        ledger().delete("int-1");
        assertTrue(ledger().findKnown("int-1", "src", List.of("a")).isEmpty());
        assertEquals(1, ledger().findKnown("int-2", "src", List.of("a")).size());
    }

    @Test
    @DisplayName("dropping a source's waiting items takes them out of the queue and leaves claimed rows and other sources")
    default void dropPending() {
        ledger().insertIfAbsent(List.of(item("src", "held", State.PENDING, T0)));
        Delivery held = claim(1, T0.plusSeconds(1));
        ledger().insertIfAbsent(List.of(item("src", "waiting", State.PENDING, T0.plusSeconds(2)),
                item("src", "base", State.BASELINE, T0.plusSeconds(3)), item("other", "else", State.PENDING, T0.plusSeconds(4))));
        Delivery retried = claim(1, T0.plusSeconds(5));
        assertEquals(List.of("waiting"), keys(retried));
        ledger().reschedule("int-1", retried.claimToken(), T0.plusSeconds(6), "boom");

        assertEquals(1, ledger().dropPending("int-1", "src"));

        WatchItem dropped = row("waiting");
        assertEquals(State.BASELINE, dropped.state());
        assertNull(dropped.deliveryId());
        assertNull(dropped.nextAttemptAt());
        assertNull(dropped.lastError());
        assertNull(dropped.payload().summary());
        assertEquals("h1", dropped.contentHash());
        assertEquals(State.CLAIMED, row("held").state());
        assertEquals(State.PENDING, ledger().findKnown("int-1", "other", List.of("else")).get("else").state());
        assertEquals(0, ledger().dropPending("int-1", "src"));

        // A claimed row was being delivered: released afterwards, it still waits.
        ledger().release("int-1", held.claimToken(), T0.plusSeconds(7), "busy");
        assertEquals(State.PENDING, row("held").state());
    }

    @Test
    @DisplayName("two nodes claiming at once never share a row, and a retried group is never split")
    default void concurrentClaims() throws Exception {
        List<WatchItem> items = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            items.add(item("src", "k%03d".formatted(i), State.PENDING, T0));
        }
        ledger().insertIfAbsent(items);
        IWatchItemLedger[] nodes = {ledger(), otherLedger()};
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Delivery> deliveries = race(pool, nodes, 40, 7);
            Set<String> claimed = new HashSet<>();
            for (Delivery delivery : deliveries) {
                for (String key : keys(delivery)) {
                    assertTrue(claimed.add(key), "claimed twice: " + key);
                }
            }
            // A caller that loses the race may get nothing; the next call gets the rest.
            Optional<Delivery> rest;
            while ((rest = ledger().claim("int-1", 7, T0.plusSeconds(1), LEASE)).isPresent()) {
                deliveries.add(rest.get());
                for (String key : keys(rest.get())) {
                    assertTrue(claimed.add(key), "claimed twice: " + key);
                }
            }
            assertEquals(100, claimed.size());

            for (Delivery delivery : deliveries) {
                ledger().reschedule("int-1", delivery.claimToken(), T0.plusSeconds(2), "boom");
            }
            Map<String, Integer> sizes = new HashMap<>();
            deliveries.forEach(d -> sizes.put(d.deliveryId(), d.items().size()));
            Set<String> retried = new HashSet<>();
            List<Delivery> retries = race(pool, nodes, 40, 7);
            // Again whatever a caller that lost the race did not get.
            while ((rest = ledger().claim("int-1", 7, T0.plusSeconds(3), LEASE)).isPresent()) {
                retries.add(rest.get());
            }
            for (Delivery retry : retries) {
                for (String key : keys(retry)) {
                    assertTrue(retried.add(key), "claimed twice on retry: " + key);
                }
                assertEquals(sizes.get(retry.deliveryId()), retry.items().size(), "group split");
            }
            assertEquals(100, retried.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("an accepted change stores hash and content and queues nothing")
    default void acceptChangeQueuesNothing() {
        ledger().insertIfAbsent(List.of(item("src", "base", State.BASELINE, T0), item("src", "todo", State.PENDING, T0.plusSeconds(1))));
        Delivery delivered = claim(10, T0.plusSeconds(5));
        ledger().complete("int-1", delivered.claimToken(), RESULT, T0.plusSeconds(6));
        ledger().insertIfAbsent(List.of(item("src", "waiting", State.PENDING, T0.plusSeconds(2))));

        for (String key : List.of("base", "todo", "waiting")) {
            assertEquals(MarkResult.UPDATED,
                    ledger().acceptChange("int-1", "src", key, "h1", "h2", payload("new-" + key), T0.plusSeconds(10)));
            assertEquals("h2", row(key).contentHash());
            assertEquals("new-" + key, row(key).payload().title());
        }

        assertEquals(State.BASELINE, row("base").state());
        assertNull(row("base").payload().summary(), "a row that is never delivered keeps no summary");
        assertEquals(State.DELIVERED, row("todo").state());
        assertEquals(State.PENDING, row("waiting").state());
        assertEquals("summary of new-waiting", row("waiting").payload().summary());
        assertEquals(List.of("waiting"), keys(claim(10, T0.plusSeconds(11))));
        assertEquals(MarkResult.STALE, ledger().acceptChange("int-1", "src", "base", "h1", "h3", payload("x"), T0));
        assertEquals(MarkResult.NOT_FOUND, ledger().acceptChange("int-1", "src", "nope", "h1", "h3", payload("x"), T0));
    }

    @Test
    @DisplayName("a change accepted while claimed does not deliver the row again")
    default void acceptChangeWhileClaimed() {
        pending("a");
        Delivery delivery = claim(1, T0.plusSeconds(1));

        assertEquals(MarkResult.UPDATED, ledger().acceptChange("int-1", "src", "a", "h1", "h2", payload("a2"), T0.plusSeconds(2)));
        ledger().complete("int-1", delivery.claimToken(), RESULT, T0.plusSeconds(3));

        assertEquals(State.DELIVERED, row("a").state());
    }

    @Test
    @DisplayName("refused content takes a waiting row out of the queue and leaves a claimed row alone")
    default void excludeChange() {
        ledger().insertIfAbsent(List.of(item("src", "base", State.BASELINE, T0), item("src", "held", State.PENDING, T0.plusSeconds(1))));
        Delivery held = claim(1, T0.plusSeconds(5));
        ledger().insertIfAbsent(List.of(item("src", "waiting", State.PENDING, T0.plusSeconds(2))));

        assertEquals(MarkResult.UPDATED,
                ledger().excludeChange("int-1", "src", "waiting", "h1", "h2", payload("bad"), T0.plusSeconds(10)));
        assertEquals(State.FILTERED, row("waiting").state());
        assertEquals("h2", row("waiting").contentHash());
        assertNull(row("waiting").payload().summary());
        assertNull(row("waiting").nextAttemptAt());
        assertTrue(ledger().claim("int-1", 10, T0.plusSeconds(11), LEASE).isEmpty());

        assertEquals(MarkResult.BUSY, ledger().excludeChange("int-1", "src", "held", "h1", "h2", payload("bad"), T0.plusSeconds(10)));
        assertEquals("h1", row("held").contentHash());
        assertEquals("held", row("held").payload().title());
        assertEquals(State.CLAIMED, row("held").state());
        assertEquals(1, ledger().complete("int-1", held.claimToken(), RESULT, T0.plusSeconds(12)));

        assertEquals(MarkResult.UPDATED, ledger().excludeChange("int-1", "src", "base", "h1", "h2", payload("bad"), T0));
        assertEquals(State.BASELINE, row("base").state());
        assertEquals(MarkResult.STALE, ledger().excludeChange("int-1", "src", "base", "h1", "h3", payload("x"), T0));
        assertEquals(MarkResult.NOT_FOUND, ledger().excludeChange("int-1", "src", "nope", "h1", "h3", payload("x"), T0));
    }

    private static List<Delivery> race(ExecutorService pool, IWatchItemLedger[] nodes, int calls, int max) throws Exception {
        List<Callable<Optional<Delivery>>> tasks = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            IWatchItemLedger node = nodes[i % nodes.length];
            tasks.add(() -> node.claim("int-1", max, T0.plus(Duration.ofSeconds(3)), LEASE));
        }
        List<Delivery> result = new ArrayList<>();
        for (Future<Optional<Delivery>> future : pool.invokeAll(tasks)) {
            future.get().ifPresent(result::add);
        }
        return result;
    }
}
