/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * A turn's context value is stored once in the step and once in the turn's
 * output (the copy clients read) — not a third time as the step datum's
 * one-element {@code possibleResults}.
 */
@DisplayName("Conversation: context is not stored twice in the step")
class ConversationContextStorageTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule())
            .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);

    private ConversationMemory memory;
    private IExecutableWorkflow workflow;

    @BeforeEach
    void setUp() {
        memory = new ConversationMemory("conv1", "agent1", 1, "user1");
        memory.setConversationState(ConversationState.READY);
        workflow = mock(IExecutableWorkflow.class);
        lenient().when(workflow.getLifecycleManager()).thenReturn(mock(ILifecycleManager.class));
        lenient().when(workflow.getWorkflowId()).thenReturn("wf1");
    }

    @Test
    @DisplayName("the stored document carries a context value twice, and the round trip keeps it")
    void storedTwiceNotThreeTimes() throws Exception {
        String marker = "context-marker-" + "x".repeat(40);
        new Conversation(List.of(workflow), memory, mock(IPropertiesHandler.class), mock(IConversation.IConversationOutputRenderer.class))
                .say("hello", Map.of("notes", new Context(Context.ContextType.string, marker)));

        IData<Context> datum = memory.getCurrentStep().getData("context:notes");
        assertNotNull(datum);
        assertTrue(datum.getPossibleResults() == null || datum.getPossibleResults().isEmpty(), "" + datum.getPossibleResults());

        var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
        String document = MAPPER.writeValueAsString(snapshot);
        assertEquals(2, occurrences(document, marker), "once in the step, once in the output: " + document.length() + " chars");

        var reloaded = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
        IData<?> reloadedDatum = reloaded.getCurrentStep().getData("context:notes");
        assertNotNull(reloadedDatum);
        assertEquals(marker, ((Context) reloadedDatum.getResult()).getValue());
    }

    /**
     * {@code ClientContextGuard} does not count the {@code data} field of an
     * {@code attachment_*} map towards the context size limit, on the grounds that
     * it is never stored. Whatever shape it has — no mime type, next to a URL, not
     * even a string — it must not reach the stored document.
     */
    @Test
    @DisplayName("the inline data the size limit exempts is never stored, whatever its shape")
    void exemptAttachmentDataIsNeverStored() throws Exception {
        String payload = "inline-payload-" + "y".repeat(40);
        Map<String, Context> context = Map.of(
                "attachment_0", new Context(Context.ContextType.object, Map.of("data", payload)),
                "attachment_1", new Context(Context.ContextType.object, Map.of("url", "https://example.com/a.png", "data", payload)),
                "attachment_2", new Context(Context.ContextType.string, Map.of("data", List.of(payload, Map.of("k", payload)))));
        new Conversation(List.of(workflow), memory, mock(IPropertiesHandler.class), mock(IConversation.IConversationOutputRenderer.class))
                .say("hello", context);

        String document = MAPPER.writeValueAsString(ConversationMemoryUtilities.convertConversationMemory(memory));
        assertEquals(0, occurrences(document, payload), document);
        assertTrue(document.contains("https://example.com/a.png"), "the rest of the entry is kept");
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }
}
