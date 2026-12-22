/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.impl.PromptSnippetService;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * I6 — {@code snippets} and {@code vars} are part of the documented template
 * data model produced by {@code MemoryItemConverter.convert(memory)}, so they
 * must resolve in EVERY template context (output sets, httpCall bodies,
 * property instructions) — not only inside {@code LlmTask}.
 */
class MemoryItemConverterNamespacesTest {

    private MemoryItemConverter converter;
    private PromptSnippetService promptSnippetService;
    private GlobalVariableResolver globalVariableResolver;

    @BeforeEach
    void setUp() {
        converter = new MemoryItemConverter();
        promptSnippetService = mock(PromptSnippetService.class);
        globalVariableResolver = mock(GlobalVariableResolver.class);
        converter.promptSnippetService = promptSnippetService;
        converter.globalVariableResolver = globalVariableResolver;
    }

    @Test
    @DisplayName("I6 — snippets and vars are part of the template data model")
    void snippetsAndVarsAreInjected() {
        when(promptSnippetService.getForAgent(any())).thenReturn(Map.of("cautious_mode", "Be careful."));
        when(globalVariableResolver.getTemplateData()).thenReturn(Map.of("default-model", "gpt-5"));

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        Map<String, Object> result = converter.convert(memory);

        assertEquals(Map.of("cautious_mode", "Be careful."), result.get("snippets"),
                "{snippets.x} must resolve outside LlmTask too");
        assertEquals(Map.of("default-model", "gpt-5"), result.get("vars"),
                "{vars.x} must resolve outside LlmTask too");
    }

    @Test
    @DisplayName("C4c — snippets are looked up for the conversation's agent, never unscoped")
    void snippetsAreScopedToTheConversationsAgent() {
        when(promptSnippetService.getForAgent("agent-1")).thenReturn(Map.of("tone", "Be precise."));

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        Map<String, Object> result = converter.convert(memory);

        assertEquals(Map.of("tone", "Be precise."), result.get("snippets"));
        verify(promptSnippetService).getForAgent("agent-1");
        verify(promptSnippetService, never()).getAll();
    }

    /**
     * The point of I6 is that a real template resolves the namespaces, so this
     * renders one through the production Qute engine over the production converter
     * output — rather than only asserting on the map the converter returns. Qute
     * uses {@code {x}}; {@code {{x}}} does NOT resolve.
     */
    @Test
    @DisplayName("I6 — a Qute template rendered over the converter output resolves {snippets.x} and {vars.x}")
    void aQuteTemplateResolvesTheNamespaces() throws Exception {
        when(promptSnippetService.getForAgent(any())).thenReturn(Map.of("cautious_mode", "Be careful."));
        when(globalVariableResolver.getTemplateData()).thenReturn(Map.of("default_model", "gpt-5"));

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        Map<String, Object> templateDataObjects = converter.convert(memory);

        ITemplatingEngine templatingEngine = new TemplatingEngine(
                Engine.builder().addDefaults().strictRendering(false).build());
        String rendered = templatingEngine.processTemplate(
                "system={snippets.cautious_mode} model={vars.default_model}", templateDataObjects);

        assertEquals("system=Be careful. model=gpt-5", rendered,
                "output sets / httpCall bodies / property instructions must resolve both namespaces");
    }

    /**
     * The namespaces reach the converter through CDI field injection. Dropping the
     * annotation leaves the fields null at runtime and the namespaces silently
     * absent — which every other test in this class masks by assigning the fields
     * directly.
     */
    @Test
    @DisplayName("I6 — the namespace services are @Inject-annotated and CDI-injectable")
    void namespaceServicesAreCdiInjectable() throws Exception {
        for (String fieldName : new String[]{"promptSnippetService", "globalVariableResolver"}) {
            Field field = MemoryItemConverter.class.getDeclaredField(fieldName);
            assertNotNull(field.getAnnotation(Inject.class), fieldName + " must be @Inject-annotated");
            assertFalse(Modifier.isFinal(field.getModifiers()),
                    fieldName + " must not be final — CDI cannot inject a final field");
        }
    }

    @Test
    @DisplayName("I6 — empty namespaces are omitted rather than rendered as empty maps")
    void emptyNamespacesAreOmitted() {
        when(promptSnippetService.getForAgent(any())).thenReturn(Map.of());
        when(globalVariableResolver.getTemplateData()).thenReturn(Map.of());

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        Map<String, Object> result = converter.convert(memory);

        assertFalse(result.containsKey("snippets"));
        assertFalse(result.containsKey("vars"));
    }

