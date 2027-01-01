/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GroupWorkspaceStore} against a real MongoDB: a stored workspace with
 * no {@code revision} field must still accept its first write — and only one of
 * two writers racing on it. A mock cannot show either, because both depend on
 * how the database evaluates the conditional filter against a missing field.
 */
@DisplayName("GroupWorkspaceStore on MongoDB — revision-less documents")
class GroupWorkspaceStoreMongoContainerTest extends MongoTestBase {

    private static final String COLLECTION = "groupworkspaces";
    private static final String GROUP_ID = "legacy-group";

    private GroupWorkspaceStore store;

    @BeforeEach
    void setUp() {
        dropCollections(COLLECTION);
        store = new GroupWorkspaceStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
    }

    /** A workspace whose stored document carries no revision field at all. */
    private String legacyWorkspace() throws Exception {
        GroupWorkspace created = store.readOrCreate(GROUP_ID);
        getDatabase().getCollection(COLLECTION)
                .updateOne(Filters.eq("_id", new ObjectId(created.getId())), Updates.unset("revision"));
        Document raw = getDatabase().getCollection(COLLECTION).find(Filters.eq("_id", new ObjectId(created.getId()))).first();
        assertFalse(raw.containsKey("revision"), "fixture: the stored document must lack the field");
        return created.getId();
    }

    @Test
    @DisplayName("the first write to a revision-less document lands and stamps revision 1")
    void legacyDocument_firstWriteLands() throws Exception {
        legacyWorkspace();
        GroupWorkspace read = store.find(GROUP_ID);
        assertEquals("0", read.getRevision(), "an absent field reads back as the model default");

        read.setRunningDiscussionId("gc-1");
        assertTrue(store.casRevision(read), "a strict revision=\"0\" filter never matches a missing field");

        GroupWorkspace after = store.find(GROUP_ID);
        assertEquals("1", after.getRevision());
        assertEquals("gc-1", after.getRunningDiscussionId());
        assertTrue(store.casRevision(after), "later writes use the normal revision CAS");
        assertEquals("2", store.find(GROUP_ID).getRevision());
    }

    @Test
    @DisplayName("two writers racing on a revision-less document: only the first lands")
    void legacyDocument_racingFirstWrites_onlyOneLands() throws Exception {
        legacyWorkspace();
        GroupWorkspace first = store.find(GROUP_ID);
        GroupWorkspace second = store.find(GROUP_ID);

        first.setRunningDiscussionId("gc-first");
        second.setRunningDiscussionId("gc-second");
        assertTrue(store.casRunningDiscussion(first));
        assertFalse(store.casRunningDiscussion(second),
                "the first write stamped the field, so the second matches neither branch");
        assertEquals("0", second.getRevision(), "the loser's stamp is restored for its re-read");

        GroupWorkspace after = store.find(GROUP_ID);
        assertEquals("gc-first", after.getRunningDiscussionId());
        assertEquals("1", after.getRevision());
    }

    @Test
    @DisplayName("concurrent creators of a real group get ONE workspace, keyed by the group id, and no write is lost")
    void concurrentCreate_convergesOnOneDocument_andKeepsEveryWrite() throws Exception {
        for (int round = 0; round < 10; round++) {
            String realGroupId = new ObjectId().toHexString();

            var outcome = WorkspaceCreateRace.run(store, realGroupId, 8);

            assertEquals(Set.of(realGroupId), outcome.idsReturned(), "every caller got the canonical document");
            assertEquals(8, outcome.writesCounted(), "a write that reported success must be in the workspace reads return");
            assertEquals(1, getDatabase().getCollection(COLLECTION).countDocuments(Filters.eq("groupId", realGroupId)));
        }
    }

    @Test
    @DisplayName("a workspace created before canonical ids is still found, and no second one is created")
    void legacyGeneratedIdWorkspace_isStillFound() throws Exception {
        String realGroupId = new ObjectId().toHexString();
        var legacy = new Document("groupId", realGroupId).append("revision", "0").append("_version", 1);
        getDatabase().getCollection(COLLECTION).insertOne(legacy);
        String legacyId = legacy.getObjectId("_id").toHexString();

        assertEquals(legacyId, store.readOrCreate(realGroupId).getId());
        assertEquals(1, getDatabase().getCollection(COLLECTION).countDocuments(Filters.eq("groupId", realGroupId)));
    }

    @Test
    @DisplayName("a stamped document at revision 0 still rejects a stale writer")
    void stampedDocument_staleWriterLoses() throws Exception {
        store.readOrCreate(GROUP_ID);
        GroupWorkspace first = store.find(GROUP_ID);
        GroupWorkspace stale = store.find(GROUP_ID);

        assertTrue(store.casRevision(first));
        assertFalse(store.casRevision(stale),
                "the \"or missing\" branch must not let a stale writer past a stamped revision");
    }

