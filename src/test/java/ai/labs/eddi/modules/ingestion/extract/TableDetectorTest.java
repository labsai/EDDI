/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.RuledRegionFinder.Grid;
import ai.labs.eddi.modules.ingestion.extract.RuledRegionFinder.Rule;
import ai.labs.eddi.modules.ingestion.extract.TableDetector.Detected;
import ai.labs.eddi.modules.ingestion.extract.TableDetector.Glyph;
import ai.labs.eddi.modules.ingestion.extract.TableDetector.Limits;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TableDetector: lattice and stream tables from positions, with confidence and bounds")
class TableDetectorTest {

    /** Glyphs spelling {@code text} from (x, baseline), 5 points per character. */
    private static List<Glyph> word(String text, float x, float baseline) {
        List<Glyph> glyphs = new ArrayList<>();
        for (int i = 0; i < text.length(); i++) {
            glyphs.add(new Glyph(String.valueOf(text.charAt(i)), x + i * 5, x + i * 5 + 4.5f, baseline - 8, baseline));
        }
        return glyphs;
    }

    /** A full grid: rows × columns cells of w × h from (0, 0), every rule drawn. */
    private static Grid fullGrid(int rows, int columns, float w, float h) {
        List<Rule> horizontal = new ArrayList<>();
        List<Rule> vertical = new ArrayList<>();
        for (int r = 0; r <= rows; r++) {
            horizontal.add(new Rule(r * h, 0, columns * w));
        }
        for (int c = 0; c <= columns; c++) {
            vertical.add(new Rule(c * w, 0, rows * h));
        }
        return new Grid(0, 0, columns * w, rows * h, horizontal, vertical);
    }