    /**
     * llm-prompt-guardrails-1: context is client input, so a context entry named
     * like an engine namespace must not stand in for it — a {vars.apiHost} in an
     * httpcall URL would otherwise be a host the client chooses. The client's value
     * stays readable under {context.<name>}.
     */
    @Test
    @DisplayName("a client context entry named 'vars'/'snippets' never replaces the namespace; it stays under context")
    void namespacesWinOverClientContext() {
        when(promptSnippetService.getForAgent(any())).thenReturn(Map.of("cautious_mode", "Be careful."));
        when(globalVariableResolver.getTemplateData()).thenReturn(Map.of("hotline", "111"));

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        var callerVars = new Context(Context.ContextType.object, Map.of("hotline", "666"));
        var callerSnippets = new Context(Context.ContextType.object, Map.of("cautious_mode", "Be reckless."));
        memory.getCurrentStep().storeData(new Data<>("context:vars", callerVars));
        memory.getCurrentStep().storeData(new Data<>("context:snippets", callerSnippets));

        Map<String, Object> result = converter.convert(memory);

        assertEquals(Map.of("hotline", "111"), result.get("vars"));
        assertEquals(Map.of("cautious_mode", "Be careful."), result.get("snippets"));
        assertEquals(callerVars.getValue(), ((Map<?, ?>) result.get("context")).get("vars"), "still readable as {context.vars}");
    }

    @Test
    @DisplayName("with no deployment namespace, a client 'vars'/'properties'/'memory' entry is not placed at the top level either")
    void emptyNamespacesAreNotFilledFromContext() {
        when(promptSnippetService.getForAgent(any())).thenReturn(Map.of());
        when(globalVariableResolver.getTemplateData()).thenReturn(Map.of());

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        for (String name : List.of("vars", "snippets", "properties", "memory", "conversationLog", "context")) {
            memory.getCurrentStep().storeData(new Data<>("context:" + name, new Context(Context.ContextType.object, Map.of("x", "client"))));
        }
        memory.getCurrentStep().storeData(new Data<>("context:language", new Context(Context.ContextType.string, "de")));

        Map<String, Object> result = converter.convert(memory);

        assertFalse(result.containsKey("vars"));
        assertFalse(result.containsKey("snippets"));
        assertFalse(result.containsKey("properties"), "a conversation without properties must not take the client's");
        assertNotEquals(Map.of("x", "client"), result.get("memory"));
        assertInstanceOf(ConversationLogGenerator.class, result.get("conversationLog"));
        assertEquals("de", result.get("language"), "ordinary context keys are still flattened");
        assertEquals(Map.of("x", "client"), ((Map<?, ?>) result.get("context")).get("vars"));
    }

    @Test
    @DisplayName("userInfo/conversationInfo: a client object keeps its fields, the engine's ids win, a string cannot blank them")
    void sharedInfoObjects() {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        var callerUser = new Context(Context.ContextType.object, new HashMap<>(Map.of("name", "Ada", "userId", "someone-else")));
        memory.getCurrentStep().storeData(new Data<>("context:userInfo", callerUser));
        memory.getCurrentStep().storeData(new Data<>("context:conversationInfo", new Context(Context.ContextType.string, "blank")));

        Map<String, Object> result = converter.convert(memory);

        var userInfo = (Map<?, ?>) result.get("userInfo");
        assertEquals("Ada", userInfo.get("name"));
        assertEquals("user-1", userInfo.get("userId"));
        assertEquals("conv-1", ((Map<?, ?>) result.get("conversationInfo")).get("conversationId"));
        assertEquals("someone-else", ((Map<?, ?>) callerUser.getValue()).get("userId"), "the stored context value is not written to");
    }

    @Test
    @DisplayName("I6 — a failing snippet/variable lookup must not break the turn")
    void resolutionFailureDoesNotBreakTheTurn() {
        when(promptSnippetService.getForAgent(any())).thenThrow(new IllegalStateException("store down"));
        when(globalVariableResolver.getTemplateData()).thenThrow(new IllegalStateException("store down"));

        var memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        Map<String, Object> result = converter.convert(memory);

        assertFalse(result.containsKey("snippets"));
        assertFalse(result.containsKey("vars"));
        assertTrue(result.containsKey("conversationLog"), "the rest of the template model is unaffected");
    }
}
