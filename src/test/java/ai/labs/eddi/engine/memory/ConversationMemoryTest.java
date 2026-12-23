/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.ConversationState;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * @author ginccc
 */
@DisplayName("ConversationMemory")
public class ConversationMemoryTest {
    private static ConversationMemory memory;

    @BeforeEach
    public void setUp() {
        memory = new ConversationMemory("", 0);
    }

    @Test
    @DisplayName("a cancel wakes every listener once and tells the event sink; abandon wakes them without telling it")
    public void cancelListenersAndAnnouncement() throws Exception {
        ConversationEventSink sink = mock(ConversationEventSink.class);
        memory.setEventSink(sink);
        var woken = new AtomicInteger();
        AutoCloseable subscription = memory.onCancel(woken::incrementAndGet);

        memory.setCancelled(true);
        memory.setCancelled(true);

        Assertions.assertTrue(memory.isCancelled());
        Assertions.assertEquals(1, woken.get(), "woken once, when the flag goes up");
        verify(sink, times(1)).onCancelRequested();

        // A listener registered after the cancel runs at once.
        var late = new AtomicInteger();
        memory.onCancel(late::incrementAndGet);
        Assertions.assertEquals(1, late.get());
        subscription.close();

        var abandoned = new ConversationMemory("", 0);
        ConversationEventSink abandonSink = mock(ConversationEventSink.class);
        abandoned.setEventSink(abandonSink);
        var abandonWoken = new AtomicInteger();
        abandoned.onCancel(abandonWoken::incrementAndGet);

        abandoned.abandon();

        Assertions.assertTrue(abandoned.isCancelled());
        Assertions.assertEquals(1, abandonWoken.get(), "a timed-out turn still stops its model call at once");
        // ... but its client is not told it was cancelled.
        verify(abandonSink, never()).onCancelRequested();
    }

    @Test
    @DisplayName("S2: a requested cancel is recorded, also when an abandon raised the flag first; an abandon alone is not a request")
    public void cancelRequestIsRecorded() {
        var abandoned = new ConversationMemory("", 0);
        abandoned.abandon();
        Assertions.assertTrue(abandoned.isCancelled());
        Assertions.assertFalse(abandoned.isCancelRequested(), "the watchdog's abandon is not the user's cancel");

        // The user's cancel arrives after the watchdog already raised the flag.
        ConversationEventSink sink = mock(ConversationEventSink.class);
        abandoned.setEventSink(sink);
        abandoned.setCancelled(true);
        Assertions.assertTrue(abandoned.isCancelRequested());
        verify(sink).onCancelRequested();

        // A cancel before the stream's sink was set is still readable at completion.
        var early = new ConversationMemory("", 0);
        early.setCancelled(true);
        Assertions.assertTrue(early.isCancelRequested());
    }

