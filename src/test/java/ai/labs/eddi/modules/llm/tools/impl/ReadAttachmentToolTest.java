/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer.Form;
import java.text.Normalizer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ReadAttachmentTool}.
 */
class ReadAttachmentToolTest {

    private static final String CONV = "conv-1";

    private IAttachmentStore store;
    private ReadAttachmentTool tool;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        tool = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), CONV);
    }

    private static Attachment att(String ref, String name, String mime, long size) {
        return new Attachment(ref, name, mime, size, CONV);
    }

    @Test
    void aFileNamedLikeAPublishedNumber_doesNotTakeThatNumberOver() throws Exception {
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(notes));
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        when(store.load("r2", CONV)).thenReturn("another file".getBytes(StandardCharsets.UTF_8));
        assertTrue(tool.listAttachments().contains("1. notes.txt"));

        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r2", "1", "text/plain", 12)));

        String answer = tool.readAttachment("1", 0);
        assertFalse(answer.contains("another file") || answer.contains("the notes"), answer);
        assertTrue(answer.contains("'notes.txt'") && answer.contains("(2)"), answer);
        assertTrue(tool.readAttachment("notes.txt", 0).contains("the notes"));
        assertTrue(tool.readAttachment("2", 0).contains("another file"));
    }

    // ==================== listAttachments ====================

    @Test
    void list_empty() {
        when(store.listAccessible(CONV)).thenReturn(List.of());
        assertTrue(tool.listAttachments().contains("No attachments"));
    }

    @Test
    void list_formatsEntries() {
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r1", "report.pdf", "application/pdf", 2048),
                att("r2", "notes.txt", "text/plain", 12)));
        String out = tool.listAttachments();
        assertTrue(out.contains("report.pdf"));
        assertTrue(out.contains("application/pdf"));
        assertTrue(out.contains("notes.txt"));
        assertFalse(out.contains("r1") || out.contains("r2"), "no storage reference (share rule 1): " + out);
    }

    @Test
    void list_isNumbered_andANumberReadsThatFile() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r2", "notes.txt", "text/plain", 12),
                att("r1", "a.txt", "text/plain", 5)));
        when(store.load("r2", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));

        String out = tool.listAttachments();

        // Sorted by name, numbered as the name-taking tools count them.
        assertTrue(out.contains("1. a.txt [text/plain, 5 bytes]\n"), out);
        assertTrue(out.contains("2. notes.txt [text/plain, 12 bytes]\n"), out);
        assertFalse(out.contains("ref=") || out.contains("r1") || out.contains("r2"), "a model never holds a reference: " + out);
        assertTrue(tool.readAttachment("2", 0).contains("the notes"));
        assertTrue(tool.readAttachment("3", 0).startsWith("No attachment named"));
    }

    @Test
    void aFileKeepsItsNumber_whateverIsAddedOrListedSince() throws Exception {
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(notes));
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        when(store.load("r2", CONV)).thenReturn("the agenda".getBytes(StandardCharsets.UTF_8));
        assertTrue(tool.listAttachments().contains("1. notes.txt"));

        // Sorts before the listed file.
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r2", "agenda.txt", "text/plain", 10)));

        // In either order of one batch of calls.
        assertTrue(tool.readAttachment("1", 0).contains("the notes"));
        String out = tool.listAttachments();
        assertTrue(out.contains("\n1. notes.txt") && out.contains("\n2. agenda.txt"), out);
        assertTrue(tool.readAttachment("1", 0).contains("the notes"));
        assertTrue(tool.readAttachment("2", 0).contains("the agenda"));
    }

    @Test
    void listingFirstInABatch_doesNotChangeWhatTheNumberChosenBeforeItMeans() throws Exception {
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(notes));
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        tool.listAttachments();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r2", "agenda.txt", "text/plain", 10)));

        tool.listAttachments();

        assertTrue(tool.readAttachment("1", 0).contains("the notes"));
    }

    @Test
    void theNumberOfAFileThatIsGone_isNotGivenToAnother() {
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r2", "agenda.txt", "text/plain", 10), notes));
        tool.listAttachments();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r3", "budget.txt", "text/plain", 10)));

        String out = tool.listAttachments();

        assertTrue(out.contains("\n2. notes.txt") && out.contains("\n3. budget.txt"), out);
        assertFalse(out.contains("\n1. "), out);
        assertTrue(tool.readAttachment("1", 0).contains("number 1 of the list is no longer available"));
    }

    @Test
    void anUndoneTurnsNumbers_areNotGivenAgain_andARedoKeepsThem() {
        var memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        var turns = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), memory, () -> new WithheldFiles(Set.of(), false));
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(notes));
        turns.listAttachments();
        memory.startNextStep();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r2", "agenda.txt", "text/plain", 10)));
        turns.listAttachments();

        memory.undoLastStep();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r3", "budget.txt", "text/plain", 10)));
        String undone = turns.listAttachments();
        memory.redoLastStep();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, att("r4", "clients.txt", "text/plain", 10)));
        String redone = turns.listAttachments();

        assertTrue(undone.contains("\n1. notes.txt") && undone.contains("\n3. budget.txt"), undone);
        assertTrue(redone.contains("\n1. notes.txt") && redone.contains("\n4. clients.txt"), redone);
    }

    @Test
    void aNumberTwoStepsGaveToDifferentFiles_isRefused_alsoAfterAnUndo() throws Exception {
        var memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        var turns = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), memory, () -> new WithheldFiles(Set.of(), false));
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        Attachment agenda = att("r2", "agenda.txt", "text/plain", 10);
        Attachment budget = att("r3", "budget.txt", "text/plain", 10);
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        when(store.listAccessible(CONV)).thenReturn(List.of(notes));
        turns.listAttachments();
        List<String> loadedByBoth = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_NUMBERING).getResult();
        // The turn of one node, and that of another which had loaded the same history.
        memory.startNextStep();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, agenda));
        turns.listAttachments();
        memory.startNextStep();
        var elsewhere = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        elsewhere.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS_NUMBERING.key(), loadedByBoth));
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, budget));
        new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), elsewhere, () -> new WithheldFiles(Set.of(), false)).listAttachments();
        memory.getCurrentStep().storeData(elsewhere.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_NUMBERING));

        memory.undoLastStep();
        when(store.listAccessible(CONV)).thenReturn(List.of(notes, agenda, budget));
        assertTrue(turns.readAttachment("2", 0).contains("number 2 of the list is no longer available"), "after an undo");
        memory.redoLastStep();
        memory.startNextStep();

        assertTrue(turns.readAttachment("2", 0).contains("number 2 of the list is no longer available"));
        assertTrue(turns.readAttachment("1", 0).contains("the notes"));
        String list = turns.listAttachments();
        assertFalse(list.contains("\n2. "), list);
        assertTrue(list.contains("\n3. agenda.txt") && list.contains("\n4. budget.txt"), list);
        memory.startNextStep();
        assertEquals(list, turns.listAttachments(), "and the new numbers stay");
    }

    @Test
    void theNumberingIsStoredOnlyOnAStepThatAddedANumber_andHoldsNoReference() {
        var memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        var turns = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), memory, () -> new WithheldFiles(Set.of(), false));
        when(store.listAccessible(CONV)).thenReturn(List.of(att("secret-reference", "notes.txt", "text/plain", 12)));
        turns.listAttachments();
        List<String> kept = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_NUMBERING).getResult();
        assertEquals(1, kept.size());
        assertFalse(kept.toString().contains("secret-reference"));

        memory.startNextStep();
        turns.listAttachments();

        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_NUMBERING));
    }

    @Test
    void aNumberWhoseFileIsGone_isRefused_notAnsweredWithTheNextFile() throws Exception {
        Attachment notes = att("r1", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r2", "agenda.txt", "text/plain", 10), notes));
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
        tool.listAttachments();

        when(store.listAccessible(CONV)).thenReturn(List.of(notes));

        String refused = tool.readAttachment("1", 0);
        assertTrue(refused.contains("number 1 of the list is no longer available"), refused);
        assertTrue(tool.readAttachment("2", 0).contains("the notes"));
    }

    @Test
    void anAmbiguousName_isRefusedWithTheNumbersAlreadyShown() throws Exception {
        Attachment first = att("r1", "notes.txt", "text/plain", 5);
        Attachment second = att("r2", "notes.txt", "text/plain", 12);
        when(store.listAccessible(CONV)).thenReturn(List.of(first, second));
        when(store.load("r1", CONV)).thenReturn("first".getBytes(StandardCharsets.UTF_8));
        tool.listAttachments();
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r3", "agenda.txt", "text/plain", 9), first, second));

        String refused = tool.readAttachment("notes.txt", 0);

        assertTrue(refused.contains("1: text/plain, 5 bytes"), refused);
        assertTrue(tool.readAttachment("1", 0).contains("first"));
    }

    @Test
    void aFileNameIsMatchedAsTheListingShowsIt_withoutSurroundingWhiteSpace() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "notes.txt ", "text/plain", 12)));
        when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));

        assertTrue(tool.listAttachments().contains("1. notes.txt ["), "listed without the trailing space");
        assertTrue(tool.readAttachment("notes.txt", 0).contains("the notes"));
        assertTrue(tool.readAttachment("  NOTES.txt", 0).contains("the notes"));
    }

    @Test
    void aNameStoredDecomposed_isFoundWhenWrittenComposed_andTheOtherWayRound() throws Exception {
        String composed = "Übung.txt";
        String decomposed = Normalizer.normalize(composed, Form.NFD);
        for (String stored : List.of(composed, decomposed)) {
            when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", stored, "text/plain", 12)));
            when(store.load("r1", CONV)).thenReturn("the notes".getBytes(StandardCharsets.UTF_8));
            for (String written : List.of(composed, decomposed, "ÜBUNG.TXT")) {
                assertTrue(tool.readAttachment(written, 0).contains("the notes"));
            }
        }
    }

    @Test
    void aNameTwoFilesShare_isRefusedWithTheirNumbers_andEachNumberReadsItsFile() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r1", "notes.txt", "text/plain", 5),
                att("r2", "notes.txt ", "text/plain", 12)));
        when(store.load("r1", CONV)).thenReturn("first".getBytes(StandardCharsets.UTF_8));
        when(store.load("r2", CONV)).thenReturn("second".getBytes(StandardCharsets.UTF_8));

        String refused = tool.readAttachment("notes.txt", 0);

        assertTrue(refused.contains("ambiguous"), refused);
        assertTrue(refused.contains("1: text/plain, 5 bytes"), refused);
        assertTrue(refused.contains("2: text/plain, 12 bytes"), refused);
        assertFalse(refused.contains("r1") || refused.contains("r2"), "no storage reference: " + refused);
        verify(store, never()).load(any(), any());
        assertTrue(tool.readAttachment("1", 0).contains("first"));
        assertTrue(tool.readAttachment("2", 0).contains("second"));
    }

    @Test
    void namesThatDifferOnlyInCase_anExactOneWins_anotherSpellingIsRefused() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r1", "Notes.txt", "text/plain", 5),
                att("r2", "notes.txt", "text/plain", 12)));
        when(store.load("r2", CONV)).thenReturn("second".getBytes(StandardCharsets.UTF_8));

        assertTrue(tool.readAttachment("NOTES.TXT", 0).contains("ambiguous"));
        assertTrue(tool.readAttachment("notes.txt", 0).contains("second"));
    }

    @Test
    void withheldFiles_areNeitherListedNorRead() throws Exception {
        var withheld = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), new ConversationMemory(CONV, null, null, null),
                () -> new WithheldFiles(Set.of("r-blocked"), false));
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r-blocked", "payload.txt", "text/plain", 40),
                att("r2", "notes.txt", "text/plain", 12)));
        when(store.load("r2", CONV)).thenReturn("fine".getBytes(StandardCharsets.UTF_8));

        String listed = withheld.listAttachments();
        assertFalse(listed.contains("payload.txt"), listed);
        assertTrue(listed.contains("notes.txt"));
        assertTrue(withheld.readAttachment("payload.txt", 0).startsWith("No attachment named"));
        assertTrue(withheld.readAttachment("r-blocked", 0).startsWith("No attachment named"));
        assertTrue(withheld.readAttachment("notes.txt", 0).contains("fine"));
        verify(store, never()).load(eq("r-blocked"), any());
    }

    @Test
    void unresolvedWithheldFiles_listAndReadNothing_untilTheStoreAnswers() throws Exception {
        var answer = new AtomicReference<>(new WithheldFiles(Set.of("r-slice"), true));
        var guarded = new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), new ConversationMemory(CONV, null, null, null), answer::get);
        when(store.listAccessible(CONV)).thenReturn(List.of(
                att("r-root", "payload.txt", "text/plain", 40),
                att("r2", "notes.txt", "text/plain", 12)));
        when(store.load("r2", CONV)).thenReturn("fine".getBytes(StandardCharsets.UTF_8));

        assertEquals(ReadAttachmentTool.WITHHELD_UNKNOWN, guarded.listAttachments());
        for (String name : List.of("payload.txt", "r-root", "1", "notes.txt")) {
            assertEquals(ReadAttachmentTool.WITHHELD_UNKNOWN, guarded.readAttachment(name, 0));
        }
        verify(store, never()).load(any(), any());

        // The next call asks again.
        answer.set(new WithheldFiles(Set.of("r-slice", "r-root"), false));
        assertFalse(guarded.listAttachments().contains("payload.txt"));
        assertTrue(guarded.readAttachment("payload.txt", 0).startsWith("No attachment named"));
        assertTrue(guarded.readAttachment("notes.txt", 0).contains("fine"));
    }

    // ==================== readAttachment ====================

    @Test
    void read_byFileName_extractsText() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "notes.txt", "text/plain", 5)));
        when(store.load("r1", CONV)).thenReturn("hello world".getBytes(StandardCharsets.UTF_8));

        String out = tool.readAttachment("notes.txt", 0);
        assertTrue(out.contains("hello world"));
    }

    @Test
    void read_aboveALoweredMemoryGuard_readsTheStream() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "notes.txt", "text/plain", 11)));
        when(store.load("r1", CONV)).thenThrow(new AttachmentTooLargeForMemoryException(11, 5));
        when(store.open("r1", CONV)).thenReturn(new ByteArrayInputStream("hello world".getBytes(StandardCharsets.UTF_8)));

        assertTrue(tool.readAttachment("notes.txt", 0).contains("hello world"));
    }

    @Test
    void read_aboveTheToolsOwnLimit_isRefusedWithoutOpeningIt() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "huge.txt", "text/plain", 99_000_000)));
        when(store.load("r1", CONV)).thenThrow(new AttachmentTooLargeForMemoryException(99_000_000, 5));

        assertTrue(tool.readAttachment("huge.txt", 0).startsWith("Could not read attachment"));
        verify(store, never()).open(any(), any());
    }

    @Test
    void read_byStorageRef_extractsText() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "notes.txt", "text/plain", 5)));
        when(store.load("r1", CONV)).thenReturn("body".getBytes(StandardCharsets.UTF_8));

        assertTrue(tool.readAttachment("r1", 0).contains("body"));
    }

    @Test
    void read_caseInsensitiveFileName() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "Notes.TXT", "text/plain", 5)));
        when(store.load("r1", CONV)).thenReturn("x".getBytes(StandardCharsets.UTF_8));
        assertTrue(tool.readAttachment("notes.txt", 0).contains("x"));
    }

    @Test
    void read_pdfPage() throws Exception {
        byte[] pdf = multiPagePdf("Alpha page", "Beta page");
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "doc.pdf", "application/pdf", pdf.length)));
        when(store.load("r1", CONV)).thenReturn(pdf);

        String out = tool.readAttachment("doc.pdf", 2);
        assertTrue(out.contains("Beta page"));
        assertFalse(out.contains("Alpha page"));
    }

    @Test
    void read_notFound() {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "a.txt", "text/plain", 1)));
        assertTrue(tool.readAttachment("missing.txt", 0).contains("No attachment named"));
    }

    /**
     * An image gets its own answer, not the generic "no extractable text": that
     * wording made models tell users OCR was missing instead of pointing at the
     * path that works (vision models see recent images directly — the forwarder
     * re-inlines them; older ones need a re-attach).
     */
    @Test
    void read_image_pointsAtVisionInsteadOfDeadEnding() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "pic.png", "image/png", 100)));
        when(store.load("r1", CONV)).thenReturn(new byte[]{1, 2, 3});
        String answer = tool.readAttachment("pic.png", 0);
        assertTrue(answer.contains("no OCR"), answer);
        assertTrue(answer.contains("re-attach"), answer);
    }

    @Test
    void read_nonExtractableType_note() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "data.bin", "application/octet-stream", 100)));
        when(store.load("r1", CONV)).thenReturn(new byte[]{1, 2, 3});
        assertTrue(tool.readAttachment("data.bin", 0).contains("no extractable text"));
    }

    @Test
    void read_loadDenied_error() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "a.txt", "text/plain", 1)));
        when(store.load("r1", CONV)).thenThrow(new AttachmentStoreException("access denied"));
        assertTrue(tool.readAttachment("a.txt", 0).contains("Could not read attachment"));
    }

    @Test
    void read_emptyText_note() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "empty.txt", "text/plain", 0)));
        when(store.load("r1", CONV)).thenReturn(new byte[0]);
        assertTrue(tool.readAttachment("empty.txt", 0).contains("no extractable text"));
    }

    @Test
    void read_blankRef_notFound() {
        when(store.listAccessible(CONV)).thenReturn(List.of(att("r1", "a.txt", "text/plain", 1)));
        assertTrue(tool.readAttachment("  ", 0).contains("No attachment named"));
    }

    // ==================== helper ====================

    private static byte[] multiPagePdf(String... pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                var page = new PDPage();
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
