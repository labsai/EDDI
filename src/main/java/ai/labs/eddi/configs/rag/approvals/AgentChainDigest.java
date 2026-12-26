/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything one agent version runs, reduced to digests: the agent, its
 * workflows and every configuration those name, by content, and what the prompt
 * snippets and global variables they name hold at this moment. Two versions
 * with the same {@link #total()} run the same thing, whatever their version
 * numbers.
 *
 * @param total
 *            over everything, prefixed with the scheme it was made with
 * @param content
 *            over the configurations alone, whatever the snippets and variables
 *            hold
 * @param parts
 *            per {@link ChainPart}, only to say in words what differs
 * @param values
 *            per snippet and variable, only to say which one differs; never a
 *            value itself
 */
public record AgentChainDigest(String total, String content, Map<ChainPart, String> parts, Map<NamedValue, String> values) {

    private static final String CONTENT = "CONTENT";
    /** In front of a snippet or a variable; no {@link ChainPart} holds a slash. */
    private static final String VALUE = "VALUE/";
    /** As many as a person reads. */
    private static final int MAX_NAMED = 20;

    /** The parts as one text, for the store. */
    public String encodedParts() {
        List<String> entries = new ArrayList<>();
        entries.add(CONTENT + "=" + content);
        new TreeMap<>(parts).forEach((part, digest) -> entries.add(part + "=" + digest));
        new TreeMap<>(values).forEach((name, digest) -> entries.add(entryOf(name) + "=" + digest));
        return String.join(";", entries);
    }

    /** By digest: a name can hold anything, and be as long as a prompt. */
    private static String entryOf(NamedValue name) {
        return VALUE + AgentChainReader.hash(name.identity());
    }

    /** The {@link #content()} an approval was given for, or null. */
    static String contentOf(KnowledgeBaseApproval approved) {
        return entriesOf(approved).get(CONTENT);
    }

    private static Map<String, String> entriesOf(KnowledgeBaseApproval approved) {
        Map<String, String> entries = new HashMap<>();
        if (approved.parts() != null) {
            for (String entry : approved.parts().split(";")) {
                int digest = entry.indexOf('=');
                if (digest > 0) {
                    entries.put(entry.substring(0, digest), entry.substring(digest + 1));
                }
            }
        }
        return entries;
    }

    /**
     * What differs from the approved version ({@link #encodedParts()}): nothing
     * when the totals are the same.
     */
    public List<ChainPart> changesSince(KnowledgeBaseApproval approved) {
        if (total.equals(approved.digest())) {
            return List.of();
        }
        Map<String, String> before = entriesOf(approved);
        List<ChainPart> changes = new ArrayList<>();
        for (ChainPart part : ChainPart.values()) {
            boolean changed = part == ChainPart.SNIPPETS_AND_VARIABLES
                    ? !changedValuesSince(approved).isEmpty()
                    : !parts.get(part).equals(before.get(part.name()));
            if (changed) {
                changes.add(part);
            }
        }
        return changes;
    }

    /**
     * The snippets and variables that hold something else than when the approval
     * was given, by name. One that is named only since then is a change of the text
     * that names it.
     */
    public List<String> changedValuesSince(KnowledgeBaseApproval approved) {
        Map<String, String> before = entriesOf(approved);
        return new TreeMap<>(values).entrySet().stream().filter(value -> {
            String known = before.get(entryOf(value.getKey()));
            return known != null && !known.equals(value.getValue());
        }).map(value -> value.getKey().label()).limit(MAX_NAMED).toList();
    }
}
