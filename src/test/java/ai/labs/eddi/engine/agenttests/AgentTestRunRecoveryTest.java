/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.IAgentTestSuiteStore;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("AgentTestRunRecovery")
class AgentTestRunRecoveryTest {

    private static final String RUN_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SUITE_ID = "0123456789abcdef01234567";
    /**
     * Long after every fixture's start: any run without a fresh heartbeat is stale.
     */
    private static final long NOW = 10_000_000L;
    private static final NodeIdentity SELF = new NodeIdentity("node-a", "boot0002");

    private IAgentTestRunStore runStore;
    private IAgentTestSuiteStore suiteStore;
    private IConversationMemoryStore memoryStore;
    private ConversationPurgeService purgeService;
    private AgentTestRunner runner;
    private AgentTestRunRecovery recovery;

    @BeforeEach
    void setUp() throws Exception {
        runStore = mock(IAgentTestRunStore.class);
        suiteStore = mock(IAgentTestSuiteStore.class);
        memoryStore = mock(IConversationMemoryStore.class);
        purgeService = mock(ConversationPurgeService.class);
        runner = mock(AgentTestRunner.class);
        recovery = new AgentTestRunRecovery(runStore, suiteStore, memoryStore, purgeService, runner, SELF);
        when(suiteStore.read(SUITE_ID, 2)).thenReturn(new AgentTestSuite("s", null, null, null, null,
                List.of(new TestCase("c", null, 2, null, List.of(new Turn("hi", null, null))))));
    }

    private static AgentTestRun running(boolean keep) {
        return owned(keep, null, null);
    }

    private static AgentTestRun owned(boolean keep, String ownerNode, Long heartbeatAt) {
        return new AgentTestRun(RUN_ID, SUITE_ID, 2, "s", "abcdefabcdefabcdefabcdef", 1, AgentTestRun.Status.RUNNING, "alice", 1_000L, null,
                null, null, 1.0, null, null, null, null, null, null, keep, null, ownerNode, heartbeatAt);
    }

    private void listed(AgentTestRun run) throws Exception {
        when(runStore.listByStatus(AgentTestRun.Status.RUNNING, AgentTestRunRecovery.MAX_RUNS_PER_SWEEP)).thenReturn(List.of(run));
    }

