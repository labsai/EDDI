/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Plans the map-reduce summary of a document (WP 4b.2): which model calls are
 * made, on what, and in what order. Pure — no store, no model — so the estimate
 * before a job starts, the job that makes the calls and a test that predicts
 * the calls all use the same plan.
 * <p>
 * <b>Leaves</b> are the document's leaf units under the split (the units no
 * other unit is part of: together they cover every page once), each already
 * fitted to {@code split.maxUnitTokens}. One leaf call each.
 * <p>
 * <b>Reduce</b> follows the outline, by parent and in document order: the
 * summaries of a unit's children are combined into the unit's summary, and the
 * top-level summaries into the document's. A parent with more than
 * {@code reduceFanIn} children has them combined in consecutive groups of at
 * most {@code reduceFanIn} first, then the groups — so no call ever takes more
 * than {@code reduceFanIn} inputs. A node with a single input makes no call:
 * its summary is that input's.
 * <p>
 * <b>Levels.</b> A leaf is level 0, a reduce one more than its highest input.
 * When following the whole outline would take more than {@code maxLevels}
 * reduce levels, the deepest outline level is dropped (its units' leaves go to
 * their grandparent) until the plan fits; a plan that does not fit even with no
 * outline at all — every leaf straight under the document — is refused.
 * <p>
 * Example: 42 leaves under one parent with {@code reduceFanIn} 12 take 42 leaf
 * calls, 4 level-1 reduce calls (12, 12, 12 and 6 inputs) and 1 root call.
 *
 * @since 6.8.0
 */
public final class SummaryTreePlanner {

    /** The id of the node that stands for the whole document. */
    public static final String DOCUMENT = "document";

    /**
     * Tokens of fixed prompt around each call's text: the frame and the instruction
     * slot.
     */
    public static final int PROMPT_OVERHEAD_TOKENS = 400;

    private SummaryTreePlanner() {
    }

    /**
     * A unit of the document as the planner sees it.
     *
     * @param id
     *            the unit id ({@code u3.1})
     * @param parentId
     *            the unit it is part of; {@code null} at the top level
     * @param firstPage
     *            its first page
     * @param lastPage
     *            its last page
     * @param estimatedTokens
     *            its text's token estimate
     */
    public record Unit(String id, String parentId, int firstPage, int lastPage, long estimatedTokens) {

        public Unit {
            Objects.requireNonNull(id, "id");
        }
    }

    /** What a node's call does. */
    public enum Kind {
        /** Summarizes the text of a unit's pages. */
        LEAF,
        /** Combines the summaries of its inputs, in order. */
        REDUCE
    }

    /**
     * One model call of the plan.
     *
     * @param id
     *            a unit id, {@value #DOCUMENT}, or {@code g<n>} for a group of a
     *            large parent's children
     * @param kind
     *            leaf or reduce
     * @param firstPage
     *            the first page it covers
     * @param lastPage
     *            the last page it covers
     * @param level
     *            0 for a leaf; one more than its highest input for a reduce
     * @param inputs
     *            the nodes whose summaries a reduce combines, in document order;
     *            empty for a leaf
     * @param inputTokens
     *            the text a call reads, estimated: the unit's text for a leaf, the
     *            inputs' summaries for a reduce, without the prompt around it
     */
    public record Node(String id, Kind kind, int firstPage, int lastPage, int level, List<String> inputs, long inputTokens) {

        public Node {
            inputs = inputs == null ? List.of() : List.copyOf(inputs);
        }

        /** {@code 12-19}. */
        public String pages() {
            return firstPage + "-" + lastPage;
        }
    }

    /**
     * The calls in the order they may be made: every leaf in document order, then
     * the reduce calls level by level, each level in document order — a call's
     * inputs always come before it.
     *
     * @param nodes
     *            the calls
     * @param rootId
     *            the node whose summary is the document's (a leaf when the document
     *            has one leaf)
     * @param outlineDepth
     *            how many outline levels the reduce follows (0: every leaf straight
     *            under the document)
     */
    public record Plan(List<Node> nodes, String rootId, int outlineDepth) {

        public Plan {
            nodes = List.copyOf(nodes);
        }

