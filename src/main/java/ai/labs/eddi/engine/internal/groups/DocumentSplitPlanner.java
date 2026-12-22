/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Turns a document's chapters into the chapter tasks of a {@code documentSplit}
 * (WP 3.2). Pure: no store, no model, no clock.
 * <p>
 * <b>Chapters are fitted to the team, never refused for their number.</b> The
 * team takes {@code takers × maxUnitsPerMember} tasks. When the document has
 * more chapters, adjacent ones are merged — the pair with the fewest tokens
 * first, preferring a pair that still fits {@code maxUnitTokens}, whole pages
 * only — until they fit. A merged task covers its chapters' pages and has no
 * chapter id of its own.
 * <p>
 * <b>The one refusal:</b> merging is bounded by what one member would have read
 * anyway — {@code maxUnitsPerMember × maxUnitTokens} tokens. When fitting the
 * chapters to the team would put more than that into one task, the team is too
 * small for the document, and the plan is refused naming the numbers.
 * <p>
 * Tasks are handed out round-robin over the takers, in document order, so no
 * member gets more than {@code maxUnitsPerMember} by construction.
 *
 * @since 6.7.0
 */
public final class DocumentSplitPlanner {

    /** The longest chapter title a task carries; titles come from the PDF. */
    public static final int MAX_TITLE_CHARS = 200;

