/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** {@link IDocumentDescriptorStore#advanceDescriptor}. */
class DocumentDescriptorAdvanceTest {

    private static final String ID = "6740832a2b0f614abcaee7a1";
    private static final String TYPE = "eddi://ai.labs.channel/channelstore/channels/";

    private IDocumentDescriptorStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IDocumentDescriptorStore.class, Mockito.CALLS_REAL_METHODS);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        Mockito.when(current.getId()).thenReturn(ID);
        Mockito.when(current.getVersion()).thenReturn(4);
        doReturn(current).when(store).getCurrentResourceId(ID);
        doReturn(1).when(store).updateDescriptor(anyString(), anyInt(), any(), any());
    }

    private void currentDescriptorNames(int resourceVersion) throws Exception {
        DocumentDescriptor descriptor = new DocumentDescriptor();
        descriptor.setName("support inbox");
        descriptor.setResource(URI.create(TYPE + ID + "?version=" + resourceVersion));
        doReturn(descriptor).when(store).readDescriptor(ID, 4);
    }

    @Test
    void movesTheCurrentDescriptorToTheNewVersionAndRecordsIt() throws Exception {
        currentDescriptorNames(2);

        assertTrue(store.advanceDescriptor(ID, URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE));

        ArgumentCaptor<DocumentDescriptor> written = ArgumentCaptor.forClass(DocumentDescriptor.class);
        verify(store).updateDescriptor(eq(ID), eq(4), written.capture(), eq(ChangeKind.UPDATE));
        assertEquals(URI.create(TYPE + ID + "?version=3"), written.getValue().getResource());
        assertEquals("support inbox", written.getValue().getName(), "the rest of the descriptor is carried forward");
    }

    @Test
    void aDescriptorAlreadyNamingTheVersionIsLeftAlone() throws Exception {
        currentDescriptorNames(3);

        assertFalse(store.advanceDescriptor(ID, URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
    }

    @Test
    void aUriWithoutAVersionMovesNothing() throws Exception {
        assertFalse(store.advanceDescriptor(ID, URI.create(TYPE + ID), ChangeKind.UPDATE));
        assertFalse(store.advanceDescriptor(ID, null, ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
    }
}
