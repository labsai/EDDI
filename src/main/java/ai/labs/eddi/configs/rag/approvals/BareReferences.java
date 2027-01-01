/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.utils.RestUtilities;

import java.util.List;
import java.util.Map;

/**
 * The settings of a language-model configuration in which an id alone names
 * another configuration, and so its newest version ({@code SummaryModel},
 * {@code DocumentIndexEligibility}). Written out as the address they stand for,
 * they are followed and judged like any other reference.
 * {@code BareReferencesTest} fails when a configuration gets another field that
 * could be one.
 */
final class BareReferences {

    /** By path below a task, the address the id belongs to. */
    static final Map<List<String>, String> FIELDS = Map.of(List.of("documents", "large", "summary", "llm"), "eddi://ai.labs.llm/llmstore/llms/",
            List.of("documents", "index", "rag"), "eddi://ai.labs.rag/ragstore/rags/");

    private BareReferences() {
    }

    /**
     * @param llm
     *            the configuration's tree; changed in place
     */
    static void writeOut(Object llm) {
        if (llm instanceof Map<?, ?> map && map.get("tasks") instanceof List<?> tasks) {
            tasks.forEach(task -> FIELDS.forEach((path, address) -> writeOut(task, path, address)));
        }
    }

    @SuppressWarnings("unchecked")
    private static void writeOut(Object task, List<String> path, String address) {
        Object at = task;
        for (String key : path.subList(0, path.size() - 1)) {
            at = at instanceof Map<?, ?> map ? map.get(key) : null;
        }
        if (at instanceof Map<?, ?> map && map.get(path.getLast()) instanceof String text && RestUtilities.isValidId(text.strip())) {
            ((Map<String, Object>) map).put(path.getLast(), address + text.strip());
        }
    }
}
