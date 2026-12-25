package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.AttachmentListings;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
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
    private static final String ANOTHER_TRY = "A request made 15 minutes or more after the last attempt tries again.";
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

    @Nested
    @DisplayName("a store that does not say which files there are")
    class ListingAway {

        private static final String MISSING = "No file named";

        static Stream<Arguments> readersAndOutages() {
            return readers().flatMap(read -> Stream.of(new MongoTimeoutException("db:27017"),
                    new RuntimeException("Failed to list attachments", new SQLException("db:5432"))).map(outage -> Arguments.of(read, outage)));
        }

        @ParameterizedTest
        @MethodSource("readersAndOutages")
        @DisplayName("no tool calls the file missing")
        void everyReader(Function<UnreadableFileToolsTest, String> read, RuntimeException outage) {
            doThrow(outage).when(store).listAccessible(any());
            String answer = read.apply(UnreadableFileToolsTest.this);
            assertTrue(answer.endsWith("': " + AWAY), answer);
        }

        @Test
        @DisplayName("listAttachments does not say there are none")
        void list() {
            var tool = new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), CONV);
            doThrow(new MongoTimeoutException("db:27017")).when(store).listAccessible(any());
            assertEquals("Could not list the attachments of this conversation: " + AWAY, tool.listAttachments());
            var library = LibrarySaveTool.lookup(null, "book.pdf", ConversationListing.of(CONV, store, Set.of(), List.of()), "Not saved");
            assertEquals("Not saved: " + AWAY, library.refusal());
        }

        @Test
        @DisplayName("a recorded part it cannot place: its name and its number wait, the file's own name and number work")
        void recordedPart() throws Exception {
            pageCount(12);
            plain().readDocumentUnit("book.pdf", "p1-2");
            Function<Set<String>, ConversationListing> listing = withheld -> AttachmentListings.current(memory, store, withheld);
            var tool = new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), memory, () -> new WithheldFiles(Set.of(), false));
            assertFalse(tool.listAttachments().contains(AWAY));
            String part = listing.apply(Set.of()).entries().stream().filter(ConversationListing.Entry::derived).findFirst().orElseThrow()
                    .displayName();
            assertEquals(BOOK, LibrarySaveTool.lookup(null, part, listing.apply(Set.of()), "Not saved").root().rootRef());

            doThrow(new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db"))).when(store).rootOf(any(), any());

            String listed = tool.listAttachments();
            assertTrue(listed.contains("1. book.pdf [") && listed.contains(AWAY), listed);
            assertEquals("Not saved: " + AWAY, LibrarySaveTool.lookup(null, part, listing.apply(Set.of()), "Not saved").refusal());
            assertEquals("Could not look up '" + part + "': " + AWAY, plain().searchDocument(part, "chapter", 3));
            for (String number : List.of("2", "3")) {
                assertEquals("Could not look up '" + number + "': " + AWAY, plain().searchDocument(number, "chapter", 3));
                assertEquals("Could not read attachment '" + number + "': " + AWAY, tool.readAttachment(number, 0));
                assertEquals("Not saved: " + AWAY, LibrarySaveTool.lookup(null, number, listing.apply(Set.of()), "Not saved").refusal());
            }
            assertTrue(plain().searchDocument("1", "chapter", 3).contains("'book.pdf'"));
            assertTrue(tool.readAttachment("1", 1).startsWith("Content of 'book.pdf'"));
            assertEquals(BOOK, LibrarySaveTool.lookup(null, "1", listing.apply(Set.of()), "Not saved").root().rootRef());
            assertEquals(BOOK, LibrarySaveTool.lookup(null, "book.pdf", listing.apply(Set.of()), "Not saved").root().rootRef());
            assertFalse(tool.readAttachment("book.pdf", 1).contains(AWAY));

            doCallRealMethod().when(store).rootOf(any(), any());
            assertEquals(part, listing.apply(Set.of()).numbered().get(2).displayName(), "the outage moved no number");
        }

        @Test
        @DisplayName("a conversation first listed while the store is away: what is listed later gets the next numbers")
        void firstListedInAnOutage() throws Exception {
            pageCount(12);
            plain().readDocumentUnit("book.pdf", "p1-2");
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS_NUMBERING.key(), List.of())); // never listed
            doThrow(new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db"))).when(store).rootOf(any(), any());
            var away = AttachmentListings.current(memory, store, Set.of());
            assertTrue(away.incomplete());
            assertEquals(Set.of(1), away.numbered().keySet());

            doCallRealMethod().when(store).rootOf(any(), any());
            var back = AttachmentListings.current(memory, store, Set.of());
            assertEquals(away.numbered().get(1), back.numbered().get(1));
            assertTrue(back.numbered().get(2).derived());
        }

        @Test
        @DisplayName("an ambiguous name is sent to numbers that still pick the same files")
        void ambiguous() throws Exception {
            pageCount(12);
            plain().readDocumentUnit("book.pdf", "p1-2");
            String other = "6560a1b2c3d4e5f6a7b8c9d9";
            store.put(other, "book.pdf", "application/pdf", PdfFixtures.outlined(2, 1), CONV);
            var tool = new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), memory, () -> new WithheldFiles(Set.of(), false));
            tool.listAttachments();

            doThrow(new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db"))).when(store).rootOf(any(), any());

            assertTrue(plain().describeDocument("book.pdf").contains("by its number (1, 2)"));
            assertTrue(tool.readAttachment("book.pdf", 0).contains("(1: application/pdf"));
            var listing = AttachmentListings.current(memory, store, Set.of());
            assertTrue(LibrarySaveTool.lookup(null, "book.pdf", listing, "Not saved").refusal().contains("by its number (1, 2)"));
            assertEquals(other, LibrarySaveTool.lookup(null, "2", listing, "Not saved").root().rootRef());
        }

        @Test
        @DisplayName("a name that is not there stays not found while the store answers")
        void answered() {
            String answer = plain().describeDocument("other.pdf");
            assertTrue(answer.startsWith(MISSING), answer);
        }
    }

    @Test
    @DisplayName("a file the store does not hand out is not loaded again to count its pages")
    void notCounted() throws Exception {
        for (Exception failure : List.of(new MongoTimeoutException("db"), new MongoGridFSException("chunk"))) {
            load(failure);
            clearInvocations(store);
            String answer = plain().readDocumentUnit("book.pdf", "p1-2");
            assertTrue(answer.endsWith("': " + AWAY) || answer.endsWith("': " + LOST), answer);
            verify(store).load(eq(BOOK), any());
        }
    }

    @Test
    @DisplayName("a failure nobody foresaw is answered, not thrown at the turn")
    void unforeseen() throws Exception {
        pageCount(12);
        doThrow(new IllegalStateException("secret-host")).when(store).listDerived(any(), eq(Derivation.Kind.TEXT_PART), any());
        assertEquals("Could not search 'book.pdf': the file is not available.", plain().searchDocument("book.pdf", "stored", 3));
        load(new IllegalStateException("secret-host"));
        assertEquals("Could not read 'book.pdf': the file is not available.", plain().readDocumentUnit("book.pdf", "p1-2"));
        assertEquals("Could not read attachment 'book.pdf': it could not be read.",
                new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), CONV).readAttachment("book.pdf", 0));
    }

    @Test
    @DisplayName("readAttachment warns of a failure nobody foresaw, and only of that")
    void unforeseenIsWarned() throws Exception {
        List<LogRecord> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record);
                }
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        Logger logger = Logger.getLogger(ReadAttachmentTool.class.getName());
        Level previous = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            var tool = new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), CONV);
            load(new MongoTimeoutException("db:27017"));
            tool.readAttachment("book.pdf", 0);
            load(new IAttachmentStore.AttachmentNotFoundException("not found"));
            tool.readAttachment("book.pdf", 0);
            assertEquals(0, warnings.size());
            load(new IllegalStateException("secret-host"));
            tool.readAttachment("book.pdf", 0);
            assertEquals(1, warnings.size());
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
    }

    /** What the store fails with for the stored part of the first window. */
    private void partFails(Derivation.Kind kind, Throwable failure) throws Exception {
        String ref = store.findDerived(BOOK, kind, DocumentParts.windowUnit(1, 4), CONV).orElseThrow().storageRef();
        doThrow(failure).when(store).load(eq(ref), any());
        doThrow(failure).when(store).open(eq(ref), any());
    }

    @Nested
    @DisplayName("what a finished job stored cannot be read")
    class StoredPartUnread {

        @BeforeEach
        void ready() throws Exception {
            textStored();
            stands(job(State.READY, null));
        }

        @Test
        @DisplayName("the text of the pages: named, instead of \"not read yet\"")
        void text() throws Exception {
            assertTrue(large().readDocumentUnit("book.pdf", "p1-2").contains("Stored text"));
            partFails(Derivation.Kind.TEXT_PART, new MongoGridFSException("chunk"));
            assertEquals("Could not read pages 1–2 of 'book.pdf' from the text stored for them: " + LOST,
                    large().readDocumentUnit("book.pdf", "p1-2"));
            partFails(Derivation.Kind.TEXT_PART, new MongoTimeoutException("db"));
            assertEquals("Could not read pages 1–2 of 'book.pdf' from the text stored for them: " + AWAY,
                    large().readDocumentUnit("book.pdf", "p1-2"));
        }

        @Test
        @DisplayName("a file that can be loaded is read itself instead")
        void loadable() throws Exception {
            partFails(Derivation.Kind.TEXT_PART, new MongoGridFSException("chunk"));
            var tools = plain().withLargeDocuments(processing, new EffectiveDocumentsConfig.Large(1, 1, false, null, null), 50_000_000);
            String answer = tools.readDocumentUnit("book.pdf", "p1-2");
            assertTrue(answer.contains("<<<document text>>>") && !answer.contains("Stored text"), answer);
        }

        /** Large by its pages, but small enough to load. */
        private DocumentTools loadableTools() {
            return plain().withLargeDocuments(processing, new EffectiveDocumentsConfig.Large(1, 1, false, null, null), 50_000_000);
        }

        @Test
        @DisplayName("a damaged structure of a file that can be loaded: describeDocument reads the file")
        void loadableDescribed() throws Exception {
            partFails(Derivation.Kind.MANIFEST_PART, new MongoGridFSException("chunk"));
            String described = loadableTools().describeDocument("book.pdf");
            assertTrue(described.contains("u1") && !described.contains("not known yet"), described);
        }

        @Test
        @DisplayName("a damaged structure of a file that can be loaded: the unit of a search is read from the file")
        void loadableUnitSearch() throws Exception {
            partFails(Derivation.Kind.MANIFEST_PART, new MongoGridFSException("chunk"));
            String found = loadableTools().searchDocument("book.pdf#u1", "stored", 3);
            assertTrue(found.contains("Stored text"), found);
        }

        @Test
        @DisplayName("a damaged structure is not looked for in the file while the job still runs")
        void loadableRunning() {
            stands(job(State.RUNNING, null));
            assertTrue(loadableTools().describeDocument("book.pdf").contains("its structure is not known yet"));
            assertTrue(loadableTools().searchDocument("book.pdf#u1", "stored", 3).contains("are not known yet"));
        }

        @Test
        @DisplayName("a search names the pages whose stored text is lost, of a file that can be loaded too")
        void loadableSearch() throws Exception {
            partFails(Derivation.Kind.TEXT_PART, new MongoGridFSException("chunk"));
            String found = loadableTools().searchDocument("book.pdf", "stored", 3);
            assertTrue(found.contains("Not searched in full: pages 1–4"), found);
        }

        @Test
        @DisplayName("the structure service names it too, when the file is too large to load")
        void blocks() throws Exception {
            structure.manifest(BOOK, CONV, SplitConfig.defaults());
            partFails(Derivation.Kind.TEXT_PART, new MongoGridFSException("chunk"));
            var pages = new AttachmentSelector(BOOK, "1-2", null, null);
            assertFalse(structure.blocks(pages, CONV, SplitConfig.defaults(), null, null, null, null, ReadTime.NO_TURN).blocks().isEmpty());
            load(new IAttachmentStore.AttachmentTooLargeForMemoryException(28, 20));
            var refused = assertThrows(SelectorException.class,
                    () -> structure.blocks(pages, CONV, SplitConfig.defaults(), null, null, null, null, ReadTime.NO_TURN));
            assertEquals(LOST, refused.getMessage() + ".");
        }

        @Test
        @DisplayName("the structure: named for a unit and for describeDocument, instead of \"not known yet\"")
        void structure() throws Exception {
            partFails(Derivation.Kind.MANIFEST_PART, new MongoGridFSException("chunk"));
            String expected = "'book.pdf' was read in the background, but what was stored of its structure cannot be read: " + LOST;
            assertEquals(expected, large().readDocumentUnit("book.pdf", "u1"));
            assertEquals(expected, large().readDocumentUnit("book.pdf", "p1-2"));
            assertEquals(expected, large().describeDocument("book.pdf"));
        }

        @Test
        @DisplayName("the structure: named for a search of a unit")
        void structureOfAUnitSearch() throws Exception {
            partFails(Derivation.Kind.MANIFEST_PART, new MongoGridFSException("chunk"));
            assertEquals("Could not search u1 of 'book.pdf': its structure was stored, but cannot be read: " + LOST
                    + " Search the whole file, or pages such as \"book.pdf#p1-50\".", large().searchDocument("book.pdf#u1", "stored", 3));
        }

        @Test
        @DisplayName("a store that is away while the structure is looked for is not \"not known yet\"")
        void structureAway() throws Exception {
            doThrow(new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db"))).when(store).ownerOf(any(), any());
            assertEquals("Could not read u1 of 'book.pdf': " + AWAY, large().readDocumentUnit("book.pdf", "u1"));
            assertEquals("Could not search u1 of 'book.pdf': " + AWAY, large().searchDocument("book.pdf#u1", "stored", 3));
        }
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

    /** The job's state in the words of a server that runs failed jobs again. */
    private void statusPromisesAnotherTry(String reason) {
        doReturn(new Status(Phase.FAILED, 0, null, List.of(), "failed: " + reason + " " + ANOTHER_TRY)).when(processing).status(BOOK);
    }

    private static DocumentJob job(State state, String reason) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, BOOK, DocumentProcessing.STAGES, "h", state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, 0, new Progress(0, List.of(), 0, 12, 0.0), reason, NOW, NOW);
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
        @DisplayName("a tool that asks for no job does not promise another try")
        void noPromise() {
            pageCount(12);
            stands(job(State.FAILED, REASON));
            statusPromisesAnotherTry(REASON);
            String image = images(large()).extractDocumentImages("book.pdf", "p1-2");
            assertTrue(image.endsWith("': reading it in the background failed: " + REASON + "."), image);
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
        @DisplayName("when the request is refused, the job stays failed and the refusal is the last word")
        void unavailable() throws Exception {
            textStored();
            stands(job(State.FAILED, "time was up"));
            statusPromisesAnotherTry("time was up");
            requestAnswers(Phase.UNAVAILABLE, "the queue is full");
            String answer = large().searchDocument("book.pdf", "stored", 3);
            verify(processing).request(any(), any(), any());
            assertTrue(answer.contains("failed: time was up. A new request was not accepted: the queue is full"), answer);
            assertFalse(answer.contains(ANOTHER_TRY), answer);
        }

        @Test
        @DisplayName("by a search of a unit whose document has no structure yet; one nobody asked for is requested")
        void unitSearch() {
            requestAnswers(Phase.QUEUED, "queued again");
            String expected = "Could not search u1 of 'book.pdf': the units of this document are not known yet. Processing: queued again. "
                    + "Search the whole file, or pages such as \"book.pdf#p1-50\".";
            stands(job(State.FAILED, "time was up"));
            assertEquals(expected, large().searchDocument("book.pdf#u1", "stored", 3));
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of());
            assertEquals(expected, large().searchDocument("book.pdf#u1", "stored", 3));
            requestAnswers(Phase.UNAVAILABLE, "the queue is full");
            stands(job(State.FAILED, "time was up"));
            assertTrue(large().searchDocument("book.pdf#u1", "stored", 3)
                    .contains("Processing: failed: time was up. A new request was not accepted: the queue is full. Search"));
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
