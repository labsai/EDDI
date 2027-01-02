/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.contentstream.operator.MissingOperandException;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.EmptyGraphicsStackException;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Finds, on each page, the rectangles worth rendering on their own, from one
 * pass over the page's drawing operators (no pixel is drawn):
 * <ul>
 * <li><b>ruled regions</b> — clusters of horizontal and vertical strokes, at
 * least {@value #MIN_RULES_EACH_WAY} each way, touching one another: the grid
 * of a ruled table. A table is not recognised from its structure (phase 2b):
 * its text still flows as text, and the region's rendering goes beside it;</li>
 * <li><b>vector figures</b> — clusters of curves, diagonal lines and filled
 * areas lying close together: charts and diagrams drawn as paths. A path that
 * covers most of the page is taken for a background and left out; a filled
 * rectangle inside a ruled region is taken for a shaded cell.</li>
 * </ul>
 * A heuristic, conservative on purpose: what it misses is still read as text. A
 * bar chart drawn over a full grid is found as a ruled region rather than a
 * figure.
 *
 * <p>
 * Bounded like the image collector: an operator cap and the deadline, forms at
 * most {@value #MAX_FORM_DEPTH} deep and never inside themselves, {@code q} at
 * most {@value #MAX_SAVE_DEPTH} deep, at most {@value #MAX_SEGMENTS_PER_PAGE}
 * path pieces recorded per page (a page with more gets no regions), at most
 * {@value #MAX_REGIONS_PER_PAGE} regions of each kind per page. Type 3 glyphs
 * are not followed: they are text.
 */
public final class RuledRegionFinder {

    static final int MAX_FORM_DEPTH = PdfImageCollector.MAX_FORM_DEPTH;
    static final int MAX_SAVE_DEPTH = PdfImageCollector.MAX_SAVE_DEPTH;
    static final int OPERATORS_PER_DEADLINE_CHECK = 1024;

    /** Operators one call runs at most, over all its pages. */
    static final long MAX_OPERATORS = 5_000_000L;

    /** Path pieces recorded per page; a page with more gets no regions. */
    static final int MAX_SEGMENTS_PER_PAGE = 4_000;

    /** Regions of each kind kept per page, the largest first. */
    static final int MAX_REGIONS_PER_PAGE = 4;

    /** Strokes needed each way for a ruled region. */
    static final int MIN_RULES_EACH_WAY = 2;

    /** Thickness, in user units, below which a rectangle or a line is a rule. */
    static final float RULE_THICKNESS = 3f;

    /** Shortest rule, in user units. */
    static final float MIN_RULE_LENGTH = 6f;

    /** How close, in user units, strokes must be to belong to one grid. */
    static final float GRID_TOLERANCE = 2f;

    /** How close, in user units, shapes must be to belong to one figure. */
    static final float FIGURE_GAP = 12f;

    /** Smallest ruled region, in user units. */
    static final float MIN_TABLE_WIDTH = 30f;
    static final float MIN_TABLE_HEIGHT = 15f;

    /** Smallest figure, in user units each way. */
    static final float MIN_FIGURE_EDGE = 24f;

    /** Shapes a figure needs, unless it is large on its own. */
    static final int MIN_FIGURE_SHAPES = 3;

    /** Area, in square user units, that makes one shape a figure on its own. */
    static final float LARGE_SHAPE_AREA = 2_500f;

    /** Share of the page a single path may cover before it counts as background. */
    static final float BACKGROUND_SHARE = 0.85f;

    /** Margin, in user units, added around a region before it is rendered. */
    static final float MARGIN = 4f;

    private RuledRegionFinder() {
    }

    /**
     * One page's regions, each in crop-box coordinates from the top-left, clipped
     * to the page, in reading order (top to bottom).
     *
     * @param tables
     *            the ruled regions, each with its margin
     * @param figures
     *            the vector figures
     * @param grids
     *            the rules of each ruled region, at the same index as
     *            {@code tables}: what structural table detection reads. Empty when
     *            built without them
     */
    public record PageRegions(List<Region> tables, List<Region> figures, List<Grid> grids) {
        public static final PageRegions NONE = new PageRegions(List.of(), List.of(), List.of());

        public PageRegions {
            tables = List.copyOf(tables);
            figures = List.copyOf(figures);
            grids = grids == null ? List.of() : List.copyOf(grids);
        }

        /** Regions without their rules. */
        public PageRegions(List<Region> tables, List<Region> figures) {
            this(tables, figures, List.of());
        }
    }

    /**
     * One stroke of a ruled region, from the top-left of the crop box: a horizontal
     * rule lies at {@code at} (its y) from {@code from} to {@code to} (x); a
     * vertical one at x {@code at}, from y {@code from} to {@code to}.
     */
    public record Rule(float at, float from, float to) {
    }

    /**
     * The rules of one ruled region, as painted; {@code left..bottom} is the
     * cluster's box without the rendering margin.
     */
    public record Grid(float left, float top, float right, float bottom, List<Rule> horizontal, List<Rule> vertical) {
        public Grid {
            horizontal = List.copyOf(horizontal);
            vertical = List.copyOf(vertical);
        }
    }

    /**
     * The regions of pages {@code firstPage..lastPage}, keyed by page; a page
     * without any is absent. The document must be open, and the decode budget armed
     * on this thread.
     *
     * @throws UnreadableDocumentException
     *             when the deadline passes
     */
    public static Map<Integer, PageRegions> find(PDDocument document, int firstPage, int lastPage, Instant deadline)
            throws IOException {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(deadline, "deadline");
        Map<Integer, PageRegions> found = new TreeMap<>();
        long[] operators = {0};
        for (int number = firstPage; number <= lastPage; number++) {
            requireBefore(deadline);
            PDPage page = document.getPage(number - 1);
            var engine = new Engine(page, deadline, operators);
            boolean finished = engine.scan();
            if (!finished) {
                break; // the operator cap: later pages are not looked at either
            }
            PageRegions regions = engine.regions();
            if (!regions.tables().isEmpty() || !regions.figures().isEmpty()) {
                found.put(number, regions);
            }
        }
        PdfDecodeBudget.requireNotExceeded();
        requireBefore(deadline);
        return found;
    }

    private static void requireBefore(Instant deadline) {
        if (Instant.now().isAfter(deadline) || Thread.currentThread().isInterrupted()) {
            throw new UnreadableDocumentException(BoundedTextStripper.TOO_LONG);
        }
    }

    /** An axis-aligned box: left, top, right, bottom, from the top-left. */
    record Box(float left, float top, float right, float bottom) {
        float width() {
            return right - left;
        }

        float height() {
            return bottom - top;
        }

        float area() {
            return width() * height();
        }

        boolean near(Box other, float gap) {
            return left - gap <= other.right && other.left - gap <= right && top - gap <= other.bottom && other.top - gap <= bottom;
        }

        boolean contains(Box other) {
            return other.left >= left - GRID_TOLERANCE && other.right <= right + GRID_TOLERANCE && other.top >= top - GRID_TOLERANCE
                    && other.bottom <= bottom + GRID_TOLERANCE;
        }

        Box union(Box other) {
            return new Box(Math.min(left, other.left), Math.min(top, other.top), Math.max(right, other.right),
                    Math.max(bottom, other.bottom));
        }
    }

    /**
     * What one painted piece of path is: a rule one way or the other, or a shape.
     */
    enum Kind {
        HORIZONTAL, VERTICAL, SHAPE, FILLED_RECTANGLE
    }

    record Piece(Kind kind, Box box) {
    }

    private static final class Stop extends RuntimeException {
        Stop() {
            super("region scan cap reached", null, false, false);
        }
    }

    /** The operators that make up a shape, and those that place one. */
    private static final Set<String> SHAPES = Set.of("q", "Q", "cm", "Do", "re", "m", "l", "c", "v", "y", "h", "n", "W", "W*", "S", "s", "f", "F",
            "f*", "B", "B*", "b", "b*");

    /** One page's pass. */
    private static final class Engine extends PDFGraphicsStreamEngine {
        private final Instant deadline;
        private final long[] operators;
        private final PDRectangle crop;
        private final float pageArea;
        private final Deque<COSStream> forms = new ArrayDeque<>();
        /** Segments of the path being built: lines as two points, curves flagged. */
        private final List<float[]> path = new ArrayList<>();
        private final List<Box> rectangles = new ArrayList<>();
        private boolean pathHasCurve;
        private final List<Piece> pieces = new ArrayList<>();
        private Point2D.Float current;
        private Point2D.Float start;
        private int ignoredSaves;
        private boolean overflow;

        Engine(PDPage page, Instant deadline, long[] operators) {
            super(page);
            this.deadline = deadline;
            this.operators = operators;
            this.crop = page.getCropBox();
            this.pageArea = Math.max(1f, crop.getWidth() * crop.getHeight());
        }

        /** @return false when the operator cap stopped the scan */
        boolean scan() throws IOException {
            try {
                PdfStructure.pageStarts();
                BoundedTextStripper.chargePageContents(getPage());
                processPage(getPage());
                return true;
            } catch (Stop stop) {
                pieces.clear();
                return false;
            }
        }

        @Override
        protected void operatorException(Operator operator, List<COSBase> operands, IOException exception) throws IOException {
            if (exception instanceof MissingOperandException || exception instanceof EmptyGraphicsStackException) {
                return;
            }
            super.operatorException(operator, operands, exception);
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            long held = PdfStructure.operatorStarts();
            try {
                carryOut(operator, operands);
            } finally {
                PdfStructure.operatorEnds(held);
            }
        }

        private void carryOut(Operator operator, List<COSBase> operands) throws IOException {
            operators[0]++;
            if (operators[0] % OPERATORS_PER_DEADLINE_CHECK == 0 || Thread.currentThread().isInterrupted()) {
                requireBefore(deadline);
            }
            if (operators[0] > MAX_OPERATORS) {
                throw new Stop();
            }
            String name = operator.getName();
            if ("q".equals(name) && getGraphicsStackSize() >= MAX_SAVE_DEPTH) {
                ignoredSaves++;
                return;
            }
            if ("Q".equals(name) && ignoredSaves > 0) {
                ignoredSaves--;
                return;
            }
            if (!SHAPES.contains(name)) {
                return; // text, colours and images: PDFBox would build fonts and decode pixels, and
                        // no region needs them
            }
            super.processOperator(operator, operands);
        }

        @Override
        public void showForm(PDFormXObject form) throws IOException {
            showGuarded(form.getCOSObject(), () -> super.showForm(form));
        }

        @Override
        public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
            showGuarded(group.getCOSObject(), () -> super.showTransparencyGroup(group));
        }

        private interface Draw {
            void run() throws IOException;
        }

        private void showGuarded(COSStream stream, Draw draw) throws IOException {
            if (forms.size() >= MAX_FORM_DEPTH || forms.stream().anyMatch(open -> open == stream)) {
                return;
            }
            requireBefore(deadline);
            forms.addLast(stream);
            int outer = ignoredSaves;
            ignoredSaves = 0;
            try {
                draw.run();
            } catch (IOException malformed) {
                PdfDecodeBudget.requireNotExceeded();
            } finally {
                ignoredSaves = outer;
                forms.removeLast();
            }
        }

        @Override
        protected void showType3Glyph(Matrix matrix, PDType3Font font, int code, Vector displacement) {
            // a glyph is text, not a figure
        }

        @Override
        public void drawImage(PDImage image) {
            // embedded images are taken on their own
        }

        @Override
        public void shadingFill(COSName shadingName) {
            // a shading fills the clip, which is not tracked
        }

        @Override
        public void clip(int windingRule) {
            // the path that follows (n) ends it
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            float left = (float) Math.min(Math.min(p0.getX(), p1.getX()), Math.min(p2.getX(), p3.getX()));
            float right = (float) Math.max(Math.max(p0.getX(), p1.getX()), Math.max(p2.getX(), p3.getX()));
            float low = (float) Math.min(Math.min(p0.getY(), p1.getY()), Math.min(p2.getY(), p3.getY()));
            float high = (float) Math.max(Math.max(p0.getY(), p1.getY()), Math.max(p2.getY(), p3.getY()));
            if (room()) {
                rectangles.add(box(left, low, right, high));
            }
            current = new Point2D.Float((float) p0.getX(), (float) p0.getY());
            start = current;
        }

        @Override
        public void moveTo(float x, float y) {
            current = new Point2D.Float(x, y);
            start = current;
        }

        @Override
        public void lineTo(float x, float y) {
            if (current != null && room()) {
                path.add(new float[]{current.x, current.y, x, y});
            }
            current = new Point2D.Float(x, y);
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
            if (current != null && room()) {
                float left = Math.min(Math.min(current.x, x1), Math.min(x2, x3));
                float right = Math.max(Math.max(current.x, x1), Math.max(x2, x3));
                float low = Math.min(Math.min(current.y, y1), Math.min(y2, y3));
                float high = Math.max(Math.max(current.y, y1), Math.max(y2, y3));
                path.add(new float[]{left, low, right, high, 1});
                pathHasCurve = true;
            }
            current = new Point2D.Float(x3, y3);
        }

        @Override
        public Point2D getCurrentPoint() {
            return current;
        }

        @Override
        public void closePath() {
            if (current != null && start != null && room()) {
                path.add(new float[]{current.x, current.y, start.x, start.y});
            }
            current = start;
        }

        @Override
        public void endPath() {
            clearPath();
        }

        @Override
        public void strokePath() {
            paint(true, false);
        }

        @Override
        public void fillPath(int windingRule) {
            paint(false, true);
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            paint(true, true);
        }

        private boolean room() {
            if (path.size() + rectangles.size() + pieces.size() >= MAX_SEGMENTS_PER_PAGE) {
                overflow = true;
                return false;
            }
            return true;
        }

        private void clearPath() {
            path.clear();
            rectangles.clear();
            pathHasCurve = false;
            current = null;
            start = null;
        }

        /** Classifies the path just painted. */
        private void paint(boolean stroked, boolean filled) {
            for (Box rectangle : rectangles) {
                if (rectangle.area() >= BACKGROUND_SHARE * pageArea) {
                    continue;
                }
                if (rectangle.height() <= RULE_THICKNESS && rectangle.width() >= MIN_RULE_LENGTH) {
                    emit(new Piece(Kind.HORIZONTAL, rectangle));
                } else if (rectangle.width() <= RULE_THICKNESS && rectangle.height() >= MIN_RULE_LENGTH) {
                    emit(new Piece(Kind.VERTICAL, rectangle));
                } else if (stroked) {
                    emit(new Piece(Kind.HORIZONTAL, new Box(rectangle.left(), rectangle.top(), rectangle.right(), rectangle.top())));
                    emit(new Piece(Kind.HORIZONTAL,
                            new Box(rectangle.left(), rectangle.bottom(), rectangle.right(), rectangle.bottom())));
                    emit(new Piece(Kind.VERTICAL, new Box(rectangle.left(), rectangle.top(), rectangle.left(), rectangle.bottom())));
                    emit(new Piece(Kind.VERTICAL, new Box(rectangle.right(), rectangle.top(), rectangle.right(), rectangle.bottom())));
                    if (filled) {
                        emit(new Piece(Kind.FILLED_RECTANGLE, rectangle));
                    }
                } else if (filled && rectangle.width() > RULE_THICKNESS && rectangle.height() > RULE_THICKNESS) {
                    emit(new Piece(Kind.FILLED_RECTANGLE, rectangle));
                }
            }
            if (!path.isEmpty()) {
                paintPath(filled);
            }
            clearPath();
        }

        /**
         * Adds a classified piece, charging it against the page's cap: one painted
         * rectangle can make several pieces, so the cap is on the pieces emitted.
         */
        private void emit(Piece piece) {
            if (pieces.size() >= MAX_SEGMENTS_PER_PAGE) {
                overflow = true;
                return;
            }
            pieces.add(piece);
        }

        private void paintPath(boolean filled) {
            Box bounds = null;
            boolean straight = !pathHasCurve;
            List<Piece> rules = new ArrayList<>();
            for (float[] segment : path) {
                Box box = segment.length == 5
                        ? box(segment[0], segment[1], segment[2], segment[3])
                        : box(Math.min(segment[0], segment[2]), Math.min(segment[1], segment[3]), Math.max(segment[0], segment[2]),
                                Math.max(segment[1], segment[3]));
                bounds = bounds == null ? box : bounds.union(box);
                if (segment.length == 5) {
                    continue;
                }
                if (box.height() <= 1f && box.width() >= MIN_RULE_LENGTH) {
                    rules.add(new Piece(Kind.HORIZONTAL, box));
                } else if (box.width() <= 1f && box.height() >= MIN_RULE_LENGTH) {
                    rules.add(new Piece(Kind.VERTICAL, box));
                } else if (box.width() > 1f || box.height() > 1f) {
                    straight = false; // a diagonal: a drawing, not a grid
                }
            }
            if (bounds == null || bounds.area() >= BACKGROUND_SHARE * pageArea) {
                return;
            }
            if (straight && !filled) {
                rules.forEach(this::emit);
            } else if (straight && bounds.height() <= RULE_THICKNESS && bounds.width() >= MIN_RULE_LENGTH) {
                emit(new Piece(Kind.HORIZONTAL, bounds));
            } else if (straight && bounds.width() <= RULE_THICKNESS && bounds.height() >= MIN_RULE_LENGTH) {
                emit(new Piece(Kind.VERTICAL, bounds));
            } else {
                emit(new Piece(Kind.SHAPE, bounds));
            }
        }

        /**
         * A box from PDF coordinates (bottom-left origin) to crop-box top-left ones.
         */
        private Box box(float left, float low, float right, float high) {
            return new Box(left - crop.getLowerLeftX(), flip(high), right - crop.getLowerLeftX(), flip(low));
        }

        private float flip(float y) {
            return crop.getUpperRightY() - y;
        }

        PageRegions regions() {
            if (overflow) {
                return PageRegions.NONE;
            }
            return classify(pieces, crop.getWidth(), crop.getHeight());
        }
    }

    /** The regions a page's painted pieces make. */
    static PageRegions classify(List<Piece> pieces, float pageWidth, float pageHeight) {
        List<Piece> rules = new ArrayList<>();
        List<Piece> others = new ArrayList<>();
        for (Piece piece : pieces) {
            (piece.kind() == Kind.HORIZONTAL || piece.kind() == Kind.VERTICAL ? rules : others).add(piece);
        }
        List<Box> tables = new ArrayList<>();
        Map<Box, List<Piece>> tableRules = new IdentityHashMap<>();
        for (List<Piece> cluster : clusters(rules, GRID_TOLERANCE)) {
            long horizontal = cluster.stream().filter(p -> p.kind() == Kind.HORIZONTAL).count();
            long vertical = cluster.size() - horizontal;
            Box bounds = bounds(cluster);
            if (horizontal >= MIN_RULES_EACH_WAY && vertical >= MIN_RULES_EACH_WAY && bounds.width() >= MIN_TABLE_WIDTH
                    && bounds.height() >= MIN_TABLE_HEIGHT) {
                tables.add(bounds);
                tableRules.put(bounds, cluster);
            }
        }
        List<Piece> shapes = new ArrayList<>();
        for (Piece piece : others) {
            boolean shadedCell = piece.kind() == Kind.FILLED_RECTANGLE && tables.stream().anyMatch(t -> t.contains(piece.box()));
            if (!shadedCell) {
                shapes.add(piece);
            }
        }
        List<Box> figures = new ArrayList<>();
        for (List<Piece> cluster : clusters(shapes, FIGURE_GAP)) {
            Box bounds = bounds(cluster);
            boolean big = cluster.stream().anyMatch(p -> p.box().area() >= LARGE_SHAPE_AREA);
            if ((cluster.size() >= MIN_FIGURE_SHAPES || big) && bounds.width() >= MIN_FIGURE_EDGE && bounds.height() >= MIN_FIGURE_EDGE) {
                figures.add(bounds);
            }
        }
        // A figure that reaches into a ruled region — a chart over a partial grid —
        // takes the region in: it is rendered once, as a figure.
        List<Box> keptTables = new ArrayList<>();
        for (Box table : tables) {
            boolean merged = false;
            for (int i = 0; i < figures.size(); i++) {
                if (figures.get(i).near(table, 0)) {
                    figures.set(i, figures.get(i).union(table));
                    merged = true;
                }
            }
            if (!merged) {
                keptTables.add(table);
            }
        }
        List<Box> chosenTables = chosen(keptTables);
        List<Region> tableRegions = new ArrayList<>();
        List<Grid> grids = new ArrayList<>();
        for (Box table : chosenTables) {
            Region region = withMargin(table, pageWidth, pageHeight);
            if (region != null) {
                tableRegions.add(region);
                grids.add(grid(table, tableRules.getOrDefault(table, List.of())));
            }
        }
        return new PageRegions(tableRegions, largest(figures, pageWidth, pageHeight), grids);
    }

    /** The cluster's rules as a grid. */
    private static Grid grid(Box bounds, List<Piece> rules) {
        List<Rule> horizontal = new ArrayList<>();
        List<Rule> vertical = new ArrayList<>();
        for (Piece piece : rules) {
            Box b = piece.box();
            if (piece.kind() == Kind.HORIZONTAL) {
                horizontal.add(new Rule((b.top() + b.bottom()) / 2f, b.left(), b.right()));
            } else if (piece.kind() == Kind.VERTICAL) {
                vertical.add(new Rule((b.left() + b.right()) / 2f, b.top(), b.bottom()));
            }
        }
        return new Grid(bounds.left(), bounds.top(), bounds.right(), bounds.bottom(), horizontal, vertical);
    }

    /**
     * At most {@link #MAX_REGIONS_PER_PAGE} boxes, the largest, in reading order
     * (top to bottom).
     */
    private static List<Box> chosen(List<Box> boxes) {
        List<Box> sorted = new ArrayList<>(boxes);
        sorted.sort((a, b) -> Float.compare(b.area(), a.area()));
        List<Box> kept = new ArrayList<>(sorted.subList(0, Math.min(MAX_REGIONS_PER_PAGE, sorted.size())));
        kept.sort((a, b) -> Float.compare(a.top(), b.top()));
        return kept;
    }

    /** A box with the rendering margin, clipped to the page; null when empty. */
    private static Region withMargin(Box box, float pageWidth, float pageHeight) {
        float left = Math.max(0, box.left() - MARGIN);
        float top = Math.max(0, box.top() - MARGIN);
        float right = Math.min(pageWidth, box.right() + MARGIN);
        float bottom = Math.min(pageHeight, box.bottom() + MARGIN);
        return right > left && bottom > top ? new Region(left, top, right - left, bottom - top) : null;
    }

    /**
     * At most {@link #MAX_REGIONS_PER_PAGE}, the largest first, with a margin,
     * clipped to the page.
     */
    private static List<Region> largest(List<Box> boxes, float pageWidth, float pageHeight) {
        List<Box> sorted = new ArrayList<>(boxes);
        sorted.sort((a, b) -> Float.compare(b.area(), a.area()));
        List<Region> regions = new ArrayList<>();
        for (Box box : sorted.subList(0, Math.min(MAX_REGIONS_PER_PAGE, sorted.size()))) {
            Region region = withMargin(box, pageWidth, pageHeight);
            if (region != null) {
                regions.add(region);
            }
        }
        // reading order: top to bottom
        regions.sort((a, b) -> Float.compare(a.y(), b.y()));
        return Collections.unmodifiableList(regions);
    }

    private static Box bounds(List<Piece> pieces) {
        Box bounds = pieces.getFirst().box();
        for (Piece piece : pieces) {
            bounds = bounds.union(piece.box());
        }
        return bounds;
    }

    /**
     * Pieces grouped by nearness (union-find, quadratic in a page's capped piece
     * count).
     */
    private static List<List<Piece>> clusters(List<Piece> pieces, float gap) {
        int[] parent = new int[pieces.size()];
        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < pieces.size(); i++) {
            for (int j = i + 1; j < pieces.size(); j++) {
                if (pieces.get(i).box().near(pieces.get(j).box(), gap)) {
                    parent[root(parent, i)] = root(parent, j);
                }
            }
        }
        Map<Integer, List<Piece>> groups = new TreeMap<>();
        for (int i = 0; i < pieces.size(); i++) {
            groups.computeIfAbsent(root(parent, i), k -> new ArrayList<>()).add(pieces.get(i));
        }
        return new ArrayList<>(groups.values());
    }

    private static int root(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }
}