    private static long ms(long millis) {
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    /** Sweeps once to observe, then again {@code laterMs} later. */
    private int sweepTwice(long laterMs) throws Exception {
        assertEquals(0, recovery.abortOrphanedRuns(NOW), "a first sighting never aborts");
        return recovery.abortOrphanedRuns(NOW + ms(laterMs));
    }

    /**
     * Replicas sharing one database without cluster mode: one must not abort — and
     * delete the conversations of — a run another is executing, however far apart
     * their clocks are: only whether the heartbeat changed is compared.
     */
    @Test
    @DisplayName("another node's run whose heartbeat keeps changing is never aborted, whatever its clock says")
    void anotherNodesLiveRunIsLeftAlone() throws Exception {
        listed(owned(false, "node-b/boot0001", 1L)); // a clock far behind ours
        assertEquals(0, recovery.abortOrphanedRuns(NOW));
        listed(owned(false, "node-b/boot0001", 2L));
        assertEquals(0, recovery.abortOrphanedRuns(NOW + ms(AgentTestRunRecovery.STALE_AFTER_MS + 1)));

        verify(runStore, never()).update(any());
        verify(runStore, never()).updateIfHeartbeat(any(), anyLong());
        verifyNoInteractions(purgeService);
    }

    @Test
    @DisplayName("another node's run whose heartbeat stopped is aborted by compare-and-swap on the heartbeat seen")
    void anotherNodesStoppedRunIsAborted() throws Exception {
        listed(owned(true, "node-b/boot0001", 42L));

        assertEquals(0, recovery.abortOrphanedRuns(NOW), "a first sighting never aborts");
        assertEquals(0, recovery.abortOrphanedRuns(NOW + ms(AgentTestRunRecovery.STALE_AFTER_MS - 1)), "not stale yet");
        assertEquals(1, recovery.abortOrphanedRuns(NOW + ms(AgentTestRunRecovery.STALE_AFTER_MS + 1)));

        var captor = ArgumentCaptor.forClass(AgentTestRun.class);
        verify(runStore).updateIfHeartbeat(captor.capture(), eq(42L));
        assertEquals(AgentTestRun.Status.ABORTED, captor.getValue().status());
        assertNull(captor.getValue().heartbeatAt(), "cleared, so the owner's next compare-and-swap fails");
        verify(runStore, never()).update(any());
    }

    /**
     * Two EDDI processes on one host derive the same node id. A run of the other
     * one is live as long as its heartbeat moves.
     */
    @Test
    @DisplayName("same node id, another boot, heartbeat still moving: not an orphan")
    void sameNodeIdWithAFreshHeartbeatIsNotOrphaned() throws Exception {
        listed(owned(false, "node-a/boot0001", 7L));
        assertEquals(0, recovery.abortOrphanedRuns(NOW));
        listed(owned(false, "node-a/boot0001", 8L));
        assertEquals(0, recovery.abortOrphanedRuns(NOW + ms(AgentTestRunRecovery.SAME_NODE_STALE_AFTER_MS + 1)));
        verify(runStore, never()).updateIfHeartbeat(any(), anyLong());
    }

    @Test
    @DisplayName("same node id, another boot, heartbeat stopped: aborted after the shorter window")
    void sameNodeIdWithAStoppedHeartbeatIsAbortedSooner() throws Exception {
        listed(owned(true, "node-a/boot0001", 7L));

        assertEquals(1, sweepTwice(AgentTestRunRecovery.SAME_NODE_STALE_AFTER_MS + 1));
        assertTrue(AgentTestRunRecovery.SAME_NODE_STALE_AFTER_MS < AgentTestRunRecovery.STALE_AFTER_MS);
    }

    @Test
    @DisplayName("another node's stopped heartbeat within the long window is not yet an orphan")
    void anotherNodeGetsTheLongWindow() throws Exception {
        listed(owned(true, "node-b/boot0001", 7L));

        assertEquals(0, sweepTwice(AgentTestRunRecovery.SAME_NODE_STALE_AFTER_MS + 1));
    }

    @Test
    @DisplayName("a heartbeat that resumes before the abort lands wins: nothing is aborted or deleted")
    void aResumedHeartbeatWinsTheRace() throws Exception {
        listed(owned(false, "node-b/boot0001", 42L));
        doThrow(new IResourceStore.ResourceModifiedException("moved")).when(runStore).updateIfHeartbeat(any(), eq(42L));

        assertEquals(0, sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1));

        verifyNoInteractions(purgeService);
    }

    @Test
    @DisplayName("a run of this boot that no longer executes is closed like any other")
    void ownDeadRunIsClosed() throws Exception {
        listed(owned(true, SELF.toString(), 1_000L));
        when(runner.isActive(RUN_ID)).thenReturn(true);
        assertEquals(0, sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1));

