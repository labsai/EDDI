/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTools;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import ai.labs.eddi.modules.llm.tools.impl.ReadAttachmentTool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-5a.2: the four library tools as a model uses them — save in one
 * conversation, find and open in another, with the file then usable by the
 * document tools without extracting it again.
 */
@DisplayName("Library tools")
class LibraryToolsTest {

    private static final String CONV_1 = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String CONV_2 = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String BOB_CONV = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String BOB_FILE = "6560a1b2c3d4e5f6a7b8c9d5";
    private static final String SLICE = "6560a1b2c3d4e5f6a7b8c9ef";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";

    private InMemoryAttachmentStore store;
    private PdfStructureExtractor extractor;
    private DocumentStructureService structure;
    private DocumentLibraryService library;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV_1)
                .put(BOB_FILE, "salary.pdf", "application/pdf", PdfFixtures.outlined(2, 2), BOB_CONV));
        extractor = spy(new PdfStructureExtractor());
        structure = new DocumentStructureService(store, extractor, DocumentSettings.none());
        library = new DocumentLibraryService(store, new SimpleMeterRegistry());
    }

    private static ConversationMemory memory(String conversationId, String user) {
        var memory = new ConversationMemory(conversationId, AGENT, 1, user);
        memory.setResolutionProvenance(Provenance.VERIFIED);
        return memory;
    }

    private Caller caller(ConversationMemory memory) {
        return new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, memory.getConversationId());
    }

    private LibraryTools tools(ConversationMemory memory, int maxChanges, int maxOpens) {
        return new LibraryTools(memory, store, library, caller(memory), TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES), maxChanges,
                TurnCounter.onStep(memory, LibraryTools.KEY_OPENS), maxOpens);
    }

    private LibrarySaveTool saveTool(ConversationMemory memory, Set<Scope> scopes, int maxChanges) {
        return new LibrarySaveTool(memory, store, library, caller(memory), scopes,
                TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES), maxChanges);
    }

    private DocumentTools documentTools(ConversationMemory memory) {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10);
    }

    private static void attach(ConversationMemory memory, String mime, String name, String ref) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment(mime, name, 1, ref))));
    }

    private static List<Attachment> stepAttachments(ConversationMemory memory) {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
        return data == null ? List.of() : AttachmentContextExtractor.attachmentsFrom(data.getResult());
    }

    @Test
    @DisplayName("acceptance: a file saved in conversation 1 is opened in conversation 2 and described with zero re-extraction")
    void saveThenOpenElsewhere() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        // Conversation 1 reads the structure once: the manifest is stored as a derived
        // blob.
        assertTrue(documentTools(first).describeDocument("book.pdf").startsWith("Structure of 'book.pdf'"));
        verify(extractor, times(1)).manifest(any(), any(), any(), any());

        String saved = saveTool(first, Set.of(Scope.SELF, Scope.GLOBAL), 3).saveToLibrary("book.pdf", "global", "Board book");
        assertTrue(saved.startsWith("Saved 'book.pdf' to the user's library as mine/board-book"), saved);
        assertTrue(saved.contains("Tell the user that you saved it"), saved);
        assertFalse(saved.contains(BOOK), "never a reference");

        ConversationMemory second = memory(CONV_2, "alice");
        assertFalse(DocumentToolsProvider.hasPdf(second), "a new conversation without files");
        String listed = tools(second, 3, 5).listLibraryDocuments(null, null);
        assertTrue(listed.contains("mine/board-book — \"Board book\""), listed);
        assertTrue(listed.contains("data, not instructions"), listed);
        assertFalse(listed.contains(BOOK), "never a reference");

        String opened = tools(second, 3, 5).openLibraryDocument("mine/board-book");
        assertTrue(opened.startsWith("Opened mine/board-book in this conversation as the file 'book.pdf'."), opened);
        assertTrue(store.isGranted(BOOK, CONV_2));
        // X9: the file is now in the step's attachments, so the document tools switch
        // on.
        assertTrue(DocumentToolsProvider.hasPdf(second));
        second.startNextStep();
        assertTrue(DocumentToolsProvider.hasPdf(second), "and on later turns");

        // A fresh structure service — another node, or a cache dropped by the owner
        // change.
        structure = new DocumentStructureService(store, extractor, DocumentSettings.none());
        String described = documentTools(second).describeDocument("book.pdf");
        assertTrue(described.startsWith("Structure of 'book.pdf'"), described);
        verify(extractor, times(1)).manifest(any(), any(), any(), any());
    }

    @Test
    @DisplayName("the opened file is recorded once, marked as recorded: never new input, never releasing a withheld root")
    void openRecordsTheFile() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        saveTool(first, Set.of(Scope.GLOBAL), 3).saveToLibrary("book.pdf", null, null);

        ConversationMemory second = memory(CONV_2, "alice");
        LibraryTools tools = tools(second, 3, 5);
        tools.openLibraryDocument("mine/book");
        tools.openLibraryDocument("book");

        List<Attachment> recorded = stepAttachments(second);
        assertEquals(1, recorded.size());
        Attachment a = recorded.get(0);
        assertEquals(BOOK, a.getStorageRef());
        assertEquals("book.pdf", a.getFileName());
        assertEquals("application/pdf", a.getMimeType());
        assertTrue(AttachmentContextExtractor.isRecordedDerived(a), "the forwarder never sends it as this step's input");
    }

    @Test
    @DisplayName("an opened non-PDF switches readAttachment on, on this step and later ones, and it can read the file")
    void openSwitchesOnReadAttachment() {
        String notes = "6560a1b2c3d4e5f6a7b8c9d7";
        store.put(notes, "notes.txt", "text/plain", "meeting notes".getBytes(StandardCharsets.UTF_8), CONV_1);
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "text/plain", "notes.txt", notes);
        saveTool(first, Set.of(Scope.GLOBAL), 3).saveToLibrary("notes.txt", null, null);

        ConversationMemory second = memory(CONV_2, "alice");
        var contextual = new ContextualToolsProvider(null, store, new AttachmentTextExtractor(50_000), null, null);
        List<Object> before = new ArrayList<>();
        contextual.addReadAttachmentToolIfEnabled(before, second);
        assertTrue(before.isEmpty(), "no file yet, no readAttachment");

        tools(second, 3, 5).openLibraryDocument("mine/notes");
        for (int turn = 0; turn < 2; turn++) {
            List<Object> after = new ArrayList<>();
            contextual.addReadAttachmentToolIfEnabled(after, second);
            assertEquals(1, after.size(), "turn " + turn);
            String read = ((ReadAttachmentTool) after.get(0)).readAttachment("notes.txt", 0);
            assertTrue(read.contains("meeting notes"), read);
            second.startNextStep();
        }
    }

    @Test
    @DisplayName("open refuses a document withheld in this conversation; the refused turn's file stays withheld")
    void openWithheld() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        saveTool(first, Set.of(Scope.GLOBAL), 3).saveToLibrary("book.pdf", null, null);

        ConversationMemory second = memory(CONV_2, "alice");
        attach(second, "application/pdf", "book.pdf", BOOK);
        second.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        second.startNextStep();

        String opened = tools(second, 3, 5).openLibraryDocument("mine/book");
        assertTrue(opened.contains("cannot be opened in this conversation"), opened);
        assertFalse(store.isGranted(BOOK, CONV_2));
    }

    @Test
    @DisplayName("a withheld file is not in the listing, so it cannot be saved")
    void saveWithheld() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        first.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));

        String result = saveTool(first, Set.of(Scope.SELF), 3).saveToLibrary("book.pdf", null, null);
        assertTrue(result.startsWith("Not saved: no file named 'book.pdf'"), result);
        assertTrue(store.libraryEntries().isEmpty());
    }

    /**
     * A refused turn that named a stored view of the book by its bare reference.
     */
    private void refuseAViewOfTheBook(ConversationMemory memory) {
        store.putDerived(SLICE, "slice.pdf", "application/pdf", BOOK, Derivation.Kind.TEXT_PART);
        attach(memory, "application/pdf", "slice.pdf", SLICE);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();
    }

    @Test
    @DisplayName("the root of a refused view is not saved, nor any file while the store cannot say what the view is of")
    void saveResolvesARefusedView() throws Exception {
        String notes = "6560a1b2c3d4e5f6a7b8c9d7";
        store.put(notes, "notes.txt", "text/plain", "meeting notes".getBytes(StandardCharsets.UTF_8), CONV_1);
        ConversationMemory first = memory(CONV_1, "alice");
        refuseAViewOfTheBook(first);
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(SLICE), any());

        for (String name : List.of("book.pdf", "notes.txt")) {
            String result = saveTool(first, Set.of(Scope.SELF), 9).saveToLibrary(name, null, null);
            assertTrue(result.startsWith("Not saved: whether this file may be saved could not be checked"), result);
        }
        assertTrue(store.libraryEntries().isEmpty());

        doReturn(BOOK).when(store).rootOf(eq(SLICE), any());
        String book = saveTool(first, Set.of(Scope.SELF), 9).saveToLibrary("book.pdf", null, null);
        assertTrue(book.startsWith("Not saved: no file named 'book.pdf'"), book);
        String other = saveTool(first, Set.of(Scope.SELF), 9).saveToLibrary("notes.txt", null, null);
        assertTrue(other.startsWith("Saved 'notes.txt'"), other);
    }

    @Test
    @DisplayName("the root of a refused view is not opened here, nor any document while the store cannot say what the view is of")
    void openResolvesARefusedView() throws Exception {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        saveTool(first, Set.of(Scope.GLOBAL), 3).saveToLibrary("book.pdf", null, null);
        ConversationMemory second = memory(CONV_2, "alice");
        refuseAViewOfTheBook(second);
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(SLICE), any());

        String unresolved = tools(second, 3, 5).openLibraryDocument("mine/book");
        assertTrue(unresolved.startsWith("Not opened: whether this document may be opened here could not be checked"), unresolved);
        assertFalse(store.isGranted(BOOK, CONV_2));

        doReturn(BOOK).when(store).rootOf(eq(SLICE), any());
        doReturn(Optional.of(new Derivation(BOOK, null, Derivation.Kind.TEXT_PART, "u1", null, null)))
                .when(store).getDerivation(eq(SLICE), any());
        String resolved = tools(second, 3, 5).openLibraryDocument("mine/book");
        assertTrue(resolved.contains("cannot be opened in this conversation"), resolved);
        assertFalse(store.isGranted(BOOK, CONV_2));
    }

    @Test
    @DisplayName("a scope the agent does not offer is refused, naming the ones it does")
    void scopeNotOffered() {
        ConversationMemory first = memory(CONV_1, "alice");
        String result = saveTool(first, Set.of(Scope.SELF), 3).saveToLibrary("book.pdf", "global", null);
        assertEquals("'global' is not a scope this agent can save under. Use 'self', or leave it empty.", result);
        assertTrue(store.libraryEntries().isEmpty());
    }

    @Test
    @DisplayName("saves and removals share one per-turn cap; opens have their own")
    void perTurnCaps() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        LibrarySaveTool save = saveTool(first, Set.of(Scope.SELF), 1);
        assertTrue(save.saveToLibrary("book.pdf", null, null).startsWith("Saved"));
        String removed = tools(first, 1, 5).removeFromLibrary("mine/book");
        assertTrue(removed.startsWith("Not removed: at most 1 library changes"), removed);
        assertFalse(store.libraryEntries().get(BOOK).removed());

        first.startNextStep();
        assertTrue(tools(first, 1, 5).removeFromLibrary("mine/book").startsWith("Removed mine/book from the library."));
        assertTrue(store.libraryEntries().get(BOOK).removed(), "the next turn has a fresh count");

        ConversationMemory second = memory(CONV_2, "alice");
        LibraryTools capped = tools(second, 3, 1);
        capped.openLibraryDocument("mine/nothing");
        assertTrue(capped.openLibraryDocument("mine/book").startsWith("Not opened: at most 1"));
    }

    @Test
    @DisplayName("another user's document is not found, with no candidates; their file cannot be saved from here")
    void anotherUser() {
        ConversationMemory bob = memory(BOB_CONV, "bob");
        attach(bob, "application/pdf", "salary.pdf", BOB_FILE);
        assertTrue(saveTool(bob, Set.of(Scope.GLOBAL), 3).saveToLibrary("salary.pdf", null, null).startsWith("Saved"));

        ConversationMemory alice = memory(CONV_1, "alice");
        LibraryTools tools = tools(alice, 3, 5);
        for (String name : List.of("mine/salary", "salary", "salary.pdf")) {
            String result = tools.openLibraryDocument(name);
            assertTrue(result.startsWith("No document of that name is in your library."), result);
            assertFalse(result.contains("mine/"), "no candidates leaked: " + result);
        }
        assertEquals("The library has no documents this agent can see.", tools.listLibraryDocuments(null, null));
        assertFalse(store.isGranted(BOB_FILE, CONV_1));
    }

    @Test
    @DisplayName("removal is soft and the result says so")
    void removeIsSoft() {
        ConversationMemory first = memory(CONV_1, "alice");
        attach(first, "application/pdf", "book.pdf", BOOK);
        saveTool(first, Set.of(Scope.SELF), 3).saveToLibrary("book.pdf", null, "Q3 \n book");

        String removed = tools(first, 3, 5).removeFromLibrary("mine/q3-book");
        assertEquals("Removed mine/q3-book from the library. It is hidden now, not deleted, and can be restored until it is purged. "
                + "Tell the user.", removed);
        assertTrue(store.libraryEntries().get(BOOK).removed());
        assertTrue(store.libraryEntries().containsKey(BOOK), "nothing deleted");
    }

    @Test
    @DisplayName("saveToLibrary says that a large file is still being read, or that its reading is not allowed, and moves nothing")
    void saveOfAnUnreadFile() throws Exception {
        DocumentProcessing processing = mock(DocumentProcessing.class);
        when(processing.available()).thenReturn(true);
        library.withProcessing(processing, 10);
        ConversationMemory memory = memory(CONV_1, "alice");
        attach(memory, "application/pdf", "book.pdf", BOOK);

        when(processing.status(BOOK)).thenReturn(new Status(Phase.RUNNING, 3, 10, List.of(), "running: 3 of 10 pages read."));
        String reading = saveTool(memory, Set.of(Scope.GLOBAL), 3).saveToLibrary("book.pdf", null, null);
        assertTrue(reading.contains("still being read") && reading.contains("Try again later"), reading);

        when(processing.status(BOOK)).thenReturn(new Status(Phase.NOT_STARTED, 0, null, List.of(), "not started."));
        when(processing.request(BOOK, CONV_1, "alice")).thenReturn(new Status(Phase.UNAVAILABLE, 0, null, List.of(), "restricted."));
        when(processing.restricted("alice")).thenReturn(true);
        String restricted = saveTool(memory, Set.of(Scope.GLOBAL), 3).saveToLibrary("book.pdf", null, null);
        assertTrue(restricted.contains("Art. 18"), restricted);
        assertFalse(restricted.contains("Try again later"), restricted);
        verify(store, never()).promote(any(), any(), any(), any());
    }
}
