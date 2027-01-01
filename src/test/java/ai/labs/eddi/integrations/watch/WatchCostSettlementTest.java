/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.CostKind;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class WatchCostSettlementTest {

    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    private static final class FailingOnce extends InMemoryWatchStateStore {
        private boolean fail = true;

        @Override
        public synchronized Optional<TrackedCost> readCost(String integrationId, String refId) {
            if (fail) {
                fail = false;
                throw new IllegalStateException("store down");
            }
            return super.readCost(integrationId, refId);
        }
    }

    @Test
    void aReportedCostThatCouldNotBeBookedIsBookedByTheNextSettlementOnce() {
        var store = new FailingOnce();
        var costs = new WatchCostSettlement(store, mock(IConversationMemoryStore.class), mock(IGroupConversationStore.class));
        costs.clock = Clock.fixed(NOW, ZoneOffset.UTC);

        costs.observe("watch-1", "conv-1", 0.5);
        assertEquals(0.0, store.spentOn("watch-1", DAY));

        costs.settle("watch-1");
        costs.settle("watch-1");

        assertEquals(0.5, store.spentOn("watch-1", DAY));
    }

    @Test
    void aGroupDiscussionThatCouldNotBeTrackedIsTrackedByTheNextSettlement() throws Exception {
        var store = new InMemoryWatchStateStore() {
            private boolean fail = true;

            @Override
            public synchronized void trackCost(String integrationId, String refId, CostKind kind, Instant startedAt) {
                if (fail) {
                    fail = false;
                    throw new IllegalStateException("store down");
                }
                super.trackCost(integrationId, refId, kind, startedAt);
            }
        };
        var groups = mock(IGroupConversationStore.class);
        var costs = new WatchCostSettlement(store, mock(IConversationMemoryStore.class), groups);
        costs.clock = Clock.fixed(NOW, ZoneOffset.UTC);

        costs.track("watch-1", "discussion-1", CostKind.GROUP);
        costs.settle("watch-1");

        verify(groups).read("discussion-1");
    }
}
