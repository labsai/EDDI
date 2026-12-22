/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.AgentStorePrimaryReads;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.SetupAgentRequest;
import ai.labs.eddi.engine.setup.SetupResult;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentTool;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.modules.llm.tools.TeardownAgentTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The dynamic-agent state that has to survive the turn boundary, on a real
 * {@link ConversationMemory}: the retain flags (M-T2), rebuilt from step data
 * on every turn because the tool instances themselves are built per turn — and
 * the delegation USE gate (M-A1), whose exemption for agents this conversation
 * created is decided from that same state plus the agent's own
 * {@code dynamicOrigin}.
 */
class DynamicAgentCrossTurnStateTest {

    private IConversationService conversationService;
    private IAgentFactory agentFactory;
    private AgentSetupService agentSetupService;
    private IAgentStore agentStore;
    private DynamicAgentToolsProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        agentFactory = mock(IAgentFactory.class);
        agentSetupService = mock(AgentSetupService.class);
        agentStore = mock(IAgentStore.class);
        provider = providerWithUseCheck(null);
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    private DynamicAgentToolsProvider providerWithUseCheck(BiPredicate<String, String> useCheck) {
        return new DynamicAgentToolsProvider(agentSetupService, mock(CapabilityRegistryService.class), conversationService, agentFactory,
                agentStore, mock(IDeploymentStore.class), new LiveDiscussionRegistry(), mock(IAgentGroupStore.class), useCheck);
    }

    private static ConversationMemory memory() {
        return new ConversationMemory("conv-1", "agent-1", 1, "user-1");
    }

    private <T> T build(ConversationMemory memory, String toolName, Class<T> type) {
        List<Object> tools = new ArrayList<>();
        provider.addDynamicAgentTools(tools, List.of(toolName), memory);
        assertEquals(1, tools.size());
        return assertInstanceOf(type, tools.get(0));
    }

