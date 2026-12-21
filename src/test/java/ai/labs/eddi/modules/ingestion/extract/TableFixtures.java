/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Generated PDFs with tables, for structural table detection (WP-8.3). All
 * pages are US Letter (612 × 792); y values in the comments are PDF units, from
 * the bottom. {@link RenderFixtures#ruledTable()} is the plain ruled table.
 */
public final class TableFixtures {

    private TableFixtures() {
    }

    @FunctionalInterface
    private interface Body {
        void build(PDDocument document) throws IOException;
    }

    private static byte[] build(Body body) {
        try (PDDocument document = new PDDocument()) {
            body.build(document);
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void text(PDPageContentStream content, float x, float y, float size, String text) throws IOException {
        content.beginText();
        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), size);
        content.newLineAtOffset(x, y);
        content.showText(text);
        content.endText();
    }

    private static void line(PDPageContentStream content, float x0, float y0, float x1, float y1) throws IOException {
        content.moveTo(x0, y0);
        content.lineTo(x1, y1);
    }

    /**
     * A ruled table, rows given top to bottom, every rule drawn; cells
     * {@code cellWidth} × {@code cellHeight}, its top-left at ({@code x},
     * {@code top}).
     */
    private static void grid(PDPageContentStream content, float x, float top, float cellWidth, float cellHeight, String[][] rows)
            throws IOException {
        int columns = rows[0].length;
        content.setLineWidth(0.75f);
        for (int r = 0; r <= rows.length; r++) {
            line(content, x, top - r * cellHeight, x + columns * cellWidth, top - r * cellHeight);
        }
        for (int c = 0; c <= columns; c++) {
            line(content, x + c * cellWidth, top, x + c * cellWidth, top - rows.length * cellHeight);
        }
        content.stroke();
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < columns; c++) {
                text(content, x + c * cellWidth + 5, top - (r + 1) * cellHeight + 7, 9, rows[r][c]);
            }
        }
    }

    /**
     * One page: a heading line, then a 3 × 3 ruled table whose top-left cell spans
     * two columns ("Region" over columns 1–2) and whose first column's last two
     * rows are one cell ("North"), then a line of text.
     *
     * <pre>
     * | Region          | Total |
     * | North | Q1      | 10    |
     * |       | Q2      | 20    |
     * </pre>
     */
    public static byte[] mergedCells() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 12, "Sales by region follow.");
                float x = 100;
                float top = 650;
                float w = 100;
                float h = 30;
                content.setLineWidth(0.75f);
                // horizontal rules: top, below row 1 (full), below row 2 (columns 2-3 only),
                // bottom
                line(content, x, top, x + 3 * w, top);
                line(content, x, top - h, x + 3 * w, top - h);
                line(content, x + w, top - 2 * h, x + 3 * w, top - 2 * h);
                line(content, x, top - 3 * h, x + 3 * w, top - 3 * h);
                // vertical rules: left, between 1-2 (rows 2-3 only), between 2-3 (full), right
                line(content, x, top, x, top - 3 * h);
                line(content, x + w, top - h, x + w, top - 3 * h);
                line(content, x + 2 * w, top, x + 2 * w, top - 3 * h);
                line(content, x + 3 * w, top, x + 3 * w, top - 3 * h);
                content.stroke();
                text(content, x + 5, top - h + 10, 9, "Region");
                text(content, x + 2 * w + 5, top - h + 10, 9, "Total");
                text(content, x + 5, top - 2 * h - 5, 9, "North");
                text(content, x + w + 5, top - 2 * h + 10, 9, "Q1");
                text(content, x + 2 * w + 5, top - 2 * h + 10, 9, "10");
                text(content, x + w + 5, top - 3 * h + 10, 9, "Q2");
                text(content, x + 2 * w + 5, top - 3 * h + 10, 9, "20");
                text(content, 72, 500, 12, "The text after the table.");
            }
        });
    }

    /**
     * One page: a paragraph, then an unruled table of 4 rows × 3 columns (columns
     * at x 72, 220, 360; 16 points apart), then a paragraph.
     */
    public static byte[] unruled() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 11, "The fleet as of this year is listed below.");
                String[][] rows = {{"Vessel", "Built", "Tonnage"}, {"Aurora", "1998", "12000"}, {"Borealis", "2004", "15500"},
                        {"Cygnus", "2011", "9800"}};
                for (int r = 0; r < rows.length; r++) {
                    float y = 680 - r * 16;
                    text(content, 72, y, 10, rows[r][0]);
                    text(content, 220, y, 10, rows[r][1]);
                    text(content, 360, y, 10, rows[r][2]);
                }
                text(content, 72, 560, 11, "These figures are rounded to the nearest hundred.");
            }
        });
    }

    /**
     * One page of prose in two columns (each line about 45 characters), which is
     * not a table.
     */
    public static byte[] proseInColumns() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                for (int r = 0; r < 12; r++) {
                    float y = 700 - r * 14;
                    text(content, 72, y, 10, "The quick brown fox jumps over the dog " + r + ".");
                    text(content, 320, y, 10, "A second column of running prose, line " + r + ".");
                }
            }
        });
    }

    /**
     * Two pages. Page 1: a line of text, then a ruled table (Item / Qty / Price,
     * then rows A1..A6) reaching down to the page's foot. Page 2: the same columns
     * at the top, the header row repeated, rows B1..B3; then a line of text.
     */
    public static byte[] acrossPages() {
        return build(document -> {
            String[] header = {"Item", "Qty", "Price"};
            var first = new PDPage(PDRectangle.LETTER);
            document.addPage(first);
            try (var content = new PDPageContentStream(document, first)) {
                text(content, 72, 720, 12, "The order lines are listed below.");
                String[][] rows = new String[7][];
                rows[0] = header;
                for (int i = 1; i <= 6; i++) {
                    rows[i] = new String[]{"A" + i, String.valueOf(i), i + ".00"};
                }
                // 7 rows of 60 points: from y 500 down to 80, the foot of the page
                grid(content, 100, 500, 120, 60, rows);
            }
            var second = new PDPage(PDRectangle.LETTER);
            document.addPage(second);
            try (var content = new PDPageContentStream(document, second)) {
                String[][] rows = new String[4][];
                rows[0] = header;
                for (int i = 1; i <= 3; i++) {
                    rows[i] = new String[]{"B" + i, String.valueOf(10 + i), (10 + i) + ".00"};
                }
                grid(content, 100, 760, 120, 30, rows);
                text(content, 72, 560, 12, "That is the whole order.");
            }
        });
    }

    /**
     * One page: a table of 4 columns × 5 rows ruled open-sided — horizontal rules
     * across all four columns, vertical rules only between the columns, none at the
     * outer edges — on a compact 16-point row pitch; then a line of text.
     */
    public static byte[] openSided() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 12, "An open-sided table follows.");
                float x = 80;
                float top = 680;
                float w = 110;
                float h = 16;
                int rows = 5;
                content.setLineWidth(0.5f);
                for (int r = 0; r <= rows; r++) {
                    line(content, x, top - r * h, x + 4 * w, top - r * h);
                }
                for (int c = 1; c < 4; c++) {
                    line(content, x + c * w, top, x + c * w, top - rows * h);
                }
                content.stroke();
                String[][] labels = labels(rows, 4);
                for (int r = 0; r < rows; r++) {
                    for (int c = 0; c < 4; c++) {
                        text(content, x + c * w + 4, top - (r + 1) * h + 4, 9, labels[r][c]);
                    }
                }
                text(content, 72, 560, 12, "The text after it.");
            }
        });
    }

    /**
     * Two pages. Page 1: a ruled grid of 40 rows × 10 columns, only its first
     * column filled ("r1".."r40"). Page 2: one line of text.
     */
    public static byte[] sparseGridThenText() {
        return build(document -> {
            var first = new PDPage(PDRectangle.LETTER);
            document.addPage(first);
            try (var content = new PDPageContentStream(document, first)) {
                float w = 50;
                float h = 16;
                content.setLineWidth(0.5f);
                for (int r = 0; r <= 40; r++) {
                    line(content, 40, 760 - r * h, 40 + 10 * w, 760 - r * h);
                }
                for (int c = 0; c <= 10; c++) {
                    line(content, 40 + c * w, 760, 40 + c * w, 760 - 40 * h);
                }
                content.stroke();
                for (int r = 0; r < 40; r++) {
                    text(content, 44, 760 - (r + 1) * h + 4, 8, "r" + (r + 1));
                }
            }
            var second = new PDPage(PDRectangle.LETTER);
            document.addPage(second);
            try (var content = new PDPageContentStream(document, second)) {
                text(content, 72, 720, 12, "Second page text.");
            }
        });
    }

    /**
     * Two pages, each with the same 3-column grid: on page 1 in the middle of the
     * page (nothing below it), on page 2 at the very top. Two tables, not one.
     */
    public static byte[] midPageThenTop() {
        return build(document -> {
            String[][] rows = {{"Item", "Qty", "Price"}, {"A1", "1", "1.00"}, {"A2", "2", "2.00"}};
            var first = new PDPage(PDRectangle.LETTER);
            document.addPage(first);
            try (var content = new PDPageContentStream(document, first)) {
                text(content, 72, 720, 12, "A short table.");
                grid(content, 100, 600, 120, 30, rows);
            }
            var second = new PDPage(PDRectangle.LETTER);
            document.addPage(second);
            try (var content = new PDPageContentStream(document, second)) {
                grid(content, 100, 760, 120, 30, rows);
                text(content, 72, 560, 12, "Another table, a separate one.");
            }
        });
    }

    /**
     * One page with a ruled 3 × 2 table and a long sentence written across its
     * column rule in the second row: the grid is not sure of its cells.
     */
    public static byte[] textOverRules() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 12, "A grid with text over its rules.");
                float x = 100;
                float top = 650;
                float w = 120;
                float h = 30;
                content.setLineWidth(0.75f);
                for (int r = 0; r <= 3; r++) {
                    line(content, x, top - r * h, x + 2 * w, top - r * h);
                }
                for (int c = 0; c <= 2; c++) {
                    line(content, x + c * w, top, x + c * w, top - 3 * h);
                }
                content.stroke();
                text(content, x + 5, top - h + 10, 9, "Key");
                text(content, x + w + 5, top - h + 10, 9, "Value");
                text(content, x + 5, top - 2 * h + 10, 9, "This sentence runs straight across the column rule");
                text(content, x + 5, top - 3 * h + 10, 9, "Last");
                text(content, x + w + 5, top - 3 * h + 10, 9, "row");
            }
        });
    }

    /** A grid's text, rows top to bottom: {@code R<row>C<col>}, 1-based. */
    public static String[][] labels(int rows, int columns) {
        String[][] out = new String[rows][columns];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                out[r][c] = "R" + (r + 1) + "C" + (c + 1);
            }
        }
        return out;
    }

    /**
     * One page with a ruled table of {@code rows} × {@code columns} small cells.
     */
    public static byte[] bigGrid(int rows, int columns) {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                float w = Math.min(60, 540f / columns);
                float h = Math.min(20, 700f / rows);
                content.setLineWidth(0.5f);
                for (int r = 0; r <= rows; r++) {
                    line(content, 36, 760 - r * h, 36 + columns * w, 760 - r * h);
                }
                for (int c = 0; c <= columns; c++) {
                    line(content, 36 + c * w, 760, 36 + c * w, 760 - rows * h);
                }
                content.stroke();
                for (int r = 0; r < rows; r++) {
                    for (int c = 0; c < columns; c++) {
                        text(content, 36 + c * w + 1, 760 - (r + 1) * h + 2, Math.min(6, h - 2), "x");
                    }
                }
            }
        });
    }
}
