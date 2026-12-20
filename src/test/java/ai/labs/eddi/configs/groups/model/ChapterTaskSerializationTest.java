/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP 3.3: the chapter records of a documentSplit run survive the round trip the
 * discussion document makes to MongoDB and PostgreSQL, so a resumed discussion
 * merges in the same order and does not retry a chapter twice; an older
 * document without them still loads.
 */
class ChapterTaskSerializationTest {

    private final JsonSerialization json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));

    private static TaskItem task(String id, int priority) {
        return new TaskItem(id, "u" + (priority + 1) + " — C", "d", TaskStatus.ASSIGNED, "a", "A", List.of(), null, null, false, priority,
                Instant.parse("2026-12-07T10:00:00Z"), null, null, null);
    }

    @Test
    void chapterRecords_surviveARoundTrip() throws Exception {
        var list = new SharedTaskList();
        list.addTask(task("t2", 1));
        list.addTask(task("t1", 0));
        int batch = list.nextChapterBatch();
        list.markChapter("t1", ChapterTask.filed(batch, 0, "u1", "Intro", "1-4", "0123456789abcdef"));
        list.markChapter("t2", ChapterTask.filed(batch, 1, "u2", "Risks", "5-8", "0123456789abcdef").withRetried().withSpent(0.25, false)
                .withGap("the member's turn failed"));
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setTaskList(list);

        String written = json.serialize(gc);
        GroupConversation back = json.deserialize(written, GroupConversation.class);

        assertFalse(written.contains("latestChapterTasks"), written);
        SharedTaskList read = back.getTaskList();
        assertEquals(1, read.getChapterBatch());
        assertEquals(list.chapterOf("t1"), read.chapterOf("t1"));
        assertEquals(list.chapterOf("t2"), read.chapterOf("t2"));
        assertEquals(List.of("t1", "t2"), read.latestChapterTasks().stream().map(v -> v.task().id()).toList(), "document order, not insertion");
        assertTrue(read.chapterOf("t2").retried());
    }

    @Test
    void anOlderDocument_withoutChapters_loads() throws Exception {
        String old = """
                {"id":"gc-old","groupId":"g","state":"IN_PROGRESS",
                 "taskList":{"tasks":[{"id":"t1","subject":"s","description":"d","status":"ASSIGNED","assignedAgentId":"a",
                   "dependsOnIds":[],"verified":false,"priority":0}]}}
                """;
        GroupConversation gc = json.deserialize(old, GroupConversation.class);

        assertNull(gc.getTaskList().chapterOf("t1"));
        assertTrue(gc.getTaskList().latestChapterTasks().isEmpty());
    }

    @Test
    void onlyTheLatestBatchIsMerged() {
        var list = new SharedTaskList();
        list.addTask(task("old", 0));
        list.markChapter("old", ChapterTask.filed(list.nextChapterBatch(), 0, "u1", "Intro", "1-4", null));
        list.addTask(task("new", 0));
        list.markChapter("new", ChapterTask.filed(list.nextChapterBatch(), 0, "u1", "Intro", "1-4", null));

        assertEquals(List.of("new"), list.latestChapterTasks().stream().map(v -> v.task().id()).toList());
    }

    @Test
    void reassignFailed_isNoRework_andKeepsTheParts() {
        var list = new SharedTaskList();
        list.addTask(task("t1", 0));
        list.startTask("t1");
        list.failTask("t1", "No result: x");

        TaskItem retried = list.reassignFailed("t1", "b", "B", null);

        assertEquals(TaskStatus.ASSIGNED, retried.status());
        assertEquals("b", retried.assignedAgentId());
        assertNull(retried.result());
        assertNull(retried.verificationNote());
        assertEquals(0, list.reworkCount("t1"));
        assertThrows(IllegalStateException.class, () -> list.reassignFailed("t1", "c", "C", null), "only a FAILED task");
    }
}