        /** The node with that id. */
        public Optional<Node> node(String id) {
            return nodes.stream().filter(node -> node.id().equals(id)).findFirst();
        }

        /** The root node. */
        public Node root() {
            return node(rootId).orElseThrow();
        }

        /** The leaf calls, in document order. */
        public List<Node> leaves() {
            return nodes.stream().filter(node -> node.kind() == Kind.LEAF).toList();
        }

        /** The reduce calls, in execution order. */
        public List<Node> reduces() {
            return nodes.stream().filter(node -> node.kind() == Kind.REDUCE).toList();
        }

        /** The reduce calls of one level, in document order. */
        public List<Node> reducesAt(int level) {
            return nodes.stream().filter(node -> node.kind() == Kind.REDUCE && node.level() == level).toList();
        }

        /** Every call: leaves and reduces. */
        public int calls() {
            return nodes.size();
        }

        /** The reduce levels: 0 for a one-leaf document. */
        public int levels() {
            return root().level();
        }

        /** Input tokens of every call, the prompt around each included. */
        public long inputTokens() {
            long total = 0;
            for (Node node : nodes) {
                total += node.inputTokens() + PROMPT_OVERHEAD_TOKENS;
            }
            return total;
        }

        /**
         * Output tokens of every call, each at {@code outputTokens} (the most a call is
         * asked for).
         */
        public long outputTokens(int outputTokens) {
            return (long) nodes.size() * Math.max(0, outputTokens);
        }
    }

    /** Why a summary cannot be planned; the message names the numbers. */
    public static final class PlanException extends Exception {

