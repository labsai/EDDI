/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffDocument;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffOrigin;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.Intake;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.Trigger;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-7.4: the team library documents a handoff carries — kept on its origin by
 * name, carried through a reviewer's decision and through a database round
 * trip, and named in the task the receiving team's run reads.
 */
@DisplayName("Workspace handoffs — documents")
class WorkspaceHandoffsDocumentsTest {

    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");
    private static final List<HandoffDocument> DOCS = List.of(new HandoffDocument("team:engineering/handbook", "Handbook"),
            new HandoffDocument("team:engineering/q3-report", null));

    private static HandoffOrigin origin(List<HandoffDocument> documents) {
        return new HandoffOrigin("h-1", SourceKind.AGENT, "agent-1", 1, "conv-1", null, Trigger.TOOL, null, null, null, 1,
                List.of("agent:agent-1"), "dk", AT, Intake.PENDING, null, null, documents);
    }

    @Test
    @DisplayName("the older constructors and a null list read as no documents")
    void absentIsNone() {
        assertEquals(List.of(), origin(null).documents());
        var older = new HandoffOrigin("h-1", SourceKind.AGENT, "agent-1", 1, "conv-1", null, Trigger.TOOL, null, null, null, 1, List.of(), "dk",
                AT, Intake.PENDING, null, null);
        assertEquals(List.of(), older.documents());
    }

    @Test
    @DisplayName("at most MAX_DOCUMENTS are kept, and a null entry never")
    void bounded() {
        List<HandoffDocument> many = new ArrayList<>();
        many.add(null);
        for (int i = 0; i < WorkspaceHandoffs.MAX_DOCUMENTS + 3; i++) {
            many.add(new HandoffDocument("team:eng/d" + i, null));
        }
        assertEquals(WorkspaceHandoffs.MAX_DOCUMENTS, origin(many).documents().size());
        assertFalse(origin(many).documents().contains(null));
    }

    @Test
    @DisplayName("a reviewer's decision keeps the documents")
    void reviewedKeepsThem() {
        HandoffOrigin reviewed = origin(DOCS).reviewed(Intake.APPROVED_EDITED, AT.plusSeconds(60));
        assertEquals(DOCS, reviewed.documents());
        assertEquals(Intake.APPROVED_EDITED, reviewed.intake());
    }

    @Test
    @DisplayName("documents survive the production JSON round trip; a stored origin without the field reads as none")
    void jsonRoundTrip() throws Exception {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        var handoffs = new WorkspaceHandoffs();
        handoffs.putOrigin("task-1", origin(DOCS));
        handoffs.addInbox(new WorkspaceHandoffs.InboxItem("h-2", "S", "d", 3, origin(DOCS)));
        WorkspaceHandoffs back = json.deserialize(json.serialize(handoffs), WorkspaceHandoffs.class);
        assertEquals(DOCS, back.originOf("task-1").documents());
        assertEquals(DOCS, back.findInbox("h-2").origin().documents());

        String old = json.serialize(handoffs).replaceAll(",\"documents\":\\[[^\\]]*\\]", "");
        assertFalse(old.contains("documents"), old);
        assertEquals(List.of(), json.deserialize(old, WorkspaceHandoffs.class).originOf("task-1").documents());
    }

    @Test
    @DisplayName("the longest list a handoff can produce stays whole in a task")
    void longestListStaysWhole() {
        String path = "a".repeat(WorkspaceHandoffs.MAX_DOCUMENT_TEAM_PATH);
        List<HandoffDocument> longest = new ArrayList<>();
        for (int i = 0; i < WorkspaceHandoffs.MAX_DOCUMENTS; i++) {
            longest.add(new HandoffDocument("team:" + path + "/" + "s".repeat(LibraryMeta.MAX_SLUG_CHARS - 1) + i, null));
        }
        String text = WorkspaceHandoffs.withDocuments("x".repeat(SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH), longest);
        assertTrue(text.endsWith("\n- " + longest.get(longest.size() - 1).name()), "the last document is named whole");
        assertTrue(text.startsWith("xxx"), "and there is room left for the description");
    }

    @Test
    @DisplayName("the task description names every document, and stays within the task limit")
    void describedInTheTask() {
        String text = WorkspaceHandoffs.withDocuments("Review the handbook.", DOCS);
        assertTrue(text.startsWith("Review the handbook.\n\nDocuments in the team library"), text);
        assertTrue(text.contains("\n- team:engineering/handbook"), text);
        assertFalse(text.contains("Handbook"), "the title is the uploader's text: never rendered into the task");
        assertTrue(text.contains("\n- team:engineering/q3-report"), text);
        assertEquals("plain", WorkspaceHandoffs.withDocuments("plain", List.of()));
        assertEquals("plain", WorkspaceHandoffs.withDocuments("plain", null));

        String longText = "x".repeat(SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH);
        String bounded = WorkspaceHandoffs.withDocuments(longText, DOCS);
        assertEquals(SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH, bounded.length());
        assertTrue(bounded.contains("team:engineering/q3-report"), "the description is shortened, never the list");
    }
}