    /**
     * Control and format characters (bidi overrides, zero-width joiners) a PDF
     * title must not smuggle into a task.
     */
    private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Co}\\p{Cn}\\u2028\\u2029]");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private DocumentSplitPlanner() {
    }

    /**
     * One chapter task.
     *
     * @param unit
     *            the chapter id ({@code u3}), or {@code null} for a task that
     *            merges several chapters
     * @param firstUnit
     *            the id of its first chapter
     * @param lastUnit
     *            the id of its last chapter (the first, when not merged)
     * @param title
     *            safe to show: control characters removed, at most
     *            {@value #MAX_TITLE_CHARS} characters
     * @param firstPage
     *            1-based, inclusive
     * @param lastPage
     *            1-based, inclusive
     * @param estimatedTokens
     *            the chapters' token estimate
     * @param order
     *            0-based position in the document — the task's priority
     * @param assigneeId
     *            the member that takes it
     */
    public record PlannedUnit(String unit, String firstUnit, String lastUnit, String title, int firstPage, int lastPage,
            long estimatedTokens, int order, String assigneeId) {

        /** {@code "12-19"}: the authoritative page range. */
        public String pages() {
            return firstPage + "-" + lastPage;
        }

        /** {@code u3}, or {@code u3–u5} for a merged task. */
        public String label() {
            return unit != null ? unit : firstUnit + "–" + lastUnit;
        }

        public boolean merged() {
            return unit == null;
        }
    }

    /**
     * The plan, or why there is none.
     *
     * @param units
     *            the tasks, in document order; empty when refused
     * @param chapters
     *            how many chapters the document has
     * @param capacity
     *            how many tasks the team takes
     * @param refusal
     *            why the run is refused, naming the numbers; {@code null} when it
     *            is not
     */
    public record Plan(List<PlannedUnit> units, int chapters, int capacity, String refusal) {

        public Plan {
            units = List.copyOf(units);
        }

        public boolean refused() {
            return refusal != null;
        }

        /** Whether chapters were merged to fit the team. */
        public boolean merged() {
            return !refused() && units.size() < chapters;
        }
    }

    /**
     * @param leaves
     *            the document's leaf chapters, in document order (they cover every
     *            page once)
     * @param takers
     *            the members that may take a chapter, in the order they are handed
     *            out; at least one
     * @param maxUnitsPerMember
     *            at least 1
     * @param maxUnitTokens
     *            the split's token budget per chapter, at least 1
     */
    public static Plan plan(List<DocumentUnit> leaves, List<String> takers, int maxUnitsPerMember, int maxUnitTokens) {
        Objects.requireNonNull(leaves, "leaves");
        if (takers == null || takers.isEmpty()) {
            return new Plan(List.of(), leaves.size(), 0, "no member can take a chapter");
        }
        int perMember = Math.max(1, maxUnitsPerMember);
        long tokenBudget = Math.max(1, maxUnitTokens);
        long capacityLong = (long) takers.size() * perMember;
        int capacity = (int) Math.min(Integer.MAX_VALUE, capacityLong);

        List<Segment> segments = new ArrayList<>(leaves.size());
        for (DocumentUnit leaf : leaves) {
            segments.add(new Segment(leaf, leaf, Math.max(0, leaf.estimatedTokens())));
        }
        while (segments.size() > capacity) {
            int at = cheapestPair(segments, tokenBudget);
            Segment left = segments.get(at);
            Segment right = segments.remove(at + 1);
            segments.set(at, new Segment(left.first, right.last, left.tokens + right.tokens));
        }

        long memberShare = tokenBudget * perMember;
        if (segments.size() < leaves.size()) {
            long largest = segments.stream().mapToLong(Segment::tokens).max().orElse(0);
            if (largest > memberShare) {
                return new Plan(List.of(), leaves.size(), capacity, ("the document has %d chapters and the team takes %d tasks (%d members × "
                        + "maxUnitsPerMember %d); merged to fit, one task would hold about %d tokens, more than one member's share of %d "
                        + "(maxUnitsPerMember %d × maxUnitTokens %d). Add members or raise maxUnitsPerMember")
                        .formatted(leaves.size(), capacity, takers.size(), perMember, largest, memberShare, perMember, tokenBudget));
            }
        }

        List<PlannedUnit> units = new ArrayList<>(segments.size());
        for (int i = 0; i < segments.size(); i++) {
            Segment s = segments.get(i);
            boolean merged = s.first != s.last;
            units.add(new PlannedUnit(merged ? null : s.first.id(), s.first.id(), s.last.id(), title(s), s.first.firstPage(),
                    s.last.lastPage(), s.tokens, i, takers.get(i % takers.size())));
        }
        return new Plan(units, leaves.size(), capacity, null);
    }

    /**
     * The left index of the adjacent pair to merge: the fewest tokens among the
     * pairs that still fit the budget, else the fewest tokens overall; the earliest
     * on a tie.
     */
    private static int cheapestPair(List<Segment> segments, long tokenBudget) {
        int bestFitting = -1;
        int bestAny = 0;
        long bestFittingSum = Long.MAX_VALUE;
        long bestAnySum = Long.MAX_VALUE;
        for (int i = 0; i + 1 < segments.size(); i++) {
            long sum = segments.get(i).tokens + segments.get(i + 1).tokens;
            if (sum < bestAnySum) {
                bestAnySum = sum;
                bestAny = i;
            }
            if (sum <= tokenBudget && sum < bestFittingSum) {
                bestFittingSum = sum;
                bestFitting = i;
            }
        }
        return bestFitting >= 0 ? bestFitting : bestAny;
    }

    private static String title(Segment s) {
        String first = safeTitle(s.first.title());
        if (s.first == s.last) {
            return first != null ? first : "pages " + s.first.firstPage() + "-" + s.first.lastPage();
        }
        String last = safeTitle(s.last.title());
        String joined = (first != null ? first : s.first.id()) + " … " + (last != null ? last : s.last.id());
        return cap(joined);
    }

    /**
     * A PDF-supplied title made safe to show: control and format characters
     * removed, whitespace collapsed, at most {@value #MAX_TITLE_CHARS} characters;
     * {@code null} when nothing is left. The title stays data: it is never part of
     * a template's source.
     */
    public static String safeTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = SPACES.matcher(UNSAFE.matcher(raw).replaceAll(" ")).replaceAll(" ").strip();
        return cleaned.isEmpty() ? null : cap(cleaned);
    }

    private static String cap(String text) {
        if (text.length() <= MAX_TITLE_CHARS) {
            return text;
        }
        int end = MAX_TITLE_CHARS - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "…";
    }

    private record Segment(DocumentUnit first, DocumentUnit last, long tokens) {
    }
}
