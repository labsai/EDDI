/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.DiscoverToolsTool;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("LazyToolCatalog.reactivate — recorded order and what is stored")
class LazyToolCatalogReactivateTest {

    private final List<ToolSpecification> lazy = new ArrayList<>();
    private ConversationMemory memory;
    private LlmConfiguration.Task task;

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
    }

    private static List<String> names(List<ToolSpecification> specs) {
        return specs.stream().map(ToolSpecification::name).toList();
    }

    @BeforeEach
    void setUp() {
        IntStream.rangeClosed(1, 6).forEach(i -> lazy.add(spec("t" + i)));
        lazy.add(spec(DiscoverToolsTool.NAME));
        memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        task = new LlmConfiguration.Task();
        task.setId("llm");
        task.setToolLoadingStrategy(LlmConfiguration.ToolLoadingStrategy.LAZY);
        task.setMaxToolsInContext(3);
    }

    private void record(String... names) {
        memory.getCurrentStep().storeData(new Data<>(LazyToolCatalog.activatedKey(task), new ArrayList<>(List.of(names))));
    }

    private List<String> stored() {
        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) memory.getCurrentStep().getLatestData(LazyToolCatalog.activatedKey(task)).getResult();
        return names;
    }

    @Test
    @DisplayName("a record over the ceiling is trimmed to the most recent and the trimmed set is stored")
    void trimmedRecordIsStored() {
        record("t1", "t2", "t3", "t4", "t5");
        var active = new ArrayList<ToolSpecification>();

        LazyToolCatalog.reactivate(memory, task, lazy, active);

        assertEquals(List.of("t3", "t4", "t5"), names(active));
        assertEquals(List.of("t3", "t4", "t5"), stored());
    }

    @Test
    @DisplayName("a record within the ceiling is left as it was")
    void untrimmedRecordIsNotRewritten() {
        record("t1", "t2");
        var before = memory.getCurrentStep().getLatestData(LazyToolCatalog.activatedKey(task));

        LazyToolCatalog.reactivate(memory, task, lazy, new ArrayList<>());

        assertEquals(before, memory.getCurrentStep().getLatestData(LazyToolCatalog.activatedKey(task)));
    }

    @Test
    @DisplayName("a tool already active (a frozen snapshot) takes its position from the newer record")
    void newerRecordOrdersAlreadyActiveTools() {
        record("t2", "t3", "t1");
        // The snapshot froze t1, t2, t3 in that order; the record says t1 was
        // rediscovered last.
        var active = new ArrayList<>(List.of(lazy.get(0), lazy.get(1), lazy.get(2)));

        LazyToolCatalog.reactivate(memory, task, lazy, active);

        assertEquals(List.of("t2", "t3", "t1"), names(active));
        // so the ceiling, unloading from the front, drops t2 and keeps the rediscovered
        // t1
        LazyToolCeiling.enforce(active, lazy, Set.of(), 2);
        assertEquals(List.of("t3", "t1"), names(active));
    }
}
