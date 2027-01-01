/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.ForwardBudget;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.UnitHeader;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Capabilities;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-8.3: tables in a part's message, in the task's format, with the inline row
 * cap.
 */
@DisplayName("DocumentContentAssembler — tables")
class DocumentContentAssemblerTablesTest {

    private static final UnitHeader HEADER = new UnitHeader("report.pdf", "u2", 3, 4, null);
    private static final Capabilities BLIND = new Capabilities(true, false);

    private static ForwardBudget budget() {
        return new ForwardBudget(10L << 20, 20L << 20, new long[1], 0, 20);
    }

    private static TableBlock table(int rows) {
        List<List<Cell>> out = new ArrayList<>();
        out.add(List.of(Cell.of("Region"), Cell.of("Revenue")));
        for (int r = 1; r < rows; r++) {
            out.add(List.of(Cell.of("R" + r), Cell.of(String.valueOf(r * 10))));
        }
        return new TableBlock(3, 200, 1, "t3.1", out, 1f, 3, 3);
    }

    private static String text(List<Content> contents) {
        StringBuilder all = new StringBuilder();
        for (Content c : contents) {
            all.append(((TextContent) c).text()).append('\n');
        }
        return all.toString();
    }

    private static List<Block> part(TableBlock table) {
        return List.of(new TextBlock(3, 10, 0, "Before the table", false), table, new TextBlock(3, 400, 2, "After the table", false));
    }

    @Test
    @DisplayName("a table is announced and written as Markdown by default, in reading order, inside the data fence")
    void markdownInOrder() {
        var meters = new SimpleMeterRegistry();
        String out = text(new DocumentContentAssembler(meters).assemble(part(table(3)), HEADER, BLIND, budget(), null));
        int before = out.indexOf("Before the table");
        int at = out.indexOf("[Table t3.1 p.3, 3 rows × 2 columns, MARKDOWN]\n| Region | Revenue |\n| --- | --- |\n| R1 | 10 |");
        int after = out.indexOf("After the table");
        assertTrue(before >= 0 && at > before && after > at, out);
        assertEquals(1, meters.find(DocumentContentAssembler.METER_BLOCKS).tag("type", "TABLE").counter().count());
    }

    @Test
    @DisplayName("the task's format is used: CSV")
    void csv() {
        var tables = new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.CSV, 60);
        String out = text(new DocumentContentAssembler(null, tables, Set.of()).assemble(part(table(3)), HEADER, BLIND, budget(), null));
        assertTrue(out.contains("CSV]\nRegion,Revenue\r\nR1,10\r\nR2,20"), out);
    }

    @Test
    @DisplayName("past maxInlineRows only the first rows are shown; the stored file is mentioned only when it exists")
    void inlineCap() {
        var tables = new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.MARKDOWN, 5);
        String stored = text(new DocumentContentAssembler(null, tables, Set.of("t3.1")).assemble(part(table(100)), HEADER, BLIND, budget(), null));
        assertTrue(stored.contains("[Only the first 5 of 100 rows are shown. The whole table is stored"), stored);
        assertFalse(stored.contains("| R5 |"), stored);
        assertTrue(stored.contains("| R4 |"), stored);
        String notStored = text(new DocumentContentAssembler(null, tables, Set.of()).assemble(part(table(100)), HEADER, BLIND, budget(), null));
        assertTrue(notStored.contains("[Only the first 5 of 100 rows are shown.]"), notStored);
    }

    @Test
    @DisplayName("merged cells are said to be merged unless the format is JSON")
    void mergedNote() {
        var spanning = new TableBlock(3, 200, 1, "t3.1", List.of(List.of(new Cell("A", 1, 2)), List.of(Cell.of("b"), Cell.of("c"))), 1f, 3, 3);
        String md = text(new DocumentContentAssembler(null).assemble(part(spanning), HEADER, BLIND, budget(), null));
        assertTrue(md.contains("merged cells"), md);
        var json = new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.JSON, 60);
        String js = text(new DocumentContentAssembler(null, json, Set.of()).assemble(part(spanning), HEADER, BLIND, budget(), null));
        assertFalse(js.contains("merged cells"), js);
        assertTrue(js.contains("\"colSpan\":2"), js);
    }

    @Test
    @DisplayName("a page with only a table is not taken for a scan")
    void tableIsText() {
        assertTrue(DocumentContentAssembler.scannedPages(List.of(table(3))).isEmpty());
    }
}
