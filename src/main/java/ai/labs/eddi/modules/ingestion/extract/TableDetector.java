/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import ai.labs.eddi.modules.ingestion.extract.RuledRegionFinder.Grid;
import ai.labs.eddi.modules.ingestion.extract.RuledRegionFinder.Rule;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Finds the rows and cells of a page's tables from where its glyphs stand — no
 * table library, no second PDF parser (D§6.4).
 *
 * <ul>
 * <li><b>Lattice</b> ({@link #lattice}): a ruled region's horizontal and
 * vertical rules ({@link RuledRegionFinder.Grid}) give the row and column
 * boundaries; a boundary that is missing inside the grid merges the two cells
 * beside it (a row or column span). Each glyph goes to the cell its centre lies
 * in.</li>
 * <li><b>Stream</b> ({@link #stream}): rows of text with wide gaps between
 * their runs, three or more rows in a row, whose runs line up in the same
 * columns. Weaker evidence than rules: its confidence never exceeds
 * {@value #STREAM_MAX_CONFIDENCE}.</li>
 * </ul>
 * Every table carries a {@code confidence} between 0 and 1. A caller compares
 * it with its threshold and, below it, keeps the text flow as it was: a table
 * that is not sure is never turned into a grid that may be wrong.
 *
 * <p>
 * Pure and bounded: the inputs are a page's glyphs (capped by the caller) and a
 * grid's rules (capped by {@link RuledRegionFinder}); a grid with more rows,
 * columns or cells than {@link Limits} allows is no table, and a cell's text is
 * cut at {@link Limits#maxCellChars()}.
 */
public final class TableDetector {

    /** How close, in points, two rules must be to be the same boundary. */
    static final float BOUNDARY_TOLERANCE = 2f;

    /**
     * Share of a row's height (or a column's width) a rule must cover to be a
     * boundary there; less, and the cells on both sides are one.
     */
    static final float COVERAGE = 0.5f;

    /** The most a stream (unruled) table's confidence can be. */
    static final float STREAM_MAX_CONFIDENCE = 0.85f;

    /**
     * How far apart, in row heights (a glyph's height, about 0.7 of the font size),
     * the baselines of two rows of one unruled table may be.
     */
    static final float STREAM_ROW_STEP = 3f;

    /** Rows an unruled table needs. */
    static final int STREAM_MIN_ROWS = 3;

    /**
     * The narrowest gap, in points, that separates two columns of an unruled table.
     */
    static final float STREAM_MIN_GAP = 8f;

    /**
     * The longest average cell, in characters, of a column of an unruled table:
     * longer, and the "column" is prose.
     */
    static final int STREAM_MAX_AVERAGE_CELL = 40;

    /** Margin, in points, added around a table's region for rendering. */
    static final float MARGIN = RuledRegionFinder.MARGIN;

    private TableDetector() {
    }

    /**
     * What a table may be at most.
     *
     * @param maxRows
     *            rows of one table
     * @param maxColumns
     *            columns of one table
     * @param maxCells
     *            rows × columns of one table
     * @param maxCellChars
     *            characters of one cell; longer text is cut, with "…"
     */
    public record Limits(int maxRows, int maxColumns, int maxCells, int maxCellChars) {
        public static final Limits DEFAULTS = new Limits(1_000, 64, 20_000, 2_000);

        public Limits {
            maxRows = Math.max(1, maxRows);
            maxColumns = Math.max(1, maxColumns);
            maxCells = Math.max(1, maxCells);
            maxCellChars = Math.max(1, maxCellChars);
        }
    }

    /**
     * One glyph of a page, in points from the crop box's top-left.
     *
     * @param bottom
     *            the baseline
     */
    public record Glyph(String text, float x, float right, float top, float bottom) {
        float centreX() {
            return (x + right) / 2f;
        }

        float centreY() {
            return (top + bottom) / 2f;
        }

        float width() {
            return right - x;
        }

        float height() {
            return bottom - top;
        }
    }

    /**
     * A table found on one page.
     *
     * @param rows
     *            rows of cells, top to bottom; a merged cell stands once, at its
     *            top-left slot, and the slots it covers are left out
     * @param columns
     *            the table's column count
     * @param confidence
     *            0 to 1
     * @param ruled
     *            whether it was found from rules (lattice) or from alignment
     * @param left
     *            the table's box, without margin
     * @param columnEdges
     *            the left edge of each column and the right edge of the last: what
     *            a continuation on the next page must match
     * @param region
     *            the box with a margin, clipped to the page: what is rendered
     *            beside it when asked
     */
    public record Detected(List<List<Cell>> rows, int columns, float confidence, boolean ruled, float left, float top, float right,
            float bottom, float[] columnEdges, Region region) {

        public Detected {
            rows = rows.stream().map(List::copyOf).toList();
            columnEdges = columnEdges.clone();
        }

        /** Whether a glyph's centre lies inside the table's box. */
        boolean contains(float x, float y) {
            return x >= left - BOUNDARY_TOLERANCE && x <= right + BOUNDARY_TOLERANCE && y >= top - BOUNDARY_TOLERANCE
                    && y <= bottom + BOUNDARY_TOLERANCE;
        }

        /** Characters of text in its cells. */
        public long characters() {
            long n = 0;
            for (List<Cell> row : rows) {
                for (Cell cell : row) {
                    n += cell.text().length();
                }
            }
            return n;
        }
    }

    // --- lattice ---

    /**
     * The table a ruled region's grid makes of the glyphs inside it, or null when
     * the grid makes none: fewer than two boundaries each way, more rows, columns
     * or cells than {@code limits} allows, or no text inside.
     */
    public static Detected lattice(Grid grid, List<Glyph> glyphs, float pageWidth, float pageHeight, Limits limits) {
        Objects.requireNonNull(grid, "grid");
        Objects.requireNonNull(limits, "limits");
        float[] ys = boundaries(grid.horizontal());
        float[] xs = boundaries(grid.vertical());
        int rows = ys.length - 1;
        int cols = xs.length - 1;
        if (rows < 1 || cols < 1 || rows * cols < 2 || rows > limits.maxRows() || cols > limits.maxColumns()
                || (long) rows * cols > limits.maxCells()) {
            return null;
        }
        // Which internal boundaries are drawn: right[r][c] = a rule between columns c
        // and c+1 in row r; below[r][c] = a rule between rows r and r+1 in column c.
        boolean[][] right = new boolean[rows][Math.max(0, cols - 1)];
        boolean[][] below = new boolean[Math.max(0, rows - 1)][cols];
        int partial = 0;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c + 1 < cols; c++) {
                float covered = coverage(grid.vertical(), xs[c + 1], ys[r], ys[r + 1]);
                right[r][c] = covered >= COVERAGE;
                if (covered > 0.1f && covered < 0.9f) {
                    partial++;
                }
            }
        }
        for (int r = 0; r + 1 < rows; r++) {
            for (int c = 0; c < cols; c++) {
                float covered = coverage(grid.horizontal(), ys[r + 1], xs[c], xs[c + 1]);
                below[r][c] = covered >= COVERAGE;
                if (covered > 0.1f && covered < 0.9f) {
                    partial++;
                }
            }
        }
        // Slots joined where a boundary is missing.
        int[] parent = new int[rows * cols];
        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                if (c + 1 < cols && !right[r][c]) {
                    union(parent, r * cols + c, r * cols + c + 1);
                }
                if (r + 1 < rows && !below[r][c]) {
                    union(parent, r * cols + c, (r + 1) * cols + c);
                }
            }
        }
        // Each joined group must be a rectangle to be a merged cell.
        int[] minR = new int[parent.length];
        int[] maxR = new int[parent.length];
        int[] minC = new int[parent.length];
        int[] maxC = new int[parent.length];
        int[] size = new int[parent.length];
        Arrays.fill(minR, Integer.MAX_VALUE);
        Arrays.fill(minC, Integer.MAX_VALUE);
        Arrays.fill(maxR, -1);
        Arrays.fill(maxC, -1);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                int root = root(parent, r * cols + c);
                minR[root] = Math.min(minR[root], r);
                maxR[root] = Math.max(maxR[root], r);
                minC[root] = Math.min(minC[root], c);
                maxC[root] = Math.max(maxC[root], c);
                size[root]++;
            }
        }
        int irregular = 0;
        for (int i = 0; i < parent.length; i++) {
            if (size[i] > 0 && size[i] != (maxR[i] - minR[i] + 1) * (maxC[i] - minC[i] + 1)) {
                irregular++;
            }
        }
        if (irregular > 0 && irregular * 2 >= countRoots(size)) {
            return null; // more broken than whole: not a grid at all
        }
        // Glyphs to cells.
        List<List<Glyph>> inCell = new ArrayList<>(parent.length);
        for (int i = 0; i < parent.length; i++) {
            inCell.add(null);
        }
        int placed = 0;
        List<List<Glyph>> byRow = new ArrayList<>(rows);
        List<List<Integer>> rootsByRow = new ArrayList<>(rows);
        for (int r = 0; r < rows; r++) {
            byRow.add(new ArrayList<>());
            rootsByRow.add(new ArrayList<>());
        }
        for (Glyph glyph : glyphs) {
            float cx = glyph.centreX();
            float cy = glyph.centreY();
            if (cx < xs[0] || cx > xs[cols] || cy < ys[0] || cy > ys[rows]) {
                continue;
            }
            int c = slot(xs, cx);
            int r = slot(ys, cy);
            int root = root(parent, r * cols + c);
            byRow.get(r).add(glyph);
            rootsByRow.get(r).add(root);
            if (inCell.get(root) == null) {
                inCell.set(root, new ArrayList<>());
            }
            inCell.get(root).add(glyph);
            placed++;
        }
        if (placed == 0) {
            return null;
        }
        int[] crossing = crossingWords(byRow, rootsByRow);
        List<List<Cell>> out = new ArrayList<>(rows);
        int filled = 0;
        int cells = 0;
        for (int r = 0; r < rows; r++) {
            List<Cell> row = new ArrayList<>();
            for (int c = 0; c < cols; c++) {
                int root = root(parent, r * cols + c);
                if (minR[root] != r || minC[root] != c) {
                    continue; // covered by a merged cell standing to the left or above
                }
                String text = cellText(inCell.get(root), limits.maxCellChars());
                cells++;
                if (!text.isEmpty()) {
                    filled++;
                }
                boolean rectangle = size[root] == (maxR[root] - minR[root] + 1) * (maxC[root] - minC[root] + 1);
                row.add(rectangle ? new Cell(text, maxR[root] - minR[root] + 1, maxC[root] - minC[root] + 1) : Cell.of(text));
            }
            out.add(row);
        }
        float confidence = 1f;
        if (irregular > 0) {
            confidence -= 0.4f;
        }
        int internal = rows * Math.max(0, cols - 1) + Math.max(0, rows - 1) * cols;
        if (internal > 0 && partial * 10 > internal) {
            confidence -= 0.2f;
        }
        if (crossing[0] * 20 > crossing[1]) {
            confidence -= 0.4f; // words cut by a rule: the rules are not this text's cells
        }
        if (filled * 10 < cells * 4) {
            confidence -= 0.2f; // mostly empty: a form or a drawing, more likely than a table
        }
        if (rows == 1 || cols == 1) {
            confidence -= 0.3f; // a boxed line or a boxed list
        }
        return new Detected(out, cols, clamp(confidence), true, xs[0], ys[0], xs[cols], ys[rows], xs,
                region(xs[0], ys[0], xs[cols], ys[rows], pageWidth, pageHeight));
    }

    /**
     * {crossing, words}: of the words in the grid's rows (glyphs of one row with no
     * gap between them), how many lie in more than one cell.
     */
    static int[] crossingWords(List<List<Glyph>> byRow, List<List<Integer>> rootsByRow) {
        int crossing = 0;
        int words = 0;
        for (int r = 0; r < byRow.size(); r++) {
            List<Glyph> row = byRow.get(r);
            List<Integer> roots = rootsByRow.get(r);
            Integer[] order = new Integer[row.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            Arrays.sort(order, Comparator.comparingDouble(i -> row.get(i).x()));
            Glyph previous = null;
            int wordRoot = -1;
            boolean wordCrosses = false;
            for (Integer i : order) {
                Glyph glyph = row.get(i);
                boolean blank = glyph.text() == null || glyph.text().isBlank();
                boolean joined = previous != null && !blank && glyph.x() - previous.right() <= Math.max(0.5f, 0.15f * glyph.height());
                if (blank) {
                    previous = null;
                    continue;
                }
                if (!joined) {
                    if (previous != null || wordRoot >= 0) {
                        crossing += wordCrosses ? 1 : 0;
                    }
                    words++;
                    wordRoot = roots.get(i);
                    wordCrosses = false;
                } else if (roots.get(i) != wordRoot) {
                    wordCrosses = true;
                }
                previous = glyph;
            }
            crossing += wordCrosses ? 1 : 0;
        }
        return new int[]{crossing, Math.max(1, words)};
    }

    /** Distinct rule positions, sorted, those within the tolerance taken as one. */
    static float[] boundaries(List<Rule> rules) {
        float[] at = new float[rules.size()];
        for (int i = 0; i < at.length; i++) {
            at[i] = rules.get(i).at();
        }
        Arrays.sort(at);
        float[] out = new float[at.length];
        int n = 0;
        int start = 0;
        for (int i = 1; i <= at.length; i++) {
            if (i == at.length || at[i] - at[i - 1] > BOUNDARY_TOLERANCE) {
                float sum = 0;
                for (int j = start; j < i; j++) {
                    sum += at[j];
                }
                out[n++] = sum / (i - start);
                start = i;
            }
        }
        return Arrays.copyOf(out, n);
    }

    /**
     * The share of {@code from..to} the rules at {@code at} cover, 0 to 1 (rules
     * may overlap; the union is measured).
     */
    static float coverage(List<Rule> rules, float at, float from, float to) {
        float length = to - from;
        if (length <= 0) {
            return 0f;
        }
        List<float[]> pieces = new ArrayList<>();
        for (Rule rule : rules) {
            if (Math.abs(rule.at() - at) <= BOUNDARY_TOLERANCE) {
                float a = Math.max(from, rule.from());
                float b = Math.min(to, rule.to());
                if (b > a) {
                    pieces.add(new float[]{a, b});
                }
            }
        }
        pieces.sort(Comparator.comparingDouble(p -> p[0]));
        float covered = 0;
        float end = from;
        for (float[] piece : pieces) {
            float a = Math.max(piece[0], end);
            if (piece[1] > a) {
                covered += piece[1] - a;
                end = piece[1];
            }
        }
        return Math.min(1f, covered / length);
    }

    /** The slot {@code v} falls in: {@code edges[i] <= v < edges[i + 1]}. */
    private static int slot(float[] edges, float v) {
        int i = Arrays.binarySearch(edges, v);
        int slot = i >= 0 ? i : -i - 2;
        return Math.max(0, Math.min(edges.length - 2, slot));
    }

    private static int countRoots(int[] size) {
        int n = 0;
        for (int s : size) {
            if (s > 0) {
                n++;
            }
        }
        return n;
    }

    // --- stream ---

    /**
     * Unruled tables among {@code glyphs}: runs of at least
     * {@value #STREAM_MIN_ROWS} rows, each with two or more runs of text separated
     * by wide gaps, whose runs fall into the same columns. Glyphs inside a ruled
     * region ({@code ruled}: the whole cluster of its strokes, not only the cells
     * its vertical rules bound) are not looked at: a ruled region whose grid is not
     * sure stays text as a whole, rather than half of it becoming an unruled table.
     */
    public static List<Detected> stream(List<Glyph> glyphs, List<Grid> ruled, float pageWidth, float pageHeight, Limits limits) {
        Objects.requireNonNull(limits, "limits");
        List<Glyph> free = new ArrayList<>();
        for (Glyph glyph : glyphs) {
            boolean inside = false;
            for (Grid grid : ruled) {
                float x = glyph.centreX();
                float y = glyph.centreY();
                if (x >= grid.left() - MARGIN && x <= grid.right() + MARGIN && y >= grid.top() - MARGIN && y <= grid.bottom() + MARGIN) {
                    inside = true;
                    break;
                }
            }
            if (!inside && glyph.text() != null && !glyph.text().isBlank()) {
                free.add(glyph);
            }
        }
        List<TextRow> rows = textRows(free);
        List<Detected> found = new ArrayList<>();
        int i = 0;
        while (i < rows.size()) {
            if (rows.get(i).runs().size() < 2) {
                i++;
                continue;
            }
            int j = i + 1;
            while (j < rows.size() && rows.get(j).runs().size() >= 2
                    && rows.get(j).bottom() - rows.get(j - 1).bottom() <= STREAM_ROW_STEP
                            * Math.max(rows.get(j - 1).height(), rows.get(j).height())) {
                j++;
            }
            if (j - i >= STREAM_MIN_ROWS) {
                Detected table = streamTable(rows.subList(i, j), pageWidth, pageHeight, limits);
                if (table != null) {
                    found.add(table);
                }
            }
            i = j;
        }
        return found;
    }

    /** One row of text: its runs, left to right. */
    record TextRow(List<Run> runs, float top, float bottom) {
        float height() {
            return Math.max(1f, bottom - top);
        }
    }

    /** Glyphs of a row that stand together, with their box. */
    record Run(List<Glyph> glyphs, float left, float right) {
    }

    /**
     * The glyphs grouped into rows by baseline, top to bottom, each split into
     * runs.
     */
    static List<TextRow> textRows(List<Glyph> glyphs) {
        List<Glyph> sorted = new ArrayList<>(glyphs);
        sorted.sort(Comparator.comparingDouble(Glyph::bottom).thenComparingDouble(Glyph::x));
        List<List<Glyph>> grouped = new ArrayList<>();
        List<Glyph> current = null;
        float baseline = 0;
        for (Glyph glyph : sorted) {
            if (current == null || glyph.bottom() - baseline > 0.4f * Math.max(1f, glyph.height())) {
                current = new ArrayList<>();
                grouped.add(current);
                baseline = glyph.bottom();
            }
            current.add(glyph);
        }
        float width = medianWidth(glyphs);
        float gap = Math.max(STREAM_MIN_GAP, 2.5f * width);
        List<TextRow> rows = new ArrayList<>(grouped.size());
        for (List<Glyph> row : grouped) {
            row.sort(Comparator.comparingDouble(Glyph::x));
            List<Run> runs = new ArrayList<>();
            List<Glyph> run = new ArrayList<>();
            float left = row.getFirst().x();
            float right = row.getFirst().right();
            float top = Float.POSITIVE_INFINITY;
            float bottom = Float.NEGATIVE_INFINITY;
            for (Glyph glyph : row) {
                top = Math.min(top, glyph.top());
                bottom = Math.max(bottom, glyph.bottom());
                if (!run.isEmpty() && glyph.x() - right >= gap) {
                    runs.add(new Run(run, left, right));
                    run = new ArrayList<>();
                    left = glyph.x();
                }
                run.add(glyph);
                right = run.size() == 1 ? glyph.right() : Math.max(right, glyph.right());
            }
            runs.add(new Run(run, left, right));
            rows.add(new TextRow(runs, top, bottom));
        }
        return rows;
    }

    private static float medianWidth(List<Glyph> glyphs) {
        if (glyphs.isEmpty()) {
            return 0f;
        }
        float[] widths = new float[glyphs.size()];
        for (int i = 0; i < widths.length; i++) {
            widths[i] = glyphs.get(i).width();
        }
        Arrays.sort(widths);
        return widths[widths.length / 2];
    }

    private static Detected streamTable(List<TextRow> rows, float pageWidth, float pageHeight, Limits limits) {
        if (rows.size() > limits.maxRows()) {
            return null;
        }
        // Columns: the runs' x-ranges, overlapping ones taken as one.
        List<float[]> spans = new ArrayList<>();
        for (TextRow row : rows) {
            for (Run run : row.runs()) {
                spans.add(new float[]{run.left(), run.right()});
            }
        }
        spans.sort(Comparator.comparingDouble(s -> s[0]));
        List<float[]> columns = new ArrayList<>();
        for (float[] span : spans) {
            float[] last = columns.isEmpty() ? null : columns.getLast();
            if (last != null && span[0] <= last[1] + 1f) {
                last[1] = Math.max(last[1], span[1]);
            } else {
                columns.add(new float[]{span[0], span[1]});
            }
        }
        int cols = columns.size();
        if (cols < 2 || cols > limits.maxColumns() || (long) cols * rows.size() > limits.maxCells()) {
            return null;
        }
        List<List<Cell>> out = new ArrayList<>(rows.size());
        int full = 0;
        int collisions = 0;
        long[] lengths = new long[cols];
        for (TextRow row : rows) {
            List<List<Glyph>> cells = new ArrayList<>(cols);
            for (int c = 0; c < cols; c++) {
                cells.add(new ArrayList<>());
            }
            int used = 0;
            for (Run run : row.runs()) {
                int c = column(columns, run.left());
                if (!cells.get(c).isEmpty()) {
                    collisions++;
                } else {
                    used++;
                }
                cells.get(c).addAll(run.glyphs());
            }
            if (used == cols) {
                full++;
            }
            List<Cell> cellRow = new ArrayList<>(cols);
            for (int c = 0; c < cols; c++) {
                String text = cellText(cells.get(c), limits.maxCellChars());
                lengths[c] += text.length();
                cellRow.add(Cell.of(text));
            }
            out.add(cellRow);
        }
        for (long length : lengths) {
            if (length / rows.size() > STREAM_MAX_AVERAGE_CELL) {
                return null; // a column of prose: text set in columns, not a table
            }
        }
        float confidence = STREAM_MAX_CONFIDENCE * (0.5f + 0.5f * full / rows.size());
        if (collisions > 0) {
            confidence -= 0.2f;
        }
        float left = columns.getFirst()[0];
        float right = columns.getLast()[1];
        float top = rows.getFirst().top();
        float bottom = rows.getLast().bottom();
        float[] edges = new float[cols + 1];
        for (int c = 0; c < cols; c++) {
            edges[c] = columns.get(c)[0];
        }
        edges[cols] = right;
        return new Detected(out, cols, clamp(confidence), false, left, top, right, bottom, edges,
                region(left, top, right, bottom, pageWidth, pageHeight));
    }

    private static int column(List<float[]> columns, float left) {
        for (int c = columns.size() - 1; c >= 0; c--) {
            if (left >= columns.get(c)[0] - 1f) {
                return c;
            }
        }
        return 0;
    }

    // --- shared ---

    /**
     * A cell's glyphs as one line of text: lines by baseline, top to bottom, each
     * left to right, a space where a gap opens; at most {@code max} characters, the
     * cut marked with "…".
     */
    static String cellText(List<Glyph> glyphs, int max) {
        if (glyphs == null || glyphs.isEmpty()) {
            return "";
        }
        List<Glyph> sorted = new ArrayList<>(glyphs);
        sorted.sort(Comparator.comparingDouble(Glyph::bottom).thenComparingDouble(Glyph::x));
        StringBuilder text = new StringBuilder();
        float baseline = Float.NaN;
        float lastRight = 0;
        List<Glyph> line = new ArrayList<>();
        for (int i = 0; i <= sorted.size(); i++) {
            Glyph glyph = i < sorted.size() ? sorted.get(i) : null;
            if (glyph == null || (!Float.isNaN(baseline) && glyph.bottom() - baseline > 0.4f * Math.max(1f, glyph.height()))) {
                line.sort(Comparator.comparingDouble(Glyph::x));
                for (Glyph g : line) {
                    if (text.length() > max) {
                        break;
                    }
                    boolean gap = g != line.getFirst() && g.x() - lastRight > Math.max(0.5f, 0.15f * g.height());
                    boolean newLine = g == line.getFirst() && !text.isEmpty();
                    if ((gap || newLine) && !text.isEmpty() && text.charAt(text.length() - 1) != ' ') {
                        text.append(' ');
                    }
                    text.append(g.text() == null ? "" : g.text());
                    lastRight = g.right();
                }
                line.clear();
                if (glyph == null) {
                    break;
                }
            }
            if (line.isEmpty()) {
                baseline = glyph.bottom();
            }
            line.add(glyph);
        }
        String cleaned = clean(text.toString());
        if (cleaned.length() > max) {
            int end = Character.isHighSurrogate(cleaned.charAt(max - 1)) ? max - 1 : max;
            return cleaned.substring(0, end) + "…";
        }
        return cleaned;
    }

    /** Control and format characters as spaces, white space collapsed. */
    static String clean(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean space = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            boolean blank = Character.isWhitespace(ch) || Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT;
            if (blank) {
                space = !out.isEmpty();
            } else {
                if (space) {
                    out.append(' ');
                    space = false;
                }
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static Region region(float left, float top, float right, float bottom, float pageWidth, float pageHeight) {
        float l = Math.max(0, left - MARGIN);
        float t = Math.max(0, top - MARGIN);
        float r = Math.min(pageWidth, right + MARGIN);
        float b = Math.min(pageHeight, bottom + MARGIN);
        return r > l && b > t ? new Region(l, t, r - l, b - t) : new Region(0, 0, Math.max(1, pageWidth), Math.max(1, pageHeight));
    }

    private static float clamp(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static void union(int[] parent, int a, int b) {
        parent[root(parent, a)] = root(parent, b);
    }

    private static int root(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }
}
