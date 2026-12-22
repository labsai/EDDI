/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.apache.pdfbox.Loader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PdfStructureExtractor.blocks with tables: grids, merged cells, unruled tables, joins, the confidence gate")
class PdfStructureExtractorTablesTest {

    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    private static final BlockOptions.Tables TABLES = BlockOptions.Tables.defaults(0.7f, false);

    private List<Block> read(byte[] pdf, int pages, BlockOptions options) {
        return extractor.blocks(pdf, unit(pages), options, ExtractionLimits.defaults());
    }

    private static DocumentUnit unit(int pages) {
        return new DocumentUnit(null, null, 1, null, 1, pages, 0, 0, 0, 0);
    }

    private static List<TableBlock> tables(List<Block> blocks) {
        return blocks.stream().filter(TableBlock.class::isInstance).map(TableBlock.class::cast).toList();
    }

    private static String text(List<Block> blocks) {
        return blocks.stream().filter(TextBlock.class::isInstance).map(b -> ((TextBlock) b).text()).collect(Collectors.joining("\n"));
    }

    private static List<String> row(TableBlock table, int index) {
        return table.rows().get(index).stream().map(Cell::text).toList();
    }

    /** Takes nothing; every rendering is a placeholder ("unavailable"). */
    private static final class NoSink implements ImageSink {
        @Override
        public Kept accept(ExtractedImage image) {
            return Kept.refused("test");
        }
    }

    private static BlockOptions.Renders tableRenders() {
        return new BlockOptions.Renders(BlockOptions.Pages.NONE, true, 72, 1568, 40_000_000, 30, Duration.ofSeconds(30), "off in this test",
                new NoSink());
    }

    private static long placeholders(List<Block> blocks) {
        return blocks.stream().filter(TextBlock.class::isInstance).map(b -> ((TextBlock) b).text()).filter(t -> t.startsWith("[Image on page "))
                .count();
    }

    @Test
    @DisplayName("a ruled table becomes one TableBlock in reading order; its text leaves the text flow, the text around it stays")
    void ruledTable() {
        List<Block> blocks = read(RenderFixtures.ruledTable(), 1, BlockOptions.of(null, null, TABLES));
        List<TableBlock> tables = tables(blocks);
        assertEquals(1, tables.size(), blocks.toString());
        TableBlock table = tables.getFirst();
        assertEquals("t1.1", table.tableId());
        assertEquals(3, table.rows().size());
        // RenderFixtures draws row 1 at the bottom: the top row reads R3
        assertEquals(List.of("R3C1", "R3C2", "R3C3", "R3C4"), row(table, 0));
        assertEquals(List.of("R1C1", "R1C2", "R1C3", "R1C4"), row(table, 2));
        assertEquals(1f, table.confidence());
        String text = text(blocks);
        assertFalse(text.contains("R2C3"), text);
        assertTrue(text.contains("Table 2: Results"), text);
        assertTrue(text.contains("The text after the table."), text);
        // order: caption, table, the text after
        int caption = indexOf(blocks, "Table 2: Results");
        int after = indexOf(blocks, "The text after the table.");
        int at = blocks.indexOf(table);
        assertTrue(caption < at && at < after, blocks.toString());
    }

