/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ConversationSummaryConfig;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * {@link ContextualToolsProvider#offersRecallTool} decides whether the system
 * message advertises {@code recallConversationDetail}; the provider's own gate
 * decides whether the tool is attached. They must agree, or the model is told
 * about a tool it cannot call — the defect this predicate fixed.
 */
@DisplayName("the recall advert follows the recall tool's own gate")
class ContextualToolsProviderRecallAdvertTest {

    static Stream<Arguments> configurations() {
        return Stream.of(Arguments.of(null, null), Arguments.of(false, null), Arguments.of(true, null), Arguments.of(true, List.of()),
                Arguments.of(true, List.of("calculator")), Arguments.of(true, List.of("conversationRecall")),
                Arguments.of(false, List.of("conversationRecall")));
    }

    @ParameterizedTest(name = "enableBuiltInTools={0}, whitelist={1}")
    @MethodSource("configurations")
    void predicateMatchesTheAssembly(Boolean builtIns, List<String> whitelist) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("openai");
        task.setEnableBuiltInTools(builtIns);
        task.setBuiltInToolsWhitelist(whitelist);
        var summary = new ConversationSummaryConfig();
        summary.setEnabled(true);
        task.setConversationSummary(summary);

        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "user-1");
        memory.getConversationProperties().put(ConversationSummarizer.PROP_RUNNING_SUMMARY,
                new Property(ConversationSummarizer.PROP_RUNNING_SUMMARY, "a summary", Scope.conversation));
        memory.getConversationProperties().put(ConversationSummarizer.PROP_SUMMARY_THROUGH_STEP,
                new Property(ConversationSummarizer.PROP_SUMMARY_THROUGH_STEP, 1, Scope.conversation));

        var provider = new ContextualToolsProvider(mock(IUserMemoryStore.class), mock(IAttachmentStore.class), mock(AttachmentTextExtractor.class));
        var contribution = provider.contribute(new ToolAssemblyContext(memory, task, whitelist, null, "user-1", "agent-1", null));
        boolean attached = contribution.toolSources().containsValue("recall");

        assertEquals(attached, ContextualToolsProvider.offersRecallTool(task));
    }
}
