/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.ReadAttachmentTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code readAttachment} on a PDF too large to load, as an agent's turn
 * assembles the tool.
 */
@DisplayName("readAttachment and the reading job of a large PDF")
class ReadAttachmentEndedJobTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String BOOK = "65a1b2c3d4e5f60718293a4b";

    private static String read(String conversation, DocumentProcessing processing, boolean documentTools) {
        IAttachmentStore store = new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV);
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class, CALLS_REAL_METHODS);
        orchestrator.setAttachmentServices(store, new AttachmentTextExtractor(50_000));
        orchestrator.documentSettings = spy(DocumentSettings.none());
        doReturn(100L).when(orchestrator.documentSettings).attachmentMaxSizeBytes();
        orchestrator.documentProcessing = processing;
        var task = new LlmConfiguration.Task();
        if (documentTools) {
            task.setDocuments(new DocumentsConfig());
            task.getDocuments().setStructure("ON_DEMAND");
        }
        var memory = new ConversationMemory(conversation, "agent-a", 1, "user-1");
        memory.getCurrentStep()
                .storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
        List<Object> tools = new ArrayList<>();
        orchestrator.contextualToolsProvider().addReadAttachmentToolIfEnabled(tools, memory, task);
        return ((ReadAttachmentTool) tools.getFirst()).readAttachment("book.pdf", 1);
    }

    @Test
    @DisplayName("the card gives the reason a job ended with, and nothing about one that did not")
    void endedJob() {
        String failed = read(CONV, processing(job(State.FAILED)), true);
        assertTrue(failed.startsWith("[Document card: book.pdf"), failed);
        assertTrue(failed.contains("\nProcessing: failed: a stored file of this document is damaged.\n"), failed);

        String running = read(CONV, processing(job(State.RUNNING)), true);
        assertTrue(running.startsWith("[Document card: book.pdf"), running);
        assertFalse(running.contains("Processing:"), running);
        assertEquals(running, read(CONV, processing(), true));
        assertEquals(running, read(CONV, null, true));
    }

    @Test
    @DisplayName("without document tools the fixed note stays: no job would let the agent read the file")
    void withoutDocumentTools() {
        DocumentProcessing processing = spy(processing(job(State.FAILED)));
        assertEquals(read(CONV, null, false), read(CONV, processing, false));
        verify(processing, never()).ended(any());
    }

    @Test
    @DisplayName("another conversation's file is not found, whatever became of its job")
    void refused() {
        String foreign = read(STRANGER, processing(job(State.FAILED)), true);
        assertTrue(foreign.startsWith("No attachment named 'book.pdf'"), foreign);
        assertEquals(read(STRANGER, null, true), foreign);
    }

    private static DocumentProcessing processing(DocumentJob... job) {
        DocumentJobService jobs = mock(DocumentJobService.class);
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job));
        return new DocumentProcessing(() -> jobs, () -> null, () -> 50);
    }

    private static DocumentJob job(State state) {
        Instant now = Instant.parse("2026-12-24T10:00:00Z");
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, BOOK, DocumentProcessing.STAGES, "h", state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, 0, new Progress(0, List.of(), 0, 12, 0.0),
                state == State.FAILED ? "a stored file of this document is damaged" : null, now, now);
    }
}