        public PlanException(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Plans the summary of {@code units}.
     *
     * @param units
     *            the document's units under the split, in document order (a
     *            manifest's units)
     * @param selected
     *            unit ids to summarize — a selected unit stands for its leaves;
     *            {@code null} or empty for the whole document
     * @param reduceFanIn
     *            the most inputs one reduce call takes (at least 2)
     * @param maxLevels
     *            the most reduce levels
     * @param outputTokens
     *            the most tokens a call is asked to write: what a reduce reads per
     *            input
     * @throws PlanException
     *             when there is nothing to summarize, a selected unit does not
     *             exist, or the plan cannot fit {@code maxLevels}
     */
    public static Plan plan(List<Unit> units, Collection<String> selected, int reduceFanIn, int maxLevels, int outputTokens)
            throws PlanException {
        if (units == null || units.isEmpty()) {
            throw new PlanException("the document has no units to summarize");
        }
        int fanIn = Math.max(2, reduceFanIn);
        Map<String, Unit> byId = new LinkedHashMap<>();
        for (Unit unit : units) {
            byId.putIfAbsent(unit.id(), unit);
        }
        Set<String> parents = new HashSet<>();
        for (Unit unit : byId.values()) {
            if (unit.parentId() != null && byId.containsKey(unit.parentId())) {
                parents.add(unit.parentId());
            }
        }
        List<Unit> leaves = new ArrayList<>(byId.values().stream().filter(unit -> !parents.contains(unit.id())).toList());
        leaves.sort(Comparator.comparingInt(Unit::firstPage).thenComparingInt(Unit::lastPage));
        Map<String, List<String>> ancestors = new HashMap<>();
        int depth = 0;
        for (Unit leaf : leaves) {
            List<String> chain = ancestors(leaf, byId);
            ancestors.put(leaf.id(), chain);
            depth = Math.max(depth, chain.size());
        }
        if (selected != null && !selected.isEmpty()) {
            List<String> unknown = selected.stream().filter(id -> !byId.containsKey(id)).toList();
            if (!unknown.isEmpty()) {
                throw new PlanException("the document has no unit " + String.join(", ", unknown));
            }
            Set<String> wanted = new HashSet<>(selected);
            leaves.removeIf(leaf -> !wanted.contains(leaf.id()) && ancestors.get(leaf.id()).stream().noneMatch(wanted::contains));
        }
        if (leaves.isEmpty()) {
            throw new PlanException("the document has no units to summarize");
        }
        for (int outline = depth; outline >= 0; outline--) {
            Plan plan = build(leaves, ancestors, outline, fanIn, outputTokens);
            if (plan.levels() <= Math.max(0, maxLevels)) {
                return plan;
            }
        }
        throw new PlanException(leaves.size() + " units need more than " + maxLevels + " levels of combining at " + fanIn
                + " inputs per call; summarize fewer units, or raise large.summary.maxLevels or large.summary.reduceFanIn");
    }

    /** The unit ids above a leaf, from the top level down to its parent. */
    private static List<String> ancestors(Unit leaf, Map<String, Unit> byId) {
        List<String> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String parent = leaf.parentId();
        while (parent != null && byId.containsKey(parent) && seen.add(parent)) {
            chain.addFirst(parent);
            parent = byId.get(parent).parentId();
        }
        return chain;
    }

    /** One branch of the outline while the plan is built. */
    private static final class Branch {
        private final String id;
        /** {@link Branch} or {@link Unit}, in document order. */
        private final List<Object> children = new ArrayList<>();
        private final Map<String, Branch> byId = new HashMap<>();

        Branch(String id) {
            this.id = id;
        }

        Branch child(String unitId) {
            return byId.computeIfAbsent(unitId, key -> {
                Branch branch = new Branch(key);
                children.add(branch);
                return branch;
            });
        }
    }

    private static Plan build(List<Unit> leaves, Map<String, List<String>> ancestors, int outline, int fanIn, int outputTokens) {
        Branch document = new Branch(DOCUMENT);
        for (Unit leaf : leaves) {
            Branch at = document;
            List<String> chain = ancestors.get(leaf.id());
            for (int i = 0; i < Math.min(outline, chain.size()); i++) {
                at = at.child(chain.get(i));
            }
            at.children.add(leaf);
        }
        Map<String, Node> nodes = new LinkedHashMap<>();
        for (Unit leaf : leaves) {
            nodes.put(leaf.id(), new Node(leaf.id(), Kind.LEAF, leaf.firstPage(), leaf.lastPage(), 0, List.of(),
                    Math.max(0, leaf.estimatedTokens())));
        }
        int[] groups = new int[1];
        Node root = reduce(document, nodes, fanIn, outputTokens, groups);
        List<Node> ordered = new ArrayList<>(nodes.values());
        // Stable: leaves keep document order; reduces go level by level, each level in
        // document order.
        ordered.sort(Comparator.comparingInt(Node::level).thenComparingInt(Node::firstPage).thenComparingInt(Node::lastPage));
        return new Plan(ordered, root.id(), outline);
    }

    private static Node reduce(Branch branch, Map<String, Node> nodes, int fanIn, int outputTokens, int[] groups) {
        List<Node> inputs = new ArrayList<>();
        for (Object child : branch.children) {
            inputs.add(child instanceof Branch sub ? reduce(sub, nodes, fanIn, outputTokens, groups) : nodes.get(((Unit) child).id()));
        }
        while (inputs.size() > fanIn) {
            List<Node> next = new ArrayList<>();
            for (int from = 0; from < inputs.size(); from += fanIn) {
                List<Node> group = inputs.subList(from, Math.min(inputs.size(), from + fanIn));
                if (group.size() == 1) {
                    next.add(group.getFirst());
                } else {
                    Node made = combine("g" + (++groups[0]), group, outputTokens);
                    nodes.put(made.id(), made);
                    next.add(made);
                }
            }
            inputs = next;
        }
        if (inputs.size() == 1) {
            return inputs.getFirst();
        }
        Node made = combine(branch.id, inputs, outputTokens);
        nodes.put(made.id(), made);
        return made;
    }

    private static Node combine(String id, List<Node> inputs, int outputTokens) {
        int first = Integer.MAX_VALUE;
        int last = Integer.MIN_VALUE;
        int level = 0;
        for (Node input : inputs) {
            first = Math.min(first, input.firstPage());
            last = Math.max(last, input.lastPage());
            level = Math.max(level, input.level());
        }
        return new Node(id, Kind.REDUCE, first, last, level + 1, inputs.stream().map(Node::id).toList(),
                (long) inputs.size() * Math.max(0, outputTokens));
    }
}