    private static List<Glyph> labels(int rows, int columns, float w, float h) {
        List<Glyph> glyphs = new ArrayList<>();
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                glyphs.addAll(word("R" + (r + 1) + "C" + (c + 1), c * w + 4, r * h + h - 6));
            }
        }
        return glyphs;
    }

    private static List<String> texts(List<Cell> row) {
        return row.stream().map(Cell::text).toList();
    }

    @Nested
    @DisplayName("lattice")
    class Lattice {

        @Test
        @DisplayName("every glyph goes to the cell its centre is in; a whole grid is fully sure")
        void fullGrid() {
            Detected table = TableDetector.lattice(TableDetectorTest.fullGrid(3, 2, 80, 20), labels(3, 2, 80, 20), 612, 792, Limits.DEFAULTS);
            assertNotNull(table);
            assertEquals(3, table.rows().size());
            assertEquals(2, table.columns());
            assertEquals(List.of("R1C1", "R1C2"), texts(table.rows().get(0)));
            assertEquals(List.of("R3C1", "R3C2"), texts(table.rows().get(2)));
            assertEquals(1f, table.confidence());
            assertTrue(table.ruled());
        }

        @Test
        @DisplayName("a missing rule merges cells: a column span in the top row, a row span in the first column")
        void mergedCells() {
            // 3 x 3 of 50 x 20. Top row: no rule between columns 0 and 1; column 0: no rule
            // between rows 1 and 2.
            List<Rule> horizontal = List.of(new Rule(0, 0, 150), new Rule(20, 0, 150), new Rule(40, 50, 150), new Rule(60, 0, 150));
            List<Rule> vertical = List.of(new Rule(0, 0, 60), new Rule(50, 20, 60), new Rule(100, 0, 60), new Rule(150, 0, 60));
            List<Glyph> glyphs = new ArrayList<>();
            glyphs.addAll(word("Head", 20, 14));
            glyphs.addAll(word("T", 110, 14));
            glyphs.addAll(word("N", 10, 40));
            glyphs.addAll(word("a", 60, 34));
            glyphs.addAll(word("1", 110, 34));
            glyphs.addAll(word("b", 60, 54));
            glyphs.addAll(word("2", 110, 54));
            Detected table = TableDetector.lattice(new Grid(0, 0, 150, 60, horizontal, vertical), glyphs, 612, 792, Limits.DEFAULTS);
            assertNotNull(table);
            assertEquals(new Cell("Head", 1, 2), table.rows().get(0).get(0));
            assertEquals("T", table.rows().get(0).get(1).text());
            assertEquals(new Cell("N", 2, 1), table.rows().get(1).get(0));
            assertEquals(List.of("a", "1"), texts(table.rows().get(1)).subList(1, 3));
            assertEquals(List.of("b", "2"), texts(table.rows().get(2)));
            assertEquals(1f, table.confidence());
        }

        @Test
        @DisplayName("glyphs written across a column rule make the grid unsure")
        void straddling() {
            List<Glyph> glyphs = new ArrayList<>(labels(2, 2, 80, 20));
            glyphs.addAll(word("acrosstheruleandbeyond", 40, 34)); // row 2 again, over x = 80
            Detected table = TableDetector.lattice(TableDetectorTest.fullGrid(2, 2, 80, 20), glyphs, 612, 792, Limits.DEFAULTS);
            assertNotNull(table);
            assertTrue(table.confidence() < 1f, "confidence " + table.confidence());
        }

        @Test
        @DisplayName("a grid with no text inside is no table")
        void empty() {
            assertNull(TableDetector.lattice(TableDetectorTest.fullGrid(2, 2, 80, 20), List.of(), 612, 792, Limits.DEFAULTS));
        }

        @Test
        @DisplayName("more columns, rows or cells than the limits allow: no table")
        void overLimits() {
            var limits = new Limits(10, 5, 30, 100);
            assertNull(TableDetector.lattice(TableDetectorTest.fullGrid(2, 6, 10, 10), labels(2, 6, 10, 10), 612, 792, limits));
            assertNull(TableDetector.lattice(TableDetectorTest.fullGrid(11, 2, 40, 10), labels(11, 2, 40, 10), 612, 792, limits));
            assertNull(TableDetector.lattice(TableDetectorTest.fullGrid(8, 4, 40, 10), labels(8, 4, 40, 10), 612, 792, limits));
            assertNotNull(TableDetector.lattice(TableDetectorTest.fullGrid(5, 5, 40, 10), labels(5, 5, 40, 10), 612, 792, limits));
        }

        @Test
        @DisplayName("a single boxed row is less sure than a table")
        void singleRow() {
            Detected table = TableDetector.lattice(TableDetectorTest.fullGrid(1, 3, 80, 20), labels(1, 3, 80, 20), 612, 792, Limits.DEFAULTS);
            assertNotNull(table);
            assertTrue(table.confidence() <= 0.7f, "confidence " + table.confidence());
        }

        @Test
        @DisplayName("a cell is cut at maxCellChars, marked with an ellipsis")
        void cellCap() {
            String text = "x".repeat(50);
            List<Glyph> glyphs = new ArrayList<>();
            for (int i = 0; i < text.length(); i++) {
                glyphs.add(new Glyph("x", 2 + i * 1.5f, 3 + i * 1.5f, 4, 12));
            }
            glyphs.addAll(word("b", 110, 14));
            Detected table = TableDetector.lattice(TableDetectorTest.fullGrid(1, 2, 100, 20), glyphs, 612, 792, new Limits(10, 10, 100, 10));
            assertNotNull(table);
            assertEquals("x".repeat(10) + "…", table.rows().getFirst().getFirst().text());
        }

        @Test
        @DisplayName("boundaries within the tolerance are one")
        void boundaries() {
            float[] at = TableDetector.boundaries(List.of(new Rule(10, 0, 1), new Rule(11, 0, 1), new Rule(30, 0, 1)));
            assertEquals(2, at.length);
            assertEquals(10.5f, at[0]);
            assertEquals(30f, at[1]);
        }
    }

    @Nested
    @DisplayName("stream")
    class Stream {

        private List<Glyph> rows(String[][] rows, float[] columns, float firstBaseline, float step) {
            List<Glyph> glyphs = new ArrayList<>();
            for (int r = 0; r < rows.length; r++) {
                for (int c = 0; c < rows[r].length; c++) {
                    glyphs.addAll(word(rows[r][c], columns[c], firstBaseline + r * step));
                }
            }
            return glyphs;
        }

        @Test
        @DisplayName("aligned rows with wide gaps are a table, never fully sure")
        void aligned() {
            String[][] data = {{"Vessel", "Built", "Tons"}, {"Aurora", "1998", "12000"}, {"Borealis", "2004", "15500"},
                    {"Cygnus", "2011", "9800"}};
            List<Detected> found = TableDetector.stream(rows(data, new float[]{72, 220, 360}, 100, 14), List.of(), 612, 792, Limits.DEFAULTS);
            assertEquals(1, found.size());
            Detected table = found.getFirst();
            assertEquals(3, table.columns());
            assertEquals(4, table.rows().size());
            assertEquals(List.of("Borealis", "2004", "15500"), texts(table.rows().get(2)));
            assertEquals(TableDetector.STREAM_MAX_CONFIDENCE, table.confidence(), 1e-6);
        }

        @Test
        @DisplayName("two such rows are not enough")
        void tooFewRows() {
            String[][] data = {{"a", "b"}, {"c", "d"}};
            assertTrue(TableDetector.stream(rows(data, new float[]{72, 220}, 100, 14), List.of(), 612, 792, Limits.DEFAULTS).isEmpty());
        }

        @Test
        @DisplayName("prose in two columns is no table")
        void prose() {
            String[][] data = new String[6][];
            for (int i = 0; i < 6; i++) {
                data[i] = new String[]{"the quick brown fox jumps over the lazy dog " + i, "a second column of running prose goes here " + i};
            }
            assertTrue(TableDetector.stream(rows(data, new float[]{20, 320}, 100, 14), List.of(), 1000, 792, Limits.DEFAULTS).isEmpty());
        }

        @Test
        @DisplayName("glyphs inside a ruled table are not looked at again")
        void skipsRuled() {
            String[][] data = {{"a", "b"}, {"c", "d"}, {"e", "f"}};
            List<Glyph> glyphs = rows(data, new float[]{72, 220}, 100, 14);
            // the whole cluster of a ruled region's strokes, wider than its vertical rules
            Grid ruled = new Grid(0, 0, 600, 200, List.of(new Rule(0, 0, 600), new Rule(200, 0, 600)),
                    List.of(new Rule(150, 0, 200), new Rule(300, 0, 200)));
            assertTrue(TableDetector.stream(glyphs, List.of(ruled), 612, 792, Limits.DEFAULTS).isEmpty());
            assertEquals(1, TableDetector.stream(glyphs, List.of(), 612, 792, Limits.DEFAULTS).size());
        }
    }

    @Test
    @DisplayName("cell text: lines joined by a space, control characters removed")
    void cellText() {
        List<Glyph> glyphs = new ArrayList<>(word("two", 0, 20));
        glyphs.addAll(word("one", 0, 10));
        glyphs.add(new Glyph("\u0007", 20, 21, 2, 10));
        assertEquals("one two", TableDetector.cellText(glyphs, 100));
    }
}
