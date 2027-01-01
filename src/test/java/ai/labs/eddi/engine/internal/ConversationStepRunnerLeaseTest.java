/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.DeadLetterEntry;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How a turn that runs under a cluster lease is wired: its memory carries the
 * lease's fencing token (so the stores refuse a stale write), the fence is
 * raised when the turn starts, and losing the lease cancels it. No other test
 * drives {@code runConversationStep} with a lease; the stores' own tests only
 * prove that a token, once set, is enforced.
 */
@DisplayName("ConversationStepRunner under a cluster lease")
class ConversationStepRunnerLeaseTest {

    private static final String ID = "6ac11c7a3dc075f0b3dbb8eb";

    /** A lease whose lost-callbacks the test can fire. */
    private static final class TestLease implements LeaseHandle {
        private volatile Long fence;
        final List<Runnable> lostCallbacks = new CopyOnWriteArrayList<>();
        volatile boolean lost;
        /** What the lease bucket answers when asked whether the lease is current. */
        volatile boolean confirmed = true;
        final AtomicInteger confirmations = new AtomicInteger();

        TestLease(Long fence) {
            this.fence = fence;
        }

        @Override
        public String key() {
            return "c." + ID;
        }

        @Override
        public String conversationId() {
            return ID;
        }

        @Override
        public Long fence() {
            return fence;
        }

        @Override
        public boolean isLost() {
            return lost;
        }

        @Override
        public void onLost(Runnable callback) {
            lostCallbacks.add(callback);
        }

        @Override
        public boolean confirmHeld() {
            confirmations.incrementAndGet();
            return confirmed;
        }

        @Override
        public void liftFence(long lifted) {
            if (lifted > fence) {
                fence = lifted;
            }
        }

        private volatile Long established;

        @Override
        public boolean fenceEstablished() {
            return established != null && established.equals(fence);
        }

        @Override
        public void establishFence() {
            established = fence;
        }
    }

    private IConversationMemoryStore store;
    private IConversationMemory memory;
    private IRuntime runtime;
    private ConversationStepRunner runner;

    private static void setFinal(Object target, String name, Object value) throws Exception {
        Field field = ConversationService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        ConversationService service = mock(ConversationService.class);
        setFinal(service, "conversationHitlService", mock(ConversationHitlService.class));
        setFinal(service, "contextLogger", mock(IContextLogger.class));
        store = mock(IConversationMemoryStore.class);
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        memory = mock(IConversationMemory.class);
        // Mockito's default for a Set is empty, which would read as "a ceiling".
        when(memory.getToolCeiling()).thenReturn(null);
        @SuppressWarnings("unchecked")
        ICache<String, ConversationState> stateCache = mock(ICache.class);
        runtime = mock(IRuntime.class);
        runner = new ConversationStepRunner(service, store, mock(IConversationDescriptorStore.class), runtime, stateCache,
                new ConcurrentHashMap<>(), 60);
    }

