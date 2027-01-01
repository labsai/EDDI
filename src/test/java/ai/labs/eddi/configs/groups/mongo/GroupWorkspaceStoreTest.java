/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * I13 review round 2 — {@link GroupWorkspaceStore}: the revision-checked write
 * and the duplicate-insert convergence guard (no unique constraint exists in
 * the storage abstraction, so the store must converge racers itself).
 */
class GroupWorkspaceStoreTest {

    private static final String GROUP_ID = "group-1";

    private IResourceStorage<GroupWorkspace> storage;
    private GroupWorkspaceStore store;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        storage = mock(IResourceStorage.class);
        var factory = mock(IResourceStorageFactory.class);
        when(factory.create(anyString(), any(), eq(GroupWorkspace.class), any())).thenReturn(storage);
        store = new GroupWorkspaceStore(factory, mock(IDocumentBuilder.class));
    }

    private IResourceStore.IResourceId resourceId(String id) {
        var resourceId = mock(IResourceStore.IResourceId.class);
        lenient().when(resourceId.getId()).thenReturn(id);
        lenient().when(resourceId.getVersion()).thenReturn(1);
        return resourceId;
    }

    @SuppressWarnings("unchecked")
    private IResourceStorage.IResource<GroupWorkspace> resource(GroupWorkspace workspace, String id) throws Exception {
        IResourceStorage.IResource<GroupWorkspace> resource = mock(IResourceStorage.IResource.class);
        lenient().when(resource.getData()).thenReturn(workspace);
        lenient().when(resource.getId()).thenReturn(id);
        return resource;
    }

    @Test
    @DisplayName("the lookup by group id compares for equality instead of matching a pattern")
    void groupIdIsComparedAsText() throws Exception {
        when(storage.findResources(any(), anyString(), anyInt(), anyInt())).thenReturn(List.of());

        store.find("group-1");

        var filters = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(storage).findResources(filters.capture(), eq("lastModified"), eq(0), eq(50));
        var filter = filters.getValue()[0].getQueryFilters().getFirst();
        assertEquals("group-1", filter.getFilter());
        assertTrue(filter.isExact());
    }

    // =================================================================
    // casRevision
    // =================================================================

    @Test
    @DisplayName("a matching revision writes conditionally and bumps the stamp")
    void casRevision_match_bumpsAndStoresConditionally() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("4");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);

        assertTrue(store.casRevision(workspace));

        assertEquals("5", workspace.getRevision());
        verify(storage).storeIfFieldEquals(res, "revision", "4");
        verify(storage, never()).storeIfFieldEqualsOrMissing(any(), anyString(), anyString());
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
    }

    @Test
    @DisplayName("a lost revision race returns false and restores the caller's stamp for the re-read")
    void casRevision_mismatch_returnsFalseAndRestores() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("4");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);
        doThrow(new IResourceStore.ResourceModifiedException("raced"))
                .when(storage).storeIfFieldEquals(any(), eq("revision"), eq("4"));

        assertFalse(store.casRevision(workspace));

        assertEquals("4", workspace.getRevision(), "a failed CAS must not leave a phantom bump on the instance");
    }

    @Test
    @DisplayName("revision \"0\" — what a stored document WITHOUT the field reads as — also matches a missing field")
    void casRevision_initialRevision_alsoMatchesAMissingField() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("0");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);

        assertTrue(store.casRevision(workspace));

        assertEquals("1", workspace.getRevision());
        // A strict revision == "0" filter never matches a stored document that has
        // no revision (on either backend), so such a document could never be
        // written again — every backlog and cadence write would 409.
        verify(storage).storeIfFieldEqualsOrMissing(res, "revision", "0");
        verify(storage, never()).storeIfFieldEquals(any(), anyString(), anyString());
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
    }

    @Test
    @DisplayName("an explicit null revision is treated as unstamped — guarded write, stamped \"1\", never blind")
    void casRevision_nullRevision_isGuardedAndStamped() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision(null);
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);

        assertTrue(store.casRevision(workspace));

        assertEquals("1", workspace.getRevision());
        verify(storage).storeIfFieldEqualsOrMissing(res, "revision", "0");
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
    }

    @Test
    @DisplayName("an unstamped writer that lost the race returns false and restores its stamp")
    void casRevision_initialRevision_lostRace_returnsFalse() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("0");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);
        doThrow(new IResourceStore.ResourceModifiedException("the other first write stamped it"))
                .when(storage).storeIfFieldEqualsOrMissing(any(), eq("revision"), eq("0"));

        assertFalse(store.casRevision(workspace));

        assertEquals("0", workspace.getRevision());
    }

    // =================================================================
    // casRunningDiscussion — the same revision guard (H14c)
    // =================================================================

    @Test
    @DisplayName("a run claim is guarded by the REVISION, so it cannot drop a concurrent backlog edit")
    void casRunningDiscussion_guardsOnRevision_andBumpsIt() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("7");
        workspace.setRunningDiscussionId("gc-new");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);

        assertTrue(store.casRunningDiscussion(workspace));

        assertEquals("8", workspace.getRevision(),
                "the claim bumps the revision, so a backlog add read before it now loses its CAS instead of "
                        + "writing the claim away");
        verify(storage).storeIfFieldEquals(res, "revision", "7");
        verify(storage, never()).storeIfFieldEquals(any(), eq("runningDiscussionId"), anyString());
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
    }

    @Test
    @DisplayName("a run claim that lost to ANY concurrent write reports false and restores the stamp")
    void casRunningDiscussion_lostToConcurrentWrite_returnsFalse() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("7");
        var res = resource(workspace, "ws-1");
        when(storage.newResource(eq("ws-1"), anyInt(), eq(workspace))).thenReturn(res);
        doThrow(new IResourceStore.ResourceModifiedException("a backlog add landed first"))
                .when(storage).storeIfFieldEquals(any(), eq("revision"), eq("7"));

        assertFalse(store.casRunningDiscussion(workspace));

        assertEquals("7", workspace.getRevision());
    }

    @Test
    @DisplayName("a corrupt (non-numeric) revision surfaces as the declared store exception, not a raw NumberFormatException")
    void casRevision_corruptRevision_throwsDeclaredException() {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId(GROUP_ID);
        workspace.setRevision("not-a-number");

        var thrown = assertThrows(
                IResourceStore.ResourceStoreException.class, () -> store.casRevision(workspace));

        assertTrue(thrown.getMessage().contains("not-a-number"), thrown.getMessage());
        assertEquals("not-a-number", workspace.getRevision(), "the corrupt value is left for diagnosis, never bumped");
    }

    // =================================================================
    // readOrCreate duplicate convergence
    // =================================================================

    @Test
    @DisplayName("a raced readOrCreate deletes its own duplicate and adopts the deterministic survivor")
    void readOrCreate_race_convergesOnSurvivor() throws Exception {
        // First find(): nothing yet (both racers miss). After OUR insert (id
        // "bbb"), the re-query sees TWO documents; the survivor is "aaa".
        var idBbb = resourceId("bbb");
        var idAaa = resourceId("aaa");
        var inserted = resource(new GroupWorkspace(), "bbb");
        var survivor = new GroupWorkspace();
        survivor.setGroupId(GROUP_ID);
        var survivorResource = resource(survivor, "aaa");
        when(storage.findResources(any(), eq("lastModified"), eq(0), eq(50)))
                .thenReturn(List.of())
                .thenReturn(List.of(idBbb, idAaa))
                .thenReturn(List.of(idAaa));
        when(storage.newResource(any(GroupWorkspace.class))).thenReturn(inserted);
        when(storage.read("aaa", 1)).thenReturn(survivorResource);
        // A group id this backend cannot use as a storage id: the legacy path.
        when(storage.newResource(eq(GROUP_ID), anyInt(), any(GroupWorkspace.class)))
                .thenThrow(new IllegalArgumentException("not an ObjectId"));

        GroupWorkspace result = store.readOrCreate(GROUP_ID);

        verify(storage).removeAllPermanently("bbb");
        assertEquals("aaa", result.getId(), "the loser adopts the earlier insert");
    }

    @Test
    @DisplayName("readOrCreate inserts under the group id itself, insert-only")
    void readOrCreate_createsCanonicalDocument() throws Exception {
        when(storage.findResources(any(), eq("lastModified"), eq(0), eq(50))).thenReturn(List.of());
        var canonical = resource(new GroupWorkspace(), GROUP_ID);
        when(storage.newResource(eq(GROUP_ID), eq(1), any(GroupWorkspace.class))).thenReturn(canonical);

        GroupWorkspace result = store.readOrCreate(GROUP_ID);

        assertEquals(GROUP_ID, result.getId());
        verify(storage).createNew(canonical);
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
        verify(storage, never()).newResource(any(GroupWorkspace.class));
    }

    @Test
    @DisplayName("a creator whose insert hits the primary key adopts the winner's document")
    void readOrCreate_lostInsert_adoptsWinner() throws Exception {
        when(storage.findResources(any(), eq("lastModified"), eq(0), eq(50))).thenReturn(List.of());
        var mine = resource(new GroupWorkspace(), GROUP_ID);
        when(storage.newResource(eq(GROUP_ID), eq(1), any(GroupWorkspace.class))).thenReturn(mine);
        doThrow(new RuntimeException("E11000 duplicate key")).when(storage).createNew(mine);
        var winner = new GroupWorkspace();
        winner.setGroupId(GROUP_ID);
        winner.setRevision("3");
        var winnerResource = resource(winner, GROUP_ID);
        // nothing at the first find(); the winner's document once the insert failed
        when(storage.read(GROUP_ID, 1)).thenReturn(null).thenReturn(winnerResource);

        GroupWorkspace result = store.readOrCreate(GROUP_ID);

        assertEquals("3", result.getRevision(), "the winner's document, not this caller's empty one");
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
        verify(storage, never()).removeAllPermanently(anyString());
    }

    @Test
    @DisplayName("find() with lingering duplicates always reads the same survivor")
    void find_duplicates_readsDeterministicSurvivor() throws Exception {
        var idBbb = resourceId("bbb");
        var idAaa = resourceId("aaa");
        var survivor = new GroupWorkspace();
        survivor.setGroupId(GROUP_ID);
        var survivorResource = resource(survivor, "aaa");
        when(storage.findResources(any(), eq("lastModified"), eq(0), eq(50)))
                .thenReturn(List.of(idBbb, idAaa));
        when(storage.read("aaa", 1)).thenReturn(survivorResource);

        GroupWorkspace result = store.find(GROUP_ID);

        assertEquals("aaa", result.getId(),
                "sorting by id, not lastModified — every reader and both racers must agree");
    }
}
