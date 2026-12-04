/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP 3.1: stored documents written before task file parts existed still load,
 * and the new fields survive a round trip — the same JSON document goes to
 * MongoDB and to PostgreSQL's JSONB column. A group configuration names a file
 * only by its position: no storage reference can be written into one.
 */
class TaskAttachmentsSerializationTest {

    private final JsonSerialization json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));

    private static final AttachmentSelector PART = new AttachmentSelector("6560a1b2c3d4e5f6a7b8c9d0", "4-7", "u2", "0123456789abcdef");

    @Test
    void anOldDiscussionDocument_withTasksButNoFileParts_loads() throws Exception {
        String old = """
                {"id":"gc-old","groupId":"g","state":"IN_PROGRESS",
                 "taskList":{"tasks":[{"id":"t1","subject":"s","description":"d","status":"ASSIGNED","assignedAgentId":"a",
                   "dependsOnIds":[],"verified":false,"priority":0}]}}
                """;

        GroupConversation gc = json.deserialize(old, GroupConversation.class);

        TaskItem task = gc.getTaskList().findById("t1");
        assertEquals(List.of(), task.attachments());
        assertFalse(gc.getTaskList().isConfiguredTasksMaterialized());
    }

    @Test
    void aTasksFileParts_surviveARoundTrip_withoutADerivedKey() throws Exception {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        var list = new SharedTaskList();
        list.addTask(new TaskItem("t1", "Chapter 2", "summarize", TaskStatus.ASSIGNED, "a", "A", List.of(), null, null, false, 0,
                Instant.parse("2026-12-04T10:00:00Z"), null, null, null, List.of(PART, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c9d1"))));
        list.setConfiguredTasksMaterialized(true);
        gc.setTaskList(list);

        String serialized = json.serialize(gc);
        GroupConversation back = json.deserialize(serialized, GroupConversation.class);

        assertFalse(serialized.contains("wholeFile"), serialized);
        assertEquals(List.of(PART, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c9d1")), back.getTaskList().findById("t1").attachments());
        assertTrue(back.getTaskList().isConfiguredTasksMaterialized());
        // Strict reading, as a stricter mapper would: every key written is a key read.
        new ObjectMapper().findAndRegisterModules().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
                .readValue(json.serialize(PART), AttachmentSelector.class);
    }

    @Test
    void aTaskWithoutFileParts_writesNoAttachmentsKey() throws Exception {
        var list = new SharedTaskList();
        list.addTask(new TaskItem("Plain", "no file", 0));

        assertFalse(json.serialize(list).contains("attachments"));
        assertFalse(json.serialize(new TaskDefinition("Plain", "no file")).contains("attachments"),
                "an untouched group configuration serializes as before");
    }

    @Test
    void anOldGroupConfiguration_withTasksButNoAttachments_loads() throws Exception {
        String old = """
                {"name":"g","tasks":[{"subject":"s","description":"d","assignToRole":"ALL","dependsOn":[],"priority":0}]}
                """;

        AgentGroupConfiguration config = json.deserialize(old, AgentGroupConfiguration.class);

        assertEquals(List.of(), config.getTasks().getFirst().attachments());
    }

    @Test
    void aConfiguredTasksRefs_roundTrip_andCarryNoStorageReference() throws Exception {
        String stored = """
                {"name":"g","tasks":[{"subject":"Chapter 3","description":"Summarize it","attachments":[
                  {"attachmentIndex":0,"unit":"u3"},{"attachmentIndex":1,"pages":"12-19"}]}]}
                """;

        AgentGroupConfiguration config = json.deserialize(stored, AgentGroupConfiguration.class);
        String written = json.serialize(config);

        assertEquals(List.of(new TaskAttachmentRef(0, "u3", null), new TaskAttachmentRef(1, null, "12-19")),
                config.getTasks().getFirst().attachments());
        assertFalse(written.contains("storageRef"), written);
        assertEquals(config.getTasks().getFirst().attachments(),
                json.deserialize(written, AgentGroupConfiguration.class).getTasks().getFirst().attachments());
    }
}
