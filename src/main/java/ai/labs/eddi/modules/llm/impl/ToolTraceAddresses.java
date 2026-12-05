/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records where each traced tool call went: its {@code source} (http, mcp,
 * builtin, ...) and, for an httpcall tool, its {@code endpoint}
 * ({@code post:/api/items}), on the {@code tool_call} entry of a finished run's
 * trace.
 * <p>
 * A later turn reads them back: the cross-turn tool context
 * ({@link ToolContextBuilder}) matches its {@code pin}, {@code exclude} and
 * {@code argumentsOnly} patterns against the same three addresses the approval
 * gate uses, so {@code http.post:*} keeps the mutations even after the tool
 * assembly that knew the endpoints is gone. Applied after the loop, where the
 * turn's {@code ToolSetup} and its trace are both in hand, rather than threaded
 * through the per-call pipeline.
 */
final class ToolTraceAddresses {

    static final String KEY_SOURCE = "source";
    static final String KEY_ENDPOINT = "endpoint";

    private ToolTraceAddresses() {
    }

    /**
     * Adds the source and endpoint to every {@code tool_call} entry that lacks
     * them. An entry stored as an immutable map is replaced by a copy; a trace that
     * cannot be changed at all is left as it is.
     */
    static void enrich(List<Map<String, Object>> trace, Map<String, String> toolSources, Map<String, String> toolEndpoints) {
        if (trace == null || trace.isEmpty()) {
            return;
        }
        for (int i = 0; i < trace.size(); i++) {
            Map<String, Object> entry = trace.get(i);
            if (entry == null || !"tool_call".equals(entry.get("type")) || entry.containsKey(KEY_SOURCE)) {
                continue;
            }
            Object tool = entry.get("tool");
            String source = tool != null && toolSources != null ? toolSources.get(tool.toString()) : null;
            String endpoint = tool != null && toolEndpoints != null ? toolEndpoints.get(tool.toString()) : null;
            if (source == null && endpoint == null) {
                continue;
            }
            Map<String, Object> enriched = new LinkedHashMap<>(entry);
            if (source != null) {
                enriched.put(KEY_SOURCE, source);
            }
            if (endpoint != null) {
                enriched.put(KEY_ENDPOINT, endpoint);
            }
            try {
                trace.set(i, enriched);
            } catch (UnsupportedOperationException immutable) {
                return;
            }
        }
    }

    /** {@link #enrich} for a run's result, with its turn's tool assembly. */
    static AgentOrchestrator.ExecutionResult enrich(AgentOrchestrator.ExecutionResult result, AgentOrchestrator.ToolSetup setup) {
        if (result != null && setup != null) {
            enrich(result.trace(), setup.toolSources(), setup.toolEndpoints());
        }
        return result;
    }
}
