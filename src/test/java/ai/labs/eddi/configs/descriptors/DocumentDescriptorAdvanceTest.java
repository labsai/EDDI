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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
        verify(store, never()).recordChange(any(), any());
    }

    /**
     * Two saves: this one wrote version 3, a concurrent one wrote 4 and moved the
     * descriptor first. The descriptor stays at 4, and version 3 still gets its
     * row.
     */
    @Test
    void aVersionAConcurrentWriteOvertookIsRecordedWithoutMovingTheDescriptor() throws Exception {
        currentDescriptorNames(4);
        URI written = URI.create(TYPE + ID + "?version=3");

        assertFalse(store.advanceDescriptor(ID, written, ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
        verify(store).recordChange(written, ChangeKind.UPDATE);
    }

    /**
     * Both saves read the descriptor before either moved it; the other one's move
     * lands first, so this one's write is refused. It reads again, finds the later
     * version and records its own.
     */
    @Test
    void aMoveRefusedByAConcurrentOneReadsAgainAndRecordsTheVersion() throws Exception {
        DocumentDescriptor before = new DocumentDescriptor();
        before.setResource(URI.create(TYPE + ID + "?version=2"));
        DocumentDescriptor after = new DocumentDescriptor();
        after.setResource(URI.create(TYPE + ID + "?version=4"));
        doReturn(before).doReturn(after).when(store).readDescriptor(ID, 4);
        doThrow(new IResourceStore.ResourceModifiedException("moved")).when(store).updateDescriptor(anyString(), anyInt(), any(), any());
        URI written = URI.create(TYPE + ID + "?version=3");

        assertFalse(store.advanceDescriptor(ID, written, ChangeKind.UPDATE));

        verify(store, times(1)).updateDescriptor(anyString(), anyInt(), any(), any());
        verify(store).recordChange(written, ChangeKind.UPDATE);
    }

    @Test
    void aMoveRefusedEveryTimeGivesUpAfterTheLastAttempt() throws Exception {
        // A fresh read every time, as the store gives: the advance edits what it read.
        doAnswer(inv -> {
            DocumentDescriptor descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create(TYPE + ID + "?version=2"));
            return descriptor;
        }).when(store).readDescriptor(ID, 4);
        doThrow(new IResourceStore.ResourceModifiedException("moved")).when(store).updateDescriptor(anyString(), anyInt(), any(), any());

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> store.advanceDescriptor(ID, URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE));

        verify(store, times(IDocumentDescriptorStore.ADVANCE_ATTEMPTS)).updateDescriptor(anyString(), anyInt(), any(), any());
        verify(store, never()).recordChange(any(), any());
    }

    @Test
    void aUriWithoutAVersionMovesNothing() throws Exception {
        assertFalse(store.advanceDescriptor(ID, URI.create(TYPE + ID), ChangeKind.UPDATE));
        assertFalse(store.advanceDescriptor(ID, null, ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
    }
}
