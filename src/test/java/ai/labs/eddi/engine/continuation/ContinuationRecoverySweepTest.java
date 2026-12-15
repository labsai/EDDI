/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.continuation.ConversationContinuations.Recovery;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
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
     * A store whose index holds {@code index} and answers like both stores do: the
     * unhandled records whose {@code sweepAt} lies before the cutoff, lowest first,
     * up to the limit; and moves a record back only while it stands where it was
     * read. A record leaves the index when the test removes it.
     */
    private void queueHolds(List<PendingContinuationCandidate> index) throws Exception {
        doAnswer(invocation -> {
            long dueBefore = invocation.getArgument(0);
            int limit = invocation.getArgument(1);
            synchronized (index) {
                return index.stream()
                        .filter(c -> c.pending().getSweepAt() != null && c.pending().getSweepAt() < dueBefore)
                        .sorted(Comparator.comparingLong(c -> c.pending().getSweepAt()))
                        .limit(limit)
                        .toList();
            }
        }).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doAnswer(invocation -> {
            String conversationId = invocation.getArgument(0);
            long expected = invocation.getArgument(3);
            synchronized (index) {
                for (PendingContinuationCandidate c : index) {
                    if (c.conversationId().equals(conversationId) && Long.valueOf(expected).equals(c.pending().getSweepAt())) {
                        c.pending().setSweepAt(invocation.getArgument(4));
                        c.pending().setSweepAttempts(invocation.getArgument(5));
                        return true;
                    }
                }
            }
            return false;
        }).when(memoryStore).deferPendingContinuation(anyString(), any(), any(), anyLong(), anyLong(), anyInt());
    }

    /**
     * Recovering {@code candidate} arms it, and its mark takes it out of the index.
     */
    private void recovers(List<PendingContinuationCandidate> index, PendingContinuationCandidate candidate) throws Exception {
        doAnswer(invocation -> {
            synchronized (index) {
                index.remove(candidate);
            }
            return Recovery.RECOVERED;
        }).when(continuations).recover(candidate);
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
    @DisplayName("a candidate whose recovery fails is moved to the back of the queue in the store, from the time of the failure")
    void failureMovesTheRecordBack() throws Exception {
        var a = candidate("a", 5L);
        doReturn(List.of(a)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(a);

        sweep.sweep();

        verify(memoryStore).deferPendingContinuation("a", 1, null, 5L,
                NOW.plus(ContinuationRecoverySweep.FIRST_BACKOFF).toEpochMilli(), 1);
    }

    @Test
    @DisplayName("a candidate waiting for its descriptor is moved back like a failure, and recovered once the descriptor exists")
    void candidateAwaitingItsDescriptorIsMovedBack() throws Exception {
        var now = new AtomicReference<>(NOW);
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, movable(now));
        var starting = candidate("starting", 1L);
        var next = candidate("next", 2L);
        var index = new ArrayList<>(List.of(starting, next));
        queueHolds(index);
        doReturn(Recovery.AWAITING_DESCRIPTOR).when(continuations).recover(starting);
        recovers(index, next);

        assertEquals(Map.of(Recovery.AWAITING_DESCRIPTOR, 1), oneAtATime.sweep(), "the first pass tries the oldest; it waits");
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep(), "the next pass reaches the one behind it");
        verify(continuations, times(1)).recover(starting);

        // Once the backoff and the grace period are over it is tried again: its start
        // may have written the descriptor by now.
        recovers(index, starting);
        now.set(NOW.plus(ContinuationRecoverySweep.FIRST_BACKOFF).plusSeconds(91));
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep());
        verify(continuations, times(2)).recover(starting);
    }

    @Test
    @DisplayName("the backoff runs from the failure, not from the start of a slow pass")
    void backoffStartsAtTheFailure() throws Exception {
        var now = new AtomicReference<>(NOW);
        var slow = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1, movable(now));
        var poisoned = candidate("poisoned", 1L);
        var index = new ArrayList<>(List.of(poisoned));
        queueHolds(index);
        doAnswer(invocation -> {
            // The pass has been running for longer than the backoff when it fails.
            now.set(NOW.plus(Duration.ofMinutes(10)));
            throw new IResourceStore.ResourceStoreException("refused for this row");
        }).when(continuations).recover(poisoned);

        slow.sweep();
        slow.sweep(); // right after: still inside the backoff that began at the failure
        verify(continuations, times(1)).recover(poisoned);
        assertEquals(NOW.plus(Duration.ofMinutes(10)).plus(ContinuationRecoverySweep.FIRST_BACKOFF).toEpochMilli(),
                poisoned.pending().getSweepAt());
    }

    @Test
    @DisplayName("the wait doubles with every attempt, up to an hour, and never overflows")
    void backoffDoublesUpToItsCap() {
        assertEquals(Duration.ofMinutes(1), ContinuationRecoverySweep.backoff(1));
        assertEquals(Duration.ofMinutes(2), ContinuationRecoverySweep.backoff(2));
        assertEquals(Duration.ofMinutes(32), ContinuationRecoverySweep.backoff(6));
        assertEquals(ContinuationRecoverySweep.MAX_BACKOFF, ContinuationRecoverySweep.backoff(7));
        assertEquals(ContinuationRecoverySweep.MAX_BACKOFF, ContinuationRecoverySweep.backoff(Integer.MAX_VALUE));
        assertEquals(Duration.ofMinutes(1), ContinuationRecoverySweep.backoff(0));
    }

    @Test
    @DisplayName("a recoverable decision behind more descriptor misses than the old holdback cap plus a batch is still reached")
    void recoverableDecisionBehindManyDescriptorMisses() throws Exception {
        // The reviewer's case: 1,100 records whose start turns never wrote their
        // descriptor, older than one decision that can be recovered. Nothing about
        // them is held in memory any more: each one tried goes to the back.
        int misses = 1_100;
        int batch = 100;
        var now = new AtomicReference<>(NOW);
        var sweeper = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), batch, movable(now));
        var index = new ArrayList<PendingContinuationCandidate>();
        for (int i = 0; i < misses; i++) {
            index.add(candidate("miss-" + i, i + 1L));
        }
        var recoverable = candidate("recoverable", misses + 1L);
        index.add(recoverable);
        queueHolds(index);
        doAnswer(invocation -> {
            PendingContinuationCandidate tried = invocation.getArgument(0);
            if (tried != recoverable) {
                return Recovery.AWAITING_DESCRIPTOR;
            }
            index.remove(recoverable);
            return Recovery.RECOVERED;
        }).when(continuations).recover(any());

        int passes = 0;
        while (index.contains(recoverable) && passes < 100) {
            now.set(NOW.plus(Duration.ofMinutes(passes)));
            sweeper.sweep();
            passes++;
        }

        assertTrue(passes <= (misses + batch) / batch, "reached within ceil(records ahead / batch) passes, took " + passes);
        verify(continuations).recover(recoverable);
    }

    @Test
    @DisplayName("one owner's many failing records do not starve another owner's fresh decision, at any count")
    void oneOwnersFailuresDoNotStarveAnother() throws Exception {
        int failing = 3_000;
        int batch = 10;
        var now = new AtomicReference<>(NOW);
        var sweeper = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), batch, movable(now));
        var index = new ArrayList<PendingContinuationCandidate>();
        for (int i = 0; i < failing; i++) {
            index.add(new PendingContinuationCandidate("noisy-" + i, "agent", "noisy-owner", ConversationState.READY,
                    new PendingContinuation(1, 3, "", null, i + 1L)));
        }
        queueHolds(index);
        var recovered = new ArrayList<PendingContinuationCandidate>();
        doAnswer(invocation -> {
            PendingContinuationCandidate tried = invocation.getArgument(0);
            if (!"quiet".equals(tried.conversationId())) {
                throw new IResourceStore.ResourceStoreException("refused for this row");
            }
            index.remove(tried);
            recovered.add(tried);
            return Recovery.RECOVERED;
        }).when(continuations).recover(any());

        // Many passes in: every failing record has been tried and moved back, some
        // several times over.
        int pass = 0;
        for (; pass < failing / batch + 30; pass++) {
            now.set(NOW.plus(Duration.ofMinutes(pass)));
            sweeper.sweep();
        }
        // Now another owner's turn decides; its record is the newest.
        long decidedAt = NOW.plus(Duration.ofMinutes(pass)).toEpochMilli();
        var fresh = new PendingContinuationCandidate("quiet", "agent", "quiet-owner", ConversationState.READY,
                new PendingContinuation(1, 3, "", null, decidedAt));
        synchronized (index) {
            index.add(fresh);
        }

        long waitedFor = 0;
        while (index.contains(fresh) && waitedFor < failing) {
            pass++;
            now.set(NOW.plus(Duration.ofMinutes(pass)));
            sweeper.sweep();
            waitedFor++;
        }

        // Ahead of it can only be the failing records that were due when it was
        // decided; each one tried goes behind it. That bounds its wait.
        assertTrue(waitedFor <= failing / batch + 2, "the fresh decision waited " + waitedFor + " passes");
        assertEquals(List.of(fresh), recovered);
    }

    @Test
    @DisplayName("a failing record is not tried again before its backoff is over, however often the sweep runs")
    void failingRecordWaitsOutItsBackoff() throws Exception {
        var now = new AtomicReference<>(NOW);
        var sweeper = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 5, movable(now));
        var poisoned = candidate("poisoned", 1L);
        var index = new ArrayList<>(List.of(poisoned));
        queueHolds(index);
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(poisoned);

        // Every ten seconds for ten minutes: tried at 0, then 1+1.5 min, then 2+1.5 min
        // after that — three times, never on every pass.
        for (int seconds = 0; seconds <= 600; seconds += 10) {
            now.set(NOW.plusSeconds(seconds));
            sweeper.sweep();
        }

        verify(continuations, times(3)).recover(poisoned);
        assertEquals(3, poisoned.pending().getSweepAttempts());
    }

    @Test
    @DisplayName("a record the store cannot read is moved back without a recovery, and the records behind it are reached")
    void unreadableRecordIsMovedBack() throws Exception {
        var oneAtATime = new ContinuationRecoverySweep(memoryStore, continuations, leases, true, Duration.ofSeconds(90), 1,
                Clock.fixed(NOW, ZoneOffset.UTC));
        var unreadablePending = new PendingContinuation();
        unreadablePending.setSweepAt(1L);
        var unreadable = new PendingContinuationCandidate("unreadable", "agent", "user", ConversationState.READY, unreadablePending);
        var next = candidate("next", 2L);
        var index = new ArrayList<>(List.of(unreadable, next));
        queueHolds(index);
        recovers(index, next);

        assertTrue(oneAtATime.sweep().isEmpty());
        assertEquals(Map.of(Recovery.RECOVERED, 1), oneAtATime.sweep());

        verify(continuations, never()).recover(unreadable);
        verify(memoryStore).deferPendingContinuation("unreadable", null, null, 1L,
                NOW.plus(ContinuationRecoverySweep.FIRST_BACKOFF).toEpochMilli(), 1);
    }

    @Test
    @DisplayName("a move back that fails is logged and the pass goes on; the record is tried again next pass")
    void failedMoveDoesNotStopThePass() throws Exception {
        var a = candidate("a", 1L);
        var b = candidate("b", 2L);
        doReturn(List.of(a, b)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doThrow(new IResourceStore.ResourceStoreException("refused for this row")).when(continuations).recover(a);
        doThrow(new IResourceStore.ResourceStoreException("update refused")).when(memoryStore).deferPendingContinuation(eq("a"), any(),
                any(), anyLong(), anyLong(), anyInt());
        doReturn(Recovery.RECOVERED).when(continuations).recover(b);

        assertEquals(Map.of(Recovery.RECOVERED, 1), sweep.sweep());
        verify(leases).release(lease);
    }

    @Test
    @DisplayName("a settled candidate is never moved back")
    void settledCandidateIsNotMoved() throws Exception {
        var a = candidate("a", 1L);
        doReturn(List.of(a)).when(memoryStore).findPendingContinuations(anyLong(), anyInt());
        doReturn(Recovery.ALREADY_ARMED).when(continuations).recover(a);

        sweep.sweep();

        verify(memoryStore, never()).deferPendingContinuation(anyString(), any(), any(), anyLong(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("another node holding the lease means this node reads nothing")
    void notTheLeader() throws Exception {
        doReturn(Optional.empty()).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);

        assertTrue(sweep.sweep().isEmpty());
        verify(memoryStore, never()).findPendingContinuations(anyLong(), anyInt());
    }

    @Test
    @DisplayName("passes without the lease while no node holds it are reported once per streak; a lease granted again ends it")
    void leaseRefusedEverywhereIsReported() throws Exception {
        doReturn(Optional.empty()).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);
        doReturn(Optional.empty()).when(leases).peekKey(ContinuationRecoverySweep.LEADER_KEY);

        for (int i = 1; i < ContinuationRecoverySweep.SKIPPED_PASSES_WARN; i++) {
            sweep.sweep();
        }
        assertFalse(sweep.stallReported(), "not before the threshold");
        sweep.sweep();
        assertTrue(sweep.stallReported());
        assertEquals(ContinuationRecoverySweep.SKIPPED_PASSES_WARN, sweep.skippedPasses());

        doReturn(Optional.of(lease)).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);
        sweep.sweep();
        assertFalse(sweep.stallReported());
        assertEquals(0, sweep.skippedPasses());
    }

    @Test
    @DisplayName("a lease that cannot be read counts as a pass without it")
    void unreadableLeaseIsReported() throws Exception {
        doThrow(new IllegalStateException("cluster store unreachable")).when(leases)
                .tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);
        doThrow(new IllegalStateException("cluster store unreachable")).when(leases)
                .peekKey(ContinuationRecoverySweep.LEADER_KEY);

        for (int i = 0; i < ContinuationRecoverySweep.SKIPPED_PASSES_WARN; i++) {
            assertTrue(sweep.sweep().isEmpty());
        }
        assertTrue(sweep.stallReported());
    }

    @Test
    @DisplayName("a follower whose leader holds the lease is not reported as stalled")
    void followerIsNotReported() throws Exception {
        doReturn(Optional.empty()).when(leases).tryAcquireKey(ContinuationRecoverySweep.LEADER_KEY);
        doReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 1L, 0L))).when(leases)
                .peekKey(ContinuationRecoverySweep.LEADER_KEY);

        for (int i = 0; i < 2 * ContinuationRecoverySweep.SKIPPED_PASSES_WARN; i++) {
            sweep.sweep();
        }
        assertFalse(sweep.stallReported());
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
