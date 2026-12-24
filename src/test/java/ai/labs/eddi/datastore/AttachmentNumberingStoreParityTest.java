/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.ReadAttachmentTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertSimpleConversationMemory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The numbers of a conversation's attachment list on both conversation stores:
 * a tool built again from the stored conversation, after a pause for an
 * approval or on a later turn, takes them as they were shown.
 */
class AttachmentNumberingStoreParityTest extends MongoTestBase {

    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String AGENDA = "6560a1b2c3d4e5f6a7b8c9d3";

    private static ReadAttachmentTool tool(InMemoryAttachmentStore files, IConversationMemory memory) {
        return new ReadAttachmentTool(files, new AttachmentTextExtractor(10_000), memory,
                () -> AttachmentContextExtractor.withheldFiles(memory, files));
    }

    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ai.labs.eddi.datastore.A2aPeerMarkStoreParityTest#conversationStores")
    void aToolRebuiltAfterAPauseKeepsTheNumbersShown(String name, Supplier<IConversationMemoryStore> supplier) throws Exception {
        var store = supplier.get();
        var started = new ConversationMemory(null, "agent-a", 1, "user-1");
        started.setConversationState(ConversationState.IN_PROGRESS);
        String id = store.storeConversationMemorySnapshot(convertConversationMemory(started));
        var memory = convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        var files = new InMemoryAttachmentStore().put(NOTES, "notes.txt", "text/plain", text("the notes"), id)
                .put(REPORT, "report.txt", "text/plain", text("the report"), id);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("text/plain", "report.txt", 10, REPORT))));
        assertTrue(tool(files, memory).listAttachments().contains("1. notes.txt"));

        memory.setConversationState(ConversationState.AWAITING_HUMAN);
        store.storeConversationMemorySnapshot(convertConversationMemory(memory));
        files.put(AGENDA, "agenda.txt", "text/plain", text("the agenda"), id); // sorts first

        var stored = store.loadConversationMemorySnapshot(id);
        var resumed = convertConversationMemorySnapshot(stored);
        assertTrue(tool(files, resumed).readAttachment("1", 0).contains("the notes"));
        assertTrue(tool(files, resumed).readAttachment("2", 0).contains("the report"));

        assertFalse(resumed.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_NUMBERING).isPublic());
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        assertFalse(mapper.writeValueAsString(resumed.getConversationOutputs()).contains(NOTES), "what templates and the model's history read");
        for (boolean detailed : new boolean[]{false, true}) {
            assertFalse(mapper.writeValueAsString(convertSimpleConversationMemory(stored, detailed, false)).contains(NOTES), "detailed: " + detailed);
        }

        // The next turn, stored and loaded again.
        resumed.setConversationState(ConversationState.READY);
        assertTrue(store.storeConversationMemorySnapshotIfState(convertConversationMemory(resumed), ConversationState.AWAITING_HUMAN));
        var next = convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        ((ConversationMemory) next).startNextStep();
        store.storeConversationMemorySnapshot(convertConversationMemory(next));
        next = convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        assertTrue(tool(files, next).readAttachment("1", 0).contains("the notes"));
        String list = tool(files, next).listAttachments();
        assertTrue(list.contains("\n2. report.txt") && list.contains("\n3. agenda.txt"), list);
        resumed = convertConversationMemorySnapshot(stored);

        // report.txt came with this turn, whose input is now refused.
        resumed.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        assertEquals("No file was read: number 2 of the list is no longer available. Call listAttachments again and use its numbers.",
                tool(files, resumed).readAttachment("2", 0), name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ai.labs.eddi.datastore.A2aPeerMarkStoreParityTest#conversationStores")
    void aNumberTwoMergedTurnsGaveToDifferentFilesIsRefused(String name, Supplier<IConversationMemoryStore> supplier) throws Exception {
        var store = supplier.get();
        var started = new ConversationMemory(null, "agent-a", 1, "user-1");
        started.setConversationState(ConversationState.READY);
        String id = store.storeConversationMemorySnapshot(convertConversationMemory(started));
        var here = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        var elsewhere = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));

        // Two turns at once, each seeing only its own file; both are appended.
        here.startNextStep();
        assertTrue(tool(new InMemoryAttachmentStore().put(NOTES, "notes.txt", "text/plain", text("the notes"), id), here).listAttachments()
                .contains("1. notes.txt"));
        elsewhere.startNextStep();
        assertTrue(tool(new InMemoryAttachmentStore().put(REPORT, "report.txt", "text/plain", text("the report"), id), elsewhere)
                .listAttachments().contains("1. report.txt"));
        store.storeConversationMemorySnapshot(convertConversationMemory(here));
        store.storeConversationMemorySnapshot(convertConversationMemory(elsewhere));

        var files = new InMemoryAttachmentStore().put(NOTES, "notes.txt", "text/plain", text("the notes"), id)
                .put(REPORT, "report.txt", "text/plain", text("the report"), id);
        var next = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        assertEquals(3, next.size(), name + ": both turns are stored");
        next.startNextStep();
        assertEquals("No file was read: number 1 of the list is no longer available. Call listAttachments again and use its numbers.",
                tool(files, next).readAttachment("1", 0), name);
        String list = tool(files, next).listAttachments();
        assertTrue(list.contains("\n2. notes.txt") && list.contains("\n3. report.txt"), list);
        assertTrue(tool(files, next).readAttachment("3", 0).contains("the report"));
    }
}