    @Test
    @DisplayName("handoff state (origins, inbox, tombstones) survives a store round trip")
    void handoffState_roundTrips() throws Exception {
        GroupWorkspace ws = store.readOrCreate(GROUP_ID);
        var origin = new WorkspaceHandoffs.HandoffOrigin("h-1", WorkspaceHandoffs.SourceKind.GROUP, "src-group", 2, "gc-9", "member-1",
                WorkspaceHandoffs.Trigger.DECISION, "VOTE@1", "art-1", "the vote", 2, List.of("agent:a", "group:src-group"), "dk-1",
                Instant.parse("2026-11-02T10:00:00Z"), WorkspaceHandoffs.Intake.PENDING, null);
        ws.getHandoffs().addInbox(new WorkspaceHandoffs.InboxItem("h-1", "Research ACME", "details", 7, origin));
        ws.getHandoffs().putOrigin("task-1", origin.reviewed(WorkspaceHandoffs.Intake.APPROVED_EDITED, Instant.parse("2026-11-02T11:00:00Z")));
        ws.getHandoffs().tombstone("dk-declined", Instant.parse("2026-11-01T10:00:00Z"));
        assertTrue(store.casRevision(ws));

        WorkspaceHandoffs back = store.find(GROUP_ID).getHandoffs();
        assertEquals(1, back.inboxSize());
        assertEquals(origin, back.findInbox("h-1").origin());
        assertEquals(7, back.findInbox("h-1").priority());
        assertEquals(WorkspaceHandoffs.Intake.APPROVED_EDITED, back.originOf("task-1").intake());
        assertEquals(List.of("agent:a", "group:src-group"), back.originOf("task-1").lineage());
        assertTrue(back.isDeclinedSince("dk-declined", Instant.parse("2026-10-01T00:00:00Z")));
    }

    @Test
    @DisplayName("the origin taint of a backlog task and of a handoff survives a store round trip (email plan v3 §5.3)")
    void taint_roundTrips() throws Exception {
        GroupWorkspace ws = store.readOrCreate(GROUP_ID);
        SharedTaskList.TaskItem tainted = ws.getBacklog()
                .addTask(new SharedTaskList.TaskItem("From a mail", "d", 1).taintedBy(TurnOrigin.EMAIL));
        SharedTaskList.TaskItem clean = ws.getBacklog().addTask(new SharedTaskList.TaskItem("From a person", "d", 1));
        var origin = new WorkspaceHandoffs.HandoffOrigin("h-2", WorkspaceHandoffs.SourceKind.AGENT, "agent-1", 1, "conv-1", null,
                WorkspaceHandoffs.Trigger.TOOL, null, null, null, 1, List.of("agent:agent-1"), "dk-2", Instant.parse("2026-11-02T10:00:00Z"),
                WorkspaceHandoffs.Intake.PENDING, null, TurnOrigin.EMAIL);
        ws.getHandoffs().addInbox(new WorkspaceHandoffs.InboxItem("h-2", "Mail work", "details", 3, origin));
        assertTrue(store.casRevision(ws));

        GroupWorkspace back = store.find(GROUP_ID);
        assertEquals(TurnOrigin.EMAIL, back.getBacklog().findById(tainted.id()).origin());
        assertNull(back.getBacklog().findById(clean.id()).origin());
        assertEquals(TurnOrigin.EMAIL, back.getHandoffs().findInbox("h-2").origin().turnOrigin());
    }

    @Test
    @DisplayName("WP-7.4: the team library documents of a handoff survive a store round trip, and an origin without them reads back none")
    void handoffDocuments_roundTrip() throws Exception {
        GroupWorkspace ws = store.readOrCreate(GROUP_ID);
        var documents = List.of(new WorkspaceHandoffs.HandoffDocument("team:engineering/handbook", "Handbook"),
                new WorkspaceHandoffs.HandoffDocument("team:engineering/q3", null));
        var withDocuments = new WorkspaceHandoffs.HandoffOrigin("h-3", WorkspaceHandoffs.SourceKind.AGENT, "agent-1", 1, "conv-1", null,
                WorkspaceHandoffs.Trigger.TOOL, null, null, null, 1, List.of("agent:agent-1"), "dk-3", Instant.parse("2026-12-21T10:00:00Z"),
                WorkspaceHandoffs.Intake.PENDING, null, null, documents);
        ws.getHandoffs().addInbox(new WorkspaceHandoffs.InboxItem("h-3", "Review the handbook", "details", 3, withDocuments));
        ws.getHandoffs().putOrigin("task-3", withDocuments.reviewed(WorkspaceHandoffs.Intake.APPROVED, Instant.parse("2026-12-21T11:00:00Z")));
        ws.getHandoffs().putOrigin("task-4", new WorkspaceHandoffs.HandoffOrigin("h-4", WorkspaceHandoffs.SourceKind.AGENT, "agent-1", 1,
                "conv-1", null, WorkspaceHandoffs.Trigger.TOOL, null, null, null, 1, List.of(), "dk-4", Instant.parse("2026-12-21T10:00:00Z"),
                WorkspaceHandoffs.Intake.AUTO, null));
        assertTrue(store.casRevision(ws));

        WorkspaceHandoffs back = store.find(GROUP_ID).getHandoffs();
        assertEquals(documents, back.findInbox("h-3").origin().documents());
        assertEquals(documents, back.originOf("task-3").documents());
        assertEquals(List.of(), back.originOf("task-4").documents());
    }

    @Test
    @DisplayName("parked cadence runs survive a store round trip, and a document without them reads back empty")
    void parkedRuns_roundTrip() throws Exception {
        GroupWorkspace ws = store.readOrCreate(GROUP_ID);
        assertTrue(ws.getParkedRuns().isEmpty());
        var parked = new GroupWorkspace.ParkedRun("gc-paused", Instant.parse("2026-11-15T08:00:00Z"), List.of("t-1", "t-2"));
        ws.setParkedRuns(List.of(parked));
        ws.setRunningDiscussionId("gc-new");
        ws.setPulledTaskIds(List.of("t-3"));
        assertTrue(store.casRunningDiscussion(ws));

        GroupWorkspace back = store.find(GROUP_ID);
        assertEquals(List.of(parked), back.getParkedRuns());
        assertEquals("gc-new", back.getRunningDiscussionId());
        assertTrue(back.isHeldByRun("t-1"));
        assertTrue(back.isHeldByRun("t-3"));
    }
}
