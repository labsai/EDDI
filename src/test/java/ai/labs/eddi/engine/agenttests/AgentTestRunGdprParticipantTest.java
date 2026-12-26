/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import java.util.Objects;
import java.util.HashMap;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.Status;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The participant on the real store, over a map in place of the database. */
@SuppressWarnings("unchecked")
class AgentTestRunGdprParticipantTest {

    private static final String PSEUDONYM = "gdpr-erased:k1:fixture";

    private final Map<String, AgentTestRun> rows = new LinkedHashMap<>();
    private IResourceStorage<AgentTestRun> storage;
    private AgentTestRunStore store;
    private AgentTestRunGdprParticipant participant;
    /** Runs once, just before the next write: another writer that is faster. */
    private Runnable beforeWrite;

    @BeforeEach
    void setUp() throws Exception {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(eq(AgentTestRunStore.COLLECTION_NAME), any(), eq(AgentTestRun.class), any(String[].class))).thenReturn(storage);
        when(storage.findResources(any(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            IResourceFilter.QueryFilter filter = call.<IResourceFilter.QueryFilters[]>getArgument(0)[0].getQueryFilters().getFirst();
            return rows.values().stream()
                    .filter(run -> filter.getFilter().equals(switch (filter.getField()) {
                        case "error" -> run.error();
                        case "cancelledBy" -> run.cancelledBy();
                        case "conversationCleanup" -> run.conversationCleanup();
                        default -> run.startedBy();
                    }))
                    .map(run -> resource(run.id(), run)).toList();
        });
        when(storage.read(anyString(), eq(1))).thenAnswer(call -> {
            AgentTestRun run = rows.get(call.<String>getArgument(0));
            return run == null ? null : resource(run.id(), run);
        });
        when(storage.newResource(anyString(), eq(1), any(AgentTestRun.class)))
                .thenAnswer(call -> resource(call.getArgument(0), call.getArgument(2)));
        doAnswer(call -> {
            IResourceStorage.IResource<AgentTestRun> next = call.getArgument(0);
            rows.put(next.getId(), next.getData());
            return null;
        }).when(storage).storeIfFieldEquals(any(), eq("heartbeatAt"), anyLong());
        doAnswer(call -> {
            Runnable other = beforeWrite;
            beforeWrite = null;
            if (other != null) {
                other.run();
            }
            IResourceStorage.IResource<AgentTestRun> next = call.getArgument(0);
            AgentTestRun current = rows.get(next.getId());
            Map<String, String> held = new HashMap<>();
            held.put("heartbeatAt", current.heartbeatAt() == null ? null : current.heartbeatAt().toString());
            held.put("status", current.status().name());
            held.put("startedBy", current.startedBy());
            held.put("error", current.error());
            held.put("cancelledBy", current.cancelledBy());
            held.put("conversationCleanup", current.conversationCleanup());
            Map<String, String> expected = call.getArgument(1);
            if (!expected.entrySet().stream().allMatch(field -> Objects.equals(field.getValue(), held.get(field.getKey())))) {
                throw new IResourceStore.ResourceModifiedException("changed");
            }
            rows.put(next.getId(), next.getData());
            return null;
        }).when(storage).storeIfFieldsEqual(any(), any());
        doAnswer(call -> {
            Runnable other = beforeWrite;
            beforeWrite = null;
            if (other != null) {
                other.run();
            }
            IResourceStorage.IResource<AgentTestRun> next = call.getArgument(0);
            rows.put(next.getId(), next.getData());
            return null;
        }).when(storage).store(any(IResourceStorage.IResource.class));
        var pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.pseudonymFor("alice")).thenReturn(PSEUDONYM);
        when(pseudonymizer.pseudonymFor("bob")).thenReturn("gdpr-erased:k1:other");
        store = new AgentTestRunStore(factory, mock(IDocumentBuilder.class));
        participant = new AgentTestRunGdprParticipant(store, pseudonymizer);
    }

    private static IResourceStorage.IResource<AgentTestRun> resource(String id, AgentTestRun run) {
        IResourceStorage.IResource<AgentTestRun> resource = mock(IResourceStorage.IResource.class);
        when(resource.getId()).thenReturn(id);
        try {
            when(resource.getData()).thenReturn(run);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return resource;
    }

    private void holds(String id, Status status, String startedBy, String error) {
        rows.put(id, new AgentTestRun(id, "suite-1", 1, "suite", "agent-1", 2, status, startedBy, 1000L, null, null, null, 1.0, null, null, null,
                null, null, null, false, error, "node", 50L));
    }

    @Test
    @DisplayName("an erasure replaces the person who started or cancelled a run and keeps everybody else")
    void replacesThePerson() throws Exception {
        holds("started", Status.PASSED, "alice", null);
        holds("cancelled", Status.CANCELLED, "bob", AgentTestRun.cancelledText("alice"));
        holds("other", Status.PASSED, "bob", null);
        AgentTestRun other = rows.get("other");

        assertEquals(2, participant.erase("alice"));

        assertEquals(PSEUDONYM, rows.get("started").startedBy());
        assertEquals(Status.PASSED, rows.get("started").status());
        assertEquals("bob", rows.get("cancelled").startedBy());
        assertFalse(rows.get("cancelled").error().contains("alice"));
        assertEquals(other, rows.get("other"));
    }

    @Test
    @DisplayName("a run of the person that is still executing is closed, so its node cannot write the name back")
    void closesARunningRun() throws Exception {
        holds("running", Status.RUNNING, "alice", null);

        assertEquals(1, participant.erase("alice"));

        assertEquals(Status.ABORTED, rows.get("running").status());
        assertEquals(PSEUDONYM, rows.get("running").startedBy());
        assertNull(rows.get("running").heartbeatAt());
    }

    @Test
    @DisplayName("a run closed by an erasure is listed until its conversations are deleted, unless they are kept")
    void aClosedRunAwaitsItsCleanup() throws Exception {
        holds("running", Status.RUNNING, "alice", null);
        holds("ended", Status.PASSED, "alice", null);
        var kept = new AgentTestRun("kept", "suite-1", 1, "suite", "agent-1", 2, Status.RUNNING, "alice", 1000L, null, null, null, 1.0, null, null,
                null, null, null, null, true, null, "node", 50L);
        rows.put("kept", kept);

        participant.erase("alice");

        assertEquals(List.of("running"), store.listAwaitingCleanup(10).stream().map(AgentTestRun::id).toList());
        assertEquals(Status.ABORTED, rows.get("kept").status());
    }

    @Test
    @DisplayName("finishing the cleanup of a run while a name on it is replaced does not bring the name back")
    void cleanupBesideAnErasure() throws Exception {
        closedAfterCancellation();
        AgentTestRun asRead = store.listAwaitingCleanup(10).getFirst();
        participant.erase("alice");

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> store.updateIfWithoutHeartbeat(asRead.withoutPendingCleanup(), asRead));

        assertEquals(PSEUDONYM, rows.get("closed").cancelledBy());
        assertEquals(1, store.listAwaitingCleanup(10).size());
    }

    @Test
    @DisplayName("a run written at the same moment is read again")
    void retriesAChangedRun() throws Exception {
        holds("started", Status.PASSED, "alice", null);
        doThrow(new IResourceStore.ResourceModifiedException("changed")).doAnswer(call -> {
            rows.put("started", call.<IResourceStorage.IResource<AgentTestRun>>getArgument(0).getData());
            return null;
        }).when(storage).storeIfFieldEquals(any(), eq("heartbeatAt"), anyLong());

        assertEquals(1, participant.erase("alice"));
        assertEquals(PSEUDONYM, rows.get("started").startedBy());
    }

    @Test
    @DisplayName("an export lists the runs the person started")
    void exportsOwnRuns() throws Exception {
        holds("started", Status.PASSED, "alice", null);
        holds("other", Status.PASSED, "bob", null);

        var section = (Map<String, Object>) participant.export("alice");

        assertEquals(List.of("started"), ((List<Map<String, Object>>) section.get("runs")).stream().map(run -> run.get("runId")).toList());
        assertEquals(false, section.get("truncated"));
        assertNull(participant.export("carol"));
    }

    @Test
    @DisplayName("an export lists a run the person only cancelled, once, without the person who started it")
    void exportsCancelledRuns() throws Exception {
        holds("cancelled", Status.CANCELLED, "bob", AgentTestRun.cancelledText("alice"));
        holds("own", Status.CANCELLED, "alice", AgentTestRun.cancelledText("alice"));

        var section = (Map<String, Object>) participant.export("alice");

        var runs = (List<Map<String, Object>>) section.get("runs");
        assertEquals(List.of("own", "cancelled"), runs.stream().map(run -> run.get("runId")).toList());
        assertEquals(List.of("started", "cancelled"), runs.getFirst().get("you"));
        assertEquals(List.of("cancelled"), runs.get(1).get("you"));
        assertFalse(section.toString().contains("bob"), section.toString());
    }

    /**
     * Bob's run, which alice asked to cancel and which was closed before it ended.
     */
    private void closedAfterCancellation() {
        holds("closed", Status.RUNNING, "bob", null);
        rows.computeIfPresent("closed", (id, run) -> run.withCancellation(AgentTestRun.cancelledText("alice"), "alice").aborted("closed", 2000L));
    }

    @Test
    @DisplayName("who cancelled a run stays in their export when the run was closed for another reason")
    void exportsACancellationOfAClosedRun() throws Exception {
        closedAfterCancellation();

        var section = (Map<String, Object>) participant.export("alice");

        assertNotNull(section);
        assertEquals(List.of("cancelled"), ((List<Map<String, Object>>) section.get("runs")).getFirst().get("you"));
        assertEquals("closed", rows.get("closed").error());
    }

    @Test
    @DisplayName("erasing the person who started a run keeps who cancelled it, and the other way round")
    void bothErasuresOfARunningRun() throws Exception {
        holds("running", Status.RUNNING, "bob", null);
        rows.computeIfPresent("running", (id, run) -> run.withCancellation(AgentTestRun.cancelledText("alice"), "alice"));

        assertEquals(1, participant.erase("bob"));
        assertEquals(Status.ABORTED, rows.get("running").status());
        assertNotNull(participant.export("alice"));

        assertEquals(1, participant.erase("alice"));
        assertEquals(PSEUDONYM, rows.get("running").cancelledBy());
        assertFalse(rows.get("running").toString().contains("alice"), rows.get("running").toString());
        assertNull(participant.export("alice"));
    }

    @Test
    @DisplayName("two erasures of a closed run at the same moment replace both names")
    void concurrentErasuresOfAClosedRun() throws Exception {
        closedAfterCancellation();
        beforeWrite = () -> {
            try {
                participant.erase("alice");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        participant.erase("bob");

        assertEquals(PSEUDONYM, rows.get("closed").cancelledBy());
        assertEquals("gdpr-erased:k1:other", rows.get("closed").startedBy());
    }

    @Test
    @DisplayName("two erasures of a run stored without a heartbeat replace both names")
    void concurrentErasuresWithoutHeartbeat() throws Exception {
        rows.put("old", new AgentTestRun("old", "suite-1", 1, "suite", "agent-1", 2, Status.CANCELLED, "alice", 1000L, null, null, null, 1.0, null,
                null, null, null, null, null, false, AgentTestRun.cancelledText("bob"), null, null));
        beforeWrite = () -> {
            try {
                participant.erase("alice");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        participant.erase("bob");

        assertEquals(PSEUDONYM, rows.get("old").startedBy());
        assertFalse(rows.get("old").error().contains("bob"), rows.get("old").error());
    }

    @Test
    void reservedActorsNameNoPerson() throws Exception {
        holds("started", Status.PASSED, ChangeContext.SYSTEM_ACTOR, null);

        assertEquals(0, participant.erase(ChangeContext.SYSTEM_ACTOR));
        assertNull(participant.export(ChangeContext.SYSTEM_ACTOR));
    }
}
