/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.event.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The paused-only cancel an approver gets (L9 of the 2026-10-15 security
 * review): one compare-and-set on {@code AWAITING_HUMAN}, and nothing else.
 */
@SuppressWarnings("unchecked")
class ConversationHitlServiceCancelTest {

    private static final String ID = "conv-1";

    private ConversationService conversationService;
    private IConversationMemoryStore store;
    private ConcurrentHashMap<String, IConversationMemory> inFlight;
    private ConversationHitlService service;

    @BeforeEach
    void setUp() {
        conversationService = mock(ConversationService.class);
        store = mock(IConversationMemoryStore.class);
        inFlight = new ConcurrentHashMap<>();
        service = new ConversationHitlService(conversationService, store, mock(IConversationCoordinator.class), mock(IRuntime.class),
                mock(IContextLogger.class), new CallerIdentityContext(null, null), mock(AuditLedgerService.class),
                mock(IScheduleStore.class), mock(IAgentStore.class), mock(IJsonSerialization.class), mock(Event.class),
                mock(Counter.class), mock(Counter.class), new SimpleMeterRegistry(), inFlight);
    }

    @Test
    @DisplayName("a paused conversation is cancelled through the AWAITING_HUMAN CAS")
    void cancelsAPause() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);

        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelPausedConversation(ID, "approver"));

        verify(store).compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED);
        verify(store, never()).compareAndSetState(eq(ID), eq(ConversationState.IN_PROGRESS), any());
    }

    @Test
    @DisplayName("an executing turn is neither signalled nor interrupted — the race the state read alone left open")
    void neverTouchesAnExecutingTurn() throws Exception {
        // The state read says paused, but by the time the CAS runs the owner has
        // resumed and the turn is executing on this node.
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL, service.cancelPausedConversation(ID, "approver"));

        verify(running, never()).setCancelled(true);
        verify(conversationService, never()).signalRemoteInFlightForCancel(anyString());
        verify(store, never()).compareAndSetState(eq(ID), eq(ConversationState.IN_PROGRESS), any());
    }

    @Test
    @DisplayName("the full cancel still signals an executing turn — the owner's and admin's path is unchanged")
    void fullCancelSignalsAnExecutingTurn() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);

        assertEquals(IConversationService.CancelOutcome.CANCELLED,
                service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));

        verify(running).setCancelled(true);
    }

    @ParameterizedTest(name = "covered by the withdrawal: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a turn that registers while the cancel withdraws is stopped only when it is a continuation the cancel withdrew")
    void turnRegisteringDuringTheWithdrawal(boolean withdrawnContinuation) throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory late = mock(IConversationMemory.class);
        when(late.isContinuationWithdrawn()).thenReturn(withdrawnContinuation);
        when(conversationService.disarmContinuations(ID)).thenAnswer(inv -> {
            inFlight.put(ID, late);
            return 0;
        });

        var outcome = service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner");

        assertEquals(withdrawnContinuation ? IConversationService.CancelOutcome.CANCELLED : IConversationService.CancelOutcome.NOTHING_TO_CANCEL,
                outcome);
        verify(late, withdrawnContinuation ? times(1) : never()).setCancelled(true);
    }

    @Test
    @DisplayName("a turn-bound cancel applied late is a no-op once a later turn owns the conversation")
    void turnBoundCancelNeverReachesALaterTurn() throws Exception {
        IConversationMemory earlier = mock(IConversationMemory.class);
        IConversationMemory later = mock(IConversationMemory.class);
        inFlight.put(ID, later);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL, service.cancelLocalTurn(ID, earlier, "client"));

        verify(later, never()).setCancelled(true);
        verify(earlier, never()).setCancelled(true);
        verify(conversationService, never()).signalRemoteInFlightForCancel(anyString());
        verify(conversationService, never()).disarmContinuations(anyString());
        verify(store, never()).getConversationState(anyString());
        verify(store, never()).compareAndSetState(anyString(), any(), any());
    }

    @Test
    @DisplayName("a cancel of a turn that is storing its continuation waits for that write, then withdraws what it stored")
    void cancelWaitsForTheTurnsContinuationWrite() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory running = mock(IConversationMemory.class);
        var commitLock = new ReentrantLock();
        when(running.continuationCommitLock()).thenReturn(commitLock);
        inFlight.put(ID, running);
        var stored = new AtomicBoolean();
        when(conversationService.disarmContinuations(ID)).thenAnswer(inv -> {
            assertTrue(stored.get(), "the withdrawal runs only once the turn's decision is stored");
            return 1;
        });

        var turn = Executors.newSingleThreadExecutor();
        var executor = Executors.newSingleThreadExecutor();
        var writing = new CountDownLatch(1);
        var finishWrite = new CountDownLatch(1);
        try {
            // The turn decided before the cancel's flag and is writing the decision.
            Future<?> write = turn.submit(() -> {
                commitLock.lock();
                try {
                    writing.countDown();
                    assertTrue(finishWrite.await(5, TimeUnit.SECONDS));
                    stored.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    commitLock.unlock();
                }
            });
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            Future<IConversationService.CancelOutcome> cancel = executor
                    .submit(() -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
            // Checkpoint: the cancel is waiting for the write, not past it.
            assertTrue(awaitWaiter(commitLock), "the cancel waits for the write");
            verify(conversationService, never()).disarmContinuations(anyString());
            finishWrite.countDown();

            assertEquals(IConversationService.CancelOutcome.CANCELLED, cancel.get(5, TimeUnit.SECONDS));
            write.get(5, TimeUnit.SECONDS);
        } finally {
            finishWrite.countDown();
            turn.shutdownNow();
            executor.shutdownNow();
        }
        verify(running).setCancelled(true);
        verify(conversationService).disarmContinuations(ID);
    }

    @Test
    @DisplayName("a cancel whose turn is still storing its continuation after the wait is not confirmed, though it withdraws what it can")
    void cancelOfATurnStillWritingIsNotConfirmed() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory running = mock(IConversationMemory.class);
        var commitLock = new ReentrantLock();
        when(running.continuationCommitLock()).thenReturn(commitLock);
        inFlight.put(ID, running);

        var turn = Executors.newSingleThreadExecutor();
        var writing = new CountDownLatch(1);
        var finishWrite = new CountDownLatch(1);
        try {
            turn.submit(() -> {
                commitLock.lock();
                try {
                    writing.countDown();
                    finishWrite.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    commitLock.unlock();
                }
            });
            assertTrue(writing.await(5, TimeUnit.SECONDS));

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
            assertThrows(IResourceStore.ResourceStoreException.class, () -> service.cancelLocalTurn(ID, running, "client"));
        } finally {
            finishWrite.countDown();
            turn.shutdownNow();
        }
        verify(conversationService, times(2)).disarmContinuations(ID);
    }

    @Test
    @DisplayName("an IN_PROGRESS cancel whose turn is still storing its continuation interrupts it, but is not confirmed")
    void inProgressCancelOfATurnStillWritingIsNotConfirmed() throws Exception {
        // The state transition goes through, but the signalled turn is still writing a
        // decision past the wait: the withdrawal may have missed it, so the caller must
        // not be told CANCELLED — it retries, and the retry withdraws what was stored.
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(false);
        when(store.compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);
        IConversationMemory running = mock(IConversationMemory.class);
        var commitLock = new ReentrantLock();
        when(running.continuationCommitLock()).thenReturn(commitLock);
        inFlight.put(ID, running);

        var turn = Executors.newSingleThreadExecutor();
        var writing = new CountDownLatch(1);
        var finishWrite = new CountDownLatch(1);
        try {
            turn.submit(() -> {
                commitLock.lock();
                try {
                    writing.countDown();
                    finishWrite.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    commitLock.unlock();
                }
            });
            assertTrue(writing.await(5, TimeUnit.SECONDS));

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        } finally {
            finishWrite.countDown();
            turn.shutdownNow();
        }
        verify(store).compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED);
        verify(conversationService).disarmContinuations(ID);
        verify(conversationService).cacheConversationState(ID, ConversationState.EXECUTION_INTERRUPTED);
    }

    @Test
    @DisplayName("a cancel from another node whose turn there was still storing its continuation is not confirmed")
    void remoteCancelOfATurnStillWritingIsNotConfirmed() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        doReturn(new ConversationService.InFlightSignal(true, false)).when(conversationService).signalRemoteInFlightForCancel(ID);

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        verify(conversationService).disarmContinuations(ID);

        doReturn(new ConversationService.InFlightSignal(true, true)).when(conversationService).signalRemoteInFlightForCancel(ID);
        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
    }

    @Test
    @DisplayName("a cancel whose signal the node holding the conversation did not answer is not confirmed")
    void unansweredRemoteSignalIsNotConfirmed() throws Exception {
        // A turn may run on that node and store a decision after this withdrawal: an
        // unanswered call is not "nothing runs there".
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        doReturn(ConversationService.InFlightSignal.UNANSWERED).when(conversationService).signalRemoteInFlightForCancel(ID);
        doReturn(1).when(conversationService).disarmContinuations(ID);

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        verify(conversationService).disarmContinuations(ID);

        // An IN_PROGRESS conversation is still interrupted, but not confirmed either.
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        // Tried by both cancels; the second one moved the state.
        verify(store, times(2)).compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED);
        verify(conversationService).cacheConversationState(ID, ConversationState.EXECUTION_INTERRUPTED);

        // A node that answered "nothing runs here" is settled.
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        doReturn(ConversationService.InFlightSignal.NONE).when(conversationService).signalRemoteInFlightForCancel(ID);
        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
    }

    /**
     * Waits (bounded) until a thread is queued on {@code lock} — the cancel's
     * bounded wait for the turn's write — instead of guessing with a sleep.
     */
    private static boolean awaitWaiter(ReentrantLock lock) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!lock.hasQueuedThreads()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.onSpinWait();
            Thread.sleep(1);
        }
        return true;
    }

    @Test
    @DisplayName("a turn-bound cancel whose turn still runs signals it and withdraws continuations, but writes no state")
    void turnBoundCancelActsOnItsOwnTurnOnly() throws Exception {
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);

        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelLocalTurn(ID, running, "client"));

        verify(running).setCancelled(true);
        verify(conversationService).disarmContinuations(ID);
        // The flagged turn settles its own state as it unwinds; nothing a later turn or
        // pause could own is written here.
        verify(store, never()).compareAndSetState(anyString(), any(), any());
        verify(conversationService, never()).signalRemoteInFlightForCancel(anyString());
    }

    @Test
    @DisplayName("a turn-bound cancel whose withdrawal failed is not confirmed: the flag is raised, and the failure reaches the caller")
    void turnBoundCancelWithAFailedWithdrawalIsNotConfirmed() throws Exception {
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);
        doReturn(ConversationContinuations.WITHDRAWAL_FAILED).when(conversationService).disarmContinuations(ID);

        assertThrows(IResourceStore.ResourceStoreException.class, () -> service.cancelLocalTurn(ID, running, "client"));

        verify(running).setCancelled(true);
        assertSame(running, inFlight.get(ID), "the turn stays registered: it unwinds on its own");
    }

    @Test
    @DisplayName("a later turn cannot register while a turn-bound cancel withdraws continuations")
    void turnBoundCancelFencesALaterTurnOutOfItsWithdrawal() throws Exception {
        // The withdrawal deletes by conversation, so a later turn that registered, ran
        // and armed a continuation between the identity check and the delete would
        // lose it. Registration comes before a turn's body: holding it off for the
        // duration of the withdrawal is the fence.
        IConversationMemory running = mock(IConversationMemory.class);
        IConversationMemory later = mock(IConversationMemory.class);
        inFlight.put(ID, running);
        var withdrawing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(conversationService.disarmContinuations(ID)).thenAnswer(inv -> {
            withdrawing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return 0;
        });

        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<IConversationService.CancelOutcome> cancel = executor.submit(() -> service.cancelLocalTurn(ID, running, "client"));
            assertTrue(withdrawing.await(5, TimeUnit.SECONDS));
            Future<?> laterRegisters = executor.submit(() -> inFlight.put(ID, later));

            assertThrows(TimeoutException.class, () -> laterRegisters.get(200, TimeUnit.MILLISECONDS),
                    "a later turn must not register while the withdrawal runs");
            release.countDown();
            assertEquals(IConversationService.CancelOutcome.CANCELLED, cancel.get(5, TimeUnit.SECONDS));
            laterRegisters.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        verify(later, never()).setCancelled(true);
    }

    @Test
    @DisplayName("a turn-bound cancel of a turn whose lease is lost withdraws only that turn's own decision, never the new holder's")
    void turnBoundCancelOfALeaseLostTurnWithdrawsOnlyItsOwnDecision() throws Exception {
        // This node's turn lost the conversation lease; another node may already run a
        // later turn and have armed its continuation in the shared schedule store. The
        // withdrawal by conversation would delete it, so only this turn's decision
        // goes.
        IConversationMemory stale = mock(IConversationMemory.class);
        when(stale.isLeaseLost()).thenReturn(true);
        inFlight.put(ID, stale);

        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelLocalTurn(ID, stale, "client"));

        verify(stale).setCancelled(true);
        verify(conversationService).disarmOwnDecision(ID, stale);
        verify(conversationService, never()).disarmContinuations(anyString());
    }

    @Test
    @DisplayName("a lease lost while the cancel waits for the turn's write: the withdrawal is scoped to that turn's decision")
    void leaseLostDuringTheWaitScopesTheWithdrawal() throws Exception {
        // The lease is read after the wait, not before it: lost during the wait, a
        // successor may have stored its own decision since, which a withdrawal by
        // conversation would remove. The turn's own decision is still withdrawn.
        IConversationMemory running = mock(IConversationMemory.class);
        var leaseLost = new AtomicBoolean();
        when(running.isLeaseLost()).thenAnswer(inv -> leaseLost.get());
        var commitLock = new ReentrantLock();
        when(running.continuationCommitLock()).thenReturn(commitLock);
        inFlight.put(ID, running);

        var turn = Executors.newSingleThreadExecutor();
        var writing = new CountDownLatch(1);
        try {
            Future<?> write = turn.submit(() -> {
                commitLock.lock();
                try {
                    writing.countDown();
                    // Checkpoint: the cancel is waiting for this write. Only then do the
                    // renewals stop, so the lease is lost during the wait, never before it.
                    assertTrue(awaitWaiter(commitLock), "the cancel waits for the write");
                    leaseLost.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    commitLock.unlock();
                }
            });
            assertTrue(writing.await(5, TimeUnit.SECONDS));

            assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelLocalTurn(ID, running, "client"));
            write.get(5, TimeUnit.SECONDS);
        } finally {
            turn.shutdownNow();
        }
        verify(conversationService).disarmOwnDecision(ID, running);
        verify(conversationService, never()).disarmContinuations(anyString());
    }

    @Test
    @DisplayName("a scoped withdrawal that failed is not confirmed either")
    void failedScopedWithdrawalIsNotConfirmed() throws Exception {
        IConversationMemory stale = mock(IConversationMemory.class);
        when(stale.isLeaseLost()).thenReturn(true);
        inFlight.put(ID, stale);
        doReturn(ConversationContinuations.WITHDRAWAL_FAILED).when(conversationService).disarmOwnDecision(ID, stale);

        assertThrows(IResourceStore.ResourceStoreException.class, () -> service.cancelLocalTurn(ID, stale, "client"));
    }

    @Test
    @DisplayName("a turn-bound cancel of a turn that still holds its lease withdraws the conversation's continuations")
    void turnBoundCancelOfAHeldTurnWithdraws() throws Exception {
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);

        assertEquals(IConversationService.CancelOutcome.CANCELLED, service.cancelLocalTurn(ID, running, "client"));

        verify(running).setCancelled(true);
        verify(conversationService).disarmContinuations(ID);
    }

    @Test
    @DisplayName("a turn-bound cancel without a turn cancels nothing")
    void turnBoundCancelWithoutATurn() throws Exception {
        inFlight.put(ID, mock(IConversationMemory.class));

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL, service.cancelLocalTurn(ID, null, "client"));

        verify(store, never()).compareAndSetState(anyString(), any(), any());
    }

    @Test
    @DisplayName("cancelling a self-continuing job between two turns withdraws its next turn and reports CANCELLED")
    void cancelBetweenContinuationTurns() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        when(conversationService.disarmContinuations(ID)).thenReturn(1);

        assertEquals(IConversationService.CancelOutcome.CANCELLED,
                service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        verify(conversationService).disarmContinuations(ID);
    }

    @Test
    @DisplayName("a cancel between two turns whose stored decision could not be withdrawn fails instead of reporting CANCELLED")
    void cancelBetweenTurnsWhoseDecisionStays() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        when(conversationService.disarmContinuations(ID)).thenReturn(ConversationContinuations.WITHDRAWAL_FAILED);

        // The conversation stays READY, so the recovery sweep could arm the job again:
        // the caller must hear that the cancel did not take, and retry.
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
    }

    @Test
    @DisplayName("an idle conversation without a pending continuation still has nothing to cancel")
    void idleWithoutContinuation() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        when(conversationService.disarmContinuations(ID)).thenReturn(0);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL,
                service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
    }

    @Test
    @DisplayName("cancelling a running continuation turn also withdraws the next one")
    void cancelRunningContinuationTurn() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        inFlight.put(ID, mock(IConversationMemory.class));

        service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner");

        verify(conversationService).disarmContinuations(ID);
    }

    @Test
    @DisplayName("an interrupted running turn whose continuation could not be withdrawn: the cancel is not confirmed")
    void interruptedTurnWithAFailedWithdrawalIsNotConfirmed() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);
        when(conversationService.disarmContinuations(ID)).thenReturn(ConversationContinuations.WITHDRAWAL_FAILED);

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
        // The state change itself still went through and was cached.
        verify(conversationService).cacheConversationState(ID, ConversationState.EXECUTION_INTERRUPTED);
    }

    @Test
    @DisplayName("a settled READY turn still registered: a withdrawal that failed is not confirmed, one that worked is")
    void settledTurnStillRegistered() throws Exception {
        // The turn committed READY and attempted its arm, but has not unregistered yet:
        // both compare-and-sets miss, and only the withdrawal can stop its decision.
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        inFlight.put(ID, mock(IConversationMemory.class));
        when(conversationService.disarmContinuations(ID)).thenReturn(ConversationContinuations.WITHDRAWAL_FAILED);

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"),
                "the stored decision is still armable: the caller must retry");

        when(conversationService.disarmContinuations(ID)).thenReturn(1);
        assertEquals(IConversationService.CancelOutcome.CANCELLED,
                service.cancelConversation(ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
    }

    @Test
    @DisplayName("the approver's paused-only cancel never touches a pending continuation")
    void approverNeverWithdrawsContinuations() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.READY);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        when(conversationService.disarmContinuations(ID)).thenReturn(1);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL, service.cancelPausedConversation(ID, "approver"));
        verify(conversationService, never()).disarmContinuations(anyString());
    }

    @Test
    @DisplayName("an unknown conversation is NOT_FOUND")
    void unknownIsNotFound() throws Exception {
        when(store.getConversationState(ID)).thenReturn(null);

        assertEquals(IConversationService.CancelOutcome.NOT_FOUND, service.cancelPausedConversation(ID, "approver"));
    }

    // --- pause-bound cancel (ABORT timeout, retention sweep) ---

    private static ConversationMemorySnapshot pausedAt(Instant pausedAt) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPausedAt(pausedAt);
        return snapshot;
    }

    @Test
    @DisplayName("a pause-bound cancel applies to the pause it names")
    void boundCancelAppliesToItsPause() throws Exception {
        Instant pause = Instant.parse("2026-10-01T10:00:00Z");
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.loadConversationMemorySnapshot(ID)).thenReturn(pausedAt(pause));
        when(store.compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);

        assertEquals(IConversationService.CancelOutcome.CANCELLED,
                service.cancelPausedConversation(ID, "system:timeout", HitlDecision.pauseIdOf(pause)));
    }

    @Test
    @DisplayName("a pause-bound cancel leaves a newer pause alone")
    void boundCancelLeavesANewerPause() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.loadConversationMemorySnapshot(ID)).thenReturn(pausedAt(Instant.parse("2026-10-01T11:00:00Z")));

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL,
                service.cancelPausedConversation(ID, "system:timeout", HitlDecision.pauseIdOf(Instant.parse("2026-10-01T10:00:00Z"))));

        verify(store, never()).compareAndSetState(eq(ID), any(), any());
    }

    @Test
    @DisplayName("a pause-bound cancel never signals a resumed, executing turn")
    void boundCancelNeverStopsAResumedTurn() throws Exception {
        when(store.getConversationState(ID)).thenReturn(ConversationState.IN_PROGRESS);
        when(store.compareAndSetState(eq(ID), any(), any())).thenReturn(false);
        IConversationMemory running = mock(IConversationMemory.class);
        inFlight.put(ID, running);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL,
                service.cancelPausedConversation(ID, "system:timeout", "1759312800000"));

        verify(running, never()).setCancelled(true);
        verify(store, never()).compareAndSetState(eq(ID), eq(ConversationState.IN_PROGRESS), any());
    }

    @Test
    @DisplayName("a pause that changed between the check and the CAS is put back untouched")
    void boundCancelPutsBackAPauseItDidNotMean() throws Exception {
        Instant mine = Instant.parse("2026-10-01T10:00:00Z");
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.loadConversationMemorySnapshot(ID)).thenReturn(pausedAt(mine), pausedAt(Instant.parse("2026-10-01T11:00:00Z")));
        when(store.compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED)).thenReturn(true);
        when(store.compareAndSetState(ID, ConversationState.EXECUTION_INTERRUPTED, ConversationState.AWAITING_HUMAN)).thenReturn(true);

        assertEquals(IConversationService.CancelOutcome.NOTHING_TO_CANCEL,
                service.cancelPausedConversation(ID, "system:timeout", HitlDecision.pauseIdOf(mine)));

        verify(store).compareAndSetState(ID, ConversationState.EXECUTION_INTERRUPTED, ConversationState.AWAITING_HUMAN);
        verify(store, never()).clearHitlBookmark(anyString());
    }

    // --- GDPR Art. 18 on resume ---

    @Test
    @DisplayName("a resume for an owner whose processing is restricted is refused and the pause is restored")
    void resumeOfARestrictedOwnerIsRefused() throws Exception {
        var snapshot = pausedAt(Instant.parse("2026-10-01T10:00:00Z"));
        snapshot.setUserId("restricted-user");
        when(store.getConversationState(ID)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(store.compareAndSetState(ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS)).thenReturn(true);
        when(store.compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN)).thenReturn(true);
        when(store.loadConversationMemorySnapshot(ID)).thenReturn(snapshot);
        when(conversationService.isProcessingRestricted("restricted-user")).thenReturn(true);
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.REJECTED);
        decision.setNote("please revise");

        assertThrows(ProcessingRestrictedException.class, () -> service.resumeConversation(ID, decision, null));

        verify(store).compareAndSetState(ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        verify(conversationService, never()).getAgent(any(), any(), any());
        assertTrue(inFlight.isEmpty());
    }

    // --- effective tool timeout policy ---

    private static PendingToolCallBatch.PendingToolCall call(String matchedRule) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setMatchedRule(matchedRule);
        return call;
    }

    private static ToolApprovalsConfig.ApprovalRule rule(String match, HitlTimeoutPolicy policy) {
        var rule = new ToolApprovalsConfig.ApprovalRule();
        rule.setMatch(match);
        rule.setTimeoutPolicy(policy);
        return rule;
    }

    private HitlTimeoutPolicy effectivePolicy(List<PendingToolCallBatch.PendingToolCall> calls, ToolApprovalsConfig.ApprovalRule governing,
                                              ToolApprovalsConfig toolApprovals, HitlTimeoutPolicy outer) {
        var batch = new PendingToolCallBatch();
        batch.setCalls(calls);
        batch.setEffectiveRule(governing);
        batch.setEffectiveToolApprovals(toolApprovals);
        IConversationMemory memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        memory.setHitlPendingToolCalls(batch);
        var hitlConfig = new AgentConfiguration.HitlConfig();
        hitlConfig.setTimeoutPolicy(outer);
        hitlConfig.setApprovalTimeout("PT1H");
        service.applyEffectiveToolTimeoutPolicy(memory, hitlConfig);
        return memory.getHitlTimeoutPolicy();
    }

    @Test
    @DisplayName("an AUTO_APPROVE rule does not auto-approve an unmatched gated call bundled into the same batch")
    void autoApproveRuleDoesNotCoverAnUnmatchedCall() {
        var autoApprove = rule("http.get:/status", HitlTimeoutPolicy.AUTO_APPROVE);
        var toolApprovals = new ToolApprovalsConfig();
        toolApprovals.setRules(List.of(autoApprove));

        // The outer AUTO_APPROVE is demoted for an inheriting call: it waits.
        assertEquals(HitlTimeoutPolicy.WAIT_INDEFINITELY, effectivePolicy(List.of(call("http.get:/status"), call(null)), autoApprove,
                toolApprovals, HitlTimeoutPolicy.AUTO_APPROVE));
        // An explicit tool-level policy is what the unmatched call inherits.
        toolApprovals.setTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, effectivePolicy(List.of(call("http.get:/status"), call(null)), autoApprove,
                toolApprovals, HitlTimeoutPolicy.AUTO_APPROVE));
    }

    @Test
    @DisplayName("an AUTO_APPROVE rule still governs a batch whose every call it covers")
    void autoApproveRuleCoveringEveryCallIsHonoured() {
        var autoApprove = rule("http.get:/status", HitlTimeoutPolicy.AUTO_APPROVE);
        var toolApprovals = new ToolApprovalsConfig();
        toolApprovals.setRules(List.of(autoApprove));

        assertEquals(HitlTimeoutPolicy.AUTO_APPROVE, effectivePolicy(List.of(call("http.get:/status"), call("http.get:/status")),
                autoApprove, toolApprovals, HitlTimeoutPolicy.WAIT_INDEFINITELY));
    }

    @Test
    @DisplayName("a call whose selected rule states no policy inherits, even when a shadowed rule with the same match states one")
    void aShadowedRuleWithTheSameMatchDoesNotSpeakForTheCall() {
        // Strict merge: the task's policy-less rule sorts before the agent's rule for
        // the same match, so the call selected the task rule and inherits WAIT.
        var taskRule = rule("mcp:delete_*", null);
        var shadowedAgentRule = rule("mcp:delete_*", HitlTimeoutPolicy.AUTO_REJECT);
        var autoApprove = rule("http.get:/status", HitlTimeoutPolicy.AUTO_APPROVE);
        var toolApprovals = new ToolApprovalsConfig();
        toolApprovals.setRules(List.of(taskRule, shadowedAgentRule, autoApprove));

        assertEquals(HitlTimeoutPolicy.WAIT_INDEFINITELY, effectivePolicy(List.of(call("http.get:/status"), call("mcp:delete_*")),
                autoApprove, toolApprovals, HitlTimeoutPolicy.WAIT_INDEFINITELY));
    }
}
