/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What one page's laid-out lines say about its layout: the body font size,
 * which lines are headings, whether the text stands in columns, and the reading
 * order. Pure; the lines come from {@link BoundedTextStripper}'s
 * {@link BoundedTextStripper.LineListener}.
 *
 * <p>
 * Heuristics, kept conservative: a page they cannot read gives no headings and
 * no columns, never an error.
 */
final class PageLayout {

    /**
     * A line is a heading when its font is at least this many times the page's body
     * size.
     */
    static final float HEADING_RATIO = 1.2f;

    /** A heading is short: at most this many characters. */
    static final int MAX_HEADING_CHARACTERS = 100;

    /** Lines a page needs before columns are looked for. */
    static final int MIN_COLUMN_LINES = 6;

    /**
     * The empty horizontal space, in points, that must separate two columns: half
     * an inch.
     */
    static final float MIN_COLUMN_GAP = 36f;

    /**
     * The narrowest run of glyphs, in points, that counts as a column's line when
     * PDFBox laid out a whole row as one line: two inches. A run narrower than that
     * beside a gap is a page number in a contents page or the key of a form, which
     * PDFBox already reads in the right order.
     */
    static final float MIN_COLUMN_WIDTH = 144f;

    /**
     * A line wider than this share of the page's text width runs across any column
     * gap: a header, a footer, a caption.
     */
    static final float WIDE_LINE_SHARE = 0.6f;

    /** At most one body line in this many may be set aside as wide. */
    static final int MAX_WIDE_LINES_PER = 5;

    /**
     * Lines of one size whose tops are at most this many font sizes apart follow
     * each other as the lines of one paragraph do.
     */
    static final float RUN_LEADING = 1.6f;

    /**
     * A heading wraps onto at most this many lines. A longer run of large lines is
     * text set larger than most of its page, not a heading.
     */
    static final int MAX_HEADING_LINES = 3;

    private PageLayout() {
    }

    /**
     * One laid-out line.
     *
     * @param top
     *            distance of the line's top from the page's top, in points
     * @param segments
     *            its runs of glyphs as left and right edges in pairs, as
     *            {@link BoundedTextStripper.LineListener#line} reports them
     */
    record Line(String text, float x, float xEnd, float top, float fontSize, float[] segments) {

        Line {
            Objects.requireNonNull(segments, "segments");
            if (segments.length % 2 != 0) {
                throw new IllegalArgumentException("segments are left and right edges in pairs, got " + segments.length + " values");
            }
        }

        /** A line of one run, {@code x} to {@code xEnd}. */
        Line(String text, float x, float xEnd, float top, float fontSize) {
            this(text, x, xEnd, top, fontSize, new float[]{x, xEnd});
        }

        /** Characters other than white space. */
        int weight() {
            int count = 0;
            for (int i = 0; i < text.length(); i++) {
                if (!Character.isWhitespace(text.charAt(i))) {
                    count++;
                }
            }
            return count;
        }
    }

    /**
     * The body font size: the median font size of the page's characters, so the
     * size most of its text is set in. 0 for a page without text.
     */
    static float bodySize(List<Line> lines) {
        List<Line> bySize = new ArrayList<>(lines);
        bySize.sort(Comparator.comparingDouble(Line::fontSize));
        long total = 0;
        for (Line line : bySize) {
            total += line.weight();
        }
        if (total == 0) {
            return 0f;
        }
        long seen = 0;
        for (Line line : bySize) {
            seen += line.weight();
            if (seen * 2 >= total) {
                return line.fontSize();
            }
        }
        return bySize.getLast().fontSize();
    }

    /**
     * A short line with a letter in it, set at least {@link #HEADING_RATIO} times
     * the body size.
     */
    static boolean isHeading(Line line, float bodySize) {
        if (bodySize <= 0 || line.fontSize() < bodySize * HEADING_RATIO) {
            return false;
        }
        String text = line.text().strip();
        return !text.isEmpty() && text.length() <= MAX_HEADING_CHARACTERS
                && text.codePoints().anyMatch(Character::isLetter);
    }

    /**
     * Which lines of a page, given in reading order, are headings:
     * {@link #isHeading} lines that stand apart from their neighbours. The body
     * size is the page's own, so on a page that is mostly small print (footnotes, a
     * table, an index) every line of ordinary text is "large" — but ordinary text
     * comes as paragraphs. A run of more than {@link #MAX_HEADING_LINES} large
     * lines of one size, each closely below the one before ({@link #RUN_LEADING}),
     * is such a paragraph and none of it is a heading. A short run, or a large line
     * with space or another size around it, is.
     *
     * @return the heading lines, by identity: ask with the instances of
     *         {@code ordered}
     */
    static Set<Line> headings(List<Line> ordered, float bodySize) {
        Set<Line> headings = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Line> run = new ArrayList<>();
        for (Line line : ordered) {
            if (line.text().isBlank()) {
                continue;
            }
            boolean candidate = isHeading(line, bodySize);
            if (!candidate || !continuesRun(run, line)) {
                closeRun(run, headings);
            }
            if (candidate) {
                run.add(line);
            }
        }
        closeRun(run, headings);
        return headings;
    }

