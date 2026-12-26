/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Everything one agent version runs, reduced to digests: the agent, its
 * workflows and every configuration those name, by content. Two versions with
 * the same {@link #total()} run the same thing, whatever their version numbers.
 *
 * @param total
 *            over everything, prefixed with the scheme it was made with
 * @param parts
 *            per {@link ChainPart}, only to say in words what differs
 */
public record AgentChainDigest(String total, Map<ChainPart, String> parts) {

    /** The parts as one text, for the store. */
    public String encodedParts() {
        return new TreeMap<>(parts).entrySet().stream().map(part -> part.getKey() + "=" + part.getValue()).collect(Collectors.joining(";"));
    }

    /**
     * What differs from the approved version whose parts are {@code approvedParts}
     * ({@link #encodedParts()}): nothing when the totals are the same.
     */
    public List<ChainPart> changesSince(KnowledgeBaseApproval approved) {
        if (total.equals(approved.digest())) {
            return List.of();
        }
        List<String> before = approved.parts() == null ? List.of() : List.of(approved.parts().split(";"));
        return parts.entrySet().stream().filter(part -> !before.contains(part.getKey() + "=" + part.getValue())).map(Map.Entry::getKey).sorted()
                .toList();
    }
}
