/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A queued turn whose caller has stopped waiting is dropped when it reaches the
 * front of the queue, before it reads or writes anything; a turn whose caller
 * still waits runs as before.
 */
@DisplayName("ConversationStepRunner — turns whose caller has gone")
class ConversationStepRunnerCallerGoneTest {

    private static final String ID = "6ac11c7a3dc075f0b3dbb8ec";

    private ConversationService service;
    private IConversationMemoryStore store;
    private IRuntime runtime;
    private ConversationStepRunner runner;
    private ConcurrentHashMap<String, IConversationMemory> inFlight;

    private static void setFinal(Object target, String name, Object value) throws Exception {
        Field field = ConversationService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        service = mock(ConversationService.class);
        setFinal(service, "conversationHitlService", mock(ConversationHitlService.class));
        setFinal(service, "contextLogger", mock(IContextLogger.class));
        store = mock(IConversationMemoryStore.class);
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        @SuppressWarnings("unchecked")
        ICache<String, ConversationState> stateCache = mock(ICache.class);
        runtime = mock(IRuntime.class);
        inFlight = new ConcurrentHashMap<>();
        runner = new ConversationStepRunner(service, store, mock(IConversationDescriptorStore.class), runtime, stateCache, inFlight, 60);
    }

    private static ConversationService.ProcessingTurn turnWhoseCallerGivesUpAt(Long epochMs) {
        var turn = ConversationService.ProcessingTurn.admit(new AtomicInteger(), new AtomicInteger(), 0);
        turn.callerGivesUpAt(epochMs);
        return turn;
    }

    /** Runs the turn; returns whether it was reported as skipped. */
    private boolean run(ConversationService.ProcessingTurn turn) {
        AtomicBoolean skipped = new AtomicBoolean();
        runner.runConversationStep(Environment.production, mock(IConversationMemory.class), ID, Map.of(), () -> null, null,
                memory -> skipped.set(true), null, turn);
        return skipped.get();
    }

    @Test
    @DisplayName("a caller who gave up: the turn is reported skipped, counted, and never reaches the store or the runtime")
    void callerGoneDropsTheTurnUnrun() throws Exception {
        var turn = turnWhoseCallerGivesUpAt(System.currentTimeMillis() - 1);

        assertTrue(run(turn), "the caller's handler must be told the turn was not run");
        assertTrue(turn.wasDroppedForCaller());
        verify(service).countTurnSkippedForCaller();
        verify(store, never()).getConversationState(ID);
        verify(runtime, never()).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("a caller who gives up while the turn is being prepared: dropped once registered, before it runs, and unregistered")
    void callerGoneDuringPreparationDropsTheTurnUnrun() throws Exception {
        long givesUpAt = System.currentTimeMillis() + 150;
        var turn = turnWhoseCallerGivesUpAt(givesUpAt);
        // The state read between dequeue and registration outlasts the caller's wait.
        when(store.getConversationState(ID)).thenAnswer(invocation -> {
            while (System.currentTimeMillis() <= givesUpAt) {
                Thread.sleep(20);
            }
            return ConversationState.READY;
        });

        assertTrue(run(turn), "the caller's handler must be told the turn was not run");
        assertTrue(turn.wasDroppedForCaller());
        verify(service).countTurnSkippedForCaller();
        verify(runtime, never()).submitCallable(any(), any(), any());
        assertTrue(inFlight.isEmpty(), "the dropped turn is unregistered");
    }

    @Test
    @DisplayName("a caller still waiting: the turn runs")
    void callerWaitingRunsTheTurn() throws Exception {
        var turn = turnWhoseCallerGivesUpAt(System.currentTimeMillis() + 60_000);

        assertFalse(run(turn));
        assertFalse(turn.wasDroppedForCaller());
        verify(service, never()).countTurnSkippedForCaller();
        verify(store).getConversationState(ID);
        verify(runtime).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("the turn knows when it is given up on: by the watchdog, or by its caller if that is earlier")
    void turnKnowsItsEnd() throws Exception {
        for (long callerWaitsMs : new long[]{20_000, 500_000}) {
            IConversationMemory memory = mock(IConversationMemory.class);
            long before = System.currentTimeMillis();
            runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, m -> {
            }, null, turnWhoseCallerGivesUpAt(before + callerWaitsMs));
            ArgumentCaptor<Long> end = ArgumentCaptor.forClass(Long.class);
            verify(memory).setTurnAbandonedAtEpochMs(end.capture());
            long expected = before + Math.min(callerWaitsMs, 60_000);
            if (callerWaitsMs < 60_000) {
                assertEquals(expected, end.getValue().longValue(), "the caller's own end, not a time counted from now");
            } else {
                assertTrue(end.getValue() >= expected && end.getValue() < expected + 10_000, end.getValue() - before + " ms");
            }
        }
    }

    @Test
    @DisplayName("no caller deadline (streams, schedules, groups): the turn runs however long it queued")
    void noCallerDeadlineRunsTheTurn() throws Exception {
        var turn = turnWhoseCallerGivesUpAt(null);

        assertFalse(run(turn));
        verify(runtime).submitCallable(any(), any(), any());
    }
}
