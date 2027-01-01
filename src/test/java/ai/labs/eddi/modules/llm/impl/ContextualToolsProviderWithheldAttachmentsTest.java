/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.ReadAttachmentTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which files the {@code readAttachment} tool of a turn is assembled without:
 * the withheld ones, by the rule the forwarder and file sharing follow
 * ({@code AttachmentContextExtractor.withheldFiles}).
 */
class ContextualToolsProviderWithheldAttachmentsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final String SLICE = "65a1b2c3d4e5f60718293a4c";
    private static final String NOTES = "65a1b2c3d4e5f60718293a4d";

    private IAttachmentStore store;
    private ContextualToolsProvider provider;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IAttachmentStore.class);
        when(store.listAccessible(CONV)).thenReturn(List.of(new IAttachmentStore.Attachment(REF, "payload.txt", "text/plain", 40, CONV)));
        when(store.load(REF, CONV)).thenReturn("the file's text".getBytes(StandardCharsets.UTF_8));
        provider = new ContextualToolsProvider(mock(IUserMemoryStore.class), store, new AttachmentTextExtractor(10_000));
        memory = new ConversationMemory(CONV, AGENT, 1, "user-1");
    }

    private ReadAttachmentTool tool() {
        List<Object> tools = new ArrayList<>();
        provider.addReadAttachmentToolIfEnabled(tools, memory);
        return assertInstanceOf(ReadAttachmentTool.class, tools.getFirst());
    }

    private void attach(Attachment attachment) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(attachment)));
    }

    private static Attachment whole() {
        return new Attachment("text/plain", "payload.txt", 40, REF);
    }

    private void assertNotServed() throws Exception {
        ReadAttachmentTool tool = tool();
        assertTrue(tool.readAttachment("payload.txt", 0).startsWith("No attachment named"));
        assertTrue(tool.listAttachments().contains("No attachments"), tool.listAttachments());
        verify(store, never()).load(eq(REF), any());
    }

    @Test
    @DisplayName("a file withheld on an earlier turn is not served when this turn names it again, whole or as a part")
    void aFileWithheldEarlierIsNotServedWhenNamedAgain() throws Exception {
        attach(whole());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
        memory.startNextStep();
        Attachment part = whole();
        part.getMetadata().putAll(new AttachmentSelector(REF, "1-2", null, null).toMetadata());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(whole(), part)));

        assertNotServed();
    }

    @Test
    @DisplayName("a file of this step whose input was withheld without being screened is not served to a later task of the step")
    void aFileOfAnUnscreenedCurrentStepIsNotServed() throws Exception {
        attach(whole());
        // What a task whose spend was refused leaves: the flag, and no guardrail
        // record.
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));

        assertNotServed();
    }

    @Test
    @DisplayName("a file of this step whose input was only redacted is served: the model was given it")
    void aFileOfARedactedCurrentStepIsServed() throws Exception {
        attach(whole());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_GUARDRAIL_PREFIX + "input:pii",
                List.of(Map.of("phase", "input", "type", "pii", "action", "redact", "taskId", "llm"))));

        assertTrue(tool().readAttachment("payload.txt", 0).contains("the file's text"));
    }

    @Test
    @DisplayName("while the store cannot say what a refused reference is a view of, nothing is served; the same tool serves again once it can")
    void unresolvedWithheldFilesServeNothing() throws Exception {
        attach(new Attachment("text/plain", "slice.txt", 5, SLICE));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
        memory.startNextStep();
        attach(new Attachment("text/plain", "notes.txt", 5, NOTES));
        when(store.listAccessible(CONV)).thenReturn(List.of(new IAttachmentStore.Attachment(REF, "payload.txt", "text/plain", 40, CONV),
                new IAttachmentStore.Attachment(NOTES, "notes.txt", "text/plain", 5, CONV)));
        when(store.load(NOTES, CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        when(store.rootOf(SLICE, CONV)).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));
        ReadAttachmentTool tool = tool();

        String listed = tool.listAttachments();
        assertFalse(listed.contains("payload.txt"), listed);
        assertTrue(listed.contains("Try again"), listed);
        assertTrue(tool.readAttachment("payload.txt", 0).contains("Try again"));
        verify(store, never()).load(any(), any());

        doReturn(REF).when(store).rootOf(SLICE, CONV);
        when(store.getDerivation(SLICE, CONV))
                .thenReturn(Optional.of(new Derivation(REF, null, Derivation.Kind.TEXT_PART, "u1", null, null)));
        assertTrue(tool.readAttachment("payload.txt", 0).startsWith("No attachment named"));
        assertTrue(tool.readAttachment("notes.txt", 0).contains("the notes"));
        verify(store, never()).load(eq(REF), any());
    }
}
