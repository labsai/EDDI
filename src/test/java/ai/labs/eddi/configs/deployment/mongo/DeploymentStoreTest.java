/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment.mongo;

import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.RecordingEventBus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("DeploymentStore cluster announcements")
class DeploymentStoreTest {

    @Test
    @DisplayName("an unrecorded deploy is announced to the other nodes without touching the store")
    void announcesTransientDeployment() {
        IDeploymentStorage storage = mock(IDeploymentStorage.class);
        DeploymentStore store = new DeploymentStore(storage);
        RecordingEventBus events = new RecordingEventBus();
        store.clusterEvents = events;

        store.announceTransientDeployment("production", "agent7", 3);

        assertEquals(1, events.published.size());
        var published = events.published.get(0);
        assertEquals(ClusterEvent.DEPLOYMENT_CHANGED, published.type());
        assertEquals(DeploymentStore.TRANSIENT, published.payload().get("status"));
        assertEquals("agent7", published.payload().get("agentId"));
        assertEquals(3, published.payload().get("version"));
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("a conditional write is announced only when it applied")
    void conditionalWritesAnnounceOnlyWhenApplied() {
        IDeploymentStorage storage = mock(IDeploymentStorage.class);
        when(storage.setUndeployedIfDeployed("production", "agent7", 3, "t1")).thenReturn(true);
        when(storage.setDeployedIfUnchanged("production", "agent7", 3, "t1")).thenReturn(false);
        DeploymentStore store = new DeploymentStore(storage);
        RecordingEventBus events = new RecordingEventBus();
        store.clusterEvents = events;

        assertTrue(store.setUndeployedIfDeployed("production", "agent7", 3, "t1"));
        assertFalse(store.setDeployedIfUnchanged("production", "agent7", 3, "t1"));

        assertEquals(1, events.published.size(), "the refused restore decided nothing");
        assertEquals("undeployed", events.published.get(0).payload().get("status"));
    }

    @Test
    @DisplayName("clearing earlier teardowns' write tokens is not announced: no record changes status")
    void clearingWriteTokensIsNotAnnounced() {
        IDeploymentStorage storage = mock(IDeploymentStorage.class);
        when(storage.clearWriteTokensOfUndeployed("agent7")).thenReturn(2L);
        DeploymentStore store = new DeploymentStore(storage);
        RecordingEventBus events = new RecordingEventBus();
        store.clusterEvents = events;

        assertEquals(2L, store.clearWriteTokensOfUndeployed("agent7"));

        assertTrue(events.published.isEmpty());
    }
}
