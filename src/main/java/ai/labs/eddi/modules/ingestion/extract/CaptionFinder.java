/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds an image's caption: the nearest line of the same page, directly below
 * or above the image and overlapping it horizontally, within {@value #MAX_GAP}
 * points, that starts like a caption — "Figure", "Fig.", "Abb.", "Abbildung",
 * "Table", "Tabelle" or "Chart", not followed by a letter (so "Figure 3", "Fig.
 * 3", "Abb.2" and "Table 1:" do, "Figures" and "Charter" do not). Below wins a
 * tie.
 *
 * <p>
 * The caption is <b>data from the document</b>: cleaned of control and
 * formatting characters, cut to {@value #MAX_CHARACTERS} characters, and used
 * only as the image's alt text — never in a log line, a metric, a file name or
 * a warning.
 */
final class CaptionFinder {

    /** How far a caption may stand from the image, in points: half an inch. */
    static final float MAX_GAP = 36f;

    /** Longest caption kept, in characters; a longer one is cut and ends in "…". */
    static final int MAX_CHARACTERS = 300;

    static final Pattern CAPTION = Pattern.compile("^(?:Figure|Fig\\.|Abb\\.|Abbildung|Table|Tabelle|Chart)(?!\\p{L})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private CaptionFinder() {
    }

    /**
     * @param lines
     *            the page's laid-out lines
     * @param left
     *            the image's left edge, in points from the page's left
     * @param top
     *            the image's top edge, in points from the page's top
     * @param width
     *            the image's width on the page
     * @param height
     *            the image's height on the page
     * @return the cleaned caption, or null
     */
    static String find(List<Line> lines, float left, float top, float width, float height) {
        float bottom = top + height;
        float right = left + width;
        String best = null;
        float bestGap = Float.MAX_VALUE;
        for (Line line : lines) {
            String text = line.text() == null ? "" : line.text().strip();
            if (text.isEmpty() || !CAPTION.matcher(text).find()) {
                continue;
            }
            if (line.xEnd() < left - MAX_GAP || line.x() > right + MAX_GAP) {
                continue; // beside another column
            }
            float lineBottom = line.top() + Math.max(line.fontSize(), 1f);
            float below = line.top() - bottom;
            float above = top - lineBottom;
            // A line that overlaps the image's edge a little (a tight layout) still counts
            float slack = Math.max(line.fontSize(), 1f) / 2;
            float gap;
            if (below >= -slack && below <= MAX_GAP) {
                gap = Math.max(0, below);
            } else if (above >= -slack && above <= MAX_GAP) {
                gap = Math.max(0, above) + 0.001f; // below wins a tie
            } else {
                continue;
            }
            if (gap < bestGap) {
                bestGap = gap;
                best = text;
            }
        }
        return best == null ? null : clean(best);
    }

    /**
     * Control and formatting characters (line breaks, bidirectional overrides)
     * become spaces, runs of space one, at most {@value #MAX_CHARACTERS} code
     * points are kept, the last of a cut caption "…". Null when nothing is left.
     */
    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        // Code points kept so far, spaces included; one more than the cap is read, so
        // a caption of exactly the cap is kept whole and a longer one cut
        int[] kept = new int[MAX_CHARACTERS + 1];
        int count = 0;
        boolean space = false;
        for (int i = 0; i < raw.length() && count <= MAX_CHARACTERS;) {
            int codePoint = raw.codePointAt(i);
            i += Character.charCount(codePoint);
            int type = Character.getType(codePoint);
            boolean blank = Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
                    || Character.isISOControl(codePoint) || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE;
            if (blank) {
                space = count > 0;
                continue;
            }
            if (space) {
                kept[count++] = ' ';
                space = false;
                if (count > MAX_CHARACTERS) {
                    break;
                }
            }
            kept[count++] = codePoint;
        }
        if (count == 0) {
            return null;
        }
        if (count > MAX_CHARACTERS) {
            int end = MAX_CHARACTERS - 1;
            while (end > 0 && kept[end - 1] == ' ') {
                end--;
            }
            return new String(kept, 0, end) + "…";
        }
        return new String(kept, 0, count);
    }
}
