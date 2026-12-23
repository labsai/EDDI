/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors.mongo;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ConfigChangeRecorder;
import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for {@link DocumentDescriptorStore}: delegation to the internal
 * DescriptorStore, and the change-log row each write records.
 */
@SuppressWarnings("unchecked")
@DisplayName("DocumentDescriptorStore")
class DocumentDescriptorStoreTest {

    private DocumentDescriptorStore store;
    private DescriptorStore<DocumentDescriptor> internalStore;
    private ConfigChangeRecorder recorder;

    @BeforeEach
    void setUp() throws Exception {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        IDocumentBuilder documentBuilder = mock(IDocumentBuilder.class);
        IResourceStorage<DocumentDescriptor> storage = mock(IResourceStorage.class);
        doReturn(storage).when(storageFactory).create(anyString(), any(), any());

        recorder = mock(ConfigChangeRecorder.class);
        store = new DocumentDescriptorStore(storageFactory, documentBuilder, recorder);

        // Replace internal descriptorStore with a mock for test isolation
        internalStore = mock(DescriptorStore.class);
        var field = DocumentDescriptorStore.class.getDeclaredField("descriptorStore");
        field.setAccessible(true);
        field.set(store, internalStore);
    }

    private IResourceStore.IResourceId mockResourceId(String id, int version) {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        doReturn(id).when(resourceId).getId();
        doReturn(version).when(resourceId).getVersion();
        return resourceId;
    }

    // ==================== readDescriptors ====================

    @Test
    @DisplayName("readDescriptors delegates to internal store")
    void readDescriptors() throws Exception {
        List<DocumentDescriptor> expected = List.of(new DocumentDescriptor());
        doReturn(expected).when(internalStore).readDescriptors("agents", "filter", 0, 10, false);

        List<DocumentDescriptor> result = store.readDescriptors("agents", "filter", 0, 10, false);

        assertSame(expected, result);
        verify(internalStore).readDescriptors("agents", "filter", 0, 10, false);
    }

    // ==================== readDescriptor ====================

    @Test
    @DisplayName("readDescriptor delegates to internal store")
    void readDescriptor() throws Exception {
        DocumentDescriptor expected = new DocumentDescriptor();
        doReturn(expected).when(internalStore).readDescriptor("res-1", 1);

        DocumentDescriptor result = store.readDescriptor("res-1", 1);

        assertSame(expected, result);
    }

    // ==================== readDescriptorWithHistory ====================

    @Test
    @DisplayName("readDescriptorWithHistory delegates to internal store")
    void readDescriptorWithHistory() throws Exception {
        DocumentDescriptor expected = new DocumentDescriptor();
        doReturn(expected).when(internalStore).readDescriptorWithHistory("res-1", 1);

        DocumentDescriptor result = store.readDescriptorWithHistory("res-1", 1);

        assertSame(expected, result);
    }

    // ==================== writes, and what they record ====================

    private static final URI AGENT_V2 = URI.create("eddi://ai.labs.agent/agentstore/agents/res-1?version=2");

    private static DocumentDescriptor describing(URI resource) {
        DocumentDescriptor descriptor = new DocumentDescriptor();
        descriptor.setResource(resource);
        return descriptor;
    }

    private static UnaryOperator<DocumentDescriptor> anyChange() {
        return any();
    }

    @Test
    @DisplayName("updateDescriptor delegates, returns the new version and records the update against the version before")
    void updateDescriptor() throws Exception {
        DocumentDescriptor descriptor = describing(AGENT_V2);
        doReturn(2).when(internalStore).updateDescriptor(eq("res-1"), eq(1), anyChange());

        Integer version = store.updateDescriptor("res-1", 1, descriptor, ChangeKind.UPDATE);

        assertEquals(2, version);
        verify(recorder).record(ChangeKind.UPDATE, AGENT_V2, 1);
    }

    @Test
    @DisplayName("an update of another kind carries no base version")
    void updateOfAnotherKind() throws Exception {
        DocumentDescriptor descriptor = describing(AGENT_V2);

        store.updateDescriptor("res-1", 1, descriptor, ChangeKind.SYNC);

        verify(recorder).record(ChangeKind.SYNC, AGENT_V2, null);
    }

    @Test
    @DisplayName("setDescriptor delegates and records its kind")
    void setDescriptor() throws Exception {
        DocumentDescriptor descriptor = describing(AGENT_V2);

        store.setDescriptor("res-1", 1, descriptor, ChangeKind.RENAME);

        verify(internalStore).rewriteDescriptor(eq("res-1"), eq(1), anyChange());
        verify(recorder).record(ChangeKind.RENAME, AGENT_V2, null);
    }

