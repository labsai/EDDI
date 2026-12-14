/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The {@code prompt} parameter takes the place of this turn's input - and only
 * of that.
 *
 * <p>
 * It removed the last message of the history whatever it was. When the turn
 * already had output before the task ran (a first LLM task with addToOutput, an
 * output step), that was the answer: it was deleted, and the request ended on
 * the untouched input followed by the prompt. A turn without input lost the
 * previous turn's answer the same way.
 */
class ConversationHistoryBuilderPromptTest {

    private final ConversationHistoryBuilder builder = new ConversationHistoryBuilder();

    private static ConversationOutput step(String input, String output) {
        var step = new ConversationOutput();
        if (input != null) {
            step.put("input", input);
        }
        if (output != null) {
            step.put("output", List.of(output));
        }
        return step;
    }

    private static IConversationMemory memoryOf(ConversationOutput... steps) {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getConversationOutputs()).thenReturn(List.of(steps));
        return memory;
    }

    private static String textOf(ChatMessage message) {
        return message instanceof UserMessage user ? user.singleText() : ((AiMessage) message).text();
    }

    @Test
    @DisplayName("a turn that already has an answer keeps it, and the prompt follows it")
    void earlierAnswerOfTheTurnIsKept() {
        var memory = memoryOf(step("What is 2+2?", "4"));

        List<ChatMessage> messages = builder.buildMessages(memory, null, "Rate the previous answer from 1 to 5", -1, true);

        assertEquals(3, messages.size(), messages.toString());
        assertInstanceOf(UserMessage.class, messages.get(0));
        assertEquals("What is 2+2?", textOf(messages.get(0)));
        assertInstanceOf(AiMessage.class, messages.get(1));
        assertEquals("4", textOf(messages.get(1)), "the answer the prompt refers to must stay");
        assertInstanceOf(UserMessage.class, messages.get(2));
        assertEquals("Rate the previous answer from 1 to 5", textOf(messages.get(2)));
    }

    @Test
    @DisplayName("a turn without input keeps the previous turn's answer, and the prompt follows it")
    void turnWithoutInputKeepsThePreviousAnswer() {
        var memory = memoryOf(step("Hello", "Hi, how can I help?"), step(null, null));

        List<ChatMessage> messages = builder.buildMessages(memory, null, "Continue with the next step", -1, true);

        assertEquals(List.of("Hello", "Hi, how can I help?", "Continue with the next step"), messages.stream().map(
                ConversationHistoryBuilderPromptTest::textOf).toList());
        assertInstanceOf(AiMessage.class, messages.get(1));
    }

    @Test
    @DisplayName("a turn whose input is the last message has it replaced, as before")
    void currentInputIsReplaced() {
        var memory = memoryOf(step("Hello", "Hi"), step("original question", null));

        List<ChatMessage> messages = builder.buildMessages(memory, null, "Custom prompt", -1, true);

        assertEquals(List.of("Hello", "Hi", "Custom prompt"), messages.stream().map(ConversationHistoryBuilderPromptTest::textOf).toList());
    }

    @Test
    @DisplayName("the token-aware build treats the prompt the same way")
    void tokenAwareKeepsTheAnswer() {
        var memory = memoryOf(step("What is 2+2?", "4"));

        List<ChatMessage> messages = builder.buildTokenAwareMessages(memory, null, "Rate it", 10_000, 2, true,
                new TokenCounterFactory().getEstimator("openai", "gpt-4o"));

        assertEquals(List.of("What is 2+2?", "4", "Rate it"), messages.stream().map(ConversationHistoryBuilderPromptTest::textOf).toList());
    }
}
