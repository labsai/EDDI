/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.continuation.ConversationContinuations.Recovery;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ContinuationRecoverySweepTest {

    private static final Instant NOW = Instant.parse("2026-11-07T12:00:00Z");

    private IConversationMemoryStore memoryStore;
    private ConversationContinuations continuations;
    private IConversationLeaseManager leases;
    private LeaseHandle lease;
    private ContinuationRecoverySweep sweep;

    @BeforeEach
    void setUp() {
        memoryStore = mock(IConversationMemoryStore.class);
        continuations = mock(ConversationContinuations.class);
        leases = mock(IConversationLeaseManager.class);
        lease = mock(LeaseHandle.class);
        doReturn(Optional.of(lease)).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);
        sweep = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 25,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static PendingContinuationCandidate candidate(String conversationId) {
        return candidate(conversationId, 0L);
    }

    private static PendingContinuationCandidate candidate(String conversationId, long decidedAt) {
        return new PendingContinuationCandidate(conversationId, "agent", "user", ConversationState.READY,
                new PendingContinuation(1, 3, "", null, decidedAt));
    }

    /** A clock the test moves. */
    private static Clock movable(AtomicReference<Instant> now) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
    }

    /**
     * A store whose index holds {@code index}, oldest first, and answers a read the
     * way both stores do: the oldest records up to the limit.
     */
    private void indexHolds(List<PendingContinuationCandidate> index) throws Exception {
        doAnswer(invocation -> {
            int limit = invocation.getArgument(1);
            return List.copyOf(index.subList(0, Math.min(limit, index.size())));
        }).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
    }

    @Test
    @DisplayName("reads only records older than the grace period, at most a batch, and hands each to recover")
    void readsPastTheGracePeriod() throws Exception {
        var a = candidate("a");
        var b = candidate("b");
        doReturn(List.of(a, b)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doReturn(Recovery.RECOVERED).when(continuations).recover(a);
        doReturn(Recovery.ALREADY_ARMED).when(continuations).recover(b);

        Map<Recovery, Integer> outcomes = sweep.sweep();

        verify(memoryStore).findPendingContinuations(NOW.minusSeconds(90).toEpochMilli(), 25);
        assertEquals(Map.of(Recovery.RECOVERED, 1, Recovery.ALREADY_ARMED, 1), outcomes);
        verify(leases).release(lease);
    }

    @Test
    @DisplayName("one candidate that fails does not stop the others")
    void oneFailureDoesNotStopThePass() throws Exception {
        var a = candidate("a");
        var b = candidate("b");
        doReturn(List.of(a, b)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doThrow(new IResourceStore.ResourceStoreException("down")).when(continuations).recover(a);
        doReturn(Recovery.RECOVERED).when(continuations).recover(b);

        assertEquals(Map.of(Recovery.RECOVERED, 1), sweep.sweep());
    }

    @Test
    @DisplayName("a candidate that keeps failing is held back, so it cannot starve the records behind it")
    void failingCandidateDoesNotStarveTheRest() throws Exception {
        var now = new AtomicReference<>(NOW);
        Clock clock = movable(now);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, clock);
        var poisoned = candidate("poisoned");
        var next = candidate("next");
        doReturn(List.of(poisoned)).when(memoryStore).findPendingContinuations(anyLong(), eq(1));
        doReturn(List.of(poisoned, next)).when(memoryStore).findPendingContinuations(anyLong(), eq(2));
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(poisoned);
        doReturn(Recovery.RECOVERED).when(continuations).recover(next);

        assertTrue(oneAtATime.sweep().isEmpty(), "the first pass tries the oldest and it fails");
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep(), "the next pass reads past it and recovers the one behind");
        verify(continuations, times(1)).recover(poisoned);

        // The one behind is marked handled and leaves the index.
        doReturn(List.of(poisoned)).when(memoryStore).findPendingContinuations(anyLong(), eq(2));
        now.set(NOW.plus(ContinuationRecoverySweep.FAILURE_BACKOFF).plusSeconds(1));
        oneAtATime.sweep();
        verify(continuations, times(2)).recover(poisoned);
    }

    @Test
    @DisplayName("a candidate waiting for its descriptor is held back like a failure: it never takes the slot of the records behind it")
    void candidateAwaitingItsDescriptorDoesNotStarveTheRest() throws Exception {
        var now = new AtomicReference<>(NOW);
        Clock clock = movable(now);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, clock);
        var starting = candidate("starting");
        var next = candidate("next");
        doReturn(List.of(starting)).when(memoryStore).findPendingContinuations(anyLong(), eq(1));
        doReturn(List.of(starting, next)).when(memoryStore).findPendingContinuations(anyLong(), eq(2));
        doReturn(Recovery.AWAITING_DESCRIPTOR).when(continuations).recover(starting);
        doReturn(Recovery.RECOVERED).when(continuations).recover(next);

        assertEquals(Map.of(Recovery.AWAITING_DESCRIPTOR, 1), oneAtATime.sweep(), "the first pass tries the oldest; it waits");
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep(), "the next pass reads past it and recovers the one behind");
        verify(continuations, times(1)).recover(starting);

        // Once the backoff is over it is tried again: its start may have written the
        // descriptor by now.
        doReturn(List.of(starting)).when(memoryStore).findPendingContinuations(anyLong(), eq(2));
        doReturn(Recovery.RECOVERED).when(continuations).recover(starting);
        now.set(NOW.plus(ContinuationRecoverySweep.FAILURE_BACKOFF).plusSeconds(1));
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep());
        verify(continuations, times(2)).recover(starting);
    }

    @Test
    @DisplayName("the backoff runs from the failure, not from the start of a slow pass")
    void backoffStartsAtTheFailure() throws Exception {
        var now = new AtomicReference<>(NOW);
        Clock clock = movable(now);
        var slow = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, clock);
        var poisoned = candidate("poisoned");
        doReturn(List.of(poisoned)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doAnswer(invocation -> {
            // The pass has been running for longer than the backoff when it fails.
            now.set(NOW.plus(ContinuationRecoverySweep.FAILURE_BACKOFF).plusSeconds(60));
            throw new IResourceStore.ResourceStoreException("refused for this row");
        }).when(continuations).recover(poisoned);

        slow.sweep();
        slow.sweep(); // right after: still inside the backoff that began at the failure
        verify(continuations, times(1)).recover(poisoned);
    }

    @Test
    @DisplayName("a sweep interval longer than the backoff does not hand every pass back to the failing head")
    void intervalLongerThanTheBackoff() throws Exception {
        var now = new AtomicReference<>(NOW);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, movable(now));
        var poisoned = candidate("poisoned", 1L);
        var healthy = candidate("healthy", 2L);
        var index = new ArrayList<>(List.of(poisoned, healthy));
        indexHolds(index);
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(poisoned);
        doAnswer(invocation -> {
            index.remove(healthy);
            return Recovery.RECOVERED;
        }).when(continuations).recover(healthy);

        oneAtATime.sweep();
        // Fifteen minutes on: the poisoned head's backoff is long over.
        now.set(NOW.plus(Duration.ofMinutes(15)));
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep(), "the record behind gets the slot");
        verify(continuations, times(1)).recover(poisoned);

        now.set(NOW.plus(Duration.ofMinutes(30)));
        oneAtATime.sweep();
        verify(continuations, times(2)).recover(poisoned);
    }

    @Test
    @DisplayName("two failing records taking turns do not starve a healthy one behind them")
    void twoFailingRecordsTakingTurns() throws Exception {
        var now = new AtomicReference<>(NOW);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, movable(now));
        var a = candidate("a", 1L);
        var b = candidate("b", 2L);
        var healthy = candidate("healthy", 3L);
        var index = new ArrayList<>(List.of(a, b, healthy));
        indexHolds(index);
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(a);
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(b);
        doAnswer(invocation -> {
            index.remove(healthy);
            return Recovery.RECOVERED;
        }).when(continuations).recover(healthy);

        // Every six minutes, under the ten-minute backoff.
        for (int pass = 0; pass < 4; pass++) {
            now.set(NOW.plus(Duration.ofMinutes(6L * pass)));
            oneAtATime.sweep();
        }

        verify(continuations).recover(healthy);
    }

    @Test
    @DisplayName("a failure whose record left the index is forgotten, so it does not widen every read")
    void departedFailureIsForgotten() throws Exception {
        var now = new AtomicReference<>(NOW);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, movable(now));
        var withdrawn = candidate("withdrawn", 1L);
        var index = new ArrayList<>(List.of(withdrawn));
        indexHolds(index);
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(withdrawn);

        oneAtATime.sweep();
        index.remove(withdrawn); // a cancel removed the record
        oneAtATime.sweep();
        oneAtATime.sweep();

        // The second read came back short, so the third reads one batch again.
        InOrder order = inOrder(memoryStore);
        order.verify(memoryStore).findPendingContinuations(anyLong(), eq(1));
        order.verify(memoryStore).findPendingContinuations(anyLong(), eq(2));
        order.verify(memoryStore).findPendingContinuations(anyLong(), eq(1));
    }

    @Test
    @DisplayName("a batch size near Integer.MAX_VALUE does not wrap the read limit once a candidate is held back")
    void largeBatchDoesNotOverflowTheReadLimit() throws Exception {
        var huge = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), Integer.MAX_VALUE,
                Clock.fixed(NOW, ZoneOffset.UTC));
        var poisoned = candidate("poisoned");
        doReturn(List.of(poisoned)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(poisoned);

        huge.sweep();
        huge.sweep();

        verify(memoryStore, times(2)).findPendingContinuations(anyLong(), eq(Integer.MAX_VALUE));
    }

    @Test
    @DisplayName("another node holding the lease means this node reads nothing")
    void notTheLeader() throws Exception {
        doReturn(Optional.empty()).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);

        assertTrue(sweep.sweep().isEmpty());
        verify(memoryStore, never()).findPendingContinuations(anyLong(), anyInt());
    }

    @Test
    @DisplayName("a store that cannot be read is logged, never thrown, and the lease is released")
    void unreadableStore() throws Exception {
        doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).findPendingContinuations(anyLong(), anyInt());

        assertTrue(sweep.sweep().isEmpty());
        verify(leases).release(lease);
        verify(continuations, never()).recover(any());
    }

    @Test
    @DisplayName("switched off, the scheduled pass does nothing")
    void disabled() throws Exception {
        var off = new ContinuationRecoverySweep(memoryStore, continuations, leases, false, Duration.ofSeconds(90), 25,
                Clock.fixed(NOW, ZoneOffset.UTC));

        off.scheduledSweep();

        verify(leases, never()).tryAcquireKey(any());
        verify(memoryStore, never()).findPendingContinuations(anyLong(), anyInt());
    }
}
