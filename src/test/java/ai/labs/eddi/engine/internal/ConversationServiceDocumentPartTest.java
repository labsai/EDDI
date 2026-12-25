/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * What {@code attachments:errors} says of a part of a PDF that is too large to
 * load, while the store has recorded no page count for it.
 */
@DisplayName("a part of a file too large to load, sent in a turn")
class ConversationServiceDocumentPartTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String BOOK = "65a1b2c3d4e5f60718293a4b";
    private static final String NOT_SENT = "Stored attachment '" + BOOK + "': the requested part was not sent: ";

    private static String errorFor(String conversation, String ref, DocumentProcessing processing) throws Exception {
        IAttachmentStore store = spy(new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV));
        doThrow(new IAttachmentStore.AttachmentTooLargeForMemoryException(28_038_701, 20_971_520)).when(store).load(eq(BOOK), eq(CONV));
        ConversationService service = mock(ConversationService.class, CALLS_REAL_METHODS);
        service.documentStructureService = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        service.documentProcessing = processing;
        Attachment part = new Attachment("application/pdf", "book.pdf", 1, ref);
        part.getMetadata().put(AttachmentSelector.META_PAGES, "3-4");
        var result = AttachmentContextExtractor.resolveAndGuard(List.of(part), store, conversation, 5,
                service.attachmentPartResolver(new ConversationMemory(conversation, "agent-a", 1, "user-1")));
        assertTrue(result.attachments().isEmpty());
        assertEquals(1, result.errors().size());
        return result.errors().getFirst();
    }

    @Test
    @DisplayName("the reason its reading job ended with is given; without one, the size")
    void endedJob() throws Exception {
        String size = NOT_SENT + "the file is too large to read its structure: 28038701 bytes, limit 20971520.";
        assertEquals(NOT_SENT + "reading it in the background failed: a stored file of this document is damaged.",
                errorFor(CONV, BOOK, processing(job(State.FAILED))));
        assertEquals(size, errorFor(CONV, BOOK, processing(job(State.RUNNING))));
        assertEquals(size, errorFor(CONV, BOOK, processing()));
        assertEquals(size, errorFor(CONV, BOOK, null));
    }

    @Test
    @DisplayName("a part refused for another reason keeps that reason")
    void otherReason() {
        var outside = new SelectorException(SelectorException.Reason.PAGES_OUT_OF_RANGE, "pages 90 are outside this file");
        AttachmentContextExtractor.PartResolver resolver = (ref, conversation, unit, pages, split) -> {
            throw outside;
        };
        assertSame(outside, assertThrows(SelectorException.class,
                () -> resolver.namingEndedJob((ref, conversation) -> "failed: time was up").resolve(BOOK, CONV, null, "90", null)));
    }

    @Test
    @DisplayName("another conversation's file and an invented reference are answered alike, whatever became of the job")
    void refused() throws Exception {
        String invented = "65a1b2c3d4e5f60718293a4c";
        String foreign = errorFor(STRANGER, BOOK, processing(job(State.FAILED)));
        assertEquals(errorFor(CONV, invented, processing(job(State.FAILED))).replace(invented, BOOK), foreign);
        assertEquals(errorFor(STRANGER, BOOK, null), foreign);
    }

    @Test
    @DisplayName("the job is found by the file's own reference, also when another spelling of it was sent")
    void otherSpelling() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.rootOf("OTHER-SPELLING", CONV)).thenReturn(BOOK);
        DocumentStructureService structure = mock(DocumentStructureService.class);
        AttachmentContextExtractor.PartResolver tooLarge = (ref, conversation, unit, pages, split) -> {
            throw new SelectorException(SelectorException.Reason.UNREADABLE, "the file is too large",
                    new IAttachmentStore.AttachmentTooLargeForMemoryException(2, 1));
        };
        when(structure.partResolver(any(), any())).thenReturn(tooLarge);
        ConversationService service = mock(ConversationService.class, CALLS_REAL_METHODS);
        service.attachmentStore = store;
        service.documentStructureService = structure;
        service.documentProcessing = processing(job(State.FAILED));
        AttachmentContextExtractor.PartResolver resolver = service.attachmentPartResolver(new ConversationMemory(CONV, "agent-a", 1, "user-1"));

        SelectorException refused = assertThrows(SelectorException.class, () -> resolver.resolve("OTHER-SPELLING", CONV, null, "3-4", null));

        assertTrue(refused.getMessage().endsWith("failed: a stored file of this document is damaged"), refused.getMessage());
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