        when(runner.isActive(RUN_ID)).thenReturn(false);
        assertEquals(1, sweepTwice(AgentTestRunRecovery.SAME_NODE_STALE_AFTER_MS + 1));
        verify(runStore).updateIfHeartbeat(any(), eq(1_000L));
    }

    @Test
    @DisplayName("a run active in this JVM is never touched")
    void ownLiveRunIsLeftAlone() throws Exception {
        listed(owned(false, "node-b/boot0001", 1_000L));
        when(runner.isActive(RUN_ID)).thenReturn(true);
        assertEquals(0, sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1));
        verify(runStore, never()).update(any());
        verify(runStore, never()).updateIfHeartbeat(any(), anyLong());
    }

    @Test
    @DisplayName("an orphaned RUNNING run is ABORTED with a reason, and its conversations are deleted")
    void orphanIsAbortedAndCleanedUp() throws Exception {
        when(runStore.listByStatus(AgentTestRun.Status.RUNNING, AgentTestRunRecovery.MAX_RUNS_PER_SWEEP)).thenReturn(List.of(running(false)));
        when(memoryStore.getConversationIdsByUserIdPrefix("agent-test:" + RUN_ID + ":")).thenReturn(List.of("c1", "c2"));

        assertEquals(1, sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1), "a legacy run without a heartbeat counts as stopped");

        var captor = ArgumentCaptor.forClass(AgentTestRun.class);
        verify(runStore).updateIfWithoutHeartbeat(captor.capture(), any());
        assertEquals(AgentTestRun.Status.ABORTED, captor.getValue().status());
        assertEquals(AgentTestRunRecovery.ABORT_REASON, captor.getValue().error());
        assertNotNull(captor.getValue().finishedAt());
        verify(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        verify(purgeService).purgeAgentTestConversation("c2", RUN_ID);
    }

    /** A run the erasure of its starter has closed. */
    private AgentTestRun closedByErasure() throws Exception {
        AgentTestRun closed = owned(false, "node-b/boot0001", 42L).withoutPerson("alice", "pseudonym").aborted("closed", 2_000L);
        when(runStore.listAwaitingCleanup(anyInt())).thenReturn(List.of(closed));
        when(memoryStore.getConversationIdsByUserIdPrefix("agent-test:" + RUN_ID + ":")).thenReturn(List.of("c1"));
        return closed;
    }

    /** Long enough for the owner of a closed run to have stopped. */
    private static long afterCleanupDelay() {
        return NOW + ms(AgentTestRunRecovery.cleanupDelayMs(new AgentTestSuite("s", null, null, null, null, List.of())) + 1);
    }

    @Test
    @DisplayName("the conversations of a run closed by an erasure are deleted once its owner had the time to stop")
    void closedRunIsCleanedUp() throws Exception {
        AgentTestRun closed = closedByErasure();

        assertEquals(0, recovery.finishCleanups(NOW));
        assertEquals(0, recovery.finishCleanups(NOW + ms(AgentTestRunRecovery.STALE_AFTER_MS)));
        verifyNoInteractions(purgeService);

        assertEquals(1, recovery.finishCleanups(afterCleanupDelay()));

        verify(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        var written = ArgumentCaptor.forClass(AgentTestRun.class);
        verify(runStore).updateIfWithoutHeartbeat(written.capture(), eq(closed));
        assertNull(written.getValue().conversationCleanup());
        assertEquals("pseudonym", written.getValue().startedBy());
        assertEquals(AgentTestRun.Status.ABORTED, written.getValue().status());
    }

    @Test
    @DisplayName("a run its owner finished, with a conversation left, is cleaned up without touching its result")
    void finishedRunIsCleanedUp() throws Exception {
        AgentTestRun finished = new AgentTestRun(RUN_ID, SUITE_ID, 2, "s", "abcdefabcdefabcdefabcdef", 1, AgentTestRun.Status.PASSED, "alice",
                1_000L, 2_000L, 1_000L, 0.0, 1.0, false, List.of(), 1, 1, 0, List.of(), false, null, "node-b/boot0001", 42L)
                .withPendingCleanup();
        when(runStore.listAwaitingCleanup(anyInt())).thenReturn(List.of(finished));
        when(memoryStore.getConversationIdsByUserIdPrefix("agent-test:" + RUN_ID + ":")).thenReturn(List.of("c1"));

        recovery.finishCleanups(NOW);
        assertEquals(1, recovery.finishCleanups(afterCleanupDelay()));

        verify(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        verify(runStore).updateIfHeartbeat(finished.withoutPendingCleanup().withHeartbeat(43L), 42L);
        verify(runStore, never()).updateIfWithoutHeartbeat(any(), any());
    }

    @Test
    @DisplayName("a closed run stays listed while one of its conversations cannot be deleted")
    void closedRunIsTriedAgain() throws Exception {
        closedByErasure();
        doThrow(new IllegalStateException("db down")).doNothing().when(purgeService).purgeAgentTestConversation("c1", RUN_ID);

        recovery.finishCleanups(NOW);
        assertEquals(0, recovery.finishCleanups(afterCleanupDelay()));
        verify(runStore, never()).updateIfWithoutHeartbeat(any(), any());

        assertEquals(1, recovery.finishCleanups(afterCleanupDelay() + ms(AgentTestRunRecovery.FIRST_CLEANUP_PAUSE_MS)));
        verify(runStore).updateIfWithoutHeartbeat(any(), any());
    }

    @Test
    @DisplayName("a descriptor that could not be deleted is deleted by the next try, and only then is the clean-up complete")
    void failedDescriptorDeleteIsFinishedLater() throws Exception {
        closedByErasure();
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setUserId(AgentTestConversations.userIdFor(RUN_ID, 0, 1));
        Set<String> snapshots = new HashSet<>(Set.of("c1"));
        Set<String> descriptors = new HashSet<>(Set.of("c1"));
        when(memoryStore.getConversationIdsByUserIdPrefix(anyString())).thenAnswer(call -> List.copyOf(snapshots));
        when(memoryStore.loadConversationMemorySnapshot("c1")).thenAnswer(call -> snapshots.contains("c1") ? snapshot : null);
        doAnswer(call -> snapshots.remove("c1")).when(memoryStore).deleteConversationMemorySnapshot("c1");
        var descriptorStore = mock(IConversationDescriptorStore.class);
        doThrow(new IllegalStateException("db down")).doAnswer(call -> descriptors.remove("c1")).when(descriptorStore).deleteAllDescriptor("c1");
        var purge = new ConversationPurgeService(memoryStore, descriptorStore, mock(IConversationService.class), null, null);
        recovery = new AgentTestRunRecovery(runStore, suiteStore, memoryStore, purge, runner, SELF);

        recovery.finishCleanups(NOW);
        assertEquals(0, recovery.finishCleanups(afterCleanupDelay()));
        verify(runStore, never()).updateIfWithoutHeartbeat(any(), any());

        assertEquals(1, recovery.finishCleanups(afterCleanupDelay() + ms(AgentTestRunRecovery.FIRST_CLEANUP_PAUSE_MS)));
        assertEquals(Set.of(), descriptors);
        assertEquals(Set.of(), snapshots);
        verify(runStore).updateIfWithoutHeartbeat(any(), any());
    }

    @Test
    @DisplayName("a delete that keeps failing is tried after growing pauses, at least once an hour, and never given up")
    void failingCleanupIsTriedLessAndLessOften() throws Exception {
        closedByErasure();
        doThrow(new IllegalStateException("db down")).when(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        recovery.finishCleanups(NOW);

        // Tried in minute 0, 1, 3, 7, 15, 31, 63, 123, 183 and so on.
        for (int minute = 0; minute < 24 * 60; minute++) {
            assertEquals(0, recovery.finishCleanups(afterCleanupDelay() + TimeUnit.MINUTES.toNanos(minute)));
        }
        verify(memoryStore, times(6 + 23)).getConversationIdsByUserIdPrefix(anyString());

        doNothing().when(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        assertEquals(1, recovery.finishCleanups(afterCleanupDelay() + TimeUnit.MINUTES.toNanos(25 * 60)));
        verify(runStore).updateIfWithoutHeartbeat(any(), any());
    }

    @Test
    @DisplayName("runs whose clean-up keeps failing do not hide the ones behind them")
    void failingRunsDoNotHideOthers() throws Exception {
        List<AgentTestRun> pending = new ArrayList<>();
        for (int i = 0; i <= AgentTestRunRecovery.MAX_RUNS_PER_SWEEP + 100; i++) {
            pending.add(owned(false, null, null).withId("run-" + i).aborted("closed", 2_000L));
        }
        String healthy = pending.getLast().id();
        when(runStore.listAwaitingCleanup(anyInt())).thenAnswer(call -> pending.subList(0, Math.min(call.<Integer>getArgument(0), pending.size())));
        when(memoryStore.getConversationIdsByUserIdPrefix(anyString())).thenReturn(List.of("c1"));
        doThrow(new IllegalStateException("db down")).when(purgeService).purgeAgentTestConversation(eq("c1"), anyString());
        doNothing().when(purgeService).purgeAgentTestConversation("c1", healthy);

        int finished = 0;
        for (int minute = 0; minute < 60; minute++) {
            finished += recovery.finishCleanups(NOW + TimeUnit.MINUTES.toNanos(minute));
        }

        assertTrue(finished > 0, "the last run was never reached");
        verify(purgeService, atLeastOnce()).purgeAgentTestConversation("c1", healthy);
    }

    @Test
    @DisplayName("a closed run that is still stopping on this node is left to it")
    void closedRunStillStoppingHere() throws Exception {
        closedByErasure();
        when(runner.isActive(RUN_ID)).thenReturn(true);

        recovery.finishCleanups(NOW);
        assertEquals(0, recovery.finishCleanups(afterCleanupDelay()));

        verifyNoInteractions(purgeService);
    }

    @Test
    @DisplayName("the conversations of a closed run are deleted although its suite is gone or cannot be read, after the longest delay")
    void closedRunWithoutItsSuite() throws Exception {
        closedByErasure();
        for (Exception unknown : List.of(new IResourceStore.ResourceNotFoundException("gone"), new IResourceStore.ResourceStoreException("down"),
                new IllegalStateException("damaged"))) {
            reset(suiteStore);
            clearInvocations(purgeService);
            when(suiteStore.read(SUITE_ID, 2)).thenThrow(unknown);

            recovery.finishCleanups(NOW);
            assertEquals(0, recovery.finishCleanups(afterCleanupDelay()), "its last turn may have been a long one");
            verifyNoInteractions(purgeService);
            assertEquals(1, recovery.finishCleanups(NOW + ms(AgentTestRunRecovery.cleanupDelayMs(null) + 1)), unknown.toString());
            verify(purgeService).purgeAgentTestConversation("c1", RUN_ID);
        }
    }

    @Test
    @DisplayName("a closed run stays listed while its conversations cannot be looked up")
    void closedRunWhoseConversationsCannotBeListed() throws Exception {
        closedByErasure();
        when(memoryStore.getConversationIdsByUserIdPrefix(anyString())).thenThrow(new IllegalStateException("db down"));

        recovery.finishCleanups(NOW);
        assertEquals(0, recovery.finishCleanups(afterCleanupDelay()));
        verify(runStore, never()).updateIfWithoutHeartbeat(any(), any());
    }

    @Test
    void keptConversationsStayKept() throws Exception {
        when(runStore.listByStatus(AgentTestRun.Status.RUNNING, AgentTestRunRecovery.MAX_RUNS_PER_SWEEP)).thenReturn(List.of(running(true)));

        sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1);

        verify(runStore).updateIfWithoutHeartbeat(any(AgentTestRun.class), any());
        verifyNoInteractions(purgeService);
    }

    @Test
    @DisplayName("a cleanup failure never stops the sweep")
    void cleanupFailureIsContained() throws Exception {
        when(runStore.listByStatus(AgentTestRun.Status.RUNNING, AgentTestRunRecovery.MAX_RUNS_PER_SWEEP)).thenReturn(List.of(running(false)));
        when(memoryStore.getConversationIdsByUserIdPrefix(anyString())).thenThrow(new IllegalStateException("db down"));

        assertEquals(1, sweepTwice(AgentTestRunRecovery.STALE_AFTER_MS + 1));
    }
}