    @Test
    @DisplayName("F1: a conversation descriptor is never written through the configuration shape — set or update")
    void conversationDescriptorWriteIsRefused() throws Exception {
        DocumentDescriptor conversation = new DocumentDescriptor();
        conversation.setResource(URI.create("eddi://ai.labs.conversation/conversationstore/conversations/conv-1?version=0"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.setDescriptor("conv-1", 0, conversation, ChangeKind.UPDATE));
        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.updateDescriptor("conv-1", 0, conversation, ChangeKind.UPDATE));
        verifyNoInteractions(internalStore);
        verifyNoInteractions(recorder);
    }

    @Test
    @DisplayName("a refused write records nothing")
    void aRefusedWriteRecordsNothing() throws Exception {
        DocumentDescriptor descriptor = describing(AGENT_V2);
        doThrow(new IResourceStore.ResourceModifiedException("stale")).when(internalStore).updateDescriptor(eq("res-1"), eq(1), anyChange());

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> store.updateDescriptor("res-1", 1, descriptor, ChangeKind.UPDATE));

        verifyNoInteractions(recorder);
    }

    @Test
    @DisplayName("createDescriptor delegates and records its kind")
    void createDescriptor() throws Exception {
        DocumentDescriptor descriptor = describing(AGENT_V2);

        store.createDescriptor("res-1", 2, descriptor, ChangeKind.CREATE);

        verify(internalStore).createDescriptor("res-1", 2, descriptor);
        verify(recorder).record(ChangeKind.CREATE, AGENT_V2, null);
    }

    // ==================== getCurrentResourceId ====================

    @Test
    @DisplayName("getCurrentResourceId delegates to internal store")
    void getCurrentResourceId() throws Exception {
        IResourceStore.IResourceId expected = mockResourceId("res-1", 1);
        doReturn(expected).when(internalStore).getCurrentResourceId("res-1");

        IResourceStore.IResourceId result = store.getCurrentResourceId("res-1");

        assertSame(expected, result);
    }

    // ==================== removals ====================

    @Test
    @DisplayName("deleteDescriptor reads what it removes first, so the row names the resource")
    void deleteDescriptor() throws Exception {
        doReturn(describing(AGENT_V2)).when(internalStore).readDescriptorWithHistory("res-1", 1);

        store.deleteDescriptor("res-1", 1, ChangeKind.DELETE);

        verify(internalStore).deleteDescriptor("res-1", 1);
        verify(recorder).record(ChangeKind.DELETE, AGENT_V2, null);
    }

    @Test
    @DisplayName("deleteAllDescriptor reads the current descriptor first; with none, the row is recorded by id")
    void deleteAllDescriptor() throws Exception {
        IResourceStore.IResourceId current = mockResourceId("res-1", 2);
        doReturn(current).when(internalStore).getCurrentResourceId("res-1");
        doReturn(describing(AGENT_V2)).when(internalStore).readDescriptorWithHistory("res-1", 2);

        store.deleteAllDescriptor("res-1", ChangeKind.DELETE_PERMANENT);

        verify(internalStore).deleteAllDescriptor("res-1");
        verify(recorder).record(ChangeKind.DELETE_PERMANENT, AGENT_V2, null);

        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(internalStore).getCurrentResourceId("res-2");
        store.deleteAllDescriptor("res-2", ChangeKind.ROLLBACK);
        verify(recorder).record(ChangeKind.ROLLBACK, null, "res-2", null, null);
    }

    @Test
    @DisplayName("a NONE removal does not even read the descriptor")
    void noneRemovalReadsNothing() throws Exception {
        store.deleteAllDescriptor("conv-1", ChangeKind.NONE);

        verify(internalStore).deleteAllDescriptor("conv-1");
        verify(internalStore, never()).getCurrentResourceId(anyString());
        verify(recorder).record(ChangeKind.NONE, null, "conv-1", null, null);
    }

    // ==================== findByOriginId ====================

    @Test
    @DisplayName("findByOriginId delegates to internal store")
    void findByOriginId() throws Exception {
        List<DocumentDescriptor> expected = List.of(new DocumentDescriptor());
        doReturn(expected).when(internalStore).findByOriginId("origin-1");

        List<DocumentDescriptor> result = store.findByOriginId("origin-1");

        assertSame(expected, result);
    }
}
