/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link IPendingSubAgentDeleteStore} contract, run against the in-memory
 * double by {@code InMemoryPendingSubAgentDeleteStoreTest} and against a real
 * database by each implementation's {@code *IT}. Every test uses agent ids of
 * its own and times far in the past, so it claims only markers it wrote as long
 * as the store holds no older due markers — the ITs start from an empty store.
 */
public interface PendingSubAgentDeleteStoreContract {

    IPendingSubAgentDeleteStore store();

    static String freshAgent() {
        return "agent-" + UUID.randomUUID();
    }

    Instant EPOCH = Instant.ofEpochMilli(1_000L);

    private PendingSubAgentDelete claimOne(String agentId, Instant now, String claimId) {
        List<PendingSubAgentDelete> claimed = store().claimDue(now, now.plusSeconds(600), claimId, 1000);
        return claimed.stream().filter(m -> m.agentId().equals(agentId)).findFirst().orElse(null);
    }

    @Test
    default void recordOrsTheLeftoversAndRestartsTheAttempts() {
        String agent = freshAgent();
        store().record(agent, true, false, EPOCH);
        PendingSubAgentDelete claimed = claimOne(agent, EPOCH, "c1");
        assertNotNull(claimed);
        assertTrue(store().reschedule(agent, "c1", true, false, 3, EPOCH, false, false));

        store().record(agent, false, true, EPOCH.plusSeconds(1));

        PendingSubAgentDelete marker = store().find(agent);
        assertTrue(marker.historyLeft(), "a later record keeps what the first one left");
        assertTrue(marker.recordsLeft());
        assertEquals(0, marker.attempts());
        assertFalse(marker.exhausted());
        assertNull(marker.claimId());
        assertEquals(EPOCH.plusSeconds(1).toEpochMilli(), marker.nextAttemptAtMs());
    }

    @Test
    default void claimsOnlyDueMarkersAndHandsEachOutOnce() {
        String due = freshAgent();
        String later = freshAgent();
        store().record(due, true, true, EPOCH);
        store().record(later, true, true, Instant.now().plusSeconds(3600));

        PendingSubAgentDelete claimed = claimOne(due, Instant.now(), "c1");
        assertNotNull(claimed);
        assertEquals("c1", claimed.claimId());
        assertTrue(claimed.historyLeft() && claimed.recordsLeft());
        assertNull(claimOne(later, Instant.now(), "c2"), "not due yet");
        assertNull(claimOne(due, Instant.now(), "c2"), "claimed already: its due time moved out");
    }

    @Test
    default void claimIsCapped() {
        Instant past = Instant.ofEpochMilli(500L);
        for (int i = 0; i < 3; i++) {
            store().record(freshAgent(), true, false, past);
        }
        assertEquals(2, store().claimDue(Instant.ofEpochMilli(600L), Instant.now().plusSeconds(600), "cap", 2).size());
    }

    @Test
    default void completeAndRescheduleNeedTheClaim() {
        String agent = freshAgent();
        store().record(agent, true, false, EPOCH);
        assertNotNull(claimOne(agent, EPOCH, "mine"));

        assertFalse(store().complete(agent, "other"));
        assertFalse(store().reschedule(agent, "other", false, false, 1, EPOCH, false, false));
        assertTrue(store().complete(agent, "mine"));
        assertNull(store().find(agent));
    }

    @Test
    default void aRecordDuringAClaimSurvivesTheClaimsCompletion() {
        String agent = freshAgent();
        store().record(agent, true, false, EPOCH);
        assertNotNull(claimOne(agent, EPOCH, "mine"));

        store().record(agent, false, true, EPOCH);

        assertFalse(store().complete(agent, "mine"), "the new record dropped the claim");
        assertTrue(store().find(agent).recordsLeft());
    }

    @Test
    default void anExhaustedMarkerIsNotClaimedAgain() {
        String agent = freshAgent();
        store().record(agent, true, false, EPOCH);
        assertNotNull(claimOne(agent, EPOCH, "c1"));
        assertTrue(store().reschedule(agent, "c1", true, false, 10, EPOCH, true, false));

        assertNull(claimOne(agent, Instant.now(), "c2"));
        PendingSubAgentDelete marker = store().find(agent);
        assertTrue(marker.exhausted());
        assertEquals(10, marker.attempts());
        assertNull(marker.claimId());
    }

    @Test
    default void anUnconfirmedRecordIsStickyAndUnionsItsRestoreRecords() {
        String agent = freshAgent();
        store().record(agent, false, true, EPOCH);
        PendingSubAgentDelete plain = store().find(agent);
        assertFalse(plain.unconfirmed(), "a plain marker is confirmed");
        assertEquals(List.of(), plain.restoreRecords());

        store().recordUnconfirmed(agent, List.of("production:1", "test:1"), EPOCH);
        store().recordUnconfirmed(agent, List.of("production:1", "production:2"), EPOCH);
        store().record(agent, false, true, EPOCH);

        PendingSubAgentDelete marker = store().find(agent);
        assertTrue(marker.unconfirmed(), "a later plain record keeps it unconfirmed");
        assertTrue(marker.historyLeft() && marker.recordsLeft(), "either may be left");
        assertEquals(Set.of("production:1", "test:1", "production:2"), Set.copyOf(marker.restoreRecords()));
        assertEquals(3, marker.restoreRecords().size(), "no duplicates");
    }

    @Test
    default void rescheduleKeepsOrClearsTheUnconfirmedState() {
        String kept = freshAgent();
        store().recordUnconfirmed(kept, List.of("production:1"), EPOCH);
        PendingSubAgentDelete claimed = claimOne(kept, EPOCH, "c1");
        assertNotNull(claimed);
        assertTrue(claimed.unconfirmed(), "a claim carries the state");
        assertEquals(List.of("production:1"), claimed.restoreRecords());
        assertTrue(store().reschedule(kept, "c1", true, true, 1, EPOCH, false, true));
        assertTrue(store().find(kept).unconfirmed());
        assertEquals(List.of("production:1"), store().find(kept).restoreRecords());

        String confirmed = freshAgent();
        store().recordUnconfirmed(confirmed, List.of("production:1"), EPOCH);
        assertNotNull(claimOne(confirmed, EPOCH, "c2"));
        assertTrue(store().reschedule(confirmed, "c2", true, false, 1, EPOCH, false, false));
        PendingSubAgentDelete marker = store().find(confirmed);
        assertFalse(marker.unconfirmed(), "a confirmed retry clears it");
        assertEquals(List.of(), marker.restoreRecords());
        assertTrue(marker.historyLeft());
        assertFalse(marker.recordsLeft());
    }

    @Test
    default void anUnconfirmedRecordWithNothingToRestore() {
        String agent = freshAgent();
        store().recordUnconfirmed(agent, List.of(), EPOCH);

        PendingSubAgentDelete marker = store().find(agent);
        assertTrue(marker.unconfirmed());
        assertTrue(marker.historyLeft() && marker.recordsLeft());
        assertEquals(List.of(), marker.restoreRecords());
    }
}
