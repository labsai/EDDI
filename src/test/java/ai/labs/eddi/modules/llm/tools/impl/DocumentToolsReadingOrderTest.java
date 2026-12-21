/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code readDocumentUnit}: the text comes in the reading order the part form's
 * blocks use, a single page is named {@code p.7}, and a refusal that is a
 * sentence of its own does not end in "..".
 */
@DisplayName("DocumentTools — reading order, part names and refusal texts")
class DocumentToolsReadingOrderTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String ROWS = "6560a1b2c3d4e5f6a7b8c9e0";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9e1";
    private static final String BROKEN = "6560a1b2c3d4e5f6a7b8c9e2";
    private static final String COLUMNS = "6560a1b2c3d4e5f6a7b8c9e3";

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore()
                .put(ROWS, "rows.pdf", "application/pdf", PdfFixtures.rowsDrawnBottomUp(), CONV)
                .put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CONV)
                .put(BROKEN, "broken.pdf", "application/pdf", "this is not a PDF at all".getBytes(StandardCharsets.US_ASCII), CONV)
                .put(COLUMNS, "columns.pdf", "application/pdf", PdfFixtures.twoColumn(), CONV);
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "rows.pdf", 1, ROWS), new Attachment("application/pdf", "book.pdf", 1, BOOK),
                        new Attachment("application/pdf", "broken.pdf", 1, BROKEN),
                        new Attachment("application/pdf", "columns.pdf", 1, COLUMNS))));
    }

    private DocumentTools tools() {
        return new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10);
    }

    private static List<String> rowOrder(String text) {
        int one = text.indexOf("ROW_ONE");
        int two = text.indexOf("ROW_TWO");
        int three = text.indexOf("ROW_THREE");
        assertTrue(one >= 0 && two >= 0 && three >= 0, text);
        return List.of(one, two, three).stream().sorted()
                .map(i -> i == one ? "ONE" : i == two ? "TWO" : "THREE").toList();
    }

    @Test
    @DisplayName("a page whose content stream draws its rows bottom-up reads top to bottom, as the part form's blocks give it")
    void readingOrderMatchesThePartForm() {
        String read = tools().readDocumentUnit("rows.pdf", "p1");

        List<String> blocksText = structure.blocks(new AttachmentSelector(ROWS, "1-1", null, null), CONV, SplitConfig.defaults(), null)
                .blocks().stream().filter(TextBlock.class::isInstance).map(b -> ((TextBlock) b).text()).toList();
        assertEquals(List.of("ONE", "TWO", "THREE"), rowOrder(String.join("\n", blocksText)), "the part form's order");
        assertEquals(List.of("ONE", "TWO", "THREE"), rowOrder(read), read);
    }

    @Test
    @DisplayName("one page is named p.7, not p.7–7; a range keeps its dash")
    void singlePageName() {
        String one = tools().readDocumentUnit("book.pdf", "p7");
        String range = tools().readDocumentUnit("book.pdf", "p8-9");

        assertTrue(one.contains("Recorded: hand this part to another agent as \"book.pdf — p.7\""), one);
        assertTrue(range.contains("as \"book.pdf — p.8–9\""), range);
    }

    @Test
    @DisplayName("a refusal that ends in a period of its own is not given a second one")
    void noDoubledPeriod() {
        String described = tools().describeDocument("broken.pdf");
        String read = tools().readDocumentUnit("broken.pdf", "p1");

        assertTrue(described.startsWith("Could not describe 'broken.pdf': "), described);
        assertFalse(described.contains(".."), described);
        assertTrue(described.endsWith("."), described);
        assertFalse(read.contains(".."), read);
    }

    @Test
    @DisplayName("a page in columns keeps the stream order — a column at a time, not interleaved — behind a note saying so")
    void columnsKeepStreamOrder() {
        String page1 = tools().readDocumentUnit("columns.pdf", "p1");
        String page2 = tools().readDocumentUnit("columns.pdf", "p2");

        assertTrue(page1.contains("[Page 1 has text in columns; its text follows the order the file stores it, usually a column at a time.]"),
                page1);
        // The fixture draws the right column, then the left: each column stays whole.
        int right1 = page1.indexOf("Right 1 ");
        int right12 = page1.indexOf("Right 12 ");
        int left1 = page1.indexOf("Left 1 ");
        assertTrue(right1 >= 0 && right12 > right1 && left1 > right12, page1);
        assertFalse(page2.contains("has text in columns"), page2);
    }

    @Test
    @DisplayName("a part named as it was spelled before (book.pdf — p.7–7) still names the recorded page")
    void legacyPartSpelling() {
        tools().readDocumentUnit("book.pdf", "p7");
        memory.startNextStep();

        String out = tools().readDocumentUnit("book.pdf — p.7–7", null);

        assertTrue(out.startsWith("Page 7 of 'book.pdf'."), out);
    }
}
