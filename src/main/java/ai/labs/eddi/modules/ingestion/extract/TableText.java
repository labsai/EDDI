/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A {@link TableBlock} written out as Markdown, CSV or JSON.
 *
 * <ul>
 * <li><b>Markdown</b> — the first row as the header, written by
 * {@link MarkdownTable}, so pipes are escaped as everywhere else.</li>
 * <li><b>CSV</b> — RFC 4180: every field quoted when it holds a comma, a quote
 * or a line break; a field that a spreadsheet would run as a formula (it starts
 * with {@code =}, {@code +}, {@code @}, a tab, a carriage return, or a
 * {@code -} unless the whole value is a numeric literal such as {@code -5} or
 * {@code -1.25}) is written with a leading apostrophe. A negative number stays
 * a number; {@code -1+1} does not.</li>
 * <li><b>JSON</b> — the only lossless form: each cell keeps its {@code rowSpan}
 * and {@code colSpan}.</li>
 * </ul>
 * Markdown and CSV cannot say that a cell spans several: its text stands in its
 * first slot and the slots it covers are empty.
 *
 * <p>
 * Bounded: at most {@code maxRows} rows (the rest are counted, not written) and
 * {@code maxCharacters} characters of output.
 */
public final class TableText {

    /** How a table is written. */
    public enum Format {
        MARKDOWN("text/markdown", ".md"), CSV("text/csv", ".csv"), JSON("application/json", ".json");

        private final String mimeType;
        private final String extension;

        Format(String mimeType, String extension) {
            this.mimeType = mimeType;
            this.extension = extension;
        }

        public String mimeType() {
            return mimeType;
        }

        public String extension() {
            return extension;
        }

