/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Focused unit tests for {@link A2AToolsProvider}, extracted from the inline
 * A2A-discovery block in {@code AgentOrchestrator#buildToolSetup} during the R2
 * (step 2) refactor. Covers {@code contribute} directly; the provider's
 * assembly through {@code ToolSourceRegistry} in {@code buildToolSetup} is
 * covered by {@code AgentOrchestratorLocalToolAssemblyTest}, and
 * {@code A2AToolProviderManager}'s own discovery logic is untouched by this
 * move and remains covered by its existing test suites.
 *
 * @author tests
 */
class A2AToolsProviderTest {

    private ToolAssemblyContext context(List<A2AAgentConfig> a2aAgents) {
        var task = new LlmConfiguration.Task();
        task.setA2aAgents(a2aAgents);
        return new ToolAssemblyContext(mock(IConversationMemory.class), task, null, null, "user-1", "agent-1", null);
    }

    @Test
    void source_isA2a() {
        assertEquals("a2a", new A2AToolsProvider(mock(A2AToolProviderManager.class)).source());
    }

    @Test
    void contribute_noConfiguredAgents_returnsEmptyWithoutCallingManager() {
        var manager = mock(A2AToolProviderManager.class);
        var provider = new A2AToolsProvider(manager);

        var contribution = provider.contribute(context(null));

        assertTrue(contribution.specs().isEmpty());
        verifyNoInteractions(manager);
    }

    @Test
    void contribute_emptyAgentList_returnsEmptyWithoutCallingManager() {
        var manager = mock(A2AToolProviderManager.class);
        var provider = new A2AToolsProvider(manager);

        var contribution = provider.contribute(context(List.of()));

        assertTrue(contribution.specs().isEmpty());
        verifyNoInteractions(manager);
    }

    @Test
    void contribute_configuredAgents_delegatesToManagerAndWrapsResult() {
        var manager = mock(A2AToolProviderManager.class);
        var agentConfig = new A2AAgentConfig();
        var spec = ToolSpecification.builder().name("peer_tool").build();
        var result = new A2AToolProviderManager.A2AToolsResult(List.of(spec), Map.of());
        when(manager.discoverTools(eq(List.of(agentConfig)), eq(SecretAccess.agent("agent-1")))).thenReturn(result);
        var provider = new A2AToolsProvider(manager);

        var contribution = provider.contribute(context(List.of(agentConfig)));

        assertEquals(List.of(spec), contribution.specs());
        // The tools are assembled for the conversation's agent: its grant is what is
        // checked.
        verify(manager).discoverTools(eq(List.of(agentConfig)), eq(SecretAccess.agent("agent-1")));
    }

    @Test
    void contribute_keepsTheGrantCheckOfTheWrappedExecutor() {
        var manager = mock(A2AToolProviderManager.class);
        var agentConfig = new A2AAgentConfig();
        var spec = ToolSpecification.builder().name("peer_tool").build();
        var gated = mock(GrantCheckedToolExecutor.class);
        when(gated.requireGrant()).thenReturn("binding-1");
        when(gated.cacheable("binding-1")).thenReturn(false);
        when(gated.executeChecked(any(), any(), eq("binding-1"))).thenReturn("answer");
        Map<String, ToolExecutor> executors = Map.of("peer_tool", gated);
        when(manager.discoverTools(eq(List.of(agentConfig)), eq(SecretAccess.agent("agent-1"))))
                .thenReturn(new A2AToolProviderManager.A2AToolsResult(List.of(spec), executors));

        var wrapped = new A2AToolsProvider(manager).contribute(context(List.of(agentConfig))).executors().get("peer_tool");

        // A wrapper that hid the check would read as "no credential" to the result
        // cache,
        // which would then answer before the grant, or the caller's own credential, is
        // read.
        var checked = assertInstanceOf(GrantCheckedToolExecutor.class, wrapped);
        assertEquals("binding-1", checked.requireGrant());
        assertFalse(checked.cacheable("binding-1"));
        var request = ToolExecutionRequest.builder().name("peer_tool").arguments("{\"message\":\"hi\"}").build();
        assertEquals("answer", checked.executeChecked(request, null, "binding-1"));
        verify(gated).executeChecked(request, null, "binding-1");
    }
}
