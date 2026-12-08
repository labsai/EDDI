/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolContextConfig;

/**
 * Test access to the package-private {@link ToolContextBuilder} for tests in
 * other packages (the store round trips).
 */
public final class ToolContextProbe {

    private ToolContextProbe() {
    }

    /**
     * The block a task of this type and id builds, default config but
     * {@code maxTurns}.
     */
    public static String block(IConversationMemory memory, String type, String taskId, int maxTurns) {
        var task = new LlmConfiguration.Task();
        task.setType(type);
        task.setId(taskId);
        var config = new ToolContextConfig();
        config.setMaxTurns(maxTurns);
        task.setToolContext(config);
        return ToolContextBuilder.build(memory, task, () -> null).text();
    }

    /**
     * The block with its retrieved-context ids masked. The envelope draws a fresh
     * random id for every build ({@code ToolResultProvenance.markRetrieved}), so
     * two builds of the same traces differ only there.
     */
    public static String withoutEnvelopeIds(String text) {
        return text.replaceAll("(retrieved context|same id) [0-9a-f]{12}", "$1 ID");
    }
}