    private void runTurn(LeaseHandle lease) {
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, m -> {
        }, lease);
    }

    @Test
    @DisplayName("the turn's memory carries the lease's fencing token and the fence is raised")
    void turnCarriesTheToken() throws Exception {
        runTurn(new TestLease(42L));
        verify(memory).setFenceToken(42L);
        verify(store).raiseFence(ID, 42L);
    }

    // Stream-leader failover (CI run 43971937053): the old KV_EDDI_LEASES leader
    // acknowledged lease writes at sequences its successor never had, and the
    // successor handed them out again. A lease from the lost range raised the
    // conversation's fence to 278765; every lease after it got a lower revision
    // (278348, 278352, ...), its raise was a silent no-op, the turn ran, and its
    // write was refused after the reply had gone out as 200 — 118 turns lost.
    @Test
    @DisplayName("failover: a current lease whose revision is below a fence from a lost revision range lifts it and runs")
    void leaseBelowALostRangeLiftsTheFence() throws Exception {
        when(store.raiseFence(ID, 278352L)).thenReturn(278765L);
        when(store.liftFence(ID, 278765L, 278766L)).thenReturn(true);
        TestLease lease = new TestLease(278352L);

        runTurn(lease);

        assertEquals(1, lease.confirmations.get(), "the lease bucket is asked whether this lease is still current");
        InOrder order = inOrder(store);
        order.verify(store).raiseFence(ID, 278352L);
        order.verify(store).liftFence(ID, 278765L, 278766L);
        order.verify(store).getStateAndRevision(ID);
        assertEquals(278766L, lease.fence(), "every later write under the lease carries the lifted fence");
        verify(memory).setFenceToken(278766L);
        verify(runtime).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("failover: the next lease of the same range lifts again, one above the last lift")
    void successiveLeasesInTheLostRangeEachLift() throws Exception {
        when(store.raiseFence(ID, 278359L)).thenReturn(278766L);
        when(store.liftFence(ID, 278766L, 278767L)).thenReturn(true);
        TestLease lease = new TestLease(278359L);

        runTurn(lease);

        verify(memory).setFenceToken(278767L);
        verify(runtime).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("a raise that did not take, on a lease the bucket no longer confirms, is answered busy and never run")
    void higherFenceOnAnUnconfirmedLeaseAnswersBusy() throws Exception {
        when(store.raiseFence(ID, 42L)).thenReturn(57L); // a newer holder started
        TestLease lease = new TestLease(42L);
        lease.confirmed = false;
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();

        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, lease);

        assertEquals(List.of(memory), skipped, "answered busy (409 + Retry-After), never a 200 for a write that cannot land");
        verify(memory).setConversationState(ConversationState.IN_PROGRESS);
        verify(store, never()).liftFence(anyString(), anyLong(), anyLong());
        verify(runtime, never()).submitCallable(any(), any(), any());
        verify(memory, never()).setFenceToken(any());
        assertEquals(42L, lease.fence());
    }

    @Test
    @DisplayName("a lift that loses its compare-and-set (another holder moved the fence) is answered busy")
    void liftThatLosesItsCasAnswersBusy() throws Exception {
        when(store.raiseFence(ID, 42L)).thenReturn(57L);
        when(store.liftFence(ID, 57L, 58L)).thenReturn(false);
        TestLease lease = new TestLease(42L);
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();

        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, lease);

        assertEquals(List.of(memory), skipped);
        verify(runtime, never()).submitCallable(any(), any(), any());
        assertEquals(42L, lease.fence(), "the lease keeps its own fence when the lift did not land");
    }

    @Test
    @DisplayName("a raise that moved the fence asks nobody and lifts nothing")
    void raiseThatMovedTheFenceNeedsNoConfirmation() throws Exception {
        when(store.raiseFence(ID, 42L)).thenReturn(7L);
        TestLease lease = new TestLease(42L);

        runTurn(lease);

        assertEquals(0, lease.confirmations.get());
        verify(store, never()).liftFence(anyString(), anyLong(), anyLong());
        verify(memory).setFenceToken(42L);
        assertTrue(lease.fenceEstablished());
    }

    @Test
    @DisplayName("a turn handed the same lease raises its own fence again: equal, established, no confirmation")
    void handedOverTurnReusesItsOwnFence() throws Exception {
        TestLease lease = new TestLease(42L);
        when(store.raiseFence(ID, 42L)).thenReturn(7L, 42L); // the first turn moved it; the second meets its own

        runTurn(lease);
        runTurn(lease);

        assertEquals(0, lease.confirmations.get());
        verify(store, never()).liftFence(anyString(), anyLong(), anyLong());
        verify(runtime, times(2)).submitCallable(any(), any(), any());
    }

    // CodeRabbit on #1449: fences are numbers, not identities. Lease A lifts the
    // fence to 58; the bucket's sequence later reaches 58 and hands it to lease B.
    // Before this, B's raise met an equal fence and "took", and both A and B could
    // write with 58 (the stores admit any token at or above the stored fence).
    @Test
    @DisplayName("a lease whose revision equals a fence another holder put there lifts it, fencing that holder out")
    void equalFenceFromAnotherHolderIsLifted() throws Exception {
        when(store.raiseFence(ID, 57L)).thenReturn(57L + 9); // A meets a fence from the lost range ...
        when(store.liftFence(ID, 66L, 67L)).thenReturn(true);
        TestLease a = new TestLease(57L);
        runTurn(a);
        assertEquals(67L, a.fence());

        when(store.raiseFence(ID, 67L)).thenReturn(67L); // ... and B's revision is A's lifted value
        when(store.liftFence(ID, 67L, 68L)).thenReturn(true);
        TestLease b = new TestLease(67L);
        runTurn(b);

        assertEquals(1, b.confirmations.get(), "an equal fence B did not put there is not B's");
        verify(store).liftFence(ID, 67L, 68L);
        assertEquals(68L, b.fence(), "B writes with a value A does not carry");
        verify(memory).setFenceToken(68L);

        // A's next turn (handed the lease) now meets 68 and is no longer the holder
        when(store.raiseFence(ID, 67L)).thenReturn(68L);
        a.confirmed = false;
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, a);
        assertEquals(List.of(memory), skipped, "A is answered busy instead of writing with 67");
    }

    @Test
    @DisplayName("an equal fence on a lease the bucket no longer confirms is answered busy")
    void equalFenceOnAnUnconfirmedLeaseAnswersBusy() throws Exception {
        when(store.raiseFence(ID, 42L)).thenReturn(42L);
        TestLease lease = new TestLease(42L);
        lease.confirmed = false;
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();

        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, lease);

        assertEquals(List.of(memory), skipped);
        verify(runtime, never()).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("losing the lease cancels the running turn")
    void lostLeaseCancelsTheTurn() {
        TestLease lease = new TestLease(42L);
        runTurn(lease);
        assertEquals(1, lease.lostCallbacks.size());
        lease.lostCallbacks.forEach(Runnable::run);
        verify(memory).abandon();
    }

    @SuppressWarnings("unchecked")
    private IRuntime.IFinishedExecution<Void> completion() {
        ArgumentCaptor<IRuntime.IFinishedExecution<Void>> captor = ArgumentCaptor.forClass(IRuntime.IFinishedExecution.class);
        verify(runtime).submitCallable(any(), captor.capture(), any());
        return captor.getValue();
    }

    @Test
    @DisplayName("a turn cancelled because its lease was lost does not stamp a state on the conversation")
    void lostLeaseTurnLeavesTheStateAlone() throws Exception {
        TestLease lease = new TestLease(42L);
        runTurn(lease);
        lease.lostCallbacks.forEach(Runnable::run);
        when(memory.isCancelled()).thenReturn(true);
        completion().onComplete(null);
        verify(store, never()).compareAndSetState(anyString(), any(), any());
    }

    @Test
    @DisplayName("a turn cancelled by an operator still marks the conversation interrupted")
    void operatorCancelStillInterrupts() throws Exception {
        runTurn(new TestLease(42L));
        when(memory.isCancelled()).thenReturn(true);
        completion().onComplete(null);
        verify(store).compareAndSetState(ID, ConversationState.READY, ConversationState.EXECUTION_INTERRUPTED);
    }

    // Replaces raiseFailureDoesNotStopTheTurn, which enshrined A3: a turn that
    // could
    // not raise the fence ran anyway, so a predecessor still writing could
    // interleave.
    @Test
    @DisplayName("A3: a turn that cannot raise the fence does not run; it is answered busy and its input is not consumed")
    void raiseFailureAnswersBusy() throws Exception {
        doThrow(new IllegalStateException("db down")).when(store).raiseFence(anyString(), anyLong());
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, new TestLease(42L));
        assertEquals(List.of(memory), skipped, "the caller is answered through the skip notifier");
        verify(memory).setConversationState(ConversationState.IN_PROGRESS);
        verify(runtime, never()).submitCallable(any(), any(), any());
        verify(store, never()).getStateAndRevision(anyString());
        verify(store, never()).getConversationState(anyString());
    }

    @Test
    @DisplayName("A3: the fence is raised before the turn reads the conversation's state, revision or snapshot")
    void fenceIsRaisedBeforeAnyRead() throws Exception {
        runTurn(new TestLease(42L));
        InOrder order = inOrder(store);
        order.verify(store).raiseFence(ID, 42L);
        order.verify(store).getStateAndRevision(ID);
    }

    @Test
    @DisplayName("RT-2: a turn the runtime refuses to start is answered busy instead of escaping to the coordinator")
    void runtimeRefusalAnswersBusy() throws Exception {
        when(runtime.submitCallable(any(), any(), any())).thenThrow(new RejectedExecutionException("pool saturated"));
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();

        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, null);
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, new TestLease(42L));

        assertEquals(List.of(memory, memory), skipped, "single node and cluster: the caller is answered through the skip notifier");
        verify(memory, times(2)).setConversationState(ConversationState.IN_PROGRESS);
        assertEquals(0, runner.abandonedTurnsRunning.get(), "a body that never started is not counted as still running");
    }

    @Test
    @DisplayName("F2: a turn the runtime refuses keeps the remembered fence for the queued turn that still needs it")
    void refusedTurnDoesNotConsumeTheRaisedFence() throws Exception {
        IConversationMemory abandoned = mock(IConversationMemory.class);
        when(abandoned.getFenceToken()).thenReturn(4L);
        runner.fenceAbandonedWrite(ID, abandoned);
        when(memory.getStoredFence()).thenReturn(3L);
        when(runtime.submitCallable(any(), any(), any())).thenThrow(new RejectedExecutionException("pool saturated"));

        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, m -> {
        }, null);

        assertEquals(5L, runner.rememberedFence(ID), "the refused turn did not run, the entry stays for the next one");
    }

    @Test
    @DisplayName("A1/A3: a turn whose lease is already lost when it starts does not run and does not raise the fence")
    void lostBeforeStartAnswersBusy() throws Exception {
        TestLease lease = new TestLease(42L);
        lease.lost = true;
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, lease);
        assertEquals(1, skipped.size());
        verify(store, never()).raiseFence(anyString(), anyLong());
        verify(runtime, never()).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("A1: a turn whose lease goes while the fence is raised does not run")
    void lostDuringRaiseAnswersBusy() throws Exception {
        TestLease lease = new TestLease(42L);
        doAnswer(inv -> {
            lease.lost = true;
            return 0L;
        }).when(store).raiseFence(ID, 42L);
        List<IConversationMemory> skipped = new CopyOnWriteArrayList<>();
        runner.runConversationStep(Environment.production, memory, ID, Map.of(), () -> null, null, skipped::add, lease);
        assertEquals(1, skipped.size());
        verify(runtime, never()).submitCallable(any(), any(), any());
    }

    @Test
    @DisplayName("A1: the turn's memory asks the lease itself, so a lease lost before its callback fires still stops the turn")
    void memoryReadsTheLeaseItself() throws Exception {
        TestLease lease = new TestLease(42L);
        runTurn(lease);
        ArgumentCaptor<BooleanSupplier> check = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(memory).setLeaseLostCheck(check.capture());
        assertFalse(check.getValue().getAsBoolean());
        lease.lost = true;
        assertTrue(check.getValue().getAsBoolean());
    }

    @Test
    @DisplayName("A1: a lease lost without its callback is still discarded as lease-lost, never stamped EXECUTION_INTERRUPTED")
    void leaseLostWithoutCallbackLeavesTheStateAlone() throws Exception {
        runTurn(new TestLease(42L));
        when(memory.isCancelled()).thenReturn(true);
        when(memory.isLeaseLost()).thenReturn(true);
        completion().onComplete(null);
        verify(store, never()).compareAndSetState(anyString(), any(), any());
    }

    @Test
    @DisplayName("without a lease (single node) the turn writes with the loaded fence as its token, and nothing is raised")
    void noLeaseNoFence() throws Exception {
        runTurn(null);
        // F2: the token of the document it loaded (none stored: 0), so a write the
        // watchdog abandons can be fenced off; the happy path costs no store call.
        verify(memory).setFenceToken(0L);
        verify(store, never()).raiseFence(anyString(), anyLong());
    }

    @Test
    @DisplayName("F2: a fence raised over an abandoned write is kept (highest wins) and used by every queued turn until it expires")
    void raisedFenceIsUsedByQueuedTurns() throws Exception {
        IConversationMemory abandoned = mock(IConversationMemory.class);
        when(abandoned.getFenceToken()).thenReturn(4L);
        runner.fenceAbandonedWrite(ID, abandoned);
        verify(store).raiseFence(ID, 5L);
        when(abandoned.getFenceToken()).thenReturn(1L);
        runner.fenceAbandonedWrite(ID, abandoned);
        assertEquals(5L, runner.rememberedFence(ID), "merge keeps the highest raised fence");

        // The next turn was loaded before the raise (its stored fence is older).
        when(memory.getStoredFence()).thenReturn(3L);
        runTurn(null);

        // A second turn queued before the raise: the first one wrote nothing (the
        // revision
        // is unchanged), so this one is not reloaded and still needs the remembered
        // fence.
        runTurn(null);

        verify(memory, times(2)).setFenceToken(5L);
        assertEquals(5L, runner.rememberedFence(ID), "kept until retention expires it");
    }

    @Test
    @DisplayName("F2: a queued turn writes with the fence the store holds, even when this node no longer remembers the raise")
    void storedFenceIsUsedWithoutARememberedRaise() throws Exception {
        // Loaded before the raise; the remembered entry was evicted or expired.
        when(memory.getStoredFence()).thenReturn(3L);
        when(store.getStateAndRevision(ID)).thenReturn(new IConversationMemoryStore.StateAndRevision(ConversationState.READY, null, 7L));
        assertNull(runner.rememberedFence(ID));

        runTurn(null);

        verify(memory).setFenceToken(7L);
    }

    @Test
    @DisplayName("F2: raised fences are remembered for 25 watchdog periods, at least ten minutes")
    void raisedFenceRetentionFollowsTheWatchdog() {
        assertEquals(Duration.ofMinutes(25), ConversationStepRunner.raisedFenceRetention(60));
        assertEquals(Duration.ofMinutes(10), ConversationStepRunner.raisedFenceRetention(10));
        assertEquals(Duration.ofMinutes(10), ConversationStepRunner.raisedFenceRetention(0));
    }

    @Test
    @DisplayName("an unfenced lease (degraded mode) is not fenced either")
    void unfencedLeaseNoFence() throws Exception {
        runTurn(new TestLease(null));
        verify(memory, never()).setFenceToken(any());
        verify(store, never()).raiseFence(anyString(), anyLong());
    }

    private static ConversationService describingService() throws Exception {
        ConversationService service = mock(ConversationService.class, CALLS_REAL_METHODS);
        setFinal(service, "captureDeadLetterInput", true);
        return service;
    }

    /**
     * An agent that does, or does not, carry a {@code scope: secret} instruction.
     */
    private static IAgent agentExpectingSecrets(boolean expectsSecrets) {
        IAgent agent = mock(IAgent.class);
        when(agent.hasSecretPropertyInstructions()).thenReturn(expectsSecrets);
        return agent;
    }

    @Test
    @DisplayName("a dead letter of a secretInput turn records neither the input nor its context, and is not replayable")
    void secretInputNeverReachesADeadLetter() throws Exception {
        ConversationService service = describingService();
        IAgent plainAgent = agentExpectingSecrets(false);
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");

        var secret = new InputData("my-password", Map.of("secretInput", new Context(Context.ContextType.string, "true")));
        Map<String, Object> turn = service.describeTurn(Environment.production, turnMemory, ID, secret, false, plainAgent);
        assertFalse(turn.containsKey("input"), "the secret must not be kept");
        assertFalse(turn.containsKey("context"));
        assertEquals(true, turn.get("secretInput"));
        assertFalse(new DeadLetterEntry("1", ID, "e", 1, "{}", turn).isReplayable());

        var plain = new InputData("hello", Map.of("lang", new Context(Context.ContextType.string, "en")));
        Map<String, Object> plainTurn = service.describeTurn(Environment.production, turnMemory, ID, plain, false, plainAgent);
        assertEquals("hello", plainTurn.get("input"), "an ordinary turn keeps its input for replay");
        assertTrue(new DeadLetterEntry("2", ID, "e", 1, "{}", plainTurn).isReplayable());
    }

    // L6 (security review 2026-10-15): the capture runs before the pipeline, so the
    // scope: secret scrub cannot have happened — the describe step must stand in.

    @Test
    @DisplayName("a turn for an agent with a scope: secret instruction is recorded as secretInput even without the client flag")
    void agentWithSecretInstructionsIsNeverCaptured() throws Exception {
        ConversationService service = describingService();
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");
        when(turnMemory.getAgentVersion()).thenReturn(3);

        var unflagged = new InputData("hunter2", Map.of("lang", new Context(Context.ContextType.string, "en")));
        Map<String, Object> turn = service.describeTurn(Environment.production, turnMemory, ID, unflagged, false,
                agentExpectingSecrets(true));

        assertFalse(turn.containsKey("input"), "the agent expects secrets: the input must not be kept");
        assertFalse(turn.containsKey("context"));
        assertEquals(true, turn.get("secretInput"));
        assertFalse(new DeadLetterEntry("3", ID, "e", 1, "{}", turn).isReplayable());
    }

    @Test
    @DisplayName("a dead letter records the email origin the turn runs under, from its context or from the stored conversation")
    void deadLetterRecordsOrigin() throws Exception {
        ConversationService service = describingService();
        IAgent plainAgent = agentExpectingSecrets(false);
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");
        var tainted = new InputData("hello", Map.of("turnOrigin", new Context(Context.ContextType.string, TurnOrigin.EMAIL)));

        assertEquals(TurnOrigin.EMAIL, service.describeTurn(Environment.production, turnMemory, ID, tainted, false, plainAgent).get("origin"));
        assertFalse(service.describeTurn(Environment.production, turnMemory, ID, new InputData("hello", Map.of()), false, plainAgent)
                .containsKey("origin"));
        when(turnMemory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
        assertEquals(TurnOrigin.EMAIL,
                service.describeTurn(Environment.production, turnMemory, ID, new InputData("hello", Map.of()), false, plainAgent).get("origin"));
    }

    @Test
    @DisplayName("a dead letter records that its turn runs with credentials withheld, and nothing otherwise")
    void deadLetterRecordsWithholding() throws Exception {
        ConversationService service = describingService();
        IAgent plainAgent = agentExpectingSecrets(false);
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");
        var hello = new InputData("hello", Map.of());

        assertEquals(true, CallerIdentityContext.withCredentialsWithheldIf(true,
                () -> service.describeTurn(Environment.production, turnMemory, ID, hello, false, plainAgent).get("credentialsWithheld")));
        assertFalse(service.describeTurn(Environment.production, turnMemory, ID, hello, false, plainAgent).containsKey("credentialsWithheld"));
    }

    @Test
    @DisplayName("a turn without a resolved agent is treated as one that expects secrets")
    void unresolvedAgentFailsClosed() throws Exception {
        ConversationService service = describingService();
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");

        Map<String, Object> turn = service.describeTurn(Environment.production, turnMemory, ID, new InputData("hello", Map.of()), false,
                null);

        assertFalse(turn.containsKey("input"));
        assertEquals(true, turn.get("secretInput"));
    }

    @Test
    @DisplayName("a captured input and its string context values pass through the secret redaction filter")
    void capturedInputIsRedacted() throws Exception {
        ConversationService service = describingService();
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");
        var original = new Context(Context.ContextType.string, "Bearer sk-abcdefghijklmnopqrstuvwxyz0123456789");
        var input = new InputData("my key is api_key=sk-abcdefghijklmnopqrstuvwxyz0123456789 ok",
                Map.of("auth", original, "lang", new Context(Context.ContextType.string, "en")));

        Map<String, Object> turn = service.describeTurn(Environment.production, turnMemory, ID, input, false,
                agentExpectingSecrets(false));

        String captured = (String) turn.get("input");
        assertFalse(captured.contains("sk-abcdefghijklmnopqrstuvwxyz0123456789"), "the credential must be masked: " + captured);
        assertTrue(captured.startsWith("my key is"), "the rest of the input is kept for replay: " + captured);
        @SuppressWarnings("unchecked")
        Map<String, Context> context = (Map<String, Context>) turn.get("context");
        assertFalse(String.valueOf(context.get("auth").getValue()).contains("abcdefghijklmnopqrstuvwxyz0123456789"));
        assertEquals("Bearer sk-abcdefghijklmnopqrstuvwxyz0123456789", original.getValue(), "the live turn's context is not rewritten");
        assertEquals("en", context.get("lang").getValue());
        assertTrue(new DeadLetterEntry("4", ID, "e", 1, "{}", turn).isReplayable());
    }

    @Test
    @DisplayName("a context entry marked secret, or under a credential-named key, is dropped; structured values are redacted inside")
    void sensitiveContextEntriesAreDroppedOrRedactedInside() throws Exception {
        ConversationService service = describingService();
        IConversationMemory turnMemory = mock(IConversationMemory.class);
        when(turnMemory.getAgentId()).thenReturn("agent1");
        var flagged = new Context(Context.ContextType.string, "plain-looking-but-flagged");
        flagged.setSecret(true);
        var nested = new Context(Context.ContextType.object, Map.of(
                "password", "correct horse battery staple",
                "note", "token=sk-abcdefghijklmnopqrstuvwxyz0123456789 ok",
                "items", List.of("fine", "api_key=sk-abcdefghijklmnopqrstuvwxyz0123456789")));
        var input = new InputData("hello", Map.of(
                "flagged", flagged,
                "password", new Context(Context.ContextType.string, "hunter2hunter2"),
                "profile", nested,
                "lang", new Context(Context.ContextType.string, "en")));

        Map<String, Object> turn = service.describeTurn(Environment.production, turnMemory, ID, input, false, agentExpectingSecrets(false));

        @SuppressWarnings("unchecked")
        Map<String, Context> context = (Map<String, Context>) turn.get("context");
        assertFalse(context.containsKey("flagged"), "an entry the client marked secret is not captured");
        assertFalse(context.containsKey("password"), "an entry under a credential-named key is not captured");
        assertEquals("en", context.get("lang").getValue());
        String profile = String.valueOf(context.get("profile").getValue());
        assertFalse(profile.contains("correct horse"), "a credential-named key inside an object value is masked: " + profile);
        assertFalse(profile.contains("abcdefghijklmnopqrstuvwxyz0123456789"), "string leaves inside an object value are redacted: " + profile);
        assertTrue(profile.contains("fine"), "ordinary leaves are kept: " + profile);
        @SuppressWarnings("unchecked")
        Map<String, Object> original = (Map<String, Object>) nested.getValue();
        assertEquals("correct horse battery staple", original.get("password"), "the live turn's context is not rewritten");
    }
    private ConversationService.ProcessingTurn processingTurn() throws Exception {
        Constructor<ConversationService.ProcessingTurn> ctor = ConversationService.ProcessingTurn.class.getDeclaredConstructor(AtomicInteger.class);
        ctor.setAccessible(true);
        return ctor.newInstance(new AtomicInteger());
    }

    @Test
    @DisplayName("a turn stopped by a lost lease is dead-lettered: the task fails with reason lease-lost, the fence and the input")
    void leaseLostTurnIsDeadLettered() throws Exception {
        ConversationService service = mock(ConversationService.class);
        setFinal(service, "conversationHitlService", mock(ConversationHitlService.class));
        setFinal(service, "contextLogger", mock(IContextLogger.class));
        setFinal(service, "callerIdentityContext", new CallerIdentityContext(null, null));
        @SuppressWarnings("unchecked")
        ICache<String, ConversationState> stateCache = mock(ICache.class);
        var turnRunner = new ConversationStepRunner(service, store, mock(IConversationDescriptorStore.class), runtime, stateCache,
                new ConcurrentHashMap<>(), 60);
        TestLease lease = new TestLease(42L);
        when(memory.getFenceToken()).thenReturn(42L);
        doAnswer(inv -> {
            // The lease goes while the pipeline runs; the pipeline stops at its next task
            // boundary.
            lease.lostCallbacks.forEach(Runnable::run);
            when(memory.isCancelled()).thenReturn(true);
            IRuntime.IFinishedExecution<Void> done = inv.getArgument(1);
            done.onComplete(null);
            return CompletableFuture.completedFuture(null);
        }).when(runtime).submitCallable(any(), any(), any());

        var task = (ConversationStepRunner.TurnTask) turnRunner.processConversationStep(Environment.production, memory, ID, Map.of(),
                m -> () -> null, false, m -> {
                }, processingTurn(), Map.of("input", "hello", "agentId", "agent1"));
        task.bindLease(lease);

        var lost = assertThrows(ConversationStepRunner.TurnLeaseLostException.class, task::call,
                "a lease-lost turn must reach the coordinator as a failure, or it vanishes without a trace");
        assertTrue(lost.getMessage().startsWith("lease-lost"));
        Map<String, Object> deadLetter = task.describe();
        assertEquals("lease-lost", deadLetter.get("reason"));
        assertEquals(42L, deadLetter.get("fence"));
        assertEquals("hello", deadLetter.get("input"), "replayable: the input travels with it");
        verify(store, never()).compareAndSetState(anyString(), any(), any());
        verify(store, never()).storeConversationMemorySnapshot(any());
    }

    @Test
    @DisplayName("A9: a turn the runtime refused after its lease was granted is answered busy, and its dead letter cannot be replayed")
    void refusedAfterLeaseIsNotReplayable() throws Exception {
        ConversationService service = mock(ConversationService.class);
        setFinal(service, "conversationHitlService", mock(ConversationHitlService.class));
        setFinal(service, "contextLogger", mock(IContextLogger.class));
        setFinal(service, "callerIdentityContext", new CallerIdentityContext(null, null));
        @SuppressWarnings("unchecked")
        ICache<String, ConversationState> stateCache = mock(ICache.class);
        var turnRunner = new ConversationStepRunner(service, store, mock(IConversationDescriptorStore.class), runtime, stateCache,
                new ConcurrentHashMap<>(), 60);
        List<IConversationMemory> answered = new CopyOnWriteArrayList<>();
        var task = (ConversationStepRunner.TurnTask) turnRunner.processConversationStep(Environment.production, memory, ID, Map.of(),
                m -> () -> null, false, answered::add, processingTurn(), Map.of("input", "hello", "agentId", "agent1"));
        task.bindLease(new TestLease(42L));

        // the coordinator dead-letters it first (describe), then tells it it was
        // dropped
        Map<String, Object> deadLetter = task.describe();
        assertFalse(new DeadLetterEntry("1", ID, "refused", 1, null, deadLetter).isReplayable(),
                "a replay on top of the caller's retry would run the turn twice");
        assertEquals(DeadLetterEntry.NOT_REPLAYABLE_ANSWERED_RETRY,
                new DeadLetterEntry("1", ID, "refused", 1, null, deadLetter).notReplayableReason());
        task.onDiscarded(new RejectedExecutionException("runtime full"));
        assertEquals(List.of(memory), answered);
        verify(memory).setConversationState(ConversationState.IN_PROGRESS);
    }

    @Test
    @DisplayName("the caller of a lease-lost turn is told it was not processed; an operator cancel is answered as before")
    void leaseLostTurnIsNotAnsweredAsDone() throws Exception {
        ConversationService service = mock(ConversationService.class, CALLS_REAL_METHODS);
        setFinal(service, "conversationStepRunner", runner);
        when(memory.isCancelled()).thenReturn(true);

        var operatorCancel = new SimpleConversationMemorySnapshot();
        operatorCancel.setConversationState(ConversationState.READY);
        TestLease lease = new TestLease(42L);
        runTurn(lease);
        assertFalse(service.stoppedByLeaseLoss(ID, memory, operatorCancel), "a cancel that is not a lease loss keeps its reply");
        assertEquals(ConversationState.READY, operatorCancel.getConversationState());

        lease.lostCallbacks.forEach(Runnable::run);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        assertTrue(service.stoppedByLeaseLoss(ID, memory, snapshot));
        assertEquals(ConversationState.IN_PROGRESS, snapshot.getConversationState(), "answered as busy (409 + Retry-After), not as done");
    }
}
