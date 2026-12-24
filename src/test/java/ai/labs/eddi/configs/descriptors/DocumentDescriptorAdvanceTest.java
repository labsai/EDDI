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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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

    /**
     * The claim is repeated on purpose: a later save's catch-up can have put the
     * descriptor on this version without recording it. The change log keeps one row
     * per version.
     */
    @Test
    void aDescriptorAlreadyNamingTheVersionIsNotMovedButTheVersionIsClaimed() throws Exception {
        currentDescriptorNames(3);

        assertFalse(store.advanceDescriptor(ID, URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
        verify(store).recordChange(URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE);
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
        // The version is stored all the same, and no later caller knows who wrote it.
        verify(store).recordChange(URI.create(TYPE + ID + "?version=3"), ChangeKind.UPDATE);
    }

    /** In-process callers have no response filter to claim the version for them. */
    @Test
    void aVersionWithoutADescriptorIsClaimedAndTheMissIsReported() throws Exception {
        doThrow(new IResourceStore.ResourceNotFoundException("no descriptor")).when(store).getCurrentResourceId(ID);
        URI written = URI.create(TYPE + ID + "?version=3");

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.advanceDescriptor(ID, written, ChangeKind.UPDATE));

        verify(store).recordChange(written, ChangeKind.UPDATE);
    }

    @Test
    void aUriWithoutAVersionMovesNothing() throws Exception {
        assertFalse(store.advanceDescriptor(ID, URI.create(TYPE + ID), ChangeKind.UPDATE));
        assertFalse(store.advanceDescriptor(ID, null, ChangeKind.UPDATE));

        verify(store, never()).updateDescriptor(anyString(), anyInt(), any(), any());
    }

    /**
     * Deployment looks a descriptor up by the resource's version, so each version
     * it missed gets one; only the version being written is recorded.
     */
    @Test
    void aDescriptorThatMissedVersionsIsWalkedThroughThem() throws Exception {
        currentDescriptorNames(4);
        var row = new AtomicInteger(4);
        doAnswer(inv -> {
            IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
            Mockito.when(current.getVersion()).thenReturn(row.get());
            return current;
        }).when(store).getCurrentResourceId(ID);
        var written = new ArrayList<String>();
        doAnswer(inv -> {
            DocumentDescriptor descriptor = inv.getArgument(2);
            written.add(inv.getArgument(1) + " -> " + descriptor.getResource().getQuery() + " " + inv.getArgument(3));
            doReturn(descriptor).when(store).readDescriptor(ID, row.incrementAndGet());
            return row.get();
        }).when(store).updateDescriptor(anyString(), anyInt(), any(), any());

        assertTrue(store.advanceDescriptor(ID, URI.create(TYPE + ID + "?version=7"), ChangeKind.UPDATE));

        assertEquals(List.of("4 -> version=5 NONE", "5 -> version=6 NONE", "6 -> version=7 UPDATE"), written);
    }
}
