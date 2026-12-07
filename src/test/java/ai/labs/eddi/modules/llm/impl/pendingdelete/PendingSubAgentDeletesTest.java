/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.engine.model.Deployment.Environment;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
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
        return new PendingSubAgentDeletes(store, agentStore, deploymentStore, registry, maxPerSweep, maxAttempts);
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
        var service = new PendingSubAgentDeletes(broken, agentStore, deploymentStore, registry, 50, 10);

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
        new PendingSubAgentDeletes(broken, agentStore, deploymentStore, registry, 50, 10).sweep();
    }

    @Test
    @DisplayName("unconfirmed: a configuration that survived the failed delete gets its deployment records back; nothing is deleted")
    void unconfirmedSurvivorIsRestored() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        var service = service(50, 10);
        assertTrue(service.recordUnconfirmed("a1", List.of(PendingSubAgentDeletes.deploymentRecord(Environment.production, 2),
                PendingSubAgentDeletes.deploymentRecord(Environment.test, 1))));
        assertEquals(1.0, count("recorded_unconfirmed"));

        service.retryDue(due());

        verify(deploymentStore).setDeploymentInfo("production", "a1", 2, DeploymentStatus.deployed);
        verify(deploymentStore).setDeploymentInfo("test", "a1", 1, DeploymentStatus.deployed);
        verify(agentStore, never()).deleteHistoryIfNoCurrentVersion(anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("survived"));
        assertEquals(0.0, count("abandoned"));
    }

    @Test
    @DisplayName("unconfirmed: a configuration confirmed gone is cleaned up like any partial delete")
    void unconfirmedGoneIsCleanedUp() throws Exception {
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1"));

        service.retryDue(due());

        verify(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        verify(deploymentStore).deleteDeploymentInfos("a1");
        verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("cleared"));
    }

    @Test
    @DisplayName("unconfirmed: still unreadable keeps the marker and what to restore")
    void unconfirmedUnreadableKeepsTheMarker() throws Exception {
        doThrow(new IllegalStateException("store down")).when(agentStore).hasCurrentVersionOnPrimary("a1");
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1"));

        service.retryDue(due());

        PendingSubAgentDelete marker = store.find("a1");
        assertTrue(marker.unconfirmed());
        assertEquals(List.of("production:1"), marker.restoreRecords());
        assertEquals(1, marker.attempts());
        assertEquals(1.0, count("retry_failed"));
        verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("unconfirmed: confirmed gone but the history removal fails, the marker is no longer unconfirmed")
    void unconfirmedBecomesConfirmedOnceGone() throws Exception {
        doThrow(new IllegalStateException("down")).when(agentStore).deleteHistoryIfNoCurrentVersion("a1");
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1"));

        service.retryDue(due());

        PendingSubAgentDelete marker = store.find("a1");
        assertFalse(marker.unconfirmed(), "a later current version is a new write, not the survivor");
        assertEquals(List.of(), marker.restoreRecords());
        assertTrue(marker.historyLeft());
        assertFalse(marker.recordsLeft());
    }

    @Test
    @DisplayName("unconfirmed: a restore that fails keeps the marker for another try")
    void unconfirmedRestoreFailureIsRetried() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        doThrow(new IllegalStateException("down")).when(deploymentStore).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1"));

        service.retryDue(due());

        PendingSubAgentDelete marker = store.find("a1");
        assertTrue(marker.unconfirmed());
        assertEquals(List.of("production:1"), marker.restoreRecords());
        assertEquals(1, marker.attempts());
        assertEquals(0.0, count("survived"));
        assertEquals(1.0, count("retry_failed"));
    }

    @Test
    @DisplayName("unconfirmed: a marker that cannot be written is reported")
    void unconfirmedRecordFailureIsReported() {
        IPendingSubAgentDeleteStore failing = mock(IPendingSubAgentDeleteStore.class);
        doThrow(new IPendingSubAgentDeleteStore.StoreException("down", null)).when(failing).recordUnconfirmed(anyString(), any(), any());
        var service = new PendingSubAgentDeletes(failing, agentStore, deploymentStore, registry, 50, 10);

        assertFalse(service.recordUnconfirmed("a1", List.of()));
        assertEquals(1.0, count("record_failed"));
    }

    @Test
    @DisplayName("unconfirmed: any store failure while restoring keeps the marker, an IllegalArgumentException too")
    void unconfirmedRestoreFailureOfAnyKindIsRetried() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(true);
        doThrow(new IllegalArgumentException("bad write")).when(deploymentStore).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1", "nonsense"));

        service.retryDue(due());

        assertNotNull(store.find("a1"), "not restored, so not dropped");
        assertEquals(0.0, count("survived"));
    }

    @Test
    @DisplayName("unconfirmed: once read gone, a configuration written later is a new write and is left alone")
    void unconfirmedGoneThenWrittenAgainIsAbandoned() throws Exception {
        when(agentStore.hasCurrentVersionOnPrimary("a1")).thenReturn(false, true);
        var service = service(50, 10);
        service.recordUnconfirmed("a1", List.of("production:1"));

        service.retryDue(due());

        verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
        assertNull(store.find("a1"));
        assertEquals(1.0, count("abandoned"));
    }
}
