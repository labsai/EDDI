/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Loads the sanitized tool-trace fixture ({@code llm/toolcontext/*.json}) into
 * a real {@link ConversationMemory}: one step per fixture step, each carrying
 * its input, its output and the LLM task's trace under the key the task writes,
 * timestamped a minute apart. The memory ends on a fresh current step — the
 * turn being answered.
 */
final class ToolContextFixtures {

    static final String CREATE_THEN_LOOKUP = "/llm/toolcontext/create-then-lookup.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolContextFixtures() {
    }

    record Fixture(String taskId, String taskType, String createdId, List<Map<String, Object>> steps, Instant start) {

        String traceKey() {
            return MemoryKeys.LANGCHAIN_TRACE_PREFIX + taskType + ":" + taskId;
        }
    }

    static Fixture load(String resource) throws IOException {
        try (InputStream in = ToolContextFixtures.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("missing test resource " + resource);
            }
            Map<String, Object> doc = MAPPER.readValue(in, new TypeReference<>() {
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> steps = (List<Map<String, Object>>) doc.get("steps");
            return new Fixture((String) doc.get("taskId"), (String) doc.get("taskType"), (String) doc.get("createdId"), steps,
                    Instant.parse((String) doc.get("startTimestamp")));
        }
    }

    /** A memory holding every fixture step, plus a new current step. */
    static ConversationMemory memoryOf(Fixture fixture, String conversationId) {
        var memory = new ConversationMemory(conversationId, "agent-fixture", 1, "user-fixture");
        for (int i = 0; i < fixture.steps().size(); i++) {
            Map<String, Object> step = fixture.steps().get(i);
            if (i > 0) {
                memory.startNextStep();
            }
            Date at = Date.from(fixture.start().plusSeconds(60L * i));
            var current = memory.getCurrentStep();
            if (step.get("input") != null) {
                current.storeData(new Data<>("input:initial", step.get("input"), null, at));
                memory.getConversationOutputs().get(i).put("input", step.get("input"));
            }
            memory.getConversationOutputs().get(i).put("output", List.of(step.get("output")));
            current.storeData(new Data<>(fixture.traceKey(), step.get("trace"), null, at));
        }
        memory.startNextStep();
        return memory;
    }
}