    private static int indexOf(List<Block> blocks, String text) {
        for (int i = 0; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof TextBlock t && t.text().contains(text)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @DisplayName("without the tables option nothing changes: the table's text flows as text (phase 2b)")
    void offByDefault() {
        List<Block> blocks = read(RenderFixtures.ruledTable(), 1, BlockOptions.textOnly());
        assertTrue(tables(blocks).isEmpty());
        assertTrue(text(blocks).contains("R2C3"));
    }

    @Test
    @DisplayName("merged cells keep their spans")
    void mergedCells() {
        TableBlock table = tables(read(TableFixtures.mergedCells(), 1, BlockOptions.of(null, null, TABLES))).getFirst();
        assertEquals(new Cell("Region", 1, 2), table.rows().get(0).get(0));
        assertEquals("Total", table.rows().get(0).get(1).text());
        assertEquals(new Cell("North", 2, 1), table.rows().get(1).get(0));
        assertEquals(List.of("Q2", "20"), row(table, 2));
    }

    @Test
    @DisplayName("an unruled table is found from alignment, with a confidence below a ruled one")
    void unruled() {
        List<Block> blocks = read(TableFixtures.unruled(), 1, BlockOptions.of(null, null, TABLES));
        List<TableBlock> tables = tables(blocks);
        assertEquals(1, tables.size(), blocks.toString());
        TableBlock table = tables.getFirst();
        assertEquals(List.of("Vessel", "Built", "Tonnage"), row(table, 0));
        assertEquals(List.of("Cygnus", "2011", "9800"), row(table, 3));
        assertTrue(table.confidence() < 1f);
        String text = text(blocks);
        assertTrue(text.contains("The fleet as of this year is listed below."), text);
        assertTrue(text.contains("These figures are rounded"), text);
        assertFalse(text.contains("Borealis"), text);
    }

    @Test
    @DisplayName("prose set in two columns is not a table")
    void prose() {
        assertTrue(tables(read(TableFixtures.proseInColumns(), 1, BlockOptions.of(null, null, TABLES))).isEmpty());
    }

    @Test
    @DisplayName("a table continued on the next page is one table, its repeated header dropped")
    void acrossPages() {
        List<Block> blocks = read(TableFixtures.acrossPages(), 2, BlockOptions.of(null, null, TABLES));
        List<TableBlock> tables = tables(blocks);
        assertEquals(1, tables.size(), blocks.toString());
        TableBlock table = tables.getFirst();
        assertEquals("t1.1", table.tableId());
        assertEquals(1, table.firstPage());
        assertEquals(2, table.lastPage());
        assertEquals(10, table.rows().size(), table.rows().toString());
        assertEquals(List.of("Item", "Qty", "Price"), row(table, 0));
        assertEquals(List.of("A6", "6", "6.00"), row(table, 6));
        assertEquals(List.of("B1", "11", "11.00"), row(table, 7));
        assertTrue(text(blocks).contains("That is the whole order."));
    }

    @Test
    @DisplayName("a table that ends mid-page does not continue into a table at the top of the next page")
    void noJoinFromMidPage() {
        List<TableBlock> tables = tables(read(TableFixtures.midPageThenTop(), 2, BlockOptions.of(null, null, TABLES)));
        assertEquals(List.of("t1.1", "t2.1"), tables.stream().map(TableBlock::tableId).toList());
        assertEquals(1, tables.getFirst().lastPage());
    }

    @Test
    @DisplayName("read a page at a time from a file, the join carries across windows")
    void acrossWindows(@TempDir Path dir) throws Exception {
        Path file = PdfFixtures.writeTo(dir.resolve("order.pdf"), TableFixtures.acrossPages());
        var reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
        List<Block> blocks = extractor.blocks(file, unit(2), BlockOptions.of(null, null, TABLES), ExtractionLimits.defaults(), reading, 1);
        List<TableBlock> tables = tables(blocks);
        assertEquals(1, tables.size(), blocks.toString());
        assertEquals(10, tables.getFirst().rows().size());
    }

    @Test
    @DisplayName("below the confidence threshold: no grid, the text stays, and the region's rendering goes beside it")
    void belowThreshold() {
        BlockOptions.Tables strict = BlockOptions.Tables.defaults(1f, true);
        List<Block> blocks = read(TableFixtures.textOverRules(), 1, BlockOptions.of(null, tableRenders(), strict));
        assertTrue(tables(blocks).isEmpty(), blocks.toString());
        assertTrue(text(blocks).contains("Value"));
        assertEquals(1, placeholders(blocks), "the region would be rendered: " + blocks);
    }

    @Test
    @DisplayName("text across a column rule makes the grid unsure at the default threshold: never a wrong grid")
    void textOverRules() {
        List<Block> blocks = read(TableFixtures.textOverRules(), 1, BlockOptions.of(null, null, TABLES));
        assertTrue(tables(blocks).isEmpty(), blocks.toString());
        assertTrue(text(blocks).contains("straight across"));
    }

    @Test
    @DisplayName("LOW_CONFIDENCE renders no region beside a sure table; ALWAYS still does")
    void renderOnlyUnsure() {
        List<Block> onlyUnsure = read(RenderFixtures.ruledTable(), 1,
                BlockOptions.of(null, tableRenders(), BlockOptions.Tables.defaults(0.7f, true)));
        assertEquals(1, tables(onlyUnsure).size());
        assertEquals(0, placeholders(onlyUnsure), onlyUnsure.toString());
        List<Block> always = read(RenderFixtures.ruledTable(), 1, BlockOptions.of(null, tableRenders(), TABLES));
        assertEquals(1, tables(always).size());
        assertEquals(1, placeholders(always), always.toString());
    }

    @Test
    @DisplayName("tables count toward the read's character cap")
    void characterCap() {
        List<Block> blocks = extractor.blocks(RenderFixtures.tablesOnEveryPage(5), unit(5), BlockOptions.of(null, null, TABLES),
                ExtractionLimits.defaults().withMaxCharacters(60));
        assertTrue(blocks.getLast().page() < 5, "the read stops early: " + blocks);
    }

    @Test
    @DisplayName("an open-sided ruled table that is not sure stays text as a whole: no half of it becomes an unruled table")
    void openSided() {
        List<Block> blocks = read(TableFixtures.openSided(), 1, BlockOptions.of(null, null, TABLES));
        assertTrue(tables(blocks).isEmpty(), blocks.toString());
        String text = text(blocks);
        for (String[] row : TableFixtures.labels(5, 4)) {
            for (String label : row) {
                assertTrue(text.contains(label), label + " is lost: " + text);
            }
        }
    }

    @Test
    @DisplayName("no character is lost or added: with tables on, text plus cells hold exactly what the text alone held")
    void conservation() {
        List<byte[]> fixtures = List.of(RenderFixtures.ruledTable(), TableFixtures.mergedCells(), TableFixtures.unruled(),
                TableFixtures.proseInColumns(), TableFixtures.acrossPages(), TableFixtures.textOverRules(), TableFixtures.openSided(),
                TableFixtures.midPageThenTop(), TableFixtures.sparseGridThenText());
        for (int i = 0; i < fixtures.size(); i++) {
            byte[] pdf = fixtures.get(i);
            int pages = pages(pdf);
            long off = visible(read(pdf, pages, BlockOptions.textOnly()));
            long on = visible(read(pdf, pages, BlockOptions.of(null, null, TABLES)));
            // the one intended difference: a continued table's repeated header row is
            // dropped
            long dropped = pdf == fixtures.get(4) ? "ItemQtyPrice".length() : 0;
            assertEquals(off - dropped, on, "fixture " + i);
        }
    }

    private static int pages(byte[] pdf) {
        try (var document = Loader.loadPDF(pdf)) {
            return document.getNumberOfPages();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Visible characters of the text blocks and the table cells; notes left out.
     */
    private static long visible(List<Block> blocks) {
        StringBuilder all = new StringBuilder();
        for (Block block : blocks) {
            if (block instanceof TextBlock t) {
                all.append(t.text());
            } else if (block instanceof TableBlock table) {
                table.rows().forEach(row -> row.forEach(cell -> all.append(cell.text())));
            }
        }
        return all.chars().filter(ch -> !Character.isWhitespace(ch) && !Character.isISOControl(ch)).count();
    }

    @Test
    @DisplayName("empty cells count toward the character cap too: a large sparse grid stops the read")
    void sparseGridCharged() {
        List<Block> blocks = extractor.blocks(TableFixtures.sparseGridThenText(), unit(2), BlockOptions.of(null, null, TABLES),
                ExtractionLimits.defaults().withMaxCharacters(500));
        assertEquals(1, tables(blocks).size(), blocks.toString());
        assertFalse(text(blocks).contains("Second page text."), blocks.toString());
    }

    @Test
    @DisplayName("a table whose cells would be cut (maxCellChars) stays text: its cells must hold every character its lines held")
    void cutCellStaysText() {
        var tiny = new BlockOptions.Tables(0.7f, false, 1_000, 64, 20_000, 2, 100);
        List<Block> blocks = read(RenderFixtures.ruledTable(), 1, BlockOptions.of(null, null, tiny));
        assertTrue(tables(blocks).isEmpty(), blocks.toString());
        assertTrue(text(blocks).contains("R2C3"), blocks.toString());
    }

    @Test
    @DisplayName("past maxTables per read, tables stay text")
    void maxTables() {
        var two = new BlockOptions.Tables(0.7f, false, 1_000, 64, 20_000, 2_000, 2);
        List<Block> blocks = read(RenderFixtures.tablesOnEveryPage(4), 4, BlockOptions.of(null, null, two));
        assertEquals(2, tables(blocks).size(), blocks.toString());
    }

    @Test
    @DisplayName("a grid with more columns than allowed is no table")
    void tooManyColumns() {
        var narrow = new BlockOptions.Tables(0.7f, false, 1_000, 8, 20_000, 2_000, 100);
        assertTrue(tables(read(TableFixtures.bigGrid(3, 12), 1, BlockOptions.of(null, null, narrow))).isEmpty());
        assertEquals(1, tables(read(TableFixtures.bigGrid(3, 12), 1, BlockOptions.of(null, null, TABLES))).size());
    }
}