    private static boolean continuesRun(List<Line> run, Line line) {
        if (run.isEmpty()) {
            return false;
        }
        Line previous = run.getLast();
        float larger = Math.max(previous.fontSize(), line.fontSize());
        return Math.abs(previous.fontSize() - line.fontSize()) <= 0.05f * larger && line.top() > previous.top()
                && line.top() - previous.top() <= RUN_LEADING * larger;
    }

    private static void closeRun(List<Line> run, Set<Line> headings) {
        if (run.size() <= MAX_HEADING_LINES) {
            headings.addAll(run);
        }
        run.clear();
    }

    /**
     * Whether the page's body text stands in two or more columns: its lines' left
     * edges fall into two groups at least {@link #MIN_COLUMN_GAP} apart, each with
     * a quarter of the lines and at least three, and every line of the left group
     * ends before the right group begins. An indented paragraph fails the last
     * test, since its lines run across the gap.
     *
     * <p>
     * A line whose runs of glyphs are all at least {@link #MIN_COLUMN_WIDTH} wide
     * counts as one line per run: a file that writes each row's left entry and then
     * its right entry has them laid out as one line across the gutter.
     *
     * <p>
     * Runs that span most of the text's width (a running header or footer, a
     * caption, an abstract) are set aside first, as long as they are at most one in
     * {@link #MAX_WIDE_LINES_PER} of the body runs: one of them would otherwise run
     * across the gap and hide the columns. When more runs are that wide, the page
     * is prose and they stay.
     */
    static boolean multiColumn(List<Line> lines, float bodySize) {
        List<Span> body = new ArrayList<>();
        for (Line line : lines) {
            if (!isHeading(line, bodySize) && !line.text().isBlank()) {
                addSpans(line, body);
            }
        }
        if (body.size() < MIN_COLUMN_LINES) {
            return false;
        }
        float left = Float.POSITIVE_INFINITY;
        float right = Float.NEGATIVE_INFINITY;
        for (Span span : body) {
            left = Math.min(left, span.x());
            right = Math.max(right, span.xEnd());
        }
        float wideFrom = (right - left) * WIDE_LINE_SHARE;
        List<Span> narrow = new ArrayList<>(body.size());
        for (Span span : body) {
            if (span.xEnd() - span.x() <= wideFrom) {
                narrow.add(span);
            }
        }
        if ((body.size() - narrow.size()) * MAX_WIDE_LINES_PER <= body.size() && narrow.size() >= MIN_COLUMN_LINES) {
            body = narrow;
        }
        body.sort(Comparator.comparingDouble(Span::x));
        int least = Math.max(3, (body.size() + 3) / 4);
        // One pass, the left group's right edge carried along: a page may hold
        // many thousands of lines.
        float leftEnd = Float.NEGATIVE_INFINITY;
        for (int split = 1; split <= body.size() - least; split++) {
            leftEnd = Math.max(leftEnd, body.get(split - 1).xEnd());
            if (split < least) {
                continue;
            }
            float rightStart = body.get(split).x();
            if (rightStart - body.get(split - 1).x() >= MIN_COLUMN_GAP && leftEnd < rightStart) {
                return true;
            }
        }
        return false;
    }

    /** A run of glyphs across a page: a whole line, or one column's part of it. */
    private record Span(float x, float xEnd) {
    }

    private static void addSpans(Line line, List<Span> body) {
        float[] segments = line.segments();
        boolean columns = segments.length > 2;
        for (int i = 0; columns && i + 1 < segments.length; i += 2) {
            columns = segments[i + 1] - segments[i] >= MIN_COLUMN_WIDTH;
        }
        if (!columns) {
            body.add(new Span(line.x(), line.xEnd()));
            return;
        }
        for (int i = 0; i + 1 < segments.length; i += 2) {
            body.add(new Span(segments[i], segments[i + 1]));
        }
    }

    /**
     * The lines in reading order: top to bottom, and left to right among lines at
     * the same height. Lines whose tops lie within half the smaller font size of a
     * row's first line join that row and take its top, so equal heights compare
     * equal.
     */
    static List<Line> readingOrder(List<Line> lines) {
        List<Line> byTop = new ArrayList<>(lines);
        byTop.sort(Comparator.comparingDouble(Line::top).thenComparingDouble(Line::x));
        List<Line> ordered = new ArrayList<>(byTop.size());
        List<Line> row = new ArrayList<>();
        for (Line line : byTop) {
            if (!row.isEmpty()) {
                Line first = row.getFirst();
                float tolerance = Math.min(first.fontSize(), line.fontSize()) / 2;
                if (line.top() - first.top() > tolerance) {
                    flush(row, ordered);
                }
            }
            row.add(line);
        }
        flush(row, ordered);
        return ordered;
    }

    private static void flush(List<Line> row, List<Line> ordered) {
        if (row.isEmpty()) {
            return;
        }
        float top = row.getFirst().top();
        row.sort(Comparator.comparingDouble(Line::x));
        for (Line line : row) {
            ordered.add(new Line(line.text(), line.x(), line.xEnd(), top, line.fontSize(), line.segments()));
        }
        row.clear();
    }
}
