/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Payload;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.State;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WatchOperationsTest {

    private final InMemoryWatchStateStore stateStore = new InMemoryWatchStateStore();
    private final InMemoryWatchItemLedger ledger = new InMemoryWatchItemLedger();
    private final IScheduleStore scheduleStore = mock(IScheduleStore.class);
    private final WatchOperations operations = new WatchOperations(stateStore, ledger, scheduleStore);

    private void item(String key, Instant seen) {
        ledger.insertIfAbsent(List.of(WatchItem.seen("w", "src", key, "h",
                new Payload(key, null, null, null, null, List.of(), null), State.PENDING, seen)));
    }

    @Test
    void statusOfAWatchThatWasNeverPolled() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w")).thenReturn(Optional.empty());
        var settings = new WatchSettings(null,
                List.of(new WatchSettings.Source("src", null, "https://example.org/rss", null, null)), null, null, null, null, null,
                null);

        var status = operations.status("w", settings);

        assertEquals(900, status.pollSeconds());
        assertNull(status.nextPollAt());
        assertEquals(0, status.today().deliveries());
        assertTrue(status.today().day().matches("\\d{4}-\\d{2}-\\d{2}"), status.today().day());
        assertEquals(100, status.today().maxDeliveries());
        assertNull(status.sources().get(0).lastPolledAt());
    }

    @Test
    void statusReportsTheCronAndItsZoneInsteadOfAnInterval() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w")).thenReturn(Optional.empty());
        operations.defaultTimeZone = "Europe/Vienna";
        var settings = new WatchSettings(null,
                List.of(new WatchSettings.Source("src", null, "https://example.org/rss", null, null)), null, null, null, null,
                new WatchSettings.Limits(null, 7, 2.0), null, "0 7 * * *", null);

        var status = operations.status("w", settings);

        assertNull(status.pollSeconds());
        assertEquals("0 7 * * *", status.cron());
        assertEquals("Europe/Vienna", status.timeZone());
        assertEquals(new WatchSettings.Limits(50, 7, 2.0, 5, 1000), status.limits());
    }

    @Test
    void pagesItemsAndRefusesUnknownFilters() {
        Instant now = Instant.parse("2026-12-28T10:00:00Z");
        item("a", now);
        item("b", now.plusSeconds(1));

        var first = operations.items("w", null, "pending", 1, null);
        var second = operations.items("w", "src", null, 1, first.nextCursor());

        assertEquals("b", first.items().get(0).itemKey());
        assertEquals("a", second.items().get(0).itemKey());
        assertNull(second.nextCursor());
        assertThrows(IllegalArgumentException.class, () -> operations.items("w", null, "nonsense", null, null));
        assertThrows(IllegalArgumentException.class, () -> operations.items("w", null, null, null, "not-a-cursor"));
    }

    @Test
    void redeliverDistinguishesUnknownItems() {
        item("a", Instant.now());

        assertEquals(Optional.empty(), operations.redeliver("w", "src", "zzz"));
        assertEquals(Optional.of(true), operations.redeliver("w", "src", "a"));
    }
}
