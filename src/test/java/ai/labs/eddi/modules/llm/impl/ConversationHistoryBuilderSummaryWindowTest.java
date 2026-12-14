/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The turns between a rolling summary's boundary and the step-count window.
 *
 * <p>
 * The step limit was applied after the boundary without a word: turns past the
 * summary were dropped although the system prompt presents everything before
 * the recent turns as condensed. With {@code recentWindowSteps} at or above the
 * limit this happened on every turn of a healthy conversation.
 */
class ConversationHistoryBuilderSummaryWindowTest {

    private final ConversationHistoryBuilder builder = new ConversationHistoryBuilder();

    private static IConversationMemory memoryWith(int steps) {
        var outputs = new ArrayList<ConversationOutput>();
        for (int i = 0; i < steps; i++) {
            var output = new ConversationOutput();
            output.put("input", "Message " + i);
            outputs.add(output);
        }
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getConversationOutputs()).thenReturn(outputs);
        return memory;
    }

    @Test
    @DisplayName("turns the step limit cuts after the summary are announced, not dropped in silence")
    void cutTurnsAreAnnounced() {
        // Summary covers steps 0-2; the limit keeps the last 2 of the 7 after it.
        List<ChatMessage> messages = builder.buildMessages(memoryWith(10), null, null, 2, true, null, 3);

        assertInstanceOf(SystemMessage.class, messages.getFirst());
        assertTrue(((SystemMessage) messages.getFirst()).text().contains("5 turns between the conversation summary"),
                ((SystemMessage) messages.getFirst()).text());
        assertEquals(List.of("Message 8", "Message 9"),
                messages.stream().skip(1).map(m -> ((UserMessage) m).singleText()).toList());
    }

    @Test
    @DisplayName("nothing is announced when the window reaches the summary boundary")
    void noCutNoMarker() {
        List<ChatMessage> messages = builder.buildMessages(memoryWith(10), null, null, 7, true, null, 3);

        assertEquals(7, messages.size());
        assertTrue(messages.stream().noneMatch(SystemMessage.class::isInstance));
    }

    @Test
    @DisplayName("a step limit within the verbatim window is raised to recentWindowSteps plus the current turn")
    void limitIsRaisedToTheVerbatimWindow() {
        assertEquals(13, ConversationHistoryBuilder.stepLimitWithSummary(10, 12), "the default limit of 10 under recentWindowSteps 12");
        assertEquals(6, ConversationHistoryBuilder.stepLimitWithSummary(5, 5));
        assertEquals(10, ConversationHistoryBuilder.stepLimitWithSummary(10, 5), "a limit that already fits is kept");
        assertEquals(-1, ConversationHistoryBuilder.stepLimitWithSummary(-1, 12), "no limit stays no limit");
        assertEquals(0, ConversationHistoryBuilder.stepLimitWithSummary(0, 12));
        // A window below 1 is the default the summarizer uses (5), not no window.
        assertEquals(6, ConversationHistoryBuilder.stepLimitWithSummary(5, 0));
        assertEquals(6, ConversationHistoryBuilder.stepLimitWithSummary(3, -2));
        assertEquals(10, ConversationHistoryBuilder.stepLimitWithSummary(10, 0));
    }

    @Test
    @DisplayName("with the raised limit a healthy summary leaves no turn out")
    void raisedLimitCoversTheWindow() {
        // recentWindowSteps 12, default limit 10: 13 steps past the boundary at build
        // time.
        int limit = ConversationHistoryBuilder.stepLimitWithSummary(10, 12);

        List<ChatMessage> messages = builder.buildMessages(memoryWith(16), null, null, limit, true, null, 3);

        assertEquals(13, messages.size());
        assertTrue(messages.stream().noneMatch(SystemMessage.class::isInstance));
    }
}