    @Test
    @DisplayName("M-T2: an agent retained on turn 1 is still protected from teardown on turn 2")
    void retainFlagSurvivesTheTurn() throws Exception {
        var memory = memory();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("sub-1")));
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS, Set.of("sub-1")));
        memory.startNextStep();
        // Created here, before the agent's own retain flag existed: the carried-over
        // list decides.
        AgentStorePrimaryReads.fromStubs(agentStore);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(agentStore.getCurrentResourceId("sub-1")).thenReturn(current);
        var configuration = new AgentConfiguration();
        configuration.setDynamicOrigin(new AgentConfiguration.DynamicOrigin("agent-1", "conv-1", null, "user-1"));
        when(agentStore.read("sub-1", 1)).thenReturn(configuration);

        String result = build(memory, "teardown_agent", TeardownAgentTool.class).teardownAgent("sub-1", true);

        assertTrue(result.contains("retained"), result);
        verifyNoInteractions(agentFactory);
    }

    @Test
    @DisplayName("M-T2: an unretain on a later turn wins — the latest recorded set is the state, not the union")
    void unretainIsNotResurrected() {
        var memory = memory();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("sub-1")));
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS, Set.of("sub-1")));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS, Set.of()));
        memory.startNextStep();

        Collection<String> seeded = DynamicAgentToolsProvider.seedRetainedAgentIds(memory, List.of("sub-1"));

        assertTrue(seeded.isEmpty(), "retained: " + seeded);
    }

    @Test
    @DisplayName("M-T2: a retain flag on an agent no longer tracked as created is dropped")
    void retainOfUntrackedAgentIsDropped() {
        var memory = memory();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS, Set.of("gone", "kept")));
        memory.startNextStep();

        assertEquals(Set.of("kept"), Set.copyOf(DynamicAgentToolsProvider.seedRetainedAgentIds(memory, List.of("kept"))));
    }

    @Test
    @DisplayName("create_sub_agent's initial-message conversation can be continued by converse_with_agent")
    void createThenContinue() throws Exception {
        // Engine-started as this same user, so main's ownership check admits it.
        var owned = new ConversationMemorySnapshot();
        owned.setUserId("user-1");
        owned.setAgentId("sub-1");
        when(conversationService.getConversationMemorySnapshot("conv-briefing")).thenReturn(owned);
        when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                .thenReturn(new SetupResult("created", "sub-1", "agent-1/Analyst", "anthropic", "m", true, "ready", null, null, null, null,
                        null, null));
        when(conversationService.startConversation(any(), eq("sub-1"), any(), any()))
                .thenReturn(new ConversationResult("conv-briefing", null));
        var memory = memory();
        List<Object> tools = new ArrayList<>();
        provider.addDynamicAgentTools(tools, List.of("create_sub_agent", "converse_with_agent"), memory);
        var create = tools.stream().filter(CreateSubAgentTool.class::isInstance).map(CreateSubAgentTool.class::cast).findFirst().orElseThrow();
        var converse = tools.stream().filter(ConverseWithAgentTool.class::isInstance).map(ConverseWithAgentTool.class::cast).findFirst()
                .orElseThrow();

        // Provider and model omitted: without an allowedModels policy only the parent's
        // own model may be chosen, and this parent's configuration is not readable.
        String created = create.createSubAgent("Analyst", "You analyse", null, null, "Here is your briefing", null);
        assertTrue(created.contains("conv-briefing"), created);
        String followUp = converse.converseWithAgent("sub-1", "follow-up", "conv-briefing");

        assertFalse(followUp.startsWith("⚠️"), followUp);
        verify(conversationService).say(any(), eq("sub-1"), eq("conv-briefing"), anyBoolean(), anyBoolean(), any(),
                argThat((InputData input) -> input != null && "follow-up".equals(input.getInput())), anyBoolean(), any());
    }

    private void storedWithOrigin(String agentId, AgentConfiguration.DynamicOrigin origin) throws Exception {
        var configuration = new AgentConfiguration();
        configuration.setDynamicOrigin(origin);
        when(agentStore.getCurrentResourceId(agentId)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return agentId;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        when(agentStore.read(agentId, 1)).thenReturn(configuration);
    }

    @Test
    @DisplayName("delegation to an agent this conversation created skips the USE check; any other agent needs it")
    void createdAgentsAreExemptFromTheDelegationUseCheck() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult("conv-new", null));
        storedWithOrigin("sub-1", new AgentConfiguration.DynamicOrigin("agent-1", "conv-1", null, "user-1"));
        var memory = memory();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("sub-1")));
        memory.startNextStep();
        var converse = (ConverseWithAgentTool) buildWith(providerWithUseCheck((agentId, principal) -> false), memory, "converse_with_agent");

        assertFalse(converse.converseWithAgent("sub-1", "hi", null).contains("not available"));
        assertTrue(converse.converseWithAgent("someone-elses-agent", "hi", null).contains("not available"));
    }

    @Test
    @DisplayName("a tracked id alone does not exempt: without a marker naming this conversation the USE check still applies")
    void trackedIdWithoutMatchingOriginIsNotExempt() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult("conv-new", null));
        // A pre-fix step may hold ids seeded from forged client context.
        storedWithOrigin("legacy-forged", null);
        storedWithOrigin("other-conversations", new AgentConfiguration.DynamicOrigin("agent-9", "conv-9", "gc-9", "user-9"));
        var memory = memory();
        memory.getCurrentStep().storeData(new Data<Object>(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("legacy-forged", "other-conversations")));
        memory.startNextStep();
        var converse = (ConverseWithAgentTool) buildWith(providerWithUseCheck((agentId, principal) -> false), memory, "converse_with_agent");

        assertTrue(converse.converseWithAgent("legacy-forged", "hi", null).contains("not available"));
        assertTrue(converse.converseWithAgent("other-conversations", "hi", null).contains("not available"));
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
    }

    private static Object buildWith(DynamicAgentToolsProvider provider, ConversationMemory memory, String toolName) {
        List<Object> tools = new ArrayList<>();
        provider.addDynamicAgentTools(tools, List.of(toolName), memory);
        return tools.get(0);
    }
}
