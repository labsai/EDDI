/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.TableText;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * {@link DocumentStructureService#blocks} with {@code tables.format}: tables
 * detected or not, long tables stored as derived {@code TABLE} files, and
 * {@link DocumentStructureService#storeTable}. Over the in-memory store and the
 * real extractor; 24-hex ids.
 */
@DisplayName("DocumentStructureService — structural tables and table files")
class DocumentStructureServiceTablesTest {

    private static final String OWNER = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";

    private InMemoryAttachmentStore store;
    private DocumentSettings settings;
    private SimpleMeterRegistry meters;
    private DocumentStructureService service;

    private void open(byte[] pdf) {
        store = spy(new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", pdf, OWNER));
        settings = spy(DocumentSettings.of(Map.of(), DocumentBounds.none()));
        meters = new SimpleMeterRegistry();
        service = new DocumentStructureService(store, new PdfStructureExtractor(), settings, meters);
        service.renderAvailability(() -> new PdfPageRenderer.Availability(false, "test"));
    }

    private static EffectiveDocumentsConfig.Tables tables(TableFormat format, int maxInlineRows) {
        return new EffectiveDocumentsConfig.Tables(TableImage.NEVER, format, maxInlineRows);
    }

    private UnitBlocks read(EffectiveDocumentsConfig.Tables tables) {
        return service.blocks(new AttachmentSelector(PDF, "1-1", null, null), OWNER, SplitConfig.defaults(), null, tables,
                ExtractionLimits.defaults());
    }

    private static List<TableBlock> tableBlocks(UnitBlocks blocks) {
        return blocks.blocks().stream().filter(TableBlock.class::isInstance).map(TableBlock.class::cast).toList();
    }

    @Test
    @DisplayName("a format detects tables; no tables block, or no format, does not")
    void detectsWithFormat() {
        open(RenderFixtures.ruledTable());
        assertEquals(1, tableBlocks(read(tables(TableFormat.MARKDOWN, 60))).size());
        assertTrue(tableBlocks(read(null)).isEmpty());
        assertTrue(tableBlocks(read(new EffectiveDocumentsConfig.Tables(TableImage.NEVER, null, 60))).isEmpty());
    }

    @Test
    @DisplayName("eddi.documents.tables.enabled=false turns detection off for everyone")
    void operatorOff() {
        open(RenderFixtures.ruledTable());
        doReturn(false).when(settings).tablesEnabled();
        assertTrue(tableBlocks(read(tables(TableFormat.MARKDOWN, 60))).isEmpty());
        assertNull(service.tableOptions(tables(TableFormat.MARKDOWN, 60)));
    }

    @Test
    @DisplayName("the operator's min-confidence and the designer's LOW_CONFIDENCE reach the extractor")
    void tableOptions() {
        open(RenderFixtures.ruledTable());
        doReturn(0.9).when(settings).tablesMinConfidence();
        var options = service.tableOptions(new EffectiveDocumentsConfig.Tables(TableImage.LOW_CONFIDENCE, TableFormat.CSV, 60));
        assertNotNull(options);
        assertEquals(0.9f, options.minConfidence(), 1e-6);
        assertTrue(options.renderOnlyUnsure());
        assertEquals(false, service.tableOptions(new EffectiveDocumentsConfig.Tables(TableImage.ALWAYS, TableFormat.CSV, 60))
                .renderOnlyUnsure());
    }

    @Test
    @DisplayName("a table longer than maxInlineRows is stored once as a derived CSV TABLE file; a short one is not")
    void longTableStored() throws Exception {
        open(RenderFixtures.ruledTable());
        UnitBlocks shortRead = read(tables(TableFormat.MARKDOWN, 60));
        assertTrue(shortRead.tableRefs().isEmpty());
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.TABLE).isEmpty());

        UnitBlocks longRead = read(tables(TableFormat.MARKDOWN, 2));
        String ref = longRead.tableRefs().get("t1.1");
        assertNotNull(ref, longRead.toString());
        Derivation derivation = store.getDerivation(ref, OWNER).orElseThrow();
        assertEquals(Derivation.Kind.TABLE, derivation.kind());
        assertEquals("table:t1.1:CSV@1.3", derivation.unitId());
        assertEquals(1, derivation.page());
        assertEquals("text/csv", store.getMetadata(ref, OWNER).mimeType());
        String csv = new String(store.load(ref, OWNER), StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("R3C1,R3C2,R3C3,R3C4\r\n"), csv);
        assertEquals(3, csv.split("\r\n").length);

        UnitBlocks again = read(tables(TableFormat.MARKDOWN, 2));
        assertEquals(ref, again.tableRefs().get("t1.1"));
        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.TABLE).size(), "found again, not stored twice");
    }

    @Test
    @DisplayName("a table the store refuses (per-source cap) stays inline, with an error naming the cap")
    void refusedStaysInline() throws Exception {
        open(RenderFixtures.ruledTable());
        doThrow(new AttachmentDerivedCapException("max-per-source", "full")).when(store).storeDerived(any(), anyString(), anyString(),
                any(Derivation.class), eq(OWNER));
        UnitBlocks read = read(tables(TableFormat.MARKDOWN, 2));
        assertEquals(1, tableBlocks(read).size());
        assertTrue(read.tableRefs().isEmpty());
        assertEquals(1, read.errors().size(), read.errors().toString());
        assertTrue(read.errors().getFirst().contains("max-per-source"), read.errors().toString());
        assertEquals(1, meters.find(DocumentStructureService.METER_REFUSED).tag("reason", "TABLE_DERIVED_CAP").counter().count());
    }

    @Test
    @DisplayName("the same table id with more rows (a read over more pages) is a different file, not the earlier partial one")
    void sameIdDifferentRowsIsAnotherFile() throws Exception {
        open(RenderFixtures.ruledTable());
        TableBlock partial = new TableBlock(1, 0, 0, "t1.1", List.of(List.of(Cell.of("a")), List.of(Cell.of("b"))), 1f, 1, 1);
        TableBlock joined = new TableBlock(1, 0, 0, "t1.1", List.of(List.of(Cell.of("a")), List.of(Cell.of("b")), List.of(Cell.of("c"))), 1f, 1,
                2);
        var first = service.storeTable(PDF, OWNER, partial, TableText.Format.CSV);
        var second = service.storeTable(PDF, OWNER, joined, TableText.Format.CSV);
        assertTrue(!first.storageRef().equals(second.storageRef()));
        assertTrue(new String(store.load(second.storageRef(), OWNER), StandardCharsets.UTF_8).contains("c"));
        assertEquals(first.storageRef(), service.storeTable(PDF, OWNER, partial, TableText.Format.CSV).storageRef());
    }

    @Test
    @DisplayName("storeTable writes the format asked for, keyed by it; a huge table is cut at the file cap and says so")
    void storeTableFormats() throws Exception {
        open(RenderFixtures.ruledTable());
        TableBlock table = new TableBlock(1, 0, 0, "t1.1", List.of(List.of(new Cell("a", 1, 2)), List.of(Cell.of("b"), Cell.of("c"))), 1f,
                1, 1);
        var json = service.storeTable(PDF, OWNER, table, TableText.Format.JSON);
        assertEquals("application/json", json.mimeType());
        assertEquals("table-t1.1.json", json.fileName());
        assertEquals("table:t1.1:JSON@1.2", store.getDerivation(json.storageRef(), OWNER).orElseThrow().unitId());
        assertTrue(new String(store.load(json.storageRef(), OWNER), StandardCharsets.UTF_8).contains("\"colSpan\":2"));

        List<List<Cell>> rows = new ArrayList<>();
        String big = "x".repeat(2_000);
        for (int r = 0; r < 1_000; r++) {
            rows.add(List.of(Cell.of(big), Cell.of(big), Cell.of(big)));
        }
        var huge = service.storeTable(PDF, OWNER, new TableBlock(1, 0, 0, "t1.2", rows, 1f, 1, 1), TableText.Format.CSV);
        assertTrue(huge.truncated());
        var again = service.storeTable(PDF, OWNER, new TableBlock(1, 0, 0, "t1.2", rows, 1f, 1, 1), TableText.Format.CSV);
        assertEquals(huge.storageRef(), again.storageRef());
        assertTrue(again.truncated(), "a table found again keeps its truncation warning");
        assertTrue(huge.sizeBytes() < DocumentStructureService.MAX_TABLE_FILE_CHARS + 10_000);
    }
}
