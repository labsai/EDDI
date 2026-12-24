package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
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
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the document tools say of a file whose bytes the store does not hand
 * out: lost bytes and a store that is away are named, "not found" stays as it
 * was, and a job that failed gives its own reason.
 */
@DisplayName("document tools on a file that cannot be read")
class UnreadableFileToolsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final long GUARD = 100;
    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
    private static final String LOST = "the stored file is damaged: its bytes, or a part of them, are missing or unreadable.";
    private static final String AWAY = "the file cannot be read at the moment; try again later.";

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private DocumentJobService jobs;
    private DocumentProcessing processing;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV));
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        jobs = mock(DocumentJobService.class);
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of());
        processing = spy(new DocumentProcessing(() -> jobs, () -> store, () -> 50));
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep()
                .storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
    }

    /** Without background processing. */
    private DocumentTools plain() {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(), TurnCounter.local(), 50);
    }

    /** With it, for a file that is too large to load. */
    private DocumentTools large() {
        return plain().withLargeDocuments(processing, EffectiveDocumentsConfig.defaults().large(), GUARD);
    }

    private DocumentImageTools images(DocumentTools tools) {
        var images = new EffectiveDocumentsConfig.Images(EffectiveDocumentsConfig.ImageMode.EMBEDDED, EffectiveDocumentsConfig.PageRender.NEVER,
                20, 1568, 48, 110);
        return new DocumentImageTools(memory, store, structure, tools, SplitConfig.defaults(), images, null, TurnCounter.local(), 50);
    }

    private DocumentTableTools tables(DocumentTools tools) {
        var tables = new EffectiveDocumentsConfig.Tables(EffectiveDocumentsConfig.TableImage.NEVER, EffectiveDocumentsConfig.TableFormat.MARKDOWN,
                60);
        return new DocumentTableTools(memory, structure, tools, SplitConfig.defaults(), tables, TurnCounter.local(), 50);
    }

    private void pageCount(int pages) {
        store.setPageCount(BOOK, pages);
    }

    private void load(Throwable failure) throws Exception {
        doThrow(failure).when(store).load(eq(BOOK), any());
    }

    static Stream<Function<UnreadableFileToolsTest, String>> readers() {
        return Stream.of(t -> t.plain().describeDocument("book.pdf"), t -> t.plain().readDocumentUnit("book.pdf", "p1-2"),
                t -> t.plain().readDocumentUnit("book.pdf", "u1"), t -> t.plain().searchDocument("book.pdf", "chapter", 3),
                t -> t.plain().searchDocument("book.pdf#u1", "chapter", 3), t -> t.images(t.plain()).extractDocumentImages("book.pdf", "p1-2"),
                t -> t.tables(t.plain()).exportTable("book.pdf", "p1", null),
                t -> new ReadAttachmentTool(t.store, new AttachmentTextExtractor(50_000), CONV).readAttachment("book.pdf", 0));
    }

    @ParameterizedTest
    @MethodSource("readers")
    @DisplayName("lost bytes are named on every path, as the driver reports them and as the store does")
    void lost(Function<UnreadableFileToolsTest, String> read) throws Exception {
        pageCount(12);
        load(new MongoGridFSException("Could not find file chunk for 65a1 at chunk index 0"));
        assertTrue(read.apply(this).endsWith("': " + LOST), read.apply(this));
        load(new IAttachmentStore.AttachmentDamagedException("Attachment 65a1 has no bytes"));
        assertTrue(read.apply(this).endsWith("': " + LOST), read.apply(this));
    }

    @ParameterizedTest
    @MethodSource("readers")
    @DisplayName("a store that is away is not a file that is missing")
    void away(Function<UnreadableFileToolsTest, String> read) throws Exception {
        pageCount(12);
        load(new MongoTimeoutException("no server at db:27017"));
        assertTrue(read.apply(this).endsWith("': " + AWAY), read.apply(this));
        load(new IAttachmentStore.AttachmentStoreException("Failed to load", new SQLException("db:5432 refused")));
        assertTrue(read.apply(this).endsWith("': " + AWAY), read.apply(this));
    }

    @ParameterizedTest
    @MethodSource("readers")
    @DisplayName("a file that is not there, or not this conversation's, gets the same answer as before")
    void refused(Function<UnreadableFileToolsTest, String> read) throws Exception {
        pageCount(12);
        load(new IAttachmentStore.AttachmentNotFoundException("not found"));
        String missing = read.apply(this);
        load(new IAttachmentStore.AttachmentAccessDeniedException("not found"));
        assertEquals(missing, read.apply(this));
        assertFalse(missing.contains(LOST) || missing.contains(AWAY), missing);
    }

    @Test
    @DisplayName("a search that cannot list the stored text says that the store is away")
    void textNotListed() throws Exception {
        doThrow(new MongoTimeoutException("db:27017")).when(store).listDerived(any(), any(), any());
        assertEquals("Could not search 'book.pdf': " + AWAY, plain().searchDocument("book.pdf", "stored", 3));
    }

    /** One window of four pages of twelve. */
    private void textStored() throws Exception {
        pageCount(12);
        var window = new WindowPart(1, 4, new int[4], List.of(), false, List.of(), List.of(new TextBlock(1, 10f, 0, "Stored text", false)), false);
        String unit = DocumentParts.windowUnit(1, 4);
        store.storeDerived(DocumentParts.encodeText(window), DocumentParts.MIME, DocumentParts.textFileName(1, 4),
                Derivation.of(BOOK, Derivation.Kind.TEXT_PART, unit).withPage(1), CONV);
        store.storeDerived(DocumentParts.encodeScan(window), DocumentParts.MIME, DocumentParts.scanFileName(1, 4),
                Derivation.of(BOOK, Derivation.Kind.MANIFEST_PART, unit).withPage(1), CONV);
    }

    private static DocumentJob job(State state, String reason) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, BOOK, DocumentProcessing.STAGES, "h", state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, new Progress(0, List.of(), 0, 12, 0.0), reason, NOW, NOW);
    }

    private void stands(DocumentJob job) {
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job));
    }

    @Nested
    @DisplayName("too large to load, and the job that reads it has ended")
    class TooLarge {

        private static final String REASON = "a stored file of this document is damaged";

        @BeforeEach
        void tooLarge() throws Exception {
            load(new IAttachmentStore.AttachmentTooLargeForMemoryException(28_038_701, 20_971_520));
        }

        @Test
        @DisplayName("readDocumentUnit gives the job's reason for pages, not the size; without a page count it asks for the job")
        void pages() {
            stands(job(State.FAILED, REASON));
            for (int i = 0; i < 2; i++) {
                String answer = large().readDocumentUnit("book.pdf", "p1-2");
                assertTrue(answer.contains("Processing: failed: " + REASON), answer);
                assertFalse(answer.contains("too large"), answer);
                pageCount(12);
            }
        }

        @ParameterizedTest
        @EnumSource(value = State.class, names = {"FAILED", "CANCELLED"})
        @DisplayName("the image and table tools give it too")
        void figures(State state) {
            pageCount(12);
            stands(job(state, REASON));
            String expected = "': reading it in the background " + (state == State.FAILED ? "failed" : "stopped") + ": " + REASON + ".";
            String image = images(large()).extractDocumentImages("book.pdf", "p1-2");
            assertTrue(image.endsWith(expected), image);
            String table = tables(large()).exportTable("book.pdf", "p1", null);
            assertTrue(table.endsWith(expected), table);
        }

        @Test
        @DisplayName("while the job runs, and without one, the size is the reason")
        void running() {
            pageCount(12);
            stands(job(State.RUNNING, null));
            String image = images(large()).extractDocumentImages("book.pdf", "p1-2");
            assertTrue(image.endsWith("the file is too large to read its structure: 28038701 bytes, limit 20971520."), image);
            String unit = plain().readDocumentUnit("book.pdf", "p1-2");
            assertEquals("Could not read 'book.pdf': the file is too large to load: 28038701 bytes, limit 20971520.", unit);
        }
    }

    @Nested
    @DisplayName("a job that failed is asked for again")
    class FailedJob {

        private void requestAnswers(Phase phase, String sentence) {
            doReturn(new Status(phase, 0, null, List.of(), sentence)).when(processing).request(BOOK, CONV, "user-1");
        }

        @Test
        @DisplayName("by a search of the text it stored, and what the request answers is shown")
        void search() throws Exception {
            textStored();
            stands(job(State.FAILED, "time was up"));
            requestAnswers(Phase.QUEUED, "queued again");
            String answer = large().searchDocument("book.pdf", "stored", 3);
            assertTrue(answer.contains("queued again") && !answer.contains("time was up"), answer);
        }

        @Test
        @DisplayName("by describeDocument with a stored structure")
        void describe() throws Exception {
            structure.manifest(BOOK, CONV, SplitConfig.defaults());
            stands(job(State.FAILED, "time was up"));
            requestAnswers(Phase.QUEUED, "queued again");
            String answer = large().describeDocument("book.pdf");
            assertTrue(answer.endsWith("Processing: queued again"), answer);
        }

        @Test
        @DisplayName("what is known stays when the request cannot be answered")
        void unavailable() throws Exception {
            textStored();
            stands(job(State.FAILED, "time was up"));
            requestAnswers(Phase.UNAVAILABLE, "processing could not be started");
            String answer = large().searchDocument("book.pdf", "stored", 3);
            verify(processing).request(any(), any(), any());
            assertTrue(answer.contains("failed: time was up") && !answer.contains("could not be started"), answer);
        }

        @ParameterizedTest
        @EnumSource(value = State.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
        @DisplayName("in no other state")
        void otherStates(State state) throws Exception {
            textStored();
            stands(job(state, null));
            large().searchDocument("book.pdf", "stored", 3);
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of());
            large().searchDocument("book.pdf", "stored", 3);
            verify(processing, never()).request(any(), any(), any());
        }
    }
}
