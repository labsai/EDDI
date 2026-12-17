/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.engine.internal.groups.DocumentSplitPlanner.Plan;
import ai.labs.eddi.engine.internal.groups.DocumentSplitPlanner.PlannedUnit;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentSplitPlanner — chapters fitted to the team")
class DocumentSplitPlannerTest {

    private static final List<String> THREE = List.of("a", "b", "c");

    /**
     * {@code count} chapters of {@code pages} pages each, {@code tokens} tokens
     * each.
     */
    static List<DocumentUnit> chapters(int count, int pages, int tokens) {
        List<DocumentUnit> units = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int first = i * pages + 1;
            units.add(new DocumentUnit("u" + (i + 1), "Chapter " + (i + 1), 1, null, first, first + pages - 1, tokens, 0, 0, 0));
        }
        return units;
    }

    /**
     * Every page of {@code 1..pageCount} is covered by exactly one task, in order.
     */
    private static void assertCoversEveryPageOnce(List<PlannedUnit> units, int pageCount) {
        int next = 1;
        for (PlannedUnit unit : units) {
            assertEquals(next, unit.firstPage(), "tasks must be contiguous and in document order: " + units);
            assertTrue(unit.lastPage() >= unit.firstPage());
            next = unit.lastPage() + 1;
        }
        assertEquals(pageCount + 1, next, "the last task must end on the last page");
    }

    @Test
    @DisplayName("3 members × 6 with a 40-chapter manifest → 18 tasks covering every page exactly once")
    void fortyChaptersThreeMembers() {
        Plan plan = DocumentSplitPlanner.plan(chapters(40, 3, 1_000), THREE, 6, 12_000);

        assertFalse(plan.refused(), plan.refusal());
        assertEquals(18, plan.units().size());
        assertEquals(40, plan.chapters());
        assertEquals(18, plan.capacity());
        assertTrue(plan.merged());
        assertCoversEveryPageOnce(plan.units(), 120);
        Map<String, Integer> perMember = new HashMap<>();
        for (int i = 0; i < plan.units().size(); i++) {
            PlannedUnit unit = plan.units().get(i);
            assertEquals(i, unit.order(), "priority is the document order");
            assertEquals(THREE.get(i % 3), unit.assigneeId(), "round-robin in document order");
            perMember.merge(unit.assigneeId(), 1, Integer::sum);
        }
        perMember.values().forEach(n -> assertTrue(n <= 6, "no member above maxUnitsPerMember: " + perMember));
        long totalTokens = plan.units().stream().mapToLong(PlannedUnit::estimatedTokens).sum();
        assertEquals(40_000, totalTokens, "merging keeps every chapter's tokens");
    }

    @Test
    @DisplayName("within capacity, one task per chapter with its id and title")
    void withinCapacity_oneTaskPerChapter() {
        Plan plan = DocumentSplitPlanner.plan(chapters(5, 4, 2_000), THREE, 6, 12_000);

        assertEquals(5, plan.units().size());
        assertFalse(plan.merged());
        PlannedUnit third = plan.units().get(2);
        assertEquals("u3", third.unit());
        assertEquals("u3", third.label());
        assertEquals("Chapter 3", third.title());
        assertEquals("9-12", third.pages());
        assertFalse(third.merged());
        assertCoversEveryPageOnce(plan.units(), 20);
    }

    @Test
    @DisplayName("a merged task has no chapter id of its own, only its pages and both ends' labels")
    void mergedTask_hasNoUnitId() {
        Plan plan = DocumentSplitPlanner.plan(chapters(4, 2, 100), List.of("a"), 2, 12_000);

        assertEquals(2, plan.units().size());
        PlannedUnit first = plan.units().getFirst();
        assertNull(first.unit());
        assertTrue(first.merged());
        assertEquals("u1–u2", first.label());
        assertEquals("1-4", first.pages());
        assertEquals("Chapter 1 … Chapter 2", first.title());
    }

    @Test
    @DisplayName("the smallest neighbours merge first")
    void smallestNeighboursMergeFirst() {
        List<DocumentUnit> units = List.of(unit("u1", 1, 1, 5_000), unit("u2", 2, 2, 100), unit("u3", 3, 3, 100),
                unit("u4", 4, 4, 5_000));

        Plan plan = DocumentSplitPlanner.plan(units, List.of("a"), 3, 12_000);

        assertEquals(List.of("u1", "u2–u3", "u4"), plan.units().stream().map(PlannedUnit::label).toList());
    }

    @Test
    @DisplayName("a pair that still fits maxUnitTokens is preferred over a cheaper one that cannot exist")
    void prefersAPairWithinTheTokenBudget() {
        // u2+u3 = 9,000 fits 10,000; u1+u2 = 13,000 and u3+u4 = 11,000 do not.
        List<DocumentUnit> units = List.of(unit("u1", 1, 1, 8_000), unit("u2", 2, 2, 5_000), unit("u3", 3, 3, 4_000),
                unit("u4", 4, 4, 7_000));

        Plan plan = DocumentSplitPlanner.plan(units, List.of("a"), 3, 10_000);

        assertEquals(List.of("u1", "u2–u3", "u4"), plan.units().stream().map(PlannedUnit::label).toList());
    }

    @Test
    @DisplayName("refused only when one task would exceed a member's whole share, naming the numbers")
    void refusedWhenATaskExceedsAMembersShare() {
        // 10 chapters of 10,000 tokens, one member taking 2: each task would hold
        // 50,000 tokens, more than 2 × 12,000.
        Plan plan = DocumentSplitPlanner.plan(chapters(10, 1, 10_000), List.of("a"), 2, 12_000);

        assertTrue(plan.refused());
        assertTrue(plan.units().isEmpty());
        assertTrue(plan.refusal().contains("10 chapters"), plan.refusal());
        assertTrue(plan.refusal().contains("2 tasks"), plan.refusal());
        assertTrue(plan.refusal().contains("24000"), plan.refusal());
    }

    @Test
    @DisplayName("no member that can take a chapter → refused")
    void noTakers_refused() {
        assertTrue(DocumentSplitPlanner.plan(chapters(3, 1, 10), List.of(), 6, 12_000).refused());
    }

    @Test
    @DisplayName("a PDF title is made safe: control and format characters removed, capped at 200 characters")
    void titlesAreMadeSafe() {
        assertEquals("Market overview", DocumentSplitPlanner.safeTitle("Market\u0000‮ overview\n"));
        String longTitle = DocumentSplitPlanner.safeTitle("x".repeat(500));
        assertEquals(DocumentSplitPlanner.MAX_TITLE_CHARS, longTitle.length());
        assertTrue(longTitle.endsWith("…"));
        assertNull(DocumentSplitPlanner.safeTitle("\u0001\u0002 "));
        // Template syntax is kept as text: the title is data, never template source.
        assertEquals("{#eval x}{inject:foo}", DocumentSplitPlanner.safeTitle("{#eval x}{inject:foo}"));
    }

    @Test
    @DisplayName("an untitled chapter is named by its pages")
    void untitledChapter_namedByPages() {
        Plan plan = DocumentSplitPlanner.plan(List.of(new DocumentUnit("u1", null, 1, null, 1, 3, 10, 0, 0, 0)), THREE, 6, 12_000);

        assertEquals("pages 1-3", plan.units().getFirst().title());
    }

    private static DocumentUnit unit(String id, int first, int last, int tokens) {
        return new DocumentUnit(id, "T " + id, 1, null, first, last, tokens, 0, 0, 0);
    }
}