    @Test
    @DisplayName("S2: concurrent cancels wake each listener exactly once")
    public void concurrentRaiseWakesOnce() throws Exception {
        for (int round = 0; round < 50; round++) {
            var raced = new ConversationMemory("", 0);
            var woken = new AtomicInteger();
            raced.onCancel(woken::incrementAndGet);
            var start = new CountDownLatch(1);
            var threads = new ArrayList<Thread>();
            for (int t = 0; t < 8; t++) {
                boolean user = t % 2 == 0;
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (user) {
                        raced.setCancelled(true);
                    } else {
                        raced.abandon();
                    }
                }));
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            Assertions.assertEquals(1, woken.get());
            Assertions.assertTrue(raced.isCancelRequested(), "a user cancel among the racers is never lost");
        }
    }

    @Test
    public void testInitialization() {
        // assert
        Assertions.assertNotNull(memory.getCurrentStep());
        Assertions.assertEquals(0, memory.getPreviousSteps().size());
    }

    @Test
    public void testQueryOrder() {
        // setup
        IConversationMemory.IWritableConversationStep step1 = memory.getCurrentStep();
        IConversationMemory.IConversationStep step2 = memory.startNextStep();
        IConversationMemory.IConversationStep step3 = memory.startNextStep();

        // test
        IConversationMemory.IConversationStepStack steps = memory.getAllSteps();

        // assert
        Assertions.assertSame(step3, steps.get(0));
        Assertions.assertSame(step2, steps.get(1));
        Assertions.assertSame(step1, steps.get(2));
    }

    @Test
    public void testStartNextStep() {
        // setup
        IConversationMemory.IWritableConversationStep entry = memory.getCurrentStep();

        final Data<LinkedList<Object>> data = new Data<>("testkey", new LinkedList<>());
        entry.storeData(data);

        // test
        memory.startNextStep();

        // assert
        Assertions.assertEquals(2, memory.size());
        Assertions.assertEquals(1, memory.getPreviousSteps().size());
        Assertions.assertSame(entry, memory.getPreviousSteps().get(0));
    }

    @Test
    public void testUndo() {
        // setup
        IConversationMemory.IWritableConversationStep entry = memory.getCurrentStep();
        final Data<LinkedList<Object>> data = new Data<>("testkey", new LinkedList<>());
        entry.storeData(data);
        memory.startNextStep();

        // test
        memory.undoLastStep();

        // assert
        Assertions.assertEquals(1, memory.size());
        Assertions.assertTrue(memory.isRedoAvailable());
    }

    @Test
    public void testRedo() {
        // setup
        memory.startNextStep();

        IConversationMemory.IWritableConversationStep entry = memory.getCurrentStep();
        final Data<LinkedList<Object>> data = new Data<>("testkey", new LinkedList<>());
        entry.storeData(data);

        memory.undoLastStep();

        // test
        memory.redoLastStep();

        // assert
        Assertions.assertEquals(2, memory.size());
        Assertions.assertNotNull(memory.getCurrentStep().getData("testkey"));
        Assertions.assertFalse(memory.isRedoAvailable());

    }

    @Test
    public void testUndoThrowsWhenNoSteps() {
        Assertions.assertThrows(IllegalStateException.class, () -> memory.undoLastStep());
    }

    @Test
    public void testRedoThrowsWhenNoCache() {
        Assertions.assertThrows(IllegalStateException.class, () -> memory.redoLastStep());
    }

    @Test
    public void testConversationState() {
        memory.setConversationState(ConversationState.IN_PROGRESS);
        Assertions.assertEquals(ConversationState.IN_PROGRESS, memory.getConversationState());
    }

    @Test
    public void testUserIdAndConversationId() {
        var memoryFull = new ConversationMemory("conv-123", "agent-1", 5, "user-42");
        Assertions.assertEquals("conv-123", memoryFull.getConversationId());
        Assertions.assertEquals("agent-1", memoryFull.getAgentId());
        Assertions.assertEquals(5, memoryFull.getAgentVersion());
        Assertions.assertEquals("user-42", memoryFull.getUserId());
    }

    @Test
    public void testConversationOutputs() {
        // initial step has 1 output
        Assertions.assertEquals(1, memory.getConversationOutputs().size());

        memory.startNextStep();
        Assertions.assertEquals(2, memory.getConversationOutputs().size());
    }

    @Test
    public void testConversationProperties() {
        var props = memory.getConversationProperties();
        Assertions.assertNotNull(props);
    }

    @Test
    public void testRedoCache() {
        // Initially empty
        Assertions.assertTrue(memory.getRedoCache().isEmpty());

        memory.startNextStep();
        memory.undoLastStep();
        Assertions.assertFalse(memory.getRedoCache().isEmpty());
    }

    @Test
    public void testAllStepsIncludesCurrentStep() {
        Assertions.assertEquals(1, memory.getAllSteps().size());
        memory.startNextStep();
        Assertions.assertEquals(2, memory.getAllSteps().size());
    }

    @Test
    public void testIsUndoAvailable() {
        Assertions.assertFalse(memory.isUndoAvailable());
        memory.startNextStep();
        Assertions.assertTrue(memory.isUndoAvailable());
    }

    @Test
    public void testConversationStepStackLatestData() {
        memory.getCurrentStep().storeData(new Data<>("input", "hello"));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>("input", "world"));

        // getAllSteps searches most recent first
        var allSteps = memory.getAllSteps();
        IData<String> latest = allSteps.getLatestData("input");
        Assertions.assertNotNull(latest);
        Assertions.assertEquals("world", latest.getResult());
    }

    @Test
    public void testConversationStepStackGetByIndex() {
        memory.getCurrentStep().storeData(new Data<>("input", "first"));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>("input", "second"));

        var allSteps = memory.getAllSteps();
        // index 0 = most recent
        IData<String> mostRecent = allSteps.get(0).getData("input");
        Assertions.assertEquals("second", mostRecent.getResult());
    }

    @Test
    @DisplayName("startNextStep after undos: the new step inherits the whole redo cache's spend, its own and inherited")
    public void startNextStepCarriesTheDiscardedSpend() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.10));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.20));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_DISCARDED_COST, 0.05));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.30));
        memory.undoLastStep();
        memory.undoLastStep();

        memory.startNextStep();

        Assertions.assertTrue(memory.getRedoCache().isEmpty());
        Assertions.assertEquals(0.55, (Double) memory.getCurrentStep().getData(MemoryKeys.AUDIT_DISCARDED_COST).getResult(), 1e-12);
        Assertions.assertNull(memory.getCurrentStep().getData(MemoryKeys.AUDIT_COST), "the new turn's own cost starts empty");
    }

    @Test
    @DisplayName("startNextStep after an undo: the delegations the dropped step was charged for stay charged")
    public void startNextStepCarriesTheDelegationCharges() {
        memory.startNextStep();
        DelegationCharges.record(memory.getCurrentStep(), "one", 0.1);
        DelegationCharges.record(memory.getCurrentStep(), "two", 0.2);
        DelegationCharges.record(memory.getCurrentStep(), "one", 0.3);
        memory.undoLastStep();
        Assertions.assertEquals(Map.of("one", 0.3, "two", 0.2), DelegationCharges.of(memory), "undone, still charged");

        memory.startNextStep();

        Assertions.assertEquals(Map.of("one", 0.3, "two", 0.2), DelegationCharges.of(memory));
    }

    @Test
    @DisplayName("startNextStep with an empty redo cache writes no spend record")
    public void startNextStepWithoutRedoWritesNothing() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.10));
        memory.startNextStep();
        Assertions.assertNull(memory.getCurrentStep().getData(MemoryKeys.AUDIT_DISCARDED_COST));
    }

    @Test
    @DisplayName("undo and redo move the pending tenant charge onto the step that becomes current — 0.0 included")
    public void undoAndRedoCarryThePendingCharge() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.50));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.0)); // recovered

        memory.undoLastStep();
        Assertions.assertEquals(0.0, (Double) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_COST).getResult(),
                "the recovery must shadow the older 0.50, or a rerun charges it twice");

        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.40)); // a rerun's outage
        memory.redoLastStep();
        Assertions.assertEquals(0.40, (Double) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_COST).getResult(),
                "the redone step owes the newer charge, not its own older 0.0");
    }

    @Test
    @DisplayName("undo and redo carry the pending charge's attribution with it, a zero marker included")
    public void undoAndRedoCarryThePendingAttribution() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.50));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND,
                Map.of("unpricedCalls", 2L, "inputTokens", 100L, "outputTokens", 40L)));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.0));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND,
                Map.of("unpricedCalls", 0L, "inputTokens", 0L, "outputTokens", 0L)));

        memory.undoLastStep();
        Assertions.assertEquals(0L, ((Map<?, ?>) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_SPEND).getResult())
                .get("inputTokens"), "the recovery's zero marker must shadow the older attribution");

        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.40));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND,
                Map.of("unpricedCalls", 1L, "inputTokens", 7L, "outputTokens", 3L)));
        memory.redoLastStep();
        Assertions.assertEquals(7L, ((Map<?, ?>) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_SPEND).getResult())
                .get("inputTokens"));
    }

    @Test
    @DisplayName("undo of a step with no pending charge leaves the restored step's own value alone")
    public void undoWithoutPendingChangesNothing() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.0));
        memory.startNextStep();
        memory.undoLastStep();
        Assertions.assertEquals(0.0, (Double) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_COST).getResult());

        memory.startNextStep();
        memory.undoLastStep();
        Assertions.assertEquals(0.0, (Double) memory.getCurrentStep().getData(MemoryKeys.AUDIT_PENDING_COST).getResult());
    }

    /**
     * A timed-out fire's stop and the commit of a pause are ordered by one
     * compare-and-set: whichever comes first wins, and the loser has no effect.
     */
    @Test
    @DisplayName("scheduled stop vs pause commit: a stop after the commit began is refused, one before it cancels the turn")
    void scheduledStopIsOrderedAgainstThePauseCommit() {
        var committing = new ConversationMemory("conv-a", "agent-1", 1, "user-1");
        Assertions.assertTrue(committing.closeToScheduledStop());
        Assertions.assertFalse(committing.requestScheduledStop(), "the pause is being committed: the stop must not withdraw it");
        Assertions.assertFalse(committing.isCancelled());
        Assertions.assertTrue(committing.closeToScheduledStop(), "closing is idempotent");

        var stopped = new ConversationMemory("conv-b", "agent-1", 1, "user-1");
        Assertions.assertTrue(stopped.requestScheduledStop());
        Assertions.assertTrue(stopped.isCancelled());
        Assertions.assertFalse(stopped.closeToScheduledStop(), "the stop came first: no pause may be committed");

        var explicit = new ConversationMemory("conv-c", "agent-1", 1, "user-1");
        Assertions.assertTrue(explicit.closeToScheduledStop());
        explicit.setCancelled(true);
        Assertions.assertTrue(explicit.isCancelled(), "an explicit cancel is not gated");
    }
}
