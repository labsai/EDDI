/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.Availability;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Cut;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Mode;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.PageSpan;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Passage;
import ai.labs.eddi.engine.documents.search.LexicalDocumentSearch;
import ai.labs.eddi.engine.documents.search.SemanticDocumentSearch;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-4.4b: {@code searchDocument} — lexical search over a job's stored text or,
 * for a small document no job has read, over text extracted in the turn; only
 * for files of the conversation's listing; capped per turn and per scan.
 */
@DisplayName("DocumentTools — searchDocument")
class DocumentToolsSearchTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8ff";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String OTHER = "6560a1b2c3d4e5f6a7b8c9ee";
    /** Smaller than any PDF: every fixture is "too large to load". */
    private static final long TINY_GUARD = 100;
    private static final Instant NOW = Instant.parse("2026-12-17T10:00:00Z");

    @Test
    @DisplayName("an unknown page count is not unboxed: a whole-file search with none still reports its coverage")
    void unknownPageCountDoesNotThrow() {
        var searched = new DocumentSearchResult(DocumentSearchResult.Mode.LEXICAL, List.of("x"), List.of(), 0,
                List.of(new DocumentSearchResult.PageSpan(1, 3)), 0, DocumentSearchResult.Cut.NONE);

        assertEquals(null, DocumentTools.lastPage(null, null));
        assertEquals(Integer.valueOf(4), DocumentTools.lastPage(new DocumentSearchResult.PageSpan(2, 4), null));
        assertEquals(Integer.valueOf(3), DocumentTools.lastPage(new DocumentSearchResult.PageSpan(2, 4), 3));
        assertTrue(DocumentTools.coversAll(searched, null, null));
        assertFalse(DocumentTools.coversAll(new DocumentSearchResult(DocumentSearchResult.Mode.LEXICAL, List.of("x"), List.of(), 0, List.of(), 0,
                DocumentSearchResult.Cut.NONE), null, null));
    }
    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private DocumentJobService jobs;
    private ConversationMemory memory;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.plain(20), CONV)
                .put(OTHER, "other.pdf", "application/pdf", PdfFixtures.plain(3), STRANGER));
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        jobs = mock(DocumentJobService.class);
        when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of());
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED), null, null));
        registry = new SimpleMeterRegistry();
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
    }

    private static DocumentJob job(State state) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, BOOK, DocumentProcessing.STAGES, "h", state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, 0, new Progress(4, List.of(), 0, 12, 0.0), null, NOW, NOW);
    }

    private DocumentTools tools(long guard, long maxScanBytes) {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10)
                .withLargeDocuments(new DocumentProcessing(() -> jobs, () -> store, () -> 50), EffectiveDocumentsConfig.defaults().large(), guard)
                .withSearch(new LexicalDocumentSearch(registry), TurnCounter.onStep(memory, DocumentTools.KEY_SEARCHES_PREFIX + "t"), 5,
                        maxScanBytes);
    }

    private DocumentTools ordinary() {
        return tools(DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, DocumentSettings.DEFAULT_SEARCH_MAX_SCAN_BYTES);
    }

    private DocumentTools large() {
        return tools(TINY_GUARD, DocumentSettings.DEFAULT_SEARCH_MAX_SCAN_BYTES);
    }

    /** One window as the worker stores it: text, then scan. */
    private void window(int first, String... texts) throws AttachmentStoreException {
        textOnly(first, texts);
        var scan = new WindowPart(first, first + texts.length - 1, new int[texts.length], List.of(), false, List.of(), List.of(), false);
        store.storeDerived(DocumentParts.encodeScan(scan), DocumentParts.MIME, DocumentParts.scanFileName(first, scan.lastPage()),
                Derivation.of(BOOK, Derivation.Kind.MANIFEST_PART, DocumentParts.windowUnit(first, scan.lastPage())), CONV);
    }

    /** One stored text part, page first+i holding texts[i]. */
    private void textOnly(int first, String... texts) throws AttachmentStoreException {
        int last = first + texts.length - 1;
        List<Block> blocks = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            blocks.add(new TextBlock(first + i, 10f, 0, texts[i], false));
        }
        store.storeDerived(DocumentParts.encodeText(new WindowPart(first, last, new int[texts.length], List.of(), false, List.of(), blocks, false)),
                DocumentParts.MIME, DocumentParts.textFileName(first, last),
                Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(first, last)), CONV);
    }

    /** Pages 1-12 stored as three windows; "torque" on page 7 and 11. */
    private void stored() throws AttachmentStoreException {
        store.setPageCount(BOOK, 12);
        window(1, "intro", "contents", "pump", "pump", "valve", "valve");
        window(7, "torque settings for the pump", "bolts", "bolts", "gasket", "torque again", "index");
    }

    @Nested
    @DisplayName("a small document no job has read")
    class Inline {

        @Test
        @DisplayName("is searched in the turn: the page with the word ranks first, every page is covered, the text is labelled data")
        void searched() {
            String answer = ordinary().searchDocument("book.pdf", "17", null);

            assertTrue(answer.startsWith("Lexical search of 'book.pdf' for: 17. It matches these words, not their meaning."), answer);
            assertTrue(answer.contains("Searched pages 1–20 of 20."), answer);
            assertTrue(answer.contains(DocumentTools.DATA_HEADER + " (passages)\n1. p17-17"), answer);
            assertTrue(answer.contains("readDocumentUnit(\"book.pdf\", \"p17-17\")"), answer);
            assertTrue(answer.contains("\"book.pdf#p17-17\""), answer);
        }

        @Test
        @DisplayName("a page range named with the file narrows the search")
        void range() {
            String answer = ordinary().searchDocument("book.pdf#p3-4", "page", 20);

            assertTrue(answer.contains("Searched pages 3–4 of 20."), answer);
            assertTrue(answer.contains("1. p3-3") && answer.contains("2. p4-4"), answer);
            assertFalse(answer.contains("3. p"), answer);
        }

        @Test
        @DisplayName("an ordinary document never asks for a background job")
        void noJob() {
            ordinary().searchDocument("book.pdf", "page", null);

            verify(jobs, never()).request(any());
        }
    }

    @Nested
    @DisplayName("a document a background job has read")
    class Stored {

        @Test
        @DisplayName("is searched from the stored text; the PDF is never loaded or opened")
        void fromParts() throws Exception {
            stored();
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.READY)));
            clearInvocations(store);

            String answer = large().searchDocument("book.pdf", "torque settings", null);

            assertTrue(answer.contains("Searched pages 1–12 of 12."), answer);
            assertTrue(answer.contains("1. p7-7"), answer);
            assertFalse(answer.contains("Processing:"), answer);
            verify(store, never()).load(eq(BOOK), any());
            verify(store, never()).open(eq(BOOK), any());
        }

        @Test
        @DisplayName("while the job is still reading: the pages read so far, and where processing stands")
        void partlyRead() throws Exception {
            store.setPageCount(BOOK, 12);
            window(1, "torque", "x", "y", "z");
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.RUNNING)));

            String answer = large().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("Partial search: searched pages 1–4 of 12, because the rest has not been read yet."), answer);
            assertTrue(answer.contains("\nProcessing: "), answer);
            verify(jobs, never()).request(any());
        }

        @Test
        @DisplayName("the scan cap: a partial search names the pages searched and how to search the rest")
        void scanCap() throws Exception {
            stored();
            // Either part fits the cap alone, the two together do not.
            long cap = store.listDerived(BOOK, Derivation.Kind.TEXT_PART, CONV).stream().mapToLong(a -> a.sizeBytes()).max().orElseThrow() + 1;

            String answer = tools(TINY_GUARD, cap).searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("Partial search: searched pages 1–6 of 12, because one search reads at most " + cap
                    + " bytes of stored text. Search the rest by naming pages, for example \"book.pdf#p7-12\"."), answer);
            assertTrue(answer.contains("No searched page contains any of these words."), answer);
        }

        @Test
        @DisplayName("maxResults defaults to 5 and is clamped to 20")
        void maxResults() throws Exception {
            store.setPageCount(BOOK, 30);
            String[] texts = new String[30];
            Arrays.fill(texts, "bolt");
            window(1, texts);

            String five = large().searchDocument("book.pdf", "bolt", null);
            String twenty = large().searchDocument("book.pdf", "bolt", 500);

            assertTrue(five.contains("30 pages match; the best 5 follow") && five.contains("\n5. p5-5") && !five.contains("\n6. p"), five);
            assertTrue(twenty.contains("the best 20 follow") && twenty.contains("\n20. p20-20") && !twenty.contains("\n21. p"), twenty);
        }
    }

    @Nested
    @DisplayName("a document too large to load that no job has read")
    class NotRead {

        @Test
        @DisplayName("asks for the job and says so; the file is never loaded")
        void requests() throws Exception {
            String answer = large().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("its text has not been read yet"), answer);
            verify(jobs).request(any());
            verify(store, never()).load(eq(BOOK), any());
            verify(store, never()).open(eq(BOOK), any());
        }

        @Test
        @DisplayName("a document over the task's page threshold but small enough to load is not read in the turn either")
        void overThreshold() throws Exception {
            store.setPageCount(BOOK, 100);

            String answer = ordinary().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("its text has not been read yet"), answer);
            verify(jobs).request(any());
            verify(store, never()).load(eq(BOOK), any());
        }

        @Test
        @DisplayName("a unit of a large document whose structure is not stored: refused, nothing extracted")
        void unitOfALargeDocument() throws Exception {
            String answer = large().searchDocument("book.pdf#u2", "torque", null);

            assertTrue(answer.startsWith("Could not search u2 of 'book.pdf': the units of this document are not known yet."), answer);
            verify(store, never()).load(eq(BOOK), any());
        }
    }

    @Nested
    @DisplayName("parts and coverage")
    class Coverage {

        private int count() {
            IData<Object> data = memory.getCurrentStep().getData(DocumentTools.KEY_SEARCHES_PREFIX + "t");
            return data == null ? 0 : ((Number) data.getResult()).intValue();
        }

        @Test
        @DisplayName("a page range that is not one is refused before it is counted")
        void badRange() {
            for (String file : List.of("book.pdf#p9-4", "book.pdf#p0-3")) {
                String answer = ordinary().searchDocument(file, "page", null);
                assertTrue(answer.startsWith("Not searched: '"), answer);
                assertTrue(answer.contains("is not a part of 'book.pdf'"), answer);
            }
            assertEquals(0, count());
        }

        @Test
        @DisplayName("pages past the end of a processed document: says how many pages it has")
        void pastTheEnd() throws Exception {
            stored();

            assertEquals("Not searched: 'book.pdf' has 12 pages.", large().searchDocument("book.pdf#p500-600", "torque", null));
        }

        @Test
        @DisplayName("a finished job with unread windows (PARTIAL): their pages are named as not searched, and the state says the rest is missing")
        void partialJob() throws Exception {
            store.setPageCount(BOOK, 12);
            textOnly(1, "torque", "x", "y", "z", "a", "b");
            var unread = PdfStructureExtractor.WindowPart.unreadable(7, 12);
            store.storeDerived(DocumentParts.encodeText(unread), DocumentParts.MIME, DocumentParts.textFileName(7, 12),
                    Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(7, 12)), CONV);
            var read = new WindowPart(1, 6, new int[6], List.of(), false, List.of(), List.of(), false);
            for (var scan : List.of(read, unread)) {
                String unit = DocumentParts.windowUnit(scan.firstPage(), scan.lastPage());
                store.storeDerived(DocumentParts.encodeScan(scan), DocumentParts.MIME,
                        DocumentParts.scanFileName(scan.firstPage(), scan.lastPage()),
                        Derivation.of(BOOK, Derivation.Kind.MANIFEST_PART, unit), CONV);
            }
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.PARTIAL)));

            String answer = large().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("Searched pages 1–6 of 12. Not searched in full: pages 7–12"), answer);
            assertTrue(answer.contains("\nProcessing: "), answer);
        }

        @Test
        @DisplayName("a window whose scan part is not written yet: its matches are kept, its pages are not reported as searched whole")
        void unknownOutcome() throws Exception {
            store.setPageCount(BOOK, 12);
            window(1, "a", "b", "c", "d", "e", "f");
            textOnly(7, "torque", "h", "i", "j", "k", "l");
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.RUNNING)));

            String answer = large().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("Searched pages 1–6 of 12. Not searched in full: pages 7–12"), answer);
            assertTrue(answer.contains("1. p7-7"), answer);
        }

        @Test
        @DisplayName("when the budget goes on a part that gives nothing, the same range is offered once and then not again")
        void noProgress() throws Exception {
            store.setPageCount(BOOK, 6);
            window(3, "torque", "b", "c", "d");
            long cap = store.listDerived(BOOK, Derivation.Kind.TEXT_PART, CONV).getFirst().sizeBytes() + 10;
            store.storeDerived("x".repeat(50).getBytes(StandardCharsets.UTF_8), DocumentParts.MIME, DocumentParts.textFileName(1, 4),
                    Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(1, 4)), CONV);

            String first = tools(TINY_GUARD, cap).searchDocument("book.pdf", "torque", null);
            String again = tools(TINY_GUARD, cap).searchDocument("book.pdf#p3-6", "torque", null);

            assertTrue(first.contains("for example \"book.pdf#p3-6\"."), first);
            assertTrue(again.contains("Searching the same pages again stops at the same place"), again);
            assertFalse(again.contains("Search the rest"), again);
        }

        private String longPages(int... lines) {
            String file = "6560a1b2c3d4e5f6a7b8c9bb";
            store.put(file, "long.pdf", "application/pdf", PdfFixtures.linesPerPage(lines), CONV);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "long.pdf", 1, file))));
            return "long.pdf";
        }

        @Test
        @DisplayName("a page over the inline allowance by itself is named, keeps its matches and is never offered again")
        void overlongPage() {
            // Far past the allowance and its slack: the page is cut even when read alone.
            String file = longPages(200, 1);
            var tools = tools(DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, 300);

            String answer = tools.searchDocument(file, "torque", null);

            assertTrue(answer.contains("Page 1 alone has more text than one search reads"), answer);
            assertTrue(answer.contains("Search the rest by naming pages, for example \"long.pdf#p2-2\"."), answer);
            assertTrue(answer.contains("1. p1-1"), answer);
            assertFalse(answer.contains("for example \"long.pdf#p1-"), answer);

            String alone = tools.searchDocument(file + "#p1-1", "torque", null);

            assertTrue(alone.contains("Page 1 alone has more text"), alone);
            assertFalse(alone.contains("Search the rest"), alone);
        }

        @Test
        @DisplayName("a page that only reaches the inline allowance counts as searched, and the next range starts after it")
        void pageThatJustFits() {
            String file = longPages(14, 1);
            var tools = tools(DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, 300);

            String answer = tools.searchDocument(file, "torque", null);

            assertTrue(answer.contains("searched page 1 of 2"), answer);
            assertTrue(answer.contains("\"long.pdf#p2-2\""), answer);
            assertFalse(answer.contains("alone has more text"), answer);
        }

        @Test
        @DisplayName("parts larger than one search may read are named as unsearchable, never offered as the next pages to search")
        void partLargerThanTheCap() throws Exception {
            stored();

            String answer = tools(TINY_GUARD, 10).searchDocument("book.pdf", "torque", null);

            assertTrue(answer.contains("Searched no page of 12. Cannot be searched: pages 1–12"), answer);
            assertTrue(answer.contains("may still contain them"), answer);
            assertFalse(answer.contains("Search the rest"), answer);
        }

        @Test
        @DisplayName("a small document cut short by the scan cap: the pages read whole, and where to go on")
        void inlineCut() {
            String answer = tools(DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, 3_000).searchDocument("book.pdf", "page", null);

            var matcher = Pattern.compile("Partial search: searched pages 1–(\\d+) of 20, because one search reads only so much of a document "
                    + "that has not been processed\\. Search the rest by naming pages, for example \"book\\.pdf#p(\\d+)-20\"\\.").matcher(answer);
            assertTrue(matcher.find(), answer);
            int searchedTo = Integer.parseInt(matcher.group(1));
            assertTrue(searchedTo >= 1 && searchedTo < 20, answer);
            assertEquals(searchedTo + 1, Integer.parseInt(matcher.group(2)), answer);
            verify(jobs, never()).request(any());
        }

        @Test
        @DisplayName("a unit of a small outlined document is searched as its pages; notes inside it do not make it partial")
        void unitOfASmallDocument() throws Exception {
            String chapters = "6560a1b2c3d4e5f6a7b8c9aa";
            store.put(chapters, "chapters.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK), new Attachment("application/pdf", "chapters.pdf", 1, chapters))));
            String pages = structure.resolve(chapters, CONV, "u2", null, null, SplitConfig.defaults()).pages();
            var span = DocumentTools.pageSpan(pages);

            String answer = ordinary().searchDocument("chapters.pdf#u2", "page", 20);

            assertTrue(answer.contains("Searched " + span.text() + " of 12."), answer);
            assertFalse(answer.contains("Partial search"), answer);
        }
    }

    @Nested
    @DisplayName("what can be searched")
    class Access {

        @Test
        @DisplayName("a file of another conversation is not found, and nothing of it is read")
        void otherConversation() throws Exception {
            String answer = ordinary().searchDocument("other.pdf", "page", null);

            assertTrue(answer.startsWith("No file named 'other.pdf' was found"), answer);
            verify(store, never()).listDerived(eq(OTHER), any(), any());
            verify(store, never()).load(eq(OTHER), any());
        }

        @Test
        @DisplayName("a file an input guardrail withheld is not searchable")
        void withheld() throws Exception {
            stored();
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();
            clearInvocations(store);

            String answer = large().searchDocument("book.pdf", "torque", null);

            assertTrue(answer.startsWith("No file named 'book.pdf' was found"), answer);
            verify(store, never()).listDerived(eq(BOOK), any(), any());
            verify(store, never()).open(any(), any());
        }
    }

    @Nested
    @DisplayName("limits")
    class Limits {

        private int count() {
            IData<Object> data = memory.getCurrentStep().getData(DocumentTools.KEY_SEARCHES_PREFIX + "t");
            return data == null ? 0 : ((Number) data.getResult()).intValue();
        }

        @Test
        @DisplayName("at most max-searches-per-turn searches per task and turn, counted on the step across tool instances")
        void perTurn() throws Exception {
            stored();
            for (int i = 0; i < 5; i++) {
                assertTrue(large().searchDocument("book.pdf", "torque", null).startsWith("Lexical search"));
            }
            clearInvocations(store);

            String sixth = large().searchDocument("book.pdf", "torque", null);

            assertEquals("Not searched: at most 5 document searches can be made per turn. Answer with what you have, "
                    + "or search again on the next turn.", sixth);
            verify(store, never()).listDerived(any(), any(), any());
            assertEquals(5, count());
        }

        @Test
        @DisplayName("a query over 500 characters, a blank one and one without words are refused and not counted")
        void queries() {
            assertTrue(ordinary().searchDocument("book.pdf", "a".repeat(501), null).startsWith("Not searched: the query has 501 characters"));
            assertTrue(ordinary().searchDocument("book.pdf", "  ", null).startsWith("Not searched: give the words"));
            assertTrue(ordinary().searchDocument("book.pdf", "?! -", null).startsWith("Not searched: the query has no words"));
            assertEquals(0, count());
            assertTrue(ordinary().searchDocument("book.pdf", "a".repeat(500), null).startsWith("Lexical search"));
        }

        @Test
        @DisplayName("each search is counted on eddi.document.search{mode=lexical}")
        void meter() {
            ordinary().searchDocument("book.pdf", "page", null);

            assertEquals(1.0, registry.get(LexicalDocumentSearch.METER_SEARCH).tags("mode", "lexical").counter().count());
        }

        @Test
        @DisplayName("the processing state of a partly read document is recorded on the step")
        void statusRecorded() throws Exception {
            store.setPageCount(BOOK, 12);
            window(1, "torque");
            when(jobs.statusOfRootWithout(eq(BOOK), any())).thenReturn(List.of(job(State.RUNNING)));

            large().searchDocument("book.pdf", "torque", null);

            IData<List<?>> rows = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_PROCESSING.key());
            assertEquals("running", ((Map<?, ?>) rows.getResult().getFirst()).get("state"));
        }
    }
    @Nested
    @DisplayName("with a document index (WP-6.2)")
    class WithIndex {

        private final Reference index = new Reference("65f0aa11bb22cc33dd44ee77", null);
        private final DocumentIndexing indexing = mock(DocumentIndexing.class);
        private final SemanticDocumentSearch semantic = mock(SemanticDocumentSearch.class);

        private DocumentTools indexed() {
            return ordinary().withSemanticSearch(semantic, indexing, index);
        }

        @Test
        @DisplayName("a ready index answers semantically, and the answer says so")
        void readyIsSemantic() {
            Availability ready = new Availability(DocumentIndexing.State.READY, index, new RagConfiguration(), CONV, null, null);
            when(indexing.request(BOOK, CONV, "user-1", index)).thenReturn(ready);
            when(semantic.search(any(), any(), any(), any(), anyInt(), any(), any())).thenReturn(new DocumentSearchResult(Mode.SEMANTIC,
                    List.of("pump pressure"), List.of(new Passage(new PageSpan(4, 4), null, "pump text", 0.9)), 1,
                    List.of(new PageSpan(1, 20)), 0L, Cut.NONE));

            String answer = indexed().searchDocument("book.pdf", "pump pressure", null);

            assertTrue(answer.startsWith("Semantic search of 'book.pdf'"), answer);
            assertTrue(answer.contains("p4-4"), answer);
            assertEquals(null, registry.find(LexicalDocumentSearch.METER_SEARCH).tags("mode", "lexical").counter(), "no lexical search ran");
        }

        @Test
        @DisplayName("without an index yet, one is asked for and this search is lexical, saying so")
        void notRequestedAsksAndFallsBack() {
            when(indexing.request(BOOK, CONV, "user-1", index))
                    .thenReturn(new Availability(DocumentIndexing.State.PENDING, index, null, CONV, null, "its semantic index is being built"));

            String answer = indexed().searchDocument("book.pdf", "page", null);

            assertTrue(answer.startsWith("Semantic search is not available for this document: its semantic index is being built. "
                    + "This search is lexical."), answer);
            assertTrue(answer.contains("Lexical search of 'book.pdf'"), answer);
            verify(semantic, never()).search(any(), any(), any(), any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("a reason that is a sentence of its own does not end in two full stops")
        void oneFullStop() {
            when(indexing.request(BOOK, CONV, "user-1", index))
                    .thenReturn(new Availability(DocumentIndexing.State.UNAVAILABLE, index, null, CONV, null,
                            "its semantic index could not be built: The index stage failed."));

            String answer = indexed().searchDocument("book.pdf", "page", null);

            assertTrue(answer.startsWith("Semantic search is not available for this document: its semantic index could not be built: "
                    + "The index stage failed. This search is lexical."), answer);
        }

        @Test
        @DisplayName("a semantic search that fails falls back to lexical and says so")
        void failureFallsBack() {
            Availability ready = new Availability(DocumentIndexing.State.READY, index, new RagConfiguration(), CONV, null, null);
            when(indexing.request(BOOK, CONV, "user-1", index)).thenReturn(ready);
            when(semantic.search(any(), any(), any(), any(), anyInt(), any(), any())).thenThrow(new IllegalStateException("store down"));

            String answer = indexed().searchDocument("book.pdf", "page", null);

            assertTrue(answer.startsWith("The semantic search of this document failed, so this search is lexical."), answer);
            assertTrue(answer.contains("Lexical search of 'book.pdf'"), answer);
        }
    }
}
