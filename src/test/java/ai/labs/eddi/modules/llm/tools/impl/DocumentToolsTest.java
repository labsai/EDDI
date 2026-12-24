/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.llm.tools.AttachmentShareBinding;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * WP-2a.6: {@code describeDocument} and {@code readDocumentUnit} against a real
 * extractor and an in-memory store with the real stores' access rules.
 * Realistic 24-hex ids, so a {@code verify(never())} cannot pass for a null id.
 */
@DisplayName("DocumentTools — describeDocument / readDocumentUnit")
class DocumentToolsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String SLICE = "6560a1b2c3d4e5f6a7b8c9ef";
    private static final String PLAIN = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String FOREIGN = "6560a1b2c3d4e5f6a7b8c9d3";

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore()
                .put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV)
                .put(PLAIN, "plain.pdf", "application/pdf", PdfFixtures.plain(25), CONV)
                .put(NOTES, "notes.txt", "text/plain", new byte[]{'h', 'i'}, CONV)
                .put(FOREIGN, "salary.pdf", "application/pdf", PdfFixtures.outlined(2, 2), STRANGER));
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
    }

    private DocumentTools tools(SplitConfig split, int maxReads, int maxChars) {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(maxChars), split,
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), maxReads);
    }

    private DocumentTools tools() {
        return tools(SplitConfig.defaults(), 10, 50_000);
    }

    private DocumentUnit unit(String id, SplitConfig split) {
        return structure.manifest(BOOK, CONV, split).units().stream().filter(u -> u.id().equals(id)).findFirst().orElseThrow();
    }

    private List<Attachment> recorded() {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
        return AttachmentContextExtractor.attachmentsFrom(data.getResult()).stream().filter(AttachmentContextExtractor::isRecordedDerived)
                .toList();
    }

    @Test
    @DisplayName("built per turn and never served from the tool result cache")
    void isConversationBound() {
        assertTrue(ToolCacheService.isConversationBound(DocumentTools.class));
    }

    @Test
    @DisplayName("a PDF with only an owner password: its text is read with a note, and the refusal of its structure says that the text can be")
    void ownerProtected() {
        store.put(BOOK, "book.pdf", "application/pdf", PdfFixtures.ownerProtected(PdfFixtures.plain(3), ""), CONV);

        String text = tools().readDocumentUnit("book.pdf", "p1");
        assertTrue(text.contains(AttachmentTextExtractor.PROTECTED_NOTE.strip()), text);
        assertTrue(tools().readDocumentUnit("book.pdf", "p9").startsWith("Could not read"), "the file has three pages");
        String structure = tools().describeDocument("book.pdf");
        assertTrue(structure.contains("tables, figures and audio cannot be read") && structure.contains("text can still be read"), structure);
        assertFalse(structure.contains("without a password."), "it needs none: " + structure);
    }

    @Nested
    @DisplayName("describeDocument")
    class Describe {

        @Test
        @DisplayName("an outlined PDF: every unit with its pages and estimate, behind the data header")
        void outlined() {
            DocumentUnit u3 = unit("u3", SplitConfig.defaults());

            String out = tools().describeDocument("book.pdf");

            assertTrue(out.startsWith("Structure of 'book.pdf': 12 pages"), out);
            assertTrue(out.contains("cut by outline"), out);
            assertTrue(out.contains(DocumentTools.DATA_HEADER), out);
            assertTrue(out.contains("- u3 \"" + u3.title() + "\" — pages " + u3.firstPage() + "–" + u3.lastPage() + ", ~"), out);
            assertTrue(out.contains("\"book.pdf#u1\""), out);
            assertFalse(out.contains(BOOK), "never a storage reference: " + out);
        }

        @Test
        @DisplayName("a PDF without an outline: page windows of this task's split")
        void noOutline() {
            var split = new SplitConfig(SplitStrategy.PAGES, 10, 12_000, 0, 60);

            String out = tools(split, 10, 50_000).describeDocument("plain.pdf");

            assertTrue(out.startsWith("Structure of 'plain.pdf': 25 pages, 3 units, cut by pages."), out);
            assertTrue(out.contains("- u1 \"Pages 1–10\" — pages 1–10") || out.contains("- u1 — pages 1–10"), out);
            assertTrue(out.contains("u3") && out.contains("pages 21–25"), out);
        }

        @Test
        @DisplayName("a number from listAttachments names the file too")
        void byNumber() {
            // Listing order: book.pdf, notes.txt, plain.pdf
            assertTrue(tools().describeDocument("1").startsWith("Structure of 'book.pdf'"));
            assertTrue(tools().describeDocument("3").startsWith("Structure of 'plain.pdf'"));
        }

        @Test
        @DisplayName("a file outside the conversation's listing is 'not found', and its bytes are never loaded")
        void foreignFileIsNotFound() throws Exception {
            String byName = tools().describeDocument("salary.pdf");
            String byRef = tools().describeDocument(FOREIGN);

            assertTrue(byName.startsWith("No file named 'salary.pdf' was found"), byName);
            assertTrue(byRef.startsWith("No file named '" + FOREIGN + "' was found"), byRef);
            verify(store, never()).load(eq(FOREIGN), any());
        }

        @Test
        @DisplayName("a file of a turn an input guardrail refused cannot be described")
        void withheldRootIsNotFound() throws Exception {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();

            String out = tools().describeDocument("book.pdf");

            assertTrue(out.startsWith("No file named 'book.pdf' was found"), out);
            verify(store, never()).load(eq(BOOK), any());
        }

        @Test
        @DisplayName("a recorded part on a later, accepted step does not release a withheld file")
        void recordedPartDoesNotReleaseAWithheldRoot() throws Exception {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();
            var part = new Attachment("application/pdf", "book.pdf — u1, p.1–3", 1, BOOK);
            part.getMetadata().putAll(new AttachmentSelector(BOOK, "1-3", null, null).toMetadata());
            part.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
            part.getMetadata().put(AttachmentSelector.META_ROOT, BOOK);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(part)));
            memory.startNextStep();

            assertTrue(AttachmentContextExtractor.withheldFiles(memory, store).refs().contains(BOOK));
            assertTrue(tools().describeDocument("book.pdf").startsWith("No file named 'book.pdf' was found"));
        }

        @Test
        @DisplayName("while the store cannot say what a refused reference is a view of, no file is read; once it can, only its root is withheld")
        void unresolvedWithheldFilesReadNothing() throws Exception {
            store.putDerived(SLICE, "slice.pdf", "application/pdf", BOOK, Derivation.Kind.TEXT_PART);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "slice.pdf", 1, SLICE))));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();
            doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(SLICE), any());

            assertEquals(ReadAttachmentTool.WITHHELD_UNKNOWN, tools().describeDocument("book.pdf"));
            assertEquals(ReadAttachmentTool.WITHHELD_UNKNOWN, tools().readDocumentUnit("book.pdf", "u1"));
            assertEquals(ReadAttachmentTool.WITHHELD_UNKNOWN, tools().searchDocument("book.pdf", "chapter", null));
            verify(store, never()).load(eq(BOOK), any());

            doReturn(BOOK).when(store).rootOf(eq(SLICE), any());
            assertTrue(tools().describeDocument("book.pdf").startsWith("No file named 'book.pdf' was found"));
            assertTrue(tools().describeDocument("plain.pdf").startsWith("Structure of 'plain.pdf'"));
        }

        @Test
        @DisplayName("a file that is not a PDF has no units")
        void notAPdf() {
            String out = tools().describeDocument("notes.txt");

            assertTrue(out.contains("is not a PDF"), out);
        }
    }

    @Nested
    @DisplayName("readDocumentUnit")
    class Read {

        @Test
        @DisplayName("returns the unit's pages only, as labelled data, and records exactly one selector with pages")
        void readsAndRecords() {
            DocumentUnit u3 = unit("u3", SplitConfig.defaults());

            String out = tools().readDocumentUnit("book.pdf", "u3");

            assertTrue(out.startsWith("Unit u3 of 'book.pdf', pages " + u3.firstPage() + "–" + u3.lastPage() + "."), out);
            assertTrue(out.contains(DocumentTools.DATA_HEADER), out);
            assertTrue(out.contains("Page " + u3.firstPage() + " line 1:"), out);
            assertTrue(out.contains("Page " + u3.lastPage() + " line 1:"), out);
            assertFalse(out.contains("Page " + (u3.firstPage() - 1) + " line 1:"), out);
            assertFalse(out.contains("Page " + (u3.lastPage() + 1) + " line 1:"), out);
            assertTrue(out.contains("not visible in this result"), out);
            assertTrue(out.contains("lets the other agent read the whole file"), out);

            List<Attachment> recorded = recorded();
            assertEquals(1, recorded.size());
            Attachment part = recorded.get(0);
            assertEquals(BOOK, part.getStorageRef());
            assertEquals(new AttachmentSelector(BOOK, u3.firstPage() + "-" + u3.lastPage(), "u3", SplitConfig.defaults().hash()),
                    AttachmentSelector.fromAttachment(part));
            assertEquals("true", part.getMetadata().get(AttachmentSelector.META_DERIVED));
            assertEquals(BOOK, part.getMetadata().get(AttachmentSelector.META_ROOT));
            assertEquals("application/pdf", part.getMimeType());
            // The upload itself is still there, untouched.
            assertEquals(2, AttachmentContextExtractor.attachmentsFrom(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS).getResult())
                    .size());
        }

        @Test
        @DisplayName("the recorded part is an entry of the listing, named as the tool reported it")
        void recordedPartIsListed() {
            String out = tools().readDocumentUnit("book.pdf", "u3");

            ConversationListing listing = ConversationListing.of(CONV, store, Set.of(), AttachmentContextExtractor.recordedDerived(memory));
            ConversationListing.Entry entry = listing.entries().stream().filter(ConversationListing.Entry::derived).findFirst()
                    .orElseThrow();
            assertTrue(out.contains("\"" + entry.displayName() + "\""), out + " / " + entry.displayName());
            assertEquals(BOOK, entry.rootRef());
        }

        @Test
        @DisplayName("reading the same unit twice in a turn records it once")
        void recordsOncePerPart() {
            tools().readDocumentUnit("book.pdf", "u3");
            tools().readDocumentUnit("book.pdf", "u3");

            assertEquals(1, recorded().size());
        }

        @Test
        @DisplayName("a page range is read and recorded as pages without a unit")
        void pageRange() {
            assertTrue(tools().readDocumentUnit("book.pdf", "p7").startsWith("Page 7 of 'book.pdf'."));
            assertTrue(tools().readDocumentUnit("book.pdf", "8-9").startsWith("Pages 8–9 of 'book.pdf'."));
            memory.getCurrentStep().storeData(new Data<>(DocumentTools.KEY_READS_PREFIX + "t", 0));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));

            String out = tools().readDocumentUnit("book.pdf", "p2-3");

            assertTrue(out.startsWith("Pages 2–3 of 'book.pdf'."), out);
            assertTrue(out.contains("Page 2 line 1:") && out.contains("Page 3 line 1:") && !out.contains("Page 4 line 1:"), out);
            assertEquals(new AttachmentSelector(BOOK, "2-3", null, null), AttachmentSelector.fromAttachment(recorded().get(0)));
        }

        @Test
        @DisplayName("the part may also come with the file name: book.pdf#u2")
        void partInTheFileName() {
            DocumentUnit u2 = unit("u2", SplitConfig.defaults());

            String out = tools().readDocumentUnit("book.pdf#u2", "");

            assertTrue(out.startsWith("Unit u2 of 'book.pdf', pages " + u2.firstPage() + "–" + u2.lastPage()), out);
        }

        @Test
        @DisplayName("unit ids are this task's split: the same id means other pages under another split")
        void unitsAreOfThisTasksSplit() {
            var pagesOfTwo = new SplitConfig(SplitStrategy.PAGES, 2, 12_000, 0, 60);
            DocumentUnit u3 = unit("u3", pagesOfTwo);
            assertEquals("5-6", u3.firstPage() + "-" + u3.lastPage());

            tools(pagesOfTwo, 10, 50_000).readDocumentUnit("book.pdf", "u3");

            assertEquals(new AttachmentSelector(BOOK, "5-6", "u3", pagesOfTwo.hash()), AttachmentSelector.fromAttachment(recorded().get(0)));
        }

        @Test
        @DisplayName("an unknown unit, pages outside the file or a word that is no unit: an answer, nothing recorded")
        void refusals() {
            assertTrue(tools().readDocumentUnit("book.pdf", "u40").contains("this file has no chapter u40"));
            assertTrue(tools().readDocumentUnit("book.pdf", "p11-13").contains("outside this file"));
            assertTrue(tools().readDocumentUnit("book.pdf", "chapter three").contains("'chapter three' is not a unit of 'book.pdf'"));
            assertTrue(tools().readDocumentUnit("book.pdf", null).startsWith("Name a unit of 'book.pdf'"));
            // A bare number is neither unit 3 nor page 3: the model is asked to say which.
            String bare = tools().readDocumentUnit("book.pdf", "3");
            assertTrue(bare.startsWith("'3' is not a unit of 'book.pdf'") && bare.contains("u3") && bare.contains("p7"), bare);
            assertTrue(recorded().isEmpty());
        }

        @Test
        @DisplayName("a file outside the listing is never loaded and nothing is recorded")
        void foreignFile() throws Exception {
            String out = tools().readDocumentUnit("salary.pdf", "u1");

            assertTrue(out.startsWith("No file named 'salary.pdf' was found"), out);
            verify(store, never()).load(eq(FOREIGN), any());
            assertTrue(recorded().isEmpty());
        }

        @Test
        @DisplayName("at most max-reads-per-turn reads per task and turn, counted on the step")
        void perTurnCap() {
            assertTrue(tools(SplitConfig.defaults(), 1, 50_000).readDocumentUnit("book.pdf", "u1").startsWith("Unit u1"));

            // A fresh object of the same task and turn shares the count.
            String second = tools(SplitConfig.defaults(), 1, 50_000).readDocumentUnit("book.pdf", "u2");

            assertTrue(second.startsWith("Not read: at most 1 document units can be read per turn"), second);
            assertEquals(1, recorded().size());
            assertEquals(1, memory.getCurrentStep().getData(DocumentTools.KEY_READS_PREFIX + "t").getResult());
        }

        @Test
        @DisplayName("text above the character cap is cut, and the result says how to narrow it")
        void truncated() {
            String out = tools(SplitConfig.defaults(), 10, 300).readDocumentUnit("book.pdf", "p1-4");

            assertTrue(out.contains("The text was cut at 300 characters. Read a narrower page range (for example p1-2)"), out);
        }

        @Test
        @DisplayName("the recorded selector survives the conversation store's map form")
        void roundTripsThroughTheStoreForm() throws Exception {
            tools().readDocumentUnit("book.pdf", "u3");
            Attachment live = recorded().get(0);
            ObjectMapper json = new ObjectMapper().findAndRegisterModules();

            @SuppressWarnings("unchecked")
            Map<String, Object> stored = json.readValue(json.writeValueAsString(live), Map.class);
            List<Attachment> back = AttachmentContextExtractor.attachmentsFrom(List.of(stored));

            assertEquals(1, back.size());
            assertTrue(AttachmentContextExtractor.isRecordedDerived(back.get(0)));
            assertEquals(AttachmentSelector.fromAttachment(live), AttachmentSelector.fromAttachment(back.get(0)));
            assertEquals(BOOK, back.get(0).getMetadata().get(AttachmentSelector.META_ROOT));
        }

        @Test
        @DisplayName("a part recorded on an earlier turn can be named by its listing name, and is read again by its pages")
        void recordedPartByName() {
            var pagesOfTwo = new SplitConfig(SplitStrategy.PAGES, 2, 12_000, 0, 60);
            tools(pagesOfTwo, 10, 50_000).readDocumentUnit("book.pdf", "u3");
            String name = ConversationListing.partName("book.pdf", AttachmentSelector.fromAttachment(recorded().get(0)));
            memory.startNextStep();

            // This task cuts the file differently: the recorded part keeps its pages.
            String out = tools().readDocumentUnit(name, null);

            assertTrue(out.startsWith("Pages 5–6 of 'book.pdf'."), out);
        }
    }

    @Test
    @DisplayName("describing is not reading: no count, no record")
    void describeIsNotARead() {
        assertNotNull(tools().describeDocument("book.pdf"));
        assertNull(memory.getCurrentStep().getData(DocumentTools.KEY_READS_PREFIX + "t"));
        assertTrue(recorded().isEmpty());
    }

    @Nested
    @DisplayName("one numbering per conversation, for every tool")
    class Numbers {

        private static final String TARGET = "64b7f0c2a1d3e4f5a6b7c8dc";
        private static final String PLAIN_2 = "6560a1b2c3d4e5f6a7b8c9d4";
        private static final String LATE = "6560a1b2c3d4e5f6a7b8c9d5";

        private ReadAttachmentTool read() {
            return new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), memory,
                    () -> AttachmentContextExtractor.withheldFiles(memory, store));
        }

        private ShareResult share(String name) {
            var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store,
                    new SharePolicy(5, 10, 3, 0, Set.of(), TurnCounter.local()));
            binding.recordStarted(TARGET);
            return binding.shareTo(TARGET, "agent-b", List.of(name));
        }

        @Test
        @DisplayName("a part recorded after listAttachments does not move a number to another file")
        void recordedPart() {
            String list = read().listAttachments();
            assertTrue(list.contains("2. notes.txt") && list.contains("3. plain.pdf"), list);

            tools().readDocumentUnit("book.pdf", "u3"); // sorts second in a new listing
            assertEquals(1, recorded().size());

            assertTrue(tools().describeDocument("3").startsWith("Structure of 'plain.pdf'"));
            assertTrue(read().readAttachment("2", 0).startsWith("Content of 'notes.txt'"));
            assertEquals(List.of("notes.txt"), share("2").shared().stream().map(ShareResult.Shared::fileName).toList());

            String renewed = read().listAttachments();
            assertTrue(renewed.contains("2. notes.txt") && renewed.contains("3. plain.pdf") && renewed.contains("\n4. book.pdf — u3"), renewed);
        }

        @Test
        @DisplayName("on a later turn a number still means the same file, after a part was recorded and a file uploaded")
        void laterTurn() {
            read().listAttachments();
            tools().readDocumentUnit("book.pdf", "u3"); // sorts second in a new listing
            memory.startNextStep();
            store.put(LATE, "agenda.txt", "text/plain", "the agenda".getBytes(StandardCharsets.UTF_8), CONV); // sorts first

            assertTrue(tools().describeDocument("3").startsWith("Structure of 'plain.pdf'"));
            assertTrue(read().readAttachment("2", 0).startsWith("Content of 'notes.txt'"));
            assertEquals(List.of("notes.txt"), share("2").shared().stream().map(ShareResult.Shared::fileName).toList());
            String list = read().listAttachments();
            assertTrue(list.indexOf("\n1. book.pdf [") < list.indexOf("\n2. notes.txt") && list.indexOf("\n3. plain.pdf") < list.indexOf("\n4. "),
                    list);
            assertTrue(list.contains(". agenda.txt") && list.contains("\n5. "), list);
        }

        @Test
        @DisplayName("a file uploaded under the name of a published number does not take that number over")
        void nameThatIsAPublishedNumber() {
            read().listAttachments();
            memory.startNextStep();
            store.put(LATE, "3", "text/plain", "another file".getBytes(StandardCharsets.UTF_8), CONV);

            String described = tools().describeDocument("3"); // plain.pdf's number
            assertTrue(described.contains("'plain.pdf'") && !described.startsWith("Structure of"), described);
            assertTrue(share("3").shared().isEmpty(), "nothing is handed on under an unclear name");
            assertTrue(tools().describeDocument("plain.pdf").startsWith("Structure of 'plain.pdf'"));
        }

        @Test
        @DisplayName("without listAttachments, the first tool that takes a number sets the numbers")
        void firstUse() {
            assertTrue(tools().describeDocument("3").startsWith("Structure of 'plain.pdf'"));
            tools().readDocumentUnit("book.pdf", "u3");

            assertTrue(tools().describeDocument("3").startsWith("Structure of 'plain.pdf'"));
            assertTrue(read().readAttachment("2", 0).startsWith("Content of 'notes.txt'"));
        }

        @Test
        @DisplayName("two files of one name get the same numbers from every tool; a file added later gets the next one")
        void ambiguousName() {
            store.put(PLAIN_2, "plain.pdf", "application/pdf", PdfFixtures.plain(3), CONV);
            read().listAttachments();
            tools().readDocumentUnit("book.pdf", "u3");

            String described = tools().describeDocument("plain.pdf");
            assertTrue(described.contains("name one by its number (3, 4)"), described);
            String refused = read().readAttachment("plain.pdf", 0);
            assertTrue(refused.contains("3: application/pdf") && refused.contains("4: application/pdf"), refused);
            String shared = share("plain.pdf").refused().getFirst().reason();
            assertTrue(shared.contains("3: application/pdf") && shared.contains("4: application/pdf"), shared);

            store.put(LATE, "plain.pdf", "application/pdf", PdfFixtures.plain(4), CONV);
            for (String answer : List.of(tools().describeDocument("plain.pdf"), read().readAttachment("plain.pdf", 0),
                    share("plain.pdf").refused().getFirst().reason())) {
                // 5 is the part readDocumentUnit recorded.
                assertTrue(answer.matches("(?s).*\\(3\\D.*\\b4\\D.*\\b6\\D.*"), answer);
            }
            assertTrue(read().readAttachment("2", 0).startsWith("Content of 'notes.txt'"), "the refusals changed no number");
        }

        @Test
        @DisplayName("the number of a file withheld since it was listed is refused by every tool, and nothing is read")
        void withheldSince() throws Exception {
            read().listAttachments();
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true)); // book.pdf came with this turn

            for (String answer : List.of(tools().describeDocument("1"), read().readAttachment("1", 0), share("1").refused().getFirst().reason())) {
                assertTrue(answer.contains("number 1 of the list is no longer available. Call listAttachments again"), answer);
            }
            verify(store, never()).load(eq(BOOK), any());
            assertTrue(read().readAttachment("2", 0).startsWith("Content of 'notes.txt'"));
        }
    }
}
