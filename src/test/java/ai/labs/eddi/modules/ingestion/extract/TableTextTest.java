/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.TableText.Format;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TableText: Markdown, CSV and JSON, merged cells, bounds")
class TableTextTest {

    /** | Region (2 cols) | Total | / | North (2 rows) | Q1 | 10 | / | Q2 | 20 | */
    private static TableBlock merged() {
        return new TableBlock(1, 100, 0, "t1.1",
                List.of(List.of(new Cell("Region", 1, 2), Cell.of("Total")), List.of(new Cell("North", 2, 1), Cell.of("Q1"), Cell.of("10")),
                        List.of(Cell.of("Q2"), Cell.of("20"))),
                1f, 1, 1);
    }

    private static TableBlock plain(int rows) {
        List<List<Cell>> out = new ArrayList<>();
        for (int r = 0; r < rows; r++) {
            out.add(List.of(Cell.of("a" + r), Cell.of("b" + r)));
        }
        return new TableBlock(3, 10, 0, "t3.1", out, 1f, 3, 4);
    }

    @Test
    @DisplayName("the grid puts a spanning cell's text in its first slot and leaves the covered slots empty")
    void grid() {
        List<String[]> grid = TableText.grid(merged(), 10);
        assertEquals(3, TableText.width(merged()));
        assertArrayEquals(new String[]{"Region", "", "Total"}, grid.get(0));
        assertArrayEquals(new String[]{"North", "Q1", "10"}, grid.get(1));
        assertArrayEquals(new String[]{"", "Q2", "20"}, grid.get(2));
        assertTrue(TableText.hasSpans(merged()));
        assertFalse(TableText.hasSpans(plain(2)));
    }

    @Test
    @DisplayName("Markdown: the first row is the header; pipes are escaped")
    void markdown() {
        var table = new TableBlock(1, 0, 0, "t1.1", List.of(List.of(Cell.of("a|b"), Cell.of("c")), List.of(Cell.of("1"), Cell.of("2"))), 1f, 1, 1);
        assertEquals("| a\\|b | c |\n| --- | --- |\n| 1 | 2 |", TableText.write(table, Format.MARKDOWN, 10, 10_000));
    }

    @Test
    @DisplayName("CSV: quoted where needed; formulas defused; negative numbers kept")
    void csv() {
        assertEquals("\"a,b\"", TableText.csvField("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", TableText.csvField("say \"hi\""));
        assertEquals("'=SUM(A1:A2)", TableText.csvField("=SUM(A1:A2)"));
        assertEquals("'+1", TableText.csvField("+1"));
        assertEquals("'@cmd", TableText.csvField("@cmd"));
        assertEquals("'-x", TableText.csvField("-x"));
        assertEquals("-5", TableText.csvField("-5"));
        assertEquals("-.5", TableText.csvField("-.5"));
        assertEquals("'-1+1", TableText.csvField("-1+1"));
        assertEquals("\"'-1+SUM(1,1)\"", TableText.csvField("-1+SUM(1,1)"));
        assertEquals("-1.25", TableText.csvField("-1.25"));
        assertEquals("Region,,Total\r\nNorth,Q1,10\r\n,Q2,20\r\n", TableText.write(merged(), Format.CSV, 10, 10_000));
    }

    @Test
    @DisplayName("JSON keeps the spans and the pages")
    void json() throws Exception {
        JsonNode node = new ObjectMapper().readTree(TableText.write(merged(), Format.JSON, 10, 10_000));
        assertEquals("t1.1", node.get("table").asText());
        assertEquals(3, node.get("columns").asInt());
        assertEquals(2, node.get("rows").get(0).get(0).get("colSpan").asInt());
        assertEquals(2, node.get("rows").get(1).get(0).get("rowSpan").asInt());
        assertNull(node.get("rows").get(1).get(1).get("rowSpan"));
        assertNull(node.get("rowsOmitted"));
    }

    @Test
    @DisplayName("rows past maxRows are left out (JSON counts them)")
    void maxRows() throws Exception {
        assertEquals(3, TableText.write(plain(10), Format.CSV, 3, 10_000).split("\r\n").length);
        JsonNode node = new ObjectMapper().readTree(TableText.write(plain(10), Format.JSON, 3, 10_000));
        assertEquals(3, node.get("rows").size());
        assertEquals(7, node.get("rowsOmitted").asInt());
    }

    @Test
    @DisplayName("output stops near maxCharacters")
    void maxCharacters() {
        assertTrue(TableText.write(plain(1000), Format.CSV, Integer.MAX_VALUE, 100).length() < 120);
        assertTrue(TableText.write(plain(1000), Format.MARKDOWN, Integer.MAX_VALUE, 100).length() < 120);
    }

    @Test
    @DisplayName("format names parse case-insensitively; anything else is null")
    void parse() {
        assertEquals(Format.CSV, Format.parse(" csv "));
        assertNull(Format.parse("xlsx"));
        assertNull(Format.parse(null));
    }
}
