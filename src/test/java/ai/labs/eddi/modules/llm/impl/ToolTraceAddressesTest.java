/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

@DisplayName("ToolTraceAddresses — a traced call records where it went")
class ToolTraceAddressesTest {

    private static AgentOrchestrator.ToolSetup setup() {
        return new AgentOrchestrator.ToolSetup(List.of(), Map.of(), Map.of("create_item", "http", "read_file", "mcp"), List.of(), Map.of(),
                Map.of("create_item", "post:/api/items"), Map.of());
    }

    @Test
    @DisplayName("a tool_call entry gains its source and, for an http tool, its endpoint")
    void enrichesCalls() {
        List<Map<String, Object>> trace = new ArrayList<>();
        trace.add(Map.of("type", "tool_call", "tool", "create_item", "callId", "c1", "arguments", "{}"));
        trace.add(new HashMap<>(Map.of("type", "tool_call", "tool", "read_file", "callId", "c2")));
        trace.add(Map.of("type", "tool_result", "tool", "create_item", "callId", "c1", "result", "{}"));
        trace.add(Map.of("type", "tool_call", "tool", "unknown_tool"));

        var result = new AgentOrchestrator.ExecutionResult("answer", trace);
        assertSame(result, ToolTraceAddresses.enrich(result, setup()));

        assertEquals("http", trace.get(0).get("source"));
        assertEquals("post:/api/items", trace.get(0).get("endpoint"));
        assertEquals("c1", trace.get(0).get("callId"), "the rest of the entry is kept");
        assertEquals("mcp", trace.get(1).get("source"));
        assertFalse(trace.get(1).containsKey("endpoint"));
        assertFalse(trace.get(2).containsKey("source"), "only tool_call entries");
        assertFalse(trace.get(3).containsKey("source"), "a tool the assembly does not know stays as it was");
    }

    @Test
    @DisplayName("an entry that already names its source is left alone; an immutable trace is tolerated")
    void keepsExistingAndToleratesImmutable() {
        List<Map<String, Object>> trace = new ArrayList<>();
        var existing = Map.<String, Object>of("type", "tool_call", "tool", "create_item", "source", "builtin");
        trace.add(existing);
        ToolTraceAddresses.enrich(trace, setup().toolSources(), setup().toolEndpoints());
        assertSame(existing, trace.getFirst());

        List<Map<String, Object>> frozen = List.of(Map.of("type", "tool_call", "tool", "create_item"));
        assertDoesNotThrow(() -> ToolTraceAddresses.enrich(frozen, setup().toolSources(), setup().toolEndpoints()));
        assertDoesNotThrow(() -> ToolTraceAddresses.enrich(new AgentOrchestrator.ExecutionResult("a", null), setup()));
    }
}
