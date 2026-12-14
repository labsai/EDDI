/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationLogGenerator;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A rerun that supplies attachments replaces the earlier run's, even when every
 * replacement is refused: the refused replacement never leaves the previous
 * file readable.
 */
@DisplayName("Conversation: a rerun's attachments replace the earlier run's")
class ConversationRerunAttachmentsTest {

    private static final String CONV = "conv1";
    private static final String GOOD = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String REFUSED = "6560a1b2c3d4e5f6a7b8c9d1";

    private ConversationMemory memory;
    private IPropertiesHandler propertiesHandler;
    private ILifecycleManager lifecycleManager;
    private IExecutableWorkflow workflow;

    @BeforeEach
    void setUp() throws Exception {
        memory = new ConversationMemory(CONV, "agent1", 1, "user1");
        memory.setConversationState(ConversationState.READY);
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.getMetadata(eq(GOOD), eq(CONV))).thenReturn(new IAttachmentStore.Attachment(GOOD, "a.pdf", "application/pdf", 10, CONV));
        when(store.getMetadata(eq(REFUSED), eq(CONV))).thenThrow(new IAttachmentStore.AttachmentNotFoundException(REFUSED));
        propertiesHandler = mock(IPropertiesHandler.class);
        when(propertiesHandler.getAttachmentStore()).thenReturn(store);
        when(propertiesHandler.getMaxAttachmentsPerTurn()).thenReturn(AttachmentContextExtractor.DEFAULT_MAX_ATTACHMENTS_PER_TURN);
        workflow = mock(IExecutableWorkflow.class);
        lifecycleManager = mock(ILifecycleManager.class);
        lenient().when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        lenient().when(workflow.getWorkflowId()).thenReturn("wf1");
    }

    private static Map<String, Context> attachment(String storageRef) {
        return Map.of("attachment_0", new Context(Context.ContextType.object, Map.of("storageRef", storageRef)));
    }

    @Test
    void aRefusedReplacement_leavesNoEarlierAttachment() throws Exception {
        List<Integer> seenCounts = new ArrayList<>();
        doAnswer(invocation -> {
            IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
            seenCounts.add(data == null ? 0 : AttachmentContextExtractor.attachmentsFrom(data.getResult()).size());
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
        var conversation = new Conversation(List.of(workflow), memory, propertiesHandler, mock(IConversation.IConversationOutputRenderer.class));

        conversation.say("read this", attachment(GOOD));
        conversation.rerun(attachment(REFUSED));

        assertEquals(List.of(1, 0), seenCounts, "the refused replacement must not leave the first run's file");
        IData<List<String>> errors = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENT_ERRORS);
        assertEquals(1, errors.getResult().size());
        assertTrue(errors.getResult().get(0).contains(REFUSED), errors.getResult().get(0));
    }

    @Test
    void aRerunWithoutAttachments_keepsTheEarlierOnes() throws Exception {
        List<Integer> seenCounts = new ArrayList<>();
        doAnswer(invocation -> {
            IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
            seenCounts.add(data == null ? 0 : AttachmentContextExtractor.attachmentsFrom(data.getResult()).size());
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
        var conversation = new Conversation(List.of(workflow), memory, propertiesHandler, mock(IConversation.IConversationOutputRenderer.class));

        conversation.say("read this", attachment(GOOD));
        conversation.rerun(Map.of());

        assertEquals(List.of(1, 1), seenCounts);
    }

    /**
     * What the history and the conversation log hand the model for the step's
     * input.
     */
    private String promptInput() {
        var steps = memory.getAllSteps();
        return ConversationLogGenerator.withAttachmentExtracts(steps, steps.size() - 1, "read this");
    }

    /**
     * The first run's forwarder extracts text from its file, as AttachmentForwarder
     * persists it.
     */
    private void firstRunExtracts(String text) throws Exception {
        doAnswer(invocation -> {
            if (memory.getCurrentStep().getData(MemoryKeys.ATTACHMENT_EXTRACTS) == null
                    && memory.getCurrentStep().getData(MemoryKeys.ATTACHMENT_ERRORS) == null) {
                var extracts = new Data<List<String>>(MemoryKeys.ATTACHMENT_EXTRACTS.key(), List.of(text));
                extracts.setPublic(false);
                memory.getCurrentStep().storeData(extracts);
            }
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
    }

    @Test
    void aRefusedReplacement_leavesNoEarlierExtractInThePrompt() throws Exception {
        firstRunExtracts("FIRST-RUN PDF TEXT");
        var conversation = new Conversation(List.of(workflow), memory, propertiesHandler, mock(IConversation.IConversationOutputRenderer.class));

        conversation.say("read this", attachment(GOOD));
        assertTrue(promptInput().contains("FIRST-RUN PDF TEXT"), "the first run's extract reaches the prompt");

        conversation.rerun(attachment(REFUSED));

        assertFalse(promptInput().contains("FIRST-RUN PDF TEXT"), "the refused replacement must not leave the first run's text");
        assertEquals("read this", promptInput());
    }

    @Test
    void aRerunWithoutAttachments_keepsTheEarlierExtract() throws Exception {
        firstRunExtracts("FIRST-RUN PDF TEXT");
        var conversation = new Conversation(List.of(workflow), memory, propertiesHandler, mock(IConversation.IConversationOutputRenderer.class));

        conversation.say("read this", attachment(GOOD));
        conversation.rerun(Map.of());

        assertTrue(promptInput().contains("FIRST-RUN PDF TEXT"), "a rerun that supplies no files keeps the earlier text");
    }
}
