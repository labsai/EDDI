/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-4.4a: the document tools and a document too large to read in the turn —
 * described from what a background job stored, the job requested on first use,
 * a unit's text read from the job's text parts, and the file never loaded.
 */
@DisplayName("DocumentTools — large documents")
class DocumentToolsLargeTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    /** Smaller than any PDF: every fixture is "too large to load". */
    private static final long TINY_GUARD = 100;
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private DocumentJobService jobs;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV));
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        jobs = mock(DocumentJobService.class);
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of());
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED), null, null));
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
    }

    private static DocumentJob job(State state) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, BOOK, DocumentProcessing.STAGES, "h", state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, 0, new Progress(0, List.of(), 0, 12, 0.0), null, NOW, NOW);
    }

    private DocumentTools tools(long guard) {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10)
                .withLargeDocuments(new DocumentProcessing(() -> jobs, () -> store, () -> 50), EffectiveDocumentsConfig.defaults().large(), guard);
    }

    private List<?> processingRows() {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_PROCESSING.key());
        return data == null ? List.of() : data.getResult();
    }

    @Test
    @DisplayName("describeDocument on a document too large to load requests the job and says so in one sentence")
    void describeRequestsTheJob() throws Exception {
        String answer = tools(TINY_GUARD).describeDocument("book.pdf");

        assertTrue(answer.contains("read in the background"), answer);
        assertTrue(answer.contains("Processing: queued"), answer);
        verify(jobs).request(any());
        verify(store, never()).load(eq(BOOK), any());
        assertEquals("queued", ((Map<?, ?>) processingRows().get(0)).get("state"));
    }

    @Test
    @DisplayName("describeDocument shows a stored structure with the job's state, without loading the file")
    void describeFromStoredStructure() throws Exception {
        structure.manifest(BOOK, CONV, SplitConfig.defaults());
        clearInvocations(store);
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.READY)));

        String answer = tools(TINY_GUARD).describeDocument("book.pdf");

        assertTrue(answer.startsWith("Structure of 'book.pdf'"), answer);
        assertTrue(answer.endsWith("Processing: ready: every page has been read."), answer);
        verify(store, never()).load(eq(BOOK), any());
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("readDocumentUnit reads a page range from the job's text parts, without loading the file")
    void readFromTextParts() throws Exception {
        store.setPageCount(BOOK, 12);
        var window = new WindowPart(1, 4, new int[4], List.of(), false, List.of(),
                List.of(new TextBlock(1, 10f, 0, "Stored text of page one", false), new TextBlock(2, 10f, 0, "and of page two", false),
                        new NoteBlock(2, 20f, 1, "[read stopped at page 2]")),
                false);
        store.storeDerived(DocumentParts.encodeText(window), DocumentParts.MIME, DocumentParts.textFileName(1, 4),
                Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(1, 4)), CONV);
        store.storeDerived(DocumentParts.encodeScan(window), DocumentParts.MIME, DocumentParts.scanFileName(1, 4),
                Derivation.of(BOOK, Derivation.Kind.MANIFEST_PART, DocumentParts.windowUnit(1, 4)), CONV);

        String answer = tools(TINY_GUARD).readDocumentUnit("book.pdf", "p1-2");

        assertTrue(answer.contains("Stored text of page one\nand of page two\n[read stopped at page 2]"), answer);
        verify(store, never()).load(eq(BOOK), any());
    }

    @Test
    @DisplayName("pages of a window the job could not read are reported as not read, never as pages without text")
    void unreadWindowIsNamed() throws Exception {
        store.setPageCount(BOOK, 12);
        var readable = new WindowPart(1, 4, new int[4], List.of(), false, List.of(),
                List.of(new TextBlock(3, 10f, 0, "Stored text of page three", false)), false);
        for (WindowPart window : List.of(readable, WindowPart.unreadable(5, 8))) {
            String unit = DocumentParts.windowUnit(window.firstPage(), window.lastPage());
            store.storeDerived(DocumentParts.encodeText(window), DocumentParts.MIME,
                    DocumentParts.textFileName(window.firstPage(), window.lastPage()),
                    Derivation.of(BOOK, Derivation.Kind.TEXT_PART, unit).withPage(window.firstPage()), CONV);
            store.storeDerived(DocumentParts.encodeScan(window), DocumentParts.MIME,
                    DocumentParts.scanFileName(window.firstPage(), window.lastPage()),
                    Derivation.of(BOOK, Derivation.Kind.MANIFEST_PART, unit).withPage(window.firstPage()), CONV);
        }

        String onlyUnread = tools(TINY_GUARD).readDocumentUnit("book.pdf", "p5-8");
        assertTrue(onlyUnread.contains("Not read: pages 5-8"), onlyUnread);
        assertFalse(onlyUnread.contains("no extractable text"), onlyUnread);

        String mixed = tools(TINY_GUARD).readDocumentUnit("book.pdf", "p3-6");
        assertTrue(mixed.contains("Not read: pages 5-6"), mixed);
        assertTrue(mixed.contains("<<<document text>>>"), mixed);
        assertTrue(mixed.contains("Stored text of page three"), mixed);
    }

    @Test
    @DisplayName("a library PDF over the large-document threshold is still described in the turn when no job can be requested")
    void libraryPdfIsDescribedInTheTurn() throws Exception {
        store.setPageCount(BOOK, 12);
        doReturn(new IAttachmentStore.OwnerRef(OwnerScope.USER, "tenant-1", "user-1")).when(store).ownerOf(eq(BOOK), any());
        var lowThreshold = new EffectiveDocumentsConfig.Large(5, EffectiveDocumentsConfig.defaults().large().thresholdBytes(), false,
                EffectiveDocumentsConfig.defaults().large().onReady(), EffectiveDocumentsConfig.defaults().large().summary());
        var tools = new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "lib"), 10)
                .withLargeDocuments(new DocumentProcessing(() -> jobs, () -> store, () -> 50), lowThreshold, 0);

        String answer = tools.describeDocument("book.pdf");

        assertTrue(answer.startsWith("Structure of 'book.pdf'"), answer);
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("a window whose text is stored but whose scan is not yet is not a finished read")
    void unfinishedWindowIsNotRead() throws Exception {
        store.setPageCount(BOOK, 12);
        var empty = WindowPart.unreadable(1, 4);
        store.storeDerived(DocumentParts.encodeText(empty), DocumentParts.MIME, DocumentParts.textFileName(1, 4),
                Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(1, 4)), CONV);

        String answer = tools(TINY_GUARD).readDocumentUnit("book.pdf", "p1-2");

        assertTrue(answer.contains("those pages have not been read yet"), answer);
        assertFalse(answer.contains("no extractable text"), answer);
    }

    @Test
    @DisplayName("readDocumentUnit on pages not read yet answers with the state, without loading the file")
    void readBeforeTheJob() throws Exception {
        store.setPageCount(BOOK, 12);

        String answer = tools(TINY_GUARD).readDocumentUnit("book.pdf", "p5-6");

        assertTrue(answer.contains("those pages have not been read yet"), answer);
        verify(store, never()).load(eq(BOOK), any());
    }

    @Test
    @DisplayName("a unit of a document too large to load, before the job: the state, not 'not found'")
    void unitBeforeTheJob() throws Exception {
        String answer = tools(TINY_GUARD).readDocumentUnit("book.pdf", "u1");

        assertTrue(answer.contains("its units are not known yet"), answer);
        assertFalse(answer.contains("not found"), answer);
        verify(store, never()).load(eq(BOOK), any());
    }

    @Test
    @DisplayName("an ordinary document is read in the turn, as before")
    void ordinaryDocument() throws Exception {
        String answer = tools(DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES).describeDocument("book.pdf");

        assertTrue(answer.startsWith("Structure of 'book.pdf'"), answer);
        assertFalse(answer.contains("Processing:"), answer);
        verify(jobs, never()).request(any());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }
}
