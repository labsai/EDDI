/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("AgentTestRunStore")
class AgentTestRunStoreTest {

    private static final String AGENT_ID = "0123456789abcdef01234567";
    private static final String RUN_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";

    /** What the delete requires of the stored record. */
    private static final Map<String, String> ENDED_WITHOUT_MARK = new HashMap<>();
    static {
        ENDED_WITHOUT_MARK.put("status", "ABORTED");
        ENDED_WITHOUT_MARK.put("conversationCleanup", null);
    }

    private IResourceStorage<AgentTestRun> storage;
    private AgentTestRunStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        storage = mock(IResourceStorage.class);
        when(factory.create(eq(AgentTestRunStore.COLLECTION_NAME), any(), eq(AgentTestRun.class), any(String[].class))).thenReturn(storage);
        store = new AgentTestRunStore(factory, mock(IDocumentBuilder.class));
    }

    private static AgentTestRun run(String id) {
        return new AgentTestRun(id, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "suite", AGENT_ID, 2, AgentTestRun.Status.RUNNING, "alice", 1000L, null, null,
                null, 1.0, null, null, null, null, null, null, false, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static IResourceStorage.IResource<AgentTestRun> resource(String id, AgentTestRun data) throws Exception {
        IResourceStorage.IResource<AgentTestRun> resource = mock(IResourceStorage.IResource.class);
        when(resource.getId()).thenReturn(id);
        when(resource.getVersion()).thenReturn(1);
        when(resource.getData()).thenReturn(data);
        return resource;
    }

    @Test
    void createWritesOnce() throws Exception {
        var generated = resource(RUN_ID, run(null));
        when(storage.newResource(any(AgentTestRun.class))).thenReturn(generated);

        assertEquals(RUN_ID, store.create(run(null)));

        // One write: a second one could put back a name an erasure replaced in between.
        verify(storage).store(any(IResourceStorage.IResource.class));
        verify(storage).store(generated);
        verify(storage, never()).newResource(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a run is read with its id, although the stored record does not repeat it")
    void readAddsTheId() throws Exception {
        var stored = resource(RUN_ID, run(null));
        when(storage.read(RUN_ID, 1)).thenReturn(stored);

        assertEquals(RUN_ID, store.read(RUN_ID).id());
    }

    /**
     * The heartbeat chain and the orphan abort rely on this being one atomic CAS.
     */
    @Test
    void updateIfHeartbeatIsACompareAndSwapOnHeartbeatAt() throws Exception {
        var stored = resource(RUN_ID, null);
        when(storage.newResource(eq(RUN_ID), eq(1), any(AgentTestRun.class))).thenReturn(stored);

        store.updateIfHeartbeat(run(RUN_ID), 42L);

        verify(storage).storeIfFieldEquals(stored, "heartbeatAt", 42L);
        verify(storage, never()).store(any(IResourceStorage.IResource.class));
    }

    @Test
    void readOfUnknownRunIsNotFound() {
        when(storage.read(RUN_ID, 1)).thenReturn(null);
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.read(RUN_ID));
    }

    @Test
    @DisplayName("an id that cannot exist never reaches the backend")
    void malformedIdIsNotFound() {
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.read("../$where"));
        verify(storage, never()).read(anyString(), anyInt());
    }

    @Test
    @DisplayName("listing filters on the exact agent id, newest first")
    void listByAgentFiltersExactlyAndSortsByStart() throws Exception {
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn(RUN_ID);
        var filters = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        when(storage.findResources(filters.capture(), eq("startedAt"), eq(0), eq(20))).thenReturn(List.of(id));
        var data = run(null);
        IResourceStorage.IResource<AgentTestRun> res = resource(RUN_ID, data);
        when(storage.read(RUN_ID, 1)).thenReturn(res);

        var runs = store.listByAgent(AGENT_ID, 0, 20);

        assertEquals(1, runs.size());
        assertEquals(RUN_ID, runs.getFirst().id());
        var filter = filters.getValue()[0].getQueryFilters().getFirst();
        assertEquals("agentId", filter.getField());
        assertTrue(filter.isExact(), "an agent id must not be used as a regex");
    }

    @Test
    @DisplayName("listing treats index as a page number: page 3 of size 20 skips 60 rows, not 3")
    void listByAgentPagesByPageNumber() throws Exception {
        when(storage.findResources(any(), eq("startedAt"), anyInt(), anyInt())).thenReturn(List.of());

        store.listByAgent(AGENT_ID, 3, 20);

        verify(storage).findResources(any(), eq("startedAt"), eq(60), eq(20));
    }

    @Test
    @DisplayName("listing offsets by the page size storage applies: limit 0 or past the cap skips and repeats nothing")
    void listByAgentOffsetUsesTheResolvedPageSize() throws Exception {
        when(storage.findResources(any(), eq("startedAt"), anyInt(), anyInt())).thenReturn(List.of());

        store.listByAgent(AGENT_ID, 1, 0);

        verify(storage).findResources(any(), eq("startedAt"), eq(IResourceStorage.MAX_RESULT_LIMIT), eq(0));
    }

    @Test
    void listForMalformedAgentIdIsEmpty() throws Exception {
        assertTrue(store.listByAgent("(.*)", 0, 20).isEmpty());
        verify(storage, never()).findResources(any(), any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("a run that cannot be read takes no other run's place in a list")
    void unreadableRunTakesNoPlace() throws Exception {
        String undecodable = "cccccccccccccccccccccccc";
        var first = mock(IResourceStore.IResourceId.class);
        when(first.getId()).thenReturn(undecodable);
        var second = mock(IResourceStore.IResourceId.class);
        when(second.getId()).thenReturn(RUN_ID);
        when(storage.findResources(any(), eq("startedAt"), eq(0), eq(1))).thenReturn(List.of(first));
        when(storage.findResources(any(), eq("startedAt"), eq(1), eq(1))).thenReturn(List.of(second));
        var broken = resource(undecodable, null);
        when(broken.getData()).thenThrow(new IOException("not a run"));
        when(storage.read(undecodable, 1)).thenReturn(broken);
        var closed = resource(RUN_ID, run(null).aborted("closed", 2000L));
        when(storage.read(RUN_ID, 1)).thenReturn(closed);

        assertEquals(List.of(RUN_ID), store.listAwaitingCleanup(1).stream().map(AgentTestRun::id).toList());
    }

    @Test
    @DisplayName("pruning keeps the newest N and deletes the rest")
    void pruneDeletesBeyondTheNewest() throws Exception {
        var old1 = mock(IResourceStore.IResourceId.class);
        when(old1.getId()).thenReturn("cccccccccccccccccccccccc");
        var old2 = mock(IResourceStore.IResourceId.class);
        when(old2.getId()).thenReturn("dddddddddddddddddddddddd");
        when(storage.findResources(any(), eq("startedAt"), eq(5), anyInt())).thenReturn(List.of(old1, old2));
        var ended = resource(RUN_ID, run(null).aborted("closed", 2000L).withoutPendingCleanup());
        when(storage.read(anyString(), eq(1))).thenReturn(ended);
        when(storage.removeIfFieldsEqual(anyString(), anyMap())).thenReturn(true);

        assertEquals(2, store.pruneOlderRuns(AGENT_ID, 5));

        verify(storage).removeIfFieldsEqual("cccccccccccccccccccccccc", ENDED_WITHOUT_MARK);
        verify(storage).removeIfFieldsEqual("dddddddddddddddddddddddd", ENDED_WITHOUT_MARK);
    }

    @Test
    @DisplayName("pruning keeps a run whose conversations still have to be deleted")
    void pruneKeepsARunAwaitingItsCleanup() throws Exception {
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn(RUN_ID);
        when(storage.findResources(any(), eq("startedAt"), eq(5), anyInt())).thenReturn(List.of(id));
        var closed = resource(RUN_ID, run(null).aborted("closed", 2000L));
        when(storage.read(RUN_ID, 1)).thenReturn(closed);

        assertEquals(0, store.pruneOlderRuns(AGENT_ID, 5));

        verify(storage, never()).removeAllPermanently(anyString());
        verify(storage, never()).removeIfFieldsEqual(anyString(), anyMap());
    }

    @Test
    @DisplayName("pruning keeps a run that is still running")
    void pruneKeepsARunningRun() throws Exception {
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn(RUN_ID);
        when(storage.findResources(any(), eq("startedAt"), eq(1), anyInt())).thenReturn(List.of(id));
        var running = resource(RUN_ID, run(null));
        when(storage.read(RUN_ID, 1)).thenReturn(running);

        assertEquals(0, store.pruneOlderRuns(AGENT_ID, 1));

        verify(storage, never()).removeAllPermanently(anyString());
        verify(storage, never()).removeIfFieldsEqual(anyString(), anyMap());
    }

    @Test
    @DisplayName("pruning removes a run without a status, as long as it still has none")
    void pruneRemovesARunWithoutAStatus() throws Exception {
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn(RUN_ID);
        when(storage.findResources(any(), eq("startedAt"), eq(5), anyInt())).thenReturn(List.of(id));
        var withoutStatus = resource(RUN_ID, new AgentTestRun(null, null, null, null, AGENT_ID, null, null, null, 1000L, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null));
        when(storage.read(RUN_ID, 1)).thenReturn(withoutStatus);
        when(storage.removeIfFieldsEqual(anyString(), anyMap())).thenReturn(true);

        assertEquals(1, store.pruneOlderRuns(AGENT_ID, 5));

        Map<String, String> expected = new HashMap<>();
        expected.put("status", null);
        expected.put("conversationCleanup", null);
        verify(storage).removeIfFieldsEqual(RUN_ID, expected);
    }

    @Test
    @DisplayName("pruning keeps a run whose record cannot be read, and goes on with the others")
    void pruneKeepsAnUnreadableRun() throws Exception {
        String undecodable = "cccccccccccccccccccccccc";
        String unreachable = "dddddddddddddddddddddddd";
        List<IResourceStore.IResourceId> ids = new ArrayList<>();
        for (String runId : List.of(undecodable, unreachable, RUN_ID)) {
            var id = mock(IResourceStore.IResourceId.class);
            when(id.getId()).thenReturn(runId);
            ids.add(id);
        }
        when(storage.findResources(any(), eq("startedAt"), eq(5), anyInt())).thenReturn(ids);
        var broken = resource(undecodable, null);
        when(broken.getData()).thenThrow(new IOException("not a run"));
        when(storage.read(undecodable, 1)).thenReturn(broken);
        when(storage.read(unreachable, 1)).thenThrow(new IllegalStateException("database down"));
        var finished = resource(RUN_ID, run(null).aborted("closed", 2000L).withoutPendingCleanup());
        when(storage.read(RUN_ID, 1)).thenReturn(finished);
        when(storage.removeIfFieldsEqual(anyString(), anyMap())).thenReturn(true);

        assertEquals(1, store.pruneOlderRuns(AGENT_ID, 5));

        verify(storage).removeIfFieldsEqual(RUN_ID, ENDED_WITHOUT_MARK);
        verify(storage, times(1)).removeIfFieldsEqual(anyString(), anyMap());
    }
}
