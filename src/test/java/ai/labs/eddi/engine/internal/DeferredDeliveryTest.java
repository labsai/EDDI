/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.memory.model.ConversationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F5: the delivery of a turn is claimed exactly once, with the outcome of the
 * claimant.
 */
class DeferredDeliveryTest {

    @Test
    @DisplayName("a turn delivered as stored can no longer be reported (or counted) as not stored")
    void storedDeliveryWinsOverALaterNotStoredClaim() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        delivery.deliver(null);

        assertFalse(delivery.deliverNotStored(TurnNotStored.Reason.OUTCOME_UNKNOWN.error()));
        assertNull(delivery.notStored(), "the stored turn's outcome is not overwritten");
        assertEquals(1, delivered.size());
    }

    @Test
    @DisplayName("the first not-stored claim keeps its precise reason; the backstop's outcome_unknown loses")
    void firstClaimKeepsItsReason() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        assertTrue(delivery.deliverNotStored(TurnNotStored.Reason.CONFLICT.error()));
        assertFalse(delivery.deliverNotStored(TurnNotStored.Reason.OUTCOME_UNKNOWN.error()));

        assertEquals("conflict", delivery.notStored().errorType());
        assertEquals(List.of(ConversationState.ERROR), delivered);
    }

    @Test
    @DisplayName("the backstop delivers a turn marked stored with its stored state, never as not stored")
    void backstopDeliversAStoredTurnAsStored() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        delivery.markStored(ConversationState.AWAITING_HUMAN);

        assertFalse(delivery.deliverUnlessStored(TurnNotStored.Reason.FENCED.error()), "no not-stored answer is made");
        assertNull(delivery.notStored());
        assertEquals(List.of(ConversationState.AWAITING_HUMAN), delivered);
        assertFalse(delivery.isPending());
    }

    @Test
    @DisplayName("a stored turn without an explicit state is delivered with the state its snapshot carries")
    void backstopDeliversAStoredTurnWithItsSnapshotState() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        delivery.markStored(null);

        assertFalse(delivery.deliverUnlessStored(TurnNotStored.Reason.OUTCOME_UNKNOWN.error()));
        assertTrue(delivery.isStored());
        assertEquals(1, delivered.size());
        assertNull(delivered.getFirst());
    }

    @Test
    @DisplayName("the backstop reports a turn that was never marked stored as not stored")
    void backstopReportsAnUnstoredTurn() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        assertTrue(delivery.deliverUnlessStored(TurnNotStored.Reason.FENCED.error()));

        assertEquals("fenced", delivery.notStored().errorType());
        assertEquals(List.of(ConversationState.ERROR), delivered);
        assertFalse(delivery.deliverUnlessStored(TurnNotStored.Reason.OUTCOME_UNKNOWN.error()), "claimed once");
    }

    @Test
    @DisplayName("work queued while the claimed callback is still running waits for the callback to return")
    void workQueuedDuringTheCallbackRunsAfterIt() {
        var delivery = new DeferredDelivery();
        List<String> order = new ArrayList<>();
        delivery.defer(state -> {
            // The claim already cleared 'pending'; the callback has not returned.
            delivery.runAfterDelivery(() -> order.add("failure report"));
            order.add("terminal callback");
        });

        assertTrue(delivery.deliverNotStored(TurnNotStored.Reason.CONFLICT.error()));

        assertEquals(List.of("terminal callback", "failure report"), order);
    }

    @Test
    @DisplayName("work runs at once when no delivery is deferred or running")
    void workRunsImmediatelyWithoutADelivery() {
        var delivery = new DeferredDelivery();
        List<String> order = new ArrayList<>();

        delivery.runAfterDelivery(() -> order.add("now"));

        assertEquals(List.of("now"), order);
    }

    @Test
    @DisplayName("the backstop answers fenced only while no store call started, and no store call starts after it")
    void backstopRefusesTheWriteItAnsweredFencedFor() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);

        var answered = delivery.deliverUnlessStored(TurnNotStored.Reason.FENCED.error(), TurnNotStored.Reason.OUTCOME_UNKNOWN.error());

        assertEquals("fenced", answered.errorType());
        assertEquals(List.of(ConversationState.ERROR), delivered);
        assertFalse(delivery.beginWrite(), "a write after a fenced answer could make the answer false");
    }

    @Test
    @DisplayName("a store call in flight when the backstop claims is answered outcome_unknown, never fenced")
    void writeInFlightIsAnsweredOutcomeUnknown() {
        var delivery = new DeferredDelivery();
        List<ConversationState> delivered = new ArrayList<>();
        delivery.defer(delivered::add);
        assertTrue(delivery.beginWrite());

        var answered = delivery.deliverUnlessStored(TurnNotStored.Reason.FENCED.error(), TurnNotStored.Reason.OUTCOME_UNKNOWN.error());

        assertEquals("outcome_unknown", answered.errorType());
        assertEquals(List.of(ConversationState.ERROR), delivered);
    }

    @Test
    @DisplayName("the watchdog may mark a turn interrupted only when it kept the store call from starting")
    void watchdogAndWriteExcludeEachOther() {
        var notStarted = new DeferredDelivery();
        assertTrue(notStarted.refuseWriteUnlessStarted());
        assertFalse(notStarted.beginWrite());

        var started = new DeferredDelivery();
        assertTrue(started.beginWrite());
        assertFalse(started.refuseWriteUnlessStarted(), "the write's own outcome decides the state");
    }
}
