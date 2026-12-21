/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Kind;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Node;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Plan;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.PlanException;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Unit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("SummaryTreePlanner")
class SummaryTreePlannerTest {

    @Test
    @DisplayName("42 leaves under one parent at fan-in 12: 42 leaf calls, 4 level-1 reduces (12, 12, 12, 6) and 1 root call")
    void flatTree() throws Exception {
        Plan plan = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.flat(42), null, 12, 4, 300);

        assertEquals(42, plan.leaves().size());
        List<Node> level1 = plan.reducesAt(1);
        assertEquals(4, level1.size());
        assertEquals(List.of(12, 12, 12, 6), level1.stream().map(node -> node.inputs().size()).toList());
        assertEquals(1, plan.reducesAt(2).size());
        assertEquals(5, plan.reduces().size());
        assertEquals(47, plan.calls());
        Node root = plan.root();
        assertEquals(Kind.REDUCE, root.kind());
        assertEquals(4, root.inputs().size());
        assertEquals("1-42", root.pages());
        assertEquals(2, plan.levels());
    }

    @Test
    @DisplayName("the same leaves straight under the document plan the same calls")
    void flatWithoutParent() throws Exception {
        List<Unit> units = SummaryTreePlannerFixtures.flat(42).subList(1, 43).stream()
                .map(u -> new Unit(u.id(), null, u.firstPage(), u.lastPage(), u.estimatedTokens()))
                .toList();

        Plan plan = SummaryTreePlanner.plan(units, null, 12, 4, 300);

        assertEquals(47, plan.calls());
        assertEquals(SummaryTreePlanner.DOCUMENT, plan.rootId());
    }

    @Test
    @DisplayName("a nested outline is reduced by parent, in order; no call takes more than the fan-in, every input comes before its call")
    void nestedOutline() throws Exception {
        Plan plan = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.nested(), null, 4, 4, 300);

        assertEquals(21, plan.leaves().size());
        Set<String> made = new HashSet<>();
        for (Node node : plan.nodes()) {
            assertTrue(node.inputs().size() <= 4, node.id() + " takes " + node.inputs().size());
            assertTrue(made.containsAll(node.inputs()), node.id() + " before its inputs");
            made.add(node.id());
        }
        // u1 (2 inputs); u2.3 (4); u2's 15 sections in groups of 4 -> g1..g4 (4,4,4,3),
        // then u2 (4);
        // the document (u1, u2, u3).
        assertEquals(List.of("u1.1", "u1.2"), plan.node("u1").orElseThrow().inputs());
        assertEquals(4, plan.node("u2.3").orElseThrow().inputs().size());
        assertEquals(List.of("u1", "u2", "u3"), plan.root().inputs());
        assertEquals(21 + 1 + 1 + 4 + 1 + 1, plan.calls());
        assertEquals("1-21", plan.root().pages());
    }

    @Test
    @DisplayName("past maxLevels the deepest outline level is dropped until the plan fits")
    void dropsOutlineLevels() throws Exception {
        Plan deep = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.nested(), null, 4, 4, 300);
        Plan shallow = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.nested(), null, 4, 3, 300);

        assertTrue(deep.levels() > 3);
        assertTrue(shallow.levels() <= 3, "levels " + shallow.levels());
        assertTrue(shallow.outlineDepth() < deep.outlineDepth());
        assertEquals(21, shallow.leaves().size(), "every leaf is still summarized");
    }

    @Test
    @DisplayName("a plan that cannot fit even with no outline is refused with the numbers")
    void refusesTooDeep() {
        PlanException refused = assertThrows(PlanException.class,
                () -> SummaryTreePlanner.plan(SummaryTreePlannerFixtures.flat(42), null, 2, 2, 300));
        assertTrue(refused.getMessage().contains("42 units"), refused.getMessage());
        assertTrue(refused.getMessage().contains("2 levels"), refused.getMessage());
    }

    @Test
    @DisplayName("a selected unit stands for its leaves; an unknown unit is refused")
    void selectedUnits() throws Exception {
        Plan plan = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.nested(), List.of("u2.3", "u3"), 12, 4, 300);
        assertEquals(List.of("u2.3.1", "u2.3.2", "u2.3.3", "u2.3.4", "u3"), plan.leaves().stream().map(Node::id).toList());

        assertThrows(PlanException.class, () -> SummaryTreePlanner.plan(SummaryTreePlannerFixtures.nested(), List.of("u9"), 12, 4, 300));
    }

    @Test
    @DisplayName("a single leaf is its own root: one call, no reduce")
    void singleLeaf() throws Exception {
        Plan plan = SummaryTreePlanner.plan(List.of(new Unit("u1", null, 1, 5, 3000)), null, 12, 4, 300);

        assertEquals(1, plan.calls());
        assertEquals("u1", plan.rootId());
        assertEquals(0, plan.levels());
    }

    @Test
    @DisplayName("the token estimate is every leaf's text, every reduce's inputs at the output size, and the prompt around each call")
    void tokens() throws Exception {
        Plan plan = SummaryTreePlanner.plan(SummaryTreePlannerFixtures.flat(42), null, 12, 4, 300);

        long leaves = 42 * 1000L;
        long reduces = (12 + 12 + 12 + 6 + 4) * 300L;
        assertEquals(leaves + reduces + 47L * SummaryTreePlanner.PROMPT_OVERHEAD_TOKENS, plan.inputTokens());
        assertEquals(47L * 300, plan.outputTokens(300));
    }
}
