/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.TableFixtures;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * WP-8.3: {@code exportTable} against the real extractor and an in-memory store
 * with the real stores' access rules. 24-hex ids.
 */
@DisplayName("DocumentTableTools — exportTable")
class DocumentTableToolsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String FOREIGN = "6560a1b2c3d4e5f6a7b8c9d3";

    private InMemoryAttachmentStore store;
    private ConversationMemory memory;

    private void open(byte[] pdf) {
        store = spy(new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", pdf, CONV).put(FOREIGN, "salary.pdf",
                "application/pdf", RenderFixtures.ruledTable(), STRANGER));
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(
                new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "report.pdf", 1, REPORT))));
    }

    private DocumentTableTools tools(EffectiveDocumentsConfig.TableFormat format, int maxPerTurn) {
        var structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        var documentTools = new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10);
        var tables = new EffectiveDocumentsConfig.Tables(EffectiveDocumentsConfig.TableImage.NEVER, format, 60);
        return new DocumentTableTools(memory, structure, documentTools, SplitConfig.defaults(), tables,
                TurnCounter.onStep(memory, DocumentTableTools.KEY_EXPORTS_PREFIX + "t"), maxPerTurn);
    }

    private List<Attachment> recorded() {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
        return AttachmentContextExtractor.attachmentsFrom(data.getResult()).stream().filter(AttachmentContextExtractor::isRecordedDerived)
                .toList();
    }

    @Test
    @DisplayName("built per turn and never served from the tool result cache")
    void isConversationBound() {
        assertTrue(ToolCacheService.isConversationBound(DocumentTableTools.class));
    }

    @Test
    @DisplayName("a table by id: stored as a derived TABLE file in the default format, recorded, previewed behind the data header")
    void exportsById() throws Exception {
        open(RenderFixtures.ruledTable());
        String out = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3).exportTable("report.pdf", "t1.1", null);
        assertTrue(out.startsWith("Exported table t1.1 of 'report.pdf' (page 1, 3 rows × 4 columns) as CSV, recorded as "
                + "\"report.pdf — table t1.1.csv\"."), out);
        assertTrue(out.contains(DocumentTools.DATA_HEADER), out);
        assertTrue(out.contains("| R3C1 | R3C2 | R3C3 | R3C4 |"), out);
        List<String> refs = store.derivedRefs(REPORT, Derivation.Kind.TABLE);
        assertEquals(1, refs.size());
        assertFalse(out.contains(refs.getFirst()), "never a storage reference: " + out);
        List<Attachment> files = recorded();
        assertEquals(1, files.size());
        Attachment file = files.getFirst();
        assertEquals(refs.getFirst(), file.getStorageRef());
        assertEquals("text/csv", file.getMimeType());
        assertEquals(REPORT, file.getMetadata().get(AttachmentSelector.META_ROOT));
        assertTrue(new String(store.load(file.getStorageRef(), CONV), StandardCharsets.UTF_8).startsWith("R3C1,R3C2,R3C3,R3C4"));
    }

    @Test
    @DisplayName("a format named by the model wins; JSON keeps the spans; a second export of the same table is found again")
    void formatAndReuse() throws Exception {
        open(TableFixtures.mergedCells());
        var tools = tools(EffectiveDocumentsConfig.TableFormat.MARKDOWN, 3);
        String out = tools.exportTable("report.pdf", "p1", "json");
        assertTrue(out.contains("as JSON"), out);
        String ref = recorded().getFirst().getStorageRef();
        assertTrue(new String(store.load(ref, CONV), StandardCharsets.UTF_8).contains("\"colSpan\":2"));
        tools.exportTable("report.pdf", "t1.1", "JSON");
        assertEquals(1, store.derivedRefs(REPORT, Derivation.Kind.TABLE).size());
        assertEquals(1, recorded().size());
        assertTrue(tools.exportTable("report.pdf", "t1.1", "CSV").contains("merged cells"));
    }

    @Test
    @DisplayName("the recorded file is an entry of the conversation's listing under the name the reply gives; the reply makes no readAttachment promise")
    void listedByName() {
        open(RenderFixtures.ruledTable());
        String out = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3).exportTable("report.pdf", "t1.1", null);
        ConversationListing listing = ConversationListing.of(CONV, store, Set.of(), AttachmentContextExtractor.recordedDerived(memory));
        assertTrue(listing.displayNames().contains("report.pdf — table t1.1.csv"), listing.displayNames().toString());
        assertFalse(out.contains("readAttachment"), out);
    }

    @Test
    @DisplayName("identical tables share one stored file: the second export names the file as it is listed")
    void identicalTables() {
        open(RenderFixtures.tablesOnEveryPage(2));
        var tools = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3);
        assertTrue(tools.exportTable("report.pdf", "t1.1", null).contains("recorded as \"report.pdf — table t1.1.csv\""));
        String second = tools.exportTable("report.pdf", "t2.1", null);
        assertTrue(second.contains("recorded as \"report.pdf — table t1.1.csv\""), second);
        assertEquals(1, recorded().size());
    }

    @Test
    @DisplayName("a table continued on the next page comes whole")
    void continued() {
        open(TableFixtures.acrossPages());
        String out = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3).exportTable("report.pdf", "t1.1", "csv");
        assertTrue(out.contains("(pages 1–2, 10 rows × 3 columns)"), out);
    }

    @Test
    @DisplayName("a file that cannot be read is refused in whole sentences")
    void unreadableFile() {
        open("not a PDF at all".getBytes(StandardCharsets.UTF_8));
        String refused = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3).exportTable("report.pdf", "t1.1", null);
        assertTrue(refused.startsWith("Could not") && refused.endsWith(".") && !refused.endsWith(".."), refused);
    }

    @Test
    @DisplayName("an unknown table lists the page's tables; a page without one says so; nothing is stored")
    void notFound() {
        open(RenderFixtures.ruledTable());
        var tools = tools(EffectiveDocumentsConfig.TableFormat.CSV, 5);
        String wrong = tools.exportTable("report.pdf", "t1.4", null);
        assertTrue(wrong.contains("No table t1.4 was found") && wrong.contains("t1.1 (3 × 4)"), wrong);
        open(TableFixtures.proseInColumns());
        String none = tools(EffectiveDocumentsConfig.TableFormat.CSV, 5).exportTable("report.pdf", "p1", null);
        assertTrue(none.startsWith("No table was found on page 1"), none);
        assertTrue(store.derivedRefs(REPORT, Derivation.Kind.TABLE).isEmpty());
    }

    @Test
    @DisplayName("names that are neither a table nor a page, an unknown format and a page past the end are refused before any read")
    void refusals() {
        open(RenderFixtures.ruledTable());
        var tools = tools(EffectiveDocumentsConfig.TableFormat.CSV, 5);
        assertTrue(tools.exportTable("report.pdf", "u3", null).contains("is not a table of 'report.pdf'"));
        assertTrue(tools.exportTable("report.pdf", "t1.1", "xlsx").contains("is not a table format"));
        assertTrue(tools.exportTable("report.pdf", "p9", null).contains("there is no page 9"));
    }

    @Test
    @DisplayName("another conversation's file is not found")
    void foreignFile() {
        open(RenderFixtures.ruledTable());
        String out = tools(EffectiveDocumentsConfig.TableFormat.CSV, 5).exportTable("salary.pdf", "t1.1", null);
        assertTrue(out.startsWith("No file named 'salary.pdf'"), out);
        assertTrue(store.derivedRefs(FOREIGN, Derivation.Kind.TABLE).isEmpty());
    }

    @Test
    @DisplayName("at most max-table-exports-per-turn calls per turn")
    void perTurnCap() {
        open(RenderFixtures.ruledTable());
        var tools = tools(EffectiveDocumentsConfig.TableFormat.CSV, 1);
        assertTrue(tools.exportTable("report.pdf", "t1.1", null).startsWith("Exported"));
        assertTrue(tools.exportTable("report.pdf", "t1.1", "JSON").startsWith("Not exported: at most 1 tables"));
    }

    @Test
    @DisplayName("a per-source cap refusal is told, not recorded")
    void capRefused() throws Exception {
        open(RenderFixtures.ruledTable());
        doThrow(new AttachmentDerivedCapException("max-per-source", "full")).when(store).storeDerived(any(), anyString(), anyString(),
                any(Derivation.class), eq(CONV));
        String out = tools(EffectiveDocumentsConfig.TableFormat.CSV, 3).exportTable("report.pdf", "t1.1", null);
        assertTrue(out.contains("was not exported") && out.contains("max-per-source"), out);
        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS).getResult().stream()
                .filter(o -> o instanceof Attachment a && AttachmentContextExtractor.isRecordedDerived(a)).findFirst().orElse(null));
    }

    @Test
    @DisplayName("table ids and pages parse; anything else does not")
    void parse() {
        assertEquals(new DocumentTableTools.Wanted(12, 1), DocumentTableTools.parse("t12.1"));
        assertEquals(new DocumentTableTools.Wanted(12, 2), DocumentTableTools.parse("T-12-2"));
        assertEquals(new DocumentTableTools.Wanted(12, 1), DocumentTableTools.parse("table t12.1"));
        assertEquals(new DocumentTableTools.Wanted(7, 0), DocumentTableTools.parse("p7"));
        assertEquals(new DocumentTableTools.Wanted(7, 0), DocumentTableTools.parse("page 7"));
        assertNull(DocumentTableTools.parse("7"));
        assertNull(DocumentTableTools.parse("t0.1"));
        assertNull(DocumentTableTools.parse("u3"));
        assertNull(DocumentTableTools.parse(null));
    }
}
