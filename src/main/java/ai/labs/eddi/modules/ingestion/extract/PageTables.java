/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import ai.labs.eddi.modules.ingestion.extract.TableDetector.Detected;
import ai.labs.eddi.modules.ingestion.extract.TableDetector.Glyph;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.Cell;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The tables of one unit's pages, page after page, for
 * {@code PdfStructureExtractor}: collects each page's glyphs while the text is
 * read, finds the page's tables when it ends ({@link TableDetector}), takes the
 * lines of every sure table out of the text flow, and joins a table that runs
 * on from the bottom of one page to the top of the next (same columns), its
 * repeated header row dropped.
 *
 * <p>
 * A table below {@link BlockOptions.Tables#minConfidence()} is left alone: its
 * lines stay text. So is a table whose lines run out past its box (text beside
 * it on the same baseline cannot be told apart from its last column), a table
 * whose cells do not hold every visible character of the lines it would take
 * out of the text (a cut cell, text outside its cells), a page that is turned,
 * and a page with more than {@value #MAX_GLYPHS_PER_PAGE} glyphs. A fault in
 * detection costs the page its tables, never the read.
 *
 * <p>
 * One per read; holds plain data and carries the join across windows.
 */
final class PageTables {

    private static final Logger LOGGER = Logger.getLogger(PageTables.class);

    /** Glyphs kept per page; a page with more gets no tables. */
    static final int MAX_GLYPHS_PER_PAGE = 30_000;

    /**
     * How far, in points, a line may run past a table's box and still be its own.
     */
    static final float STRADDLE = 6f;

    /**
     * Height, in points, of the page's top and bottom bands, where running headers
     * and footers stand: text there does not stop a table from continuing. A table
     * continues only when it ends within two bands of one page's foot and its
     * continuation starts within two bands of the next page's top.
     */
    static final float FURNITURE = 72f;

    /** How close, in points, a continuation's column edges must be. */
    static final float EDGE_TOLERANCE = 4f;

    private final BlockOptions.Tables options;
    private final TableDetector.Limits limits;
    private final List<Glyph> glyphs = new ArrayList<>();
    private boolean overflow;
    private int turnedIntoBlocks;
    /** The last sure table of the previous page, when it ended at its foot. */
    private Open open;

    private record Open(TableBlock table, float[] edges, int columns, int page) {
    }

    /**
     * What a page's tables come to.
     *
     * @param textLines
     *            the page's lines without those of its sure tables
     * @param tables
     *            the page's sure tables as blocks, top to bottom, a continuation
     *            excluded
     * @param joined
     *            the previous page's table with this page's continuation appended,
     *            to replace it; or null
     * @param joinedCharacters
     *            characters the continuation added
     * @param sureRuled
     *            indices, among the page's ruled regions, of those that became sure
     *            tables
     * @param unsure
     *            the boxes of unruled tables found but not sure enough: rendered
     *            beside their text when table regions are rendered
     */
    record Result(List<Line> textLines, List<TableBlock> tables, TableBlock joined, long joinedCharacters, Set<Integer> sureRuled,
            List<Region> unsure) {
        static Result untouched(List<Line> lines) {
            return new Result(lines, List.of(), null, 0, Set.of(), List.of());
        }
    }

    PageTables(BlockOptions.Tables options) {
        this.options = options;
        this.limits = new TableDetector.Limits(options.maxRows(), options.maxColumns(), options.maxCells(), options.maxCellChars());
    }

    /** One glyph of the page being read. */
    void glyph(String text, float x, float right, float top, float bottom) {
        if (glyphs.size() >= MAX_GLYPHS_PER_PAGE) {
            overflow = true;
            return;
        }
        glyphs.add(new Glyph(text, x, right, top, bottom));
    }

    /**
     * The tables of the page that just ended, and its lines without theirs. Clears
     * the page's glyphs.
     */
    Result page(int page, List<Line> lines, RuledRegionFinder.PageRegions regions, float pageWidth, float pageHeight, boolean turned) {
        try {
            if (turned || overflow) {
                open = null;
                return Result.untouched(lines);
            }
            return find(page, lines, regions == null ? RuledRegionFinder.PageRegions.NONE : regions, pageWidth, pageHeight);
        } catch (RuntimeException e) {
            // The detector's fault, not the file's: the page keeps its text.
            LOGGER.debugf("Tables on a page could not be read: %s", e.getClass().getSimpleName());
            open = null;
            return Result.untouched(lines);
        } finally {
            glyphs.clear();
            overflow = false;
        }
    }

    private record Candidate(Detected table, int ruledIndex) {
    }

    private Result find(int page, List<Line> lines, RuledRegionFinder.PageRegions regions, float pageWidth, float pageHeight) {
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < regions.grids().size(); i++) {
            Detected table = TableDetector.lattice(regions.grids().get(i), glyphs, pageWidth, pageHeight, limits);
            if (table != null) {
                candidates.add(new Candidate(table, i));
            }
        }
        for (Detected table : TableDetector.stream(glyphs, regions.grids(), pageWidth, pageHeight, limits)) {
            candidates.add(new Candidate(table, -1));
        }
        if (candidates.isEmpty()) {
            open = null;
            return Result.untouched(lines);
        }
        candidates.sort(Comparator.comparingDouble(c -> c.table().top()));

        List<Line> text = new ArrayList<>(lines);
        List<TableBlock> blocks = new ArrayList<>();
        Set<Integer> sureRuled = new HashSet<>();
        List<Region> unsure = new ArrayList<>();
        List<Detected> sure = new ArrayList<>();
        int number = 0;
        for (Candidate candidate : candidates) {
            number++;
            Detected table = candidate.table();
            List<Line> own = new ArrayList<>();
            boolean straddles = false;
            for (Line line : text) {
                if (inside(line, table)) {
                    own.add(line);
                    straddles |= line.x() < table.left() - STRADDLE || line.xEnd() > table.right() + STRADDLE;
                }
            }
            // Nothing may go missing: the lines the table takes out of the text must hold
            // exactly the characters its cells hold (a cut cell, or text the grid did not
            // place, makes it unsure).
            boolean conserved = visible(own) == visibleCells(table.rows());
            boolean isSure = table.confidence() >= options.minConfidence() && !straddles && !own.isEmpty() && conserved
                    && turnedIntoBlocks < options.maxTables();
            if (!isSure) {
                if (candidate.ruledIndex() < 0) {
                    unsure.add(table.region());
                }
                continue;
            }
            turnedIntoBlocks++;
            text.removeAll(own);
            sure.add(table);
            if (candidate.ruledIndex() >= 0) {
                sureRuled.add(candidate.ruledIndex());
            }
            blocks.add(new TableBlock(page, table.top(), 0, tableId(page, number), table.rows(), table.confidence(), page, page));
        }

        // A continuation: the first sure table, above all of the page's other text but
        // its header band, with the columns of the open table from the page before.
        TableBlock joined = null;
        long joinedCharacters = 0;
        if (open != null && open.page() == page - 1 && !sure.isEmpty()) {
            Detected first = sure.getFirst();
            boolean firstOnPage = first.top() <= 2 * FURNITURE
                    && text.stream().noneMatch(line -> line.top() >= FURNITURE && line.top() < first.top());
            if (firstOnPage && first.columns() == open.columns() && sameEdges(first.columnEdges(), open.edges())) {
                List<List<Cell>> rows = new ArrayList<>(open.table().rows());
                List<List<Cell>> more = first.rows();
                if (!more.isEmpty() && !rows.isEmpty() && sameText(more.getFirst(), rows.getFirst())) {
                    more = more.subList(1, more.size()); // the header, repeated
                }
                if (rows.size() + more.size() <= options.maxRows()) {
                    rows.addAll(more);
                    joinedCharacters = charge(more);
                    TableBlock previous = open.table();
                    joined = new TableBlock(previous.page(), previous.y(), previous.order(), previous.tableId(), rows,
                            Math.min(previous.confidence(), first.confidence()), previous.firstPage(), page);
                    blocks.removeFirst();
                    turnedIntoBlocks--; // a continuation is no new table
                }
            }
        }

        // What may continue on the next page: the page's last sure table, with no text
        // below it but the footer band.
        open = null;
        if (!sure.isEmpty()) {
            Detected last = sure.getLast();
            boolean atFoot = last.bottom() >= pageHeight - 2 * FURNITURE
                    && text.stream().noneMatch(line -> line.top() > last.bottom() && line.top() < pageHeight - FURNITURE);
            TableBlock lastBlock = blocks.isEmpty() || (joined != null && sure.size() == 1) ? joined : blocks.getLast();
            if (atFoot && lastBlock != null) {
                open = new Open(lastBlock, last.columnEdges(), last.columns(), page);
            }
        }
        return new Result(text, blocks, joined, joinedCharacters, sureRuled, unsure);
    }

    /**
     * What a table counts toward a read's character cap: its text, plus
     * {@value #CHARGE_PER_CELL} per cell and one per row for the separators every
     * format writes — so a large grid of empty cells is not free.
     */
    static long charge(List<List<Cell>> rows) {
        long total = rows.size();
        for (List<Cell> row : rows) {
            for (Cell cell : row) {
                total += cell.text().length() + CHARGE_PER_CELL;
            }
        }
        return total;
    }

    /** Characters charged per cell beyond its text. */
    static final int CHARGE_PER_CELL = 3;

    /**
     * Characters of lines that are not white space, control or format characters.
     */
    static long visible(List<Line> lines) {
        long n = 0;
        for (Line line : lines) {
            n += visible(line.text());
        }
        return n;
    }

    private static long visibleCells(List<List<Cell>> rows) {
        long n = 0;
        for (List<Cell> row : rows) {
            for (Cell cell : row) {
                n += visible(cell.text());
            }
        }
        return n;
    }

    private static long visible(String text) {
        long n = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (!Character.isWhitespace(ch) && !Character.isISOControl(ch) && Character.getType(ch) != Character.FORMAT) {
                n++;
            }
        }
        return n;
    }

    /** {@code t<page>.<n>}: the n-th table found on the page, top to bottom. */
    static String tableId(int page, int number) {
        return "t" + page + "." + number;
    }

    /**
     * Whether a line belongs to a table: its middle inside the box, its run over
     * it.
     */
    private static boolean inside(Line line, Detected table) {
        float middle = line.top() + line.fontSize() / 2f;
        return middle >= table.top() - TableDetector.BOUNDARY_TOLERANCE && middle <= table.bottom() + TableDetector.BOUNDARY_TOLERANCE
                && line.xEnd() > table.left() && line.x() < table.right();
    }

    private static boolean sameEdges(float[] a, float[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (Math.abs(a[i] - b[i]) > EDGE_TOLERANCE) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameText(List<Cell> a, List<Cell> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).text().equals(b.get(i).text())) {
                return false;
            }
        }
        return !a.isEmpty();
    }
}
