/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A permanent delete of a sub-agent that removed its current version but left
 * its history or deployment records behind used to be logged and forgotten.
 * {@link PendingSubAgentDeletes} keeps a durable marker and retries it.
 */
@DisplayName("PendingSubAgentDeletes")
class PendingSubAgentDeletesTest {

    private InMemoryPendingSubAgentDeleteStore store;
    private IAgentStore agentStore;
    private IDeploymentStore deploymentStore;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryPendingSubAgentDeleteStore();
        agentStore = mock(IAgentStore.class);
        deploymentStore = mock(IDeploymentStore.class);
        registry = new SimpleMeterRegistry();
        when(agentStore.hasCurrentVersionOnPrimary(anyString())).thenReturn(false);
        when(agentStore.deleteHistoryIfNoCurrentVersion(anyString())).thenReturn(true);
    }

    private PendingSubAgentDeletes service(int maxPerSweep, int maxAttempts) {
        return new PendingSubAgentDeletes(store, agentStore, deploymentStore, registry, maxPerSweep, maxAttempts, (IConversationLeaseManager) null);
    }

    private double count(String outcome) {
        return registry.counter(PendingSubAgentDeletes.METRIC, "outcome", outcome).count();
    }

    private static Instant due() {
        return Instant.now().plus(PendingSubAgentDeletes.BASE_BACKOFF).plusSeconds(1);
    }

    @Test
    @DisplayName("a partial delete writes a marker naming what was left, due after the first backoff")
    void recordWritesAMarker() {
        assertTrue(service(50, 10).record("a1", true, false));

        PendingSubAgentDelete marker = store.find("a1");
        assertNotNull(marker);
        assertTrue(marker.historyLeft());
        assertFalse(marker.recordsLeft());
        assertTrue(marker.nextAttemptAtMs() > Instant.now().toEpochMilli(), "not retried in the same breath");
        assertEquals(1.0, count("recorded"));
    }

    @Test
    @DisplayName("nothing left, no marker")
    void nothingLeftWritesNothing() {
        assertTrue(service(50, 10).record("a1", false, false));
        assertNull(store.find("a1"));
    }

    @Test
    @DisplayName("a marker that cannot be written is reported, never thrown")
    void recordFailureIsReported() {
        IPendingSubAgentDeleteStore broken = mock(IPendingSubAgentDeleteStore.class);
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(broken).record(anyString(), anyBoolean(), anyBoolean(), any());
        var service = new PendingSubAgentDeletes(broken, agentStore, deploymentStore, registry, 50, 10, (IConversationLeaseManager) null);

        assertFalse(service.record("a1", true, true));
        assertEquals(1.0, registry.counter(PendingSubAgentDeletes.METRIC, "outcome", "record_failed").count());
    }

    @Test
    @DisplayName("a retry that removes every leftover clears the marker")
    void successfulRetryClearsTheMarker() throws Exception {
        var service = service(50, 10);
        service.record("a1", true, true);

        assertEquals(1, service.retryDue(due()));

        verify(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        verify(agentStore, never()).deleteAllPermanently(anyString());
        verify(deploymentStore).deleteDeploymentInfos("a1");
        assertNull(store.find("a1"));
        assertEquals(1.0, count("cleared"));
    }

    @Test
    @DisplayName("an agent written under the id before the history removal keeps everything; the marker is dropped")
    void historyRemovalRefusedByACurrentVersion() throws Exception {
        when(agentStore.deleteHistoryIfNoCurrentVersion("a1")).thenReturn(false);
        var service = service(50, 10);
        service.record("a1", true, true);

        service.retryDue(due());

        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("abandoned"));
        assertEquals(0.0, count("cleared"));
    }

    @Test
    @DisplayName("an agent written under the id after the history removal keeps its deployment records")
    void recordsAreCheckedAgainAfterTheHistory() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(false, true);
        var service = service(50, 10);
        service.record("a1", true, true);

        service.retryDue(due());

        verify(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("abandoned"));
    }

    @Test
    @DisplayName("a records-only marker reads the current version once")
    void recordsOnlyMarkerChecksOnce() throws Exception {
        var service = service(50, 10);
        service.record("a1", false, true);

        service.retryDue(due());

        verify(agentStore, times(1)).hasCurrentVersionOnPrimary("a1");
        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        verify(deploymentStore).deleteDeploymentInfos("a1");
        assertNull(store.find("a1"));
    }

    @Test
    @DisplayName("a pass past half the claim starts no more retries; the rest of its batch lapses to a later sweep")
    void passStopsBeforeItsClaimsLapse() throws Exception {
        var service = service(50, 10);
        service.record("a1", true, false);
        service.record("a2", true, false);
        service.record("a3", true, false);
        long step = PendingSubAgentDeletes.CLAIM_BUDGET.toNanos() + 1;
        long[] clock = {0};
        // started, then before each marker: the first is in budget, the second past it.
        service.nanoTime = () -> {
            long t = clock[0];
            clock[0] += step / 2 + 1;
            return t;
        };

        assertEquals(3, service.retryDue(due()));

        verify(agentStore, times(1)).deleteHistoryIfNoCurrentVersion(anyString());
        assertEquals(2, store.markers.size(), "two markers stay, still claimed until the claim lapses");
        store.markers.values().forEach(marker -> assertNotNull(marker.claimId()));
    }

    @Test
    @DisplayName("a failed retry keeps the marker with what is still left, one more attempt and a longer wait")
    void failedRetryKeepsTheMarkerWithBackoff() throws Exception {
        var service = service(50, 10);
        service.record("a1", true, true);
        doThrow(new IllegalStateException("history still failing")).when(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        Instant now = due();

        service.retryDue(now);

        PendingSubAgentDelete marker = store.find("a1");
        assertNotNull(marker, "leftovers remain, so the marker stays");
        assertTrue(marker.historyLeft());
        assertFalse(marker.recordsLeft(), "the records went, so only the history is retried");
        assertEquals(1, marker.attempts());
        assertEquals(now.plus(PendingSubAgentDeletes.backoff(1)).toEpochMilli(), marker.nextAttemptAtMs());
        assertNull(marker.claimId());
        assertEquals(1.0, count("retry_failed"));

        // Not due before its backoff ran out.
        assertEquals(0, service.retryDue(now.plusSeconds(1)));
    }

    @Test
    @DisplayName("an unreadable agent store counts as a failed attempt and deletes nothing")
    void unreadableAgentIsAFailedAttempt() throws Exception {
        doThrow(new IllegalStateException("store down")).when(agentStore).hasCurrentVersionOnPrimary("a1");
        var service = service(50, 10);
        service.record("a1", true, false);

        service.retryDue(due());

        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        assertEquals(1, store.find("a1").attempts());
    }

    @Test
    @DisplayName("after the last attempt the marker stays, exhausted, and is not retried again")
    void retriesAreBounded() throws Exception {
        var service = service(50, 2);
        service.record("a1", true, false);
        doThrow(new IllegalStateException("down")).when(agentStore).deleteHistoryIfNoCurrentVersion("a1");

        Instant now = due();
        service.retryDue(now);
        now = now.plus(PendingSubAgentDeletes.backoff(1)).plusSeconds(1);
        service.retryDue(now);

        PendingSubAgentDelete marker = store.find("a1");
        assertTrue(marker.exhausted());
        assertEquals(2, marker.attempts());
        assertEquals(1.0, count("exhausted"));
        assertEquals(0, service.retryDue(now.plus(Duration.ofDays(30))));
    }

    @Test
    @DisplayName("one sweep retries at most max-per-sweep markers")
    void sweepIsCapped() {
        var service = service(2, 10);
        service.record("a1", true, false);
        service.record("a2", true, false);
        service.record("a3", true, false);

        assertEquals(2, service.retryDue(due()));
        assertEquals(1, store.markers.size());
        assertEquals(1, service.retryDue(due()));
        assertTrue(store.markers.isEmpty());
    }

    @Test
    @DisplayName("an id that has a current version on the primary is never deleted; its marker is dropped")
    void anAgentThatExistsAgainIsLeftAlone() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        var service = service(50, 10);
        service.record("a1", true, true);

        service.retryDue(due());

        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("abandoned"));
    }

    @Test
    @DisplayName("backoff doubles from one minute and stops at six hours")
    void backoffDoublesAndIsCapped() {
        assertEquals(Duration.ofMinutes(1), PendingSubAgentDeletes.backoff(1));
        assertEquals(Duration.ofMinutes(2), PendingSubAgentDeletes.backoff(2));
        assertEquals(Duration.ofMinutes(8), PendingSubAgentDeletes.backoff(4));
        assertEquals(Duration.ofHours(6), PendingSubAgentDeletes.backoff(12));
        assertEquals(Duration.ofHours(6), PendingSubAgentDeletes.backoff(1000));
    }

    @Test
    @DisplayName("a sweep whose store is down logs and returns")
    void sweepNeverThrows() {
        IPendingSubAgentDeleteStore broken = mock(IPendingSubAgentDeleteStore.class);
        when(broken.claimDue(any(), any(), anyString(), anyInt()))
                .thenThrow(new IPendingSubAgentDeleteStore.StoreException("down", null));
        new PendingSubAgentDeletes(broken, agentStore, deploymentStore, registry, 50, 10, (IConversationLeaseManager) null).sweep();
    }

    private static Instant intentDue() {
        return Instant.now().plus(PendingSubAgentDeletes.INTENT_GRACE).plusSeconds(1);
    }

    private static String entry(Environment environment, int version) {
        return PendingSubAgentDeletes.deploymentRecord(environment, version, "t1");
    }

    @Test
    @DisplayName("intent: not due before the grace period, past any teardown still working on it")
    void intentWaitsForItsGrace() {
        var service = service(50, 10);
        assertTrue(service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false));

        assertEquals(0, service.retryDue(due()));
        assertNotNull(store.find("a1"));
        assertEquals("t1", store.find("a1").intentId());
    }

    @Test
    @DisplayName("intent: a configuration that survived gets back each record still carrying the teardown's token; nothing is deleted")
    void intentSurvivorIsRestored() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        when(deploymentStore.setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString())).thenReturn(true);
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 2), entry(Environment.test, 1)), false);

        service.retryDue(intentDue());

        verify(deploymentStore).setDeployedIfUnchanged("production", "a1", 2, "t1");
        verify(deploymentStore).setDeployedIfUnchanged("test", "a1", 1, "t1");
        verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("survived"));
        assertEquals(0.0, count("abandoned"));
    }

    @Test
    @DisplayName("intent: a record decided since (its token gone) is left as decided, and leaves the marker")
    void intentNewerDecisionWins() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        when(deploymentStore.setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString())).thenReturn(false);
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("survived"));
    }

    @Test
    @DisplayName("intent: each record leaves the marker once handled, so a retry after a partial failure never writes it again")
    void intentRestoreProgressIsPersisted() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        when(deploymentStore.setDeployedIfUnchanged("production", "a1", 1, "t1")).thenReturn(true);
        when(deploymentStore.setDeployedIfUnchanged("test", "a1", 1, "t1")).thenThrow(new IllegalStateException("down")).thenReturn(true);
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1), entry(Environment.test, 1)), false);

        service.retryDue(intentDue());

        PendingSubAgentDelete marker = store.find("a1");
        assertEquals(List.of(entry(Environment.test, 1)), marker.restoreRecords(), "the restored record is off the list");
        assertTrue(marker.unconfirmed());
        assertEquals(1, marker.attempts());
        assertEquals(1.0, count("retry_failed"));

        // An operator undeploys production version 1 now; the retry must not write it
        // back.
        service.retryDue(Instant.ofEpochMilli(marker.nextAttemptAtMs()).plusSeconds(1));

        verify(deploymentStore, times(1)).setDeployedIfUnchanged("production", "a1", 1, "t1");
        verify(deploymentStore, times(2)).setDeployedIfUnchanged("test", "a1", 1, "t1");
        assertNull(store.find("a1"));
        assertEquals(1.0, count("survived"));
    }

    @Test
    @DisplayName("intent: a record restored but not yet taken off the marker is refused by its token on the next retry")
    void intentRestoredButNotRemovedIsNotWrittenTwice() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        // Restored once; after that the record no longer carries the token.
        when(deploymentStore.setDeployedIfUnchanged("production", "a1", 1, "t1")).thenReturn(true, false);
        boolean[] failOnce = {true};
        store = new InMemoryPendingSubAgentDeleteStore() {
            @Override
            public synchronized boolean removeRestoreRecord(String agentId, String claimId, String restoreRecord) {
                if (failOnce[0]) {
                    failOnce[0] = false;
                    throw new IPendingSubAgentDeleteStore.StoreException("down", null);
                }
                return super.removeRestoreRecord(agentId, claimId, restoreRecord);
            }
        };
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());
        assertEquals(List.of(entry(Environment.production, 1)), store.find("a1").restoreRecords());
        service.retryDue(Instant.ofEpochMilli(store.find("a1").nextAttemptAtMs()).plusSeconds(1));

        verify(deploymentStore, times(2)).setDeployedIfUnchanged("production", "a1", 1, "t1");
        assertNull(store.find("a1"));
        assertEquals(1.0, count("survived"));
    }

    @Test
    @DisplayName("intent: a configuration confirmed gone is cleaned up like any partial delete")
    void intentGoneIsCleanedUp() throws Exception {
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        verify(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        verify(deploymentStore).deleteDeploymentInfos("a1");
        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("cleared"));
    }

    @Test
    @DisplayName("intent: a configuration confirmed gone has its descriptor flagged, which the teardown never learned to do")
    void intentGoneRetiresTheDescriptor() throws Exception {
        IDocumentDescriptorStore descriptors = descriptorOf("a1");
        var service = service(50, 10);
        service.descriptorStore = descriptors;
        service.recordIntent("a1", "t1", List.of(), true);

        service.retryDue(intentDue());

        verify(descriptors).setDescriptor(eq("a1"), eq(1), any(DocumentDescriptor.class), eq(ChangeKind.DELETE_PERMANENT));
    }

    @Test
    @DisplayName("a confirmed marker's descriptor was flagged by its teardown: not flagged again")
    void confirmedMarkerDoesNotRetireTheDescriptorAgain() throws Exception {
        IDocumentDescriptorStore descriptors = descriptorOf("a1");
        var service = service(50, 10);
        service.descriptorStore = descriptors;
        service.record("a1", true, false);

        service.retryDue(intentDue());

        verify(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        verify(descriptors, never()).setDescriptor(anyString(), anyInt(), any(), any());
    }

    private static IDocumentDescriptorStore descriptorOf(String agentId) throws Exception {
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(descriptors.getCurrentResourceId(agentId)).thenReturn(current);
        when(descriptors.readDescriptorWithHistory(agentId, 1)).thenReturn(new DocumentDescriptor());
        return descriptors;
    }

    @Test
    @DisplayName("intent: still unreadable keeps the marker and what to restore")
    void intentUnreadableKeepsTheMarker() throws Exception {
        doThrow(new IllegalStateException("store down")).when(agentStore).hasCurrentVersionOnPrimary("a1");
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        PendingSubAgentDelete marker = store.find("a1");
        assertTrue(marker.unconfirmed());
        assertEquals(List.of(entry(Environment.production, 1)), marker.restoreRecords());
        assertEquals(1, marker.attempts());
        assertEquals(1.0, count("retry_failed"));
        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
    }

    @Test
    @DisplayName("intent: confirmed gone but the history removal fails, the marker is no longer unconfirmed")
    void intentBecomesConfirmedOnceGone() throws Exception {
        doThrow(new IllegalStateException("down")).when(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        PendingSubAgentDelete marker = store.find("a1");
        assertFalse(marker.unconfirmed(), "a later current version is a new write, not the survivor");
        assertEquals(List.of(), marker.restoreRecords());
        assertNull(marker.intentId());
        assertTrue(marker.historyLeft());
        assertFalse(marker.recordsLeft());
    }

    @Test
    @DisplayName("intent: an intent that cannot be written is reported, and the caller must not delete")
    void intentFailureIsReported() {
        IPendingSubAgentDeleteStore failing = mock(IPendingSubAgentDeleteStore.class);
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(failing).recordIntent(anyString(), anyString(), any(),
                anyBoolean(), any());
        var service = new PendingSubAgentDeletes(failing, agentStore, deploymentStore, registry, 50, 10, (IConversationLeaseManager) null);

        assertFalse(service.recordIntent("a1", "t1", List.of(), false));
        assertEquals(1.0, count("intent_failed"));
    }

    @Test
    @DisplayName("intent: a write that throws anything keeps the record for another try; an unreadable record is dropped")
    void intentRestoreFailureOfAnyKindIsRetried() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        doThrow(new IllegalArgumentException("bad write")).when(deploymentStore).setDeployedIfUnchanged(anyString(), anyString(), anyInt(),
                anyString());
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1), "nonsense", "production:1"), false);

        service.retryDue(intentDue());

        assertEquals(List.of(entry(Environment.production, 1)), store.find("a1").restoreRecords(), "not restored, so not dropped");
        assertEquals(0.0, count("survived"));
    }

    @Test
    @DisplayName("intent: once read gone, a configuration written later is a new write and is left alone")
    void intentGoneThenWrittenAgainIsAbandoned() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(false, true);
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("abandoned"));
    }

    @Test
    @DisplayName("an agent whose guard is held elsewhere is deferred: nothing written, no attempt counted")
    void heldGuardDefers() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            SubAgentLocks.lockFor("a1").lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                SubAgentLocks.lockFor("a1").unlock();
            }
        });
        holder.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            assertEquals(1, service.retryDue(intentDue()));
        } finally {
            release.countDown();
            holder.join();
        }

        verify(agentStore, never()).hasCurrentVersionOnPrimary("a1");
        PendingSubAgentDelete marker = store.find("a1");
        assertEquals(0, marker.attempts());
        assertEquals(List.of(entry(Environment.production, 1)), marker.restoreRecords());
        assertEquals(1.0, count("deferred"));
    }

    private static IConversationLeaseManager clusteredLeases(Long fence, boolean lost) {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        LeaseHandle handle = mock(LeaseHandle.class);
        when(handle.fence()).thenReturn(fence);
        when(handle.isLost()).thenReturn(lost);
        when(leases.acquireKey(anyString(), any(Duration.class))).thenReturn(CompletableFuture.completedFuture(handle));
        return leases;
    }

    @Test
    @DisplayName("a degraded cluster lease (unfenced) defers the marker: nothing read, nothing written, no attempt counted")
    void degradedLeaseDefers() throws Exception {
        var service = new PendingSubAgentDeletes(store, agentStore, deploymentStore, registry, 50, 10, clusteredLeases(null, false));
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        verify(agentStore, never()).hasCurrentVersionOnPrimary("a1");
        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
        assertEquals(0, store.find("a1").attempts());
        assertEquals(1.0, count("deferred"));
    }

    @Test
    @DisplayName("a lease lost before a restore or a delete writes nothing; the claim lapses to a later sweep")
    void lostLeaseWritesNothing() throws Exception {
        var service = new PendingSubAgentDeletes(store, agentStore, deploymentStore, registry, 50, 10, clusteredLeases(1L, true));
        when(agentStore.hasCurrentVersionOnPrimary("survivor")).thenReturn(true);
        service.recordIntent("survivor", "t1", List.of(entry(Environment.production, 1)), false);
        service.recordIntent("gone", "t2", List.of(), false);

        service.retryDue(intentDue());

        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertEquals(List.of(entry(Environment.production, 1)), store.find("survivor").restoreRecords());
        assertNotNull(store.find("survivor").claimId(), "still claimed: it lapses");
        assertNotNull(store.find("gone"));
        assertEquals(0, store.find("gone").attempts());
    }

    @Test
    @DisplayName("a marker recorded again while the sweep waited for the guard is left to the newer record")
    void recordedAgainWhileWaitingIsLeftAlone() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        boolean[] first = {true};
        store = new InMemoryPendingSubAgentDeleteStore() {
            @Override
            public PendingSubAgentDelete find(String agentId) {
                if (first[0]) {
                    // A teardown records its intent while this sweep waits for the guard.
                    first[0] = false;
                    recordIntent(agentId, "t2", List.of(), true, Instant.now().plus(PendingSubAgentDeletes.INTENT_GRACE));
                }
                return super.find(agentId);
            }
        };
        var service = service(50, 10);
        service.recordIntent("a1", "t1", List.of(entry(Environment.production, 1)), false);

        service.retryDue(intentDue());

        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), anyString(), anyInt(), anyString());
        assertEquals("t2", store.find("a1").intentId());
        assertEquals(0.0, count("survived"));
    }

    @Test
    @DisplayName("clearing, withdrawing and superseding an intent never throw")
    void intentHousekeepingNeverThrows() {
        IPendingSubAgentDeleteStore failing = mock(IPendingSubAgentDeleteStore.class);
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(failing).clearIntent(anyString(), anyString());
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(failing).withdrawIntent(anyString(), anyString());
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(failing).clearRestoreRecords(anyString());
        var service = new PendingSubAgentDeletes(failing, agentStore, deploymentStore, registry, 50, 10, (IConversationLeaseManager) null);

        service.clearIntent("a1", "t1");
        service.withdrawIntent("a1", "t1");
        assertFalse(service.clearRestoreRecords("a1"));
    }
}
