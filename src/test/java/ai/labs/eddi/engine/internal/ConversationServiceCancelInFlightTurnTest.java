/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ConversationService.cancelInFlightTurn — only the turn that carries the context")
class ConversationServiceCancelInFlightTurnTest {

    private ConversationService service;
    private ConcurrentHashMap<String, IConversationMemory> inFlight;

    @BeforeEach
    void setUp() throws Exception {
        service = mock(ConversationService.class, CALLS_REAL_METHODS);
        inFlight = new ConcurrentHashMap<>();
        Field field = ConversationService.class.getDeclaredField("inFlightConversations");
        field.setAccessible(true);
        field.set(service, inFlight);
        // A partial mock skips field initialisers.
        Field admitted = ConversationService.class.getDeclaredField("admittedTurnsByConversation");
        admitted.setAccessible(true);
        admitted.set(service, new ConcurrentHashMap<String, Integer>());
    }

    @SuppressWarnings("unchecked")
    private IConversationMemory turnCarrying(String key, String value) {
        IConversationMemory memory = mock(IConversationMemory.class);
        IWritableConversationStep step = mock(IWritableConversationStep.class);
        when(memory.getCurrentStep()).thenReturn(step);
        if (key != null) {
            IData<Object> data = mock(IData.class);
            when(data.getResult()).thenReturn(new Context(Context.ContextType.string, value));
            when(step.getData("context:" + key)).thenReturn(data);
        }
        return memory;
    }

    @Test
    @DisplayName("the turn with this fire's run id is signalled")
    void signalsTheMatchingTurn() {
        IConversationMemory fire = turnCarrying("scheduleFireId", "s@1");
        when(fire.requestScheduledStop()).thenReturn(true);
        inFlight.put("conv", fire);

        assertTrue(service.cancelInFlightTurn("conv", "scheduleFireId", "s@1"));

        // through the gate the pause commit closes, never the ungated flag
        verify(fire).requestScheduledStop();
        verify(fire, never()).setCancelled(true);
    }

    @Test
    @DisplayName("a human's turn, or another fire's, running in the same conversation is left alone")
    void leavesOtherTurnsAlone() {
        IConversationMemory human = turnCarrying(null, null);
        inFlight.put("conv", human);
        assertFalse(service.cancelInFlightTurn("conv", "scheduleFireId", "s@1"));
        verify(human, never()).setCancelled(true);
        verify(human, never()).requestScheduledStop();

        IConversationMemory otherFire = turnCarrying("scheduleFireId", "s@2");
        inFlight.put("conv", otherFire);
        assertFalse(service.cancelInFlightTurn("conv", "scheduleFireId", "s@1"));
        verify(otherFire, never()).setCancelled(true);
        verify(otherFire, never()).requestScheduledStop();
    }

    @Test
    @DisplayName("a matching turn whose pipeline ended in a pause is left for its approver")
    void leavesAPausedTurnAlone() {
        IConversationMemory paused = turnCarrying("scheduleFireId", "s@1");
        when(paused.getConversationState()).thenReturn(ConversationState.AWAITING_HUMAN);
        inFlight.put("conv", paused);

        assertFalse(service.cancelInFlightTurn("conv", "scheduleFireId", "s@1"));

        verify(paused, never()).setCancelled(true);
        verify(paused, never()).requestScheduledStop();
    }

    @Test
    @DisplayName("mayHaveLiveTurn: a turn on this node, or a lease some node holds; an unreadable lease counts as live")
    void mayHaveLiveTurn() {
        assertFalse(service.mayHaveLiveTurn("conv"));
        inFlight.put("conv", turnCarrying(null, null));
        assertTrue(service.mayHaveLiveTurn("conv"));
        inFlight.clear();

        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        service.leaseManager = leases;
        when(leases.isClustered()).thenReturn(false);
        assertFalse(service.mayHaveLiveTurn("conv"), "single node: the local registry is the whole answer");

        when(leases.isClustered()).thenReturn(true);
        when(leases.peekStrict("conv")).thenReturn(Optional.of(new LeaseInfo("node-2", "boot-1", 1L, 0L)));
        assertTrue(service.mayHaveLiveTurn("conv"), "another node holds the lease");
        when(leases.peekStrict("conv")).thenReturn(Optional.empty());
        assertFalse(service.mayHaveLiveTurn("conv"));
        when(leases.peekStrict("conv")).thenThrow(new IllegalStateException("nats down"));
        assertTrue(service.mayHaveLiveTurn("conv"), "an outage is not \"nothing is running\"");
    }

    @Test
    @DisplayName("nothing in flight, or no ids: nothing happens")
    void nothingInFlight() {
        assertFalse(service.cancelInFlightTurn("conv", "scheduleFireId", "s@1"));
        assertFalse(service.cancelInFlightTurn(null, "scheduleFireId", "s@1"));
        assertFalse(service.cancelInFlightTurn("conv", null, "s@1"));
        assertFalse(service.cancelInFlightTurn("conv", "scheduleFireId", null));
    }
}
