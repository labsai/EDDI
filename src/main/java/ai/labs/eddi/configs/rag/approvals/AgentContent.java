/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.rag.approvals.AgentChainReader.AgentChain;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Changeable;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Destination;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Document;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Obstacle;
import ai.labs.eddi.configs.rag.approvals.Marked.Mark;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The configurations of one agent version, read once. They do not change; what
 * the prompt snippets and global variables they name hold does, so that is
 * asked for each time ({@link #with}).
 *
 * @param content
 *            digest over the configurations
 * @param parts
 *            the same per part
 * @param names
 *            the snippets and variables they name
 * @param obstacle
 *            what stands in the way whatever those hold, or null
 * @param destinations
 *            the servers and models that are written out
 * @param settings
 *            the configurations whose model settings or addresses name a
 *            snippet or a variable, without their prompts
 * @param personalKnowledgeBases
 *            the ids of the knowledge bases with audience {@code OWNER}
 */
record AgentContent(String content, Map<ChainPart, String> parts, Set<NamedValue> names, Obstacle obstacle, List<Destination> destinations,
        List<Settings> settings, Set<String> personalKnowledgeBases, Function<List<Document>, List<Destination>> destinationsIn) {

    /** A configuration whose settings name snippets or variables, and which. */
    record Settings(Document document, Set<NamedValue> names) {
    }

    /** More than any real agent names; ends what leads nowhere. */
    private static final int MAX_NAMES = 1_000;

    /**
     * What the agent amounts to with these values.
     *
     * @throws ChainUnreadableException
     *             when a value cannot be read
     */
    AgentChain with(NamedValues values) {
        Map<NamedValue, String> digests = digestsOf(values);
        String total = AgentChainReader.SCHEME + (digests.isEmpty() ? content : AgentChainReader.hash(withValues(digests)));
        Obstacle first = obstacle;
        Set<Destination> named = new LinkedHashSet<>(destinations);
        if (!settings.isEmpty()) {
            ReadBudget budget = new ReadBudget();
            List<Document> filled = settings.stream().map(Settings::document)
                    .map(document -> document.withTree(filled(document.tree(), values, budget))).toList();
            named.addAll(destinationsIn.apply(filled));
            first = first == null ? obstacleIn(filled, values) : first;
        }
        return new AgentChain(new AgentChainDigest(total, content, parts, digests), first, List.copyOf(named), personalKnowledgeBases);
    }

    private Marked withValues(Map<NamedValue, String> digests) {
        List<Object> all = new ArrayList<>(List.of(content));
        digests.forEach((name, digest) -> all.add(Marked.of(Mark.VALUE, name.identity(), digest)));
        return new Marked(Mark.WITH_VALUES, all);
    }

    /**
     * By name, a digest of every value: of those the configurations name, and of
     * those that such a value names in turn. That there is none counts too.
     */
    private Map<NamedValue, String> digestsOf(NamedValues values) {
        Map<NamedValue, String> digests = new TreeMap<>();
        Deque<NamedValue> open = new ArrayDeque<>(names);
        while (!open.isEmpty()) {
            NamedValue name = open.pop();
            if (digests.containsKey(name)) {
                continue;
            }
            if (digests.size() >= MAX_NAMES) {
                throw new ChainUnreadableException("it names more than " + MAX_NAMES + " prompt snippets and global variables", null);
            }
            String value = values.of(name);
            digests.put(name, AgentChainReader.hash(Marked.of(Mark.VALUE, name.identity(), value)));
            if (value != null) {
                open.addAll(NamedValueReferences.inValue(value));
            }
        }
        return digests;
    }

    private static Object filled(Object node, NamedValues values, ReadBudget budget) {
        return switch (node) {
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new TreeMap<>();
                map.forEach((key, value) -> copy.put(String.valueOf(key), filled(value, values, budget)));
                yield copy;
            }
            case List<?> list -> {
                List<Object> copy = new ArrayList<>();
                list.forEach(element -> copy.add(filled(element, values, budget)));
                yield copy;
            }
            case String text -> NamedValueReferences.filled(text, values, budget);
            case null, default -> node;
        };
    }

    private Obstacle obstacleIn(List<Document> filled, NamedValues values) {
        for (int i = 0; i < filled.size(); i++) {
            Obstacle found = AgentChainReader.filledInObstacle(filled.get(i));
            if (found != null) {
                NamedValue missing = settings.get(i).names().stream().filter(name -> values.of(name) == null)
                        .findFirst().orElse(null);
                return missing == null ? found : new Obstacle(found.where(), Changeable.MISSING_VALUE, missing.label());
            }
        }
        return null;
    }
}