        /** The format a name stands for (case ignored); null for none. */
        public static Format parse(String name) {
            if (name == null || name.isBlank()) {
                return null;
            }
            try {
                return valueOf(name.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private TableText() {
    }

    /**
     * The table laid out on its grid: one string per slot, a spanning cell's text
     * in its first slot and "" in the slots it covers. Rows past {@code maxRows}
     * are left out.
     */
    public static List<String[]> grid(TableBlock table, int maxRows) {
        Objects.requireNonNull(table, "table");
        int rows = Math.min(table.rows().size(), Math.max(0, maxRows));
        int width = width(table);
        List<String[]> grid = new ArrayList<>(rows);
        List<boolean[]> taken = new ArrayList<>(rows);
        for (int r = 0; r < rows; r++) {
            if (grid.size() <= r) {
                grid.add(blank(width));
                taken.add(new boolean[width]);
            }
            int c = 0;
            for (Cell cell : table.rows().get(r)) {
                while (c < width && taken.get(r)[c]) {
                    c++;
                }
                if (c >= width) {
                    break;
                }
                grid.get(r)[c] = cell.text();
                for (int dr = 0; dr < cell.rowSpan() && r + dr < rows; dr++) {
                    while (grid.size() <= r + dr) {
                        grid.add(blank(width));
                        taken.add(new boolean[width]);
                    }
                    for (int dc = 0; dc < cell.colSpan() && c + dc < width; dc++) {
                        taken.get(r + dr)[c + dc] = true;
                    }
                }
                c += cell.colSpan();
            }
        }
        return grid;
    }

    /** Columns of the table's grid: the widest row once spans are laid out. */
    public static int width(TableBlock table) {
        int width = 0;
        // Spans from rows above take slots of the rows below them.
        List<int[]> carried = new ArrayList<>(); // {firstColumn, colSpan, rowsLeft}
        for (List<Cell> row : table.rows()) {
            List<int[]> slots = new ArrayList<>();
            for (int[] span : carried) {
                slots.add(new int[]{span[0], span[0] + span[1]});
            }
            int c = 0;
            List<int[]> next = new ArrayList<>();
            for (int[] span : carried) {
                if (span[2] > 1) {
                    next.add(new int[]{span[0], span[1], span[2] - 1});
                }
            }
            for (Cell cell : row) {
                c = free(slots, c);
                slots.add(new int[]{c, c + cell.colSpan()});
                if (cell.rowSpan() > 1) {
                    next.add(new int[]{c, cell.colSpan(), cell.rowSpan() - 1});
                }
                c += cell.colSpan();
                width = Math.max(width, c);
            }
            for (int[] slot : slots) {
                width = Math.max(width, slot[1]);
            }
            carried = next;
            if (width > 4096) {
                return 4096; // a hostile span; callers cap far lower anyway
            }
        }
        return width;
    }

    private static int free(List<int[]> slots, int c) {
        boolean moved = true;
        while (moved) {
            moved = false;
            for (int[] slot : slots) {
                if (c >= slot[0] && c < slot[1]) {
                    c = slot[1];
                    moved = true;
                }
            }
        }
        return c;
    }

    private static String[] blank(int width) {
        String[] row = new String[width];
        Arrays.fill(row, "");
        return row;
    }

    /** Whether any cell spans more than one slot. */
    public static boolean hasSpans(TableBlock table) {
        return table.rows().stream().flatMap(List::stream).anyMatch(c -> c.rowSpan() > 1 || c.colSpan() > 1);
    }

    /**
     * The table in {@code format}, at most {@code maxRows} rows and about
     * {@code maxCharacters} characters.
     */
    public static String write(TableBlock table, Format format, int maxRows, int maxCharacters) {
        return switch (format == null ? Format.MARKDOWN : format) {
            case MARKDOWN -> markdown(table, maxRows, maxCharacters);
            case CSV -> csv(table, maxRows, maxCharacters);
            case JSON -> json(table, maxRows, maxCharacters);
        };
    }

    static String markdown(TableBlock table, int maxRows, int maxCharacters) {
        List<String[]> grid = grid(table, maxRows);
        if (grid.isEmpty()) {
            return "";
        }
        List<List<String>> rows = new ArrayList<>(grid.size());
        for (String[] row : grid) {
            rows.add(Arrays.asList(row));
        }
        StringBuilder out = new StringBuilder();
        int width = grid.getFirst().length;
        MarkdownTable.append(out, rows, new ExtractionLimits(Math.max(1, maxCharacters), 1, Math.max(1, maxRows), Math.max(1, width), 1));
        return out.toString().stripTrailing();
    }

    static String csv(TableBlock table, int maxRows, int maxCharacters) {
        StringBuilder out = new StringBuilder();
        for (String[] row : grid(table, maxRows)) {
            if (out.length() >= maxCharacters) {
                break;
            }
            for (int c = 0; c < row.length; c++) {
                if (c > 0) {
                    out.append(',');
                }
                out.append(csvField(row[c]));
            }
            out.append("\r\n");
        }
        return out.toString();
    }

    /** One CSV field, quoted when needed and defused as a formula. */
    static String csvField(String raw) {
        String text = raw == null ? "" : raw;
        if (!text.isEmpty() && formulaLike(text)) {
            text = "'" + text;
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    private static final Pattern NEGATIVE_NUMBER = Pattern.compile("-(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)");

    private static boolean formulaLike(String text) {
        char first = text.charAt(0);
        if (first == '=' || first == '+' || first == '@' || first == '\t' || first == '\r') {
            return true;
        }
        if (first == '-') {
            // Only a complete numeric literal stays a number; "-1+1" is a formula.
            return !NEGATIVE_NUMBER.matcher(text).matches();
        }
        return false;
    }

    static String json(TableBlock table, int maxRows, int maxCharacters) {
        ObjectNode root = JSON.createObjectNode();
        root.put("table", table.tableId());
        root.put("firstPage", table.firstPage());
        root.put("lastPage", table.lastPage());
        root.put("columns", width(table));
        ArrayNode rows = root.putArray("rows");
        long size = 0;
        int written = 0;
        for (List<Cell> row : table.rows()) {
            if (written >= maxRows || size >= maxCharacters) {
                break;
            }
            ArrayNode cells = rows.addArray();
            for (Cell cell : row) {
                ObjectNode node = cells.addObject();
                node.put("text", cell.text());
                if (cell.rowSpan() > 1) {
                    node.put("rowSpan", cell.rowSpan());
                }
                if (cell.colSpan() > 1) {
                    node.put("colSpan", cell.colSpan());
                }
                size += cell.text().length() + 12;
            }
            written++;
        }
        if (written < table.rows().size()) {
            root.put("rowsOmitted", table.rows().size() - written);
        }
        try {
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A table could not be written as JSON", e);
        }
    }
}
