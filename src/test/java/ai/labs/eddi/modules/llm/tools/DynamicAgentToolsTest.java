/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService.CapabilityMatch;
import ai.labs.eddi.configs.agents.AgentStorePrimaryReads;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.AgentSetupService.AgentSetupException;
import ai.labs.eddi.engine.setup.SetupAgentRequest;
import ai.labs.eddi.engine.setup.SetupResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for the Dynamic Agent LLM tools: CreateSubAgentTool,
 * ConverseWithAgentTool, FindAgentsByCapabilityTool, and TeardownAgentTool.
 *
 * @since 6.0.0
 */
class DynamicAgentToolsTest {

    // === CreateSubAgentTool ===

    @Nested
    class CreateSubAgentToolTest {

        private AgentSetupService agentSetupService;
        private IConversationService conversationService;
        private DynamicAgentConfig config;
        private List<String> createdAgentIds;
        private Set<String> retainedAgentIds;
        private CreateSubAgentTool tool;

        @BeforeEach
        void setUp() {
            agentSetupService = mock(AgentSetupService.class);
            conversationService = mock(IConversationService.class);
            config = new DynamicAgentConfig();
            config.setEnabled(true);
            config.setAllowCreation(true);
            config.setMaxCreatedAgentsPerDiscussion(5);
            createdAgentIds = new CopyOnWriteArrayList<>();
            retainedAgentIds = ConcurrentHashMap.newKeySet();
            tool = new CreateSubAgentTool(agentSetupService,
                    conversationService, "parent-agent-1", "user-1", config, createdAgentIds, retainedAgentIds);
        }

        private void stubParentsOnRequestedModel() {
            when(agentSetupService.resolveParentLlmProfile(anyString()))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
        }

        @Test
        void createSubAgent_success() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/DataAnalyst",
                            "anthropic", "claude-sonnet-4-6", true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("DataAnalyst", "You analyze data", "anthropic", "claude-sonnet-4-6", null, null);

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("sub-agent-1"));
            assertEquals(1, createdAgentIds.size());
            assertEquals("sub-agent-1", createdAgentIds.get(0));
        }

        @Test
        @DisplayName("the created agent is stamped with the origin teardown_agent later requires")
        void createSubAgent_stampsDynamicOrigin() throws Exception {
            var stampingTool = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", "gc-7");
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/DataAnalyst",
                            "anthropic", "claude-sonnet-4-6", true, "ready", null, null, null, null, null, null));

            stampingTool.createSubAgent("DataAnalyst", "You analyze data", "anthropic", "claude-sonnet-4-6", null, null);

            var origin = ArgumentCaptor.forClass(DynamicOrigin.class);
            verify(agentSetupService).setupAgent(any(SetupAgentRequest.class), origin.capture());
            assertEquals("parent-agent-1", origin.getValue().getCreatedByAgentId());
            assertEquals("conv-parent", origin.getValue().getCreatedInConversationId());
            assertEquals("gc-7", origin.getValue().getCreatedInGroupConversationId());
            assertEquals("user-1", origin.getValue().getCreatedForUserId());
        }

        @Test
        void createSubAgent_failedInheritanceIsExplained() throws Exception {
            // The parent's profile could not be read (the mock returns null), so no key
            // was inherited — the model must be told that, not just "API key is required".
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenThrow(new AgentSetupService.AgentSetupException("API key is required for cloud LLM providers"));

            String result = tool.createSubAgent("Helper", "You help", null, null, null, null);

            assertTrue(result.contains("API key is required"), result);
            assertTrue(result.contains("nothing was inherited"), result);
            assertTrue(result.contains("could not be read"), result);
        }

        @Test
        @DisplayName("a named OpenAI-compatible provider without a model gets its own default, not the Claude one")
        void createSubAgent_compatibleProviderDefaultModel() throws Exception {
            // Another provider than the parent's needs an allowedModels entry.
            config.setAllowedModels(Map.of("xai", List.of("grok-4.7")));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            "xai", "grok-4.7", true, "ready", null, null, null, null, null, null));

            tool.createSubAgent("Test", "prompt", "xai", null, null, null);

            var captor = ArgumentCaptor.forClass(SetupAgentRequest.class);
            verify(agentSetupService).setupAgent(captor.capture(), any());
            assertEquals("grok-4.7", captor.getValue().model());
        }

        @Test
        @DisplayName("the allowedModels guard sees the resolved default of a compatible provider")
        void createSubAgent_allowedModelsSeesResolvedDefault() throws Exception {
            config.setAllowedModels(Map.of("xai", List.of("grok-4.5")));

            String result = tool.createSubAgent("Test", "prompt", "xai", null, null, null);

            assertTrue(result.contains("⚠️"), result);
            assertTrue(result.contains("grok-4.7"), result);
            verify(agentSetupService, never()).setupAgent(any(), any());
        }

        @Test
        void createSubAgent_creationDisabled() {
            config.setAllowCreation(false);

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not enabled"));
            assertTrue(createdAgentIds.isEmpty());
        }

        @Test
        void createSubAgent_maxReached() throws Exception {
            config.setMaxCreatedAgentsPerDiscussion(2);
            createdAgentIds.add("agent-1");
            createdAgentIds.add("agent-2");

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("Maximum created agents"));
            verify(agentSetupService, never()).setupAgent(any(), any());
        }

        @Test
        @DisplayName("parallel members share one discussion-wide cap, not a dispatch-time snapshot each")
        void createSubAgent_parallelMembersShareTheDiscussionCap() throws Exception {
            // Without allowedModels a sub-agent may only use its parent's model: every
            // parent here runs the anthropic model these creations ask for.
            stubParentsOnRequestedModel();
            config.setMaxCreatedAgentsPerDiscussion(2);
            var gc = new GroupConversation();
            gc.setId("gc-7");
            int[] next = {0};
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenAnswer(ignored -> new SetupResult("created", "sub-" + (++next[0]), "p/x", "anthropic", "claude-sonnet-4-6", true,
                            "ready", null, null, null, null, null, null));

            // Three members dispatched in the same parallel wave: each was handed the
            // same (empty) created-agent snapshot, so each local check passes.
            List<String> replies = new ArrayList<>();
            for (int member = 0; member < 3; member++) {
                var memberTool = new CreateSubAgentTool(agentSetupService, conversationService, "parent-" + member, "user-1", config,
                        new CopyOnWriteArrayList<>(), ConcurrentHashMap.newKeySet(), "conv-" + member, "gc-7", gc);
                replies.add(memberTool.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null));
            }

            verify(agentSetupService, times(2)).setupAgent(any(), any());
            assertTrue(replies.get(2).contains("Maximum created agents"), replies.get(2));
            assertEquals(List.of("sub-1", "sub-2"), gc.getCreatedAgentIds(), "a creation holds its slot at once, not at turn end");
        }

        @Test
        @DisplayName("a creation still in setup holds its slot: an overlapping one is refused without entering setup")
        void createSubAgent_overlappingCreationIsRefusedWhileTheFirstIsInSetup() throws Exception {
            // Without allowedModels a sub-agent may only use its parent's model: every
            // parent here runs the anthropic model these creations ask for.
            stubParentsOnRequestedModel();
            config.setMaxCreatedAgentsPerDiscussion(1);
            var gc = new GroupConversation();
            gc.setId("gc-7");
            var inSetup = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any())).thenAnswer(ignored -> {
                inSetup.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS), "the test never released the first setup");
                return new SetupResult("created", "sub-1", "p/x", "anthropic", "claude-sonnet-4-6", true, "ready", null, null, null,
                        null, null, null);
            });
            var first = new CreateSubAgentTool(agentSetupService, conversationService, "parent-0", "user-1", config,
                    new CopyOnWriteArrayList<>(), ConcurrentHashMap.newKeySet(), "conv-0", "gc-7", gc);
            var second = new CreateSubAgentTool(agentSetupService, conversationService, "parent-1", "user-1", config,
                    new CopyOnWriteArrayList<>(), ConcurrentHashMap.newKeySet(), "conv-1", "gc-7", gc);

            var firstReply = CompletableFuture.supplyAsync(
                    () -> first.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null));
            try {
                assertTrue(inSetup.await(10, TimeUnit.SECONDS), "the first creation never reached setup");
                assertTrue(gc.getCreatedAgentIds().isEmpty(), "nothing is committed while setup runs");

                String secondReply = second.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null);

                assertTrue(secondReply.contains("Maximum created agents"), secondReply);
                verify(agentSetupService, times(1)).setupAgent(any(), any());
            } finally {
                release.countDown();
            }
            assertTrue(firstReply.get(10, TimeUnit.SECONDS).contains("sub-1"));
            assertEquals(List.of("sub-1"), gc.getCreatedAgentIds());
        }

        @Test
        @DisplayName("a retained creation reaches the live discussion together with its id, before the member turn merges")
        void createSubAgent_retainReachesTheLiveDiscussionWithTheId() throws Exception {
            // Without allowedModels a sub-agent may only use its parent's model: every
            // parent here runs the anthropic model these creations ask for.
            stubParentsOnRequestedModel();
            var gc = new GroupConversation();
            gc.setId("gc-7");
            var memberTool = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-1", "gc-7", gc);
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-1", "p/x", "anthropic", "claude-sonnet-4-6", true, "ready", null, null,
                            null, null, null, null))
                    .thenReturn(new SetupResult("created", "sub-2", "p/y", "anthropic", "claude-sonnet-4-6", true, "ready", null, null,
                            null, null, null, null));

            memberTool.createSubAgent("Keeper", "You help", "anthropic", "claude-sonnet-4-6", null, true);
            memberTool.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, false);

            // No propagateDynamicAgentTracking has run: what cleanup would read now.
            assertEquals(List.of("sub-1", "sub-2"), gc.getCreatedAgentIds());
            assertEquals(Set.of("sub-1"), Set.copyOf(gc.getRetainedAgentIds()));
        }

        @Test
        @DisplayName("a failed creation gives its reserved slot back")
        void createSubAgent_failedCreationReleasesTheSlot() throws Exception {
            // Without allowedModels a sub-agent may only use its parent's model: every
            // parent here runs the anthropic model these creations ask for.
            stubParentsOnRequestedModel();
            config.setMaxCreatedAgentsPerDiscussion(1);
            var gc = new GroupConversation();
            gc.setId("gc-7");
            var memberTool = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-1", "gc-7", gc);
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenThrow(new AgentSetupService.AgentSetupException("boom"))
                    .thenReturn(new SetupResult("created", "sub-1", "p/x", "anthropic", "claude-sonnet-4-6", true, "ready", null, null,
                            null, null, null, null));

            memberTool.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null);
            String second = memberTool.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null);

            assertTrue(second.contains("sub-1"), second);
            assertTrue(gc.tryReserveAgentCreation(2), "one slot taken, one free");
        }

        @Test
        @DisplayName("an Error escaping setup still gives the reserved slot back")
        void createSubAgent_errorInSetupReleasesTheSlot() throws Exception {
            config.setMaxCreatedAgentsPerDiscussion(1);
            var gc = new GroupConversation();
            gc.setId("gc-7");
            var memberTool = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-1", "gc-7", gc);
            stubParentsOnRequestedModel();
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any())).thenThrow(new AssertionError("setup broke"));

            // Reaches setup (the parent runs on the requested model), and the Error
            // propagates; what matters is the slot.
            assertThrows(AssertionError.class,
                    () -> memberTool.createSubAgent("Helper", "You help", "anthropic", "claude-sonnet-4-6", null, null));
            verify(agentSetupService).setupAgent(any(SetupAgentRequest.class), any());

            assertTrue(gc.tryReserveAgentCreation(1), "no agent was committed, so the only slot is free again");
        }

        @Test
        void createSubAgent_providerNotAllowed() {
            config.setAllowedProviders(List.of("openai"));

            String result = tool.createSubAgent("Test", "prompt", "anthropic", null, null, null);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not allowed"));
        }

        @Test
        void createSubAgent_modelNotAllowed() {
            config.setAllowedProviders(List.of("openai"));
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o-mini")));

            String result = tool.createSubAgent("Test", "prompt", "openai", "gpt-4o", null, null);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not allowed"));
        }

        @Test
        void createSubAgent_modelNotAllowed_providerOmitted() {
            // When provider is omitted, model must still be checked against all provider
            // lists
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o-mini")));

            String result = tool.createSubAgent("Test", "prompt", null, "unknown-model", null, null);

            assertTrue(result.contains("⚠️"));
            // Message changed with the semantics: the model is no longer judged against
            // "any provider's list", because it can only ever be paired with one.
            assertTrue(result.contains("without naming a provider"), result);
        }

        @Test
        void createSubAgent_quotaEnforcedByConversationStart() throws Exception {
            // Quota is enforced by startConversation() internally, not by
            // CreateSubAgentTool.
            // The tool no longer holds a TenantQuotaService reference at all.
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("✅"));
        }

        @Test
        void createSubAgent_nameRequired() {
            String result = tool.createSubAgent(null, "prompt", null, null, null, null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("name is required"));
        }

        @Test
        void createSubAgent_promptRequired() {
            String result = tool.createSubAgent("Test", null, null, null, null, null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("prompt is required"));
        }

        @Test
        void createSubAgent_setupFailure() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenThrow(new AgentSetupException("DB error"));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("❌"));
            assertTrue(result.contains("DB error"));
            assertTrue(createdAgentIds.isEmpty());
        }

        @Test
        void createSubAgent_retainFlag() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, true);

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("retained"));
            assertTrue(retainedAgentIds.contains("sub-agent-1"));
        }

        @Test
        void createSubAgent_modelAllowed_caseInsensitiveKey() throws Exception {
            // Config uses mixed-case key "OpenAI", but caller passes lowercase "openai"
            config.setAllowedProviders(List.of("openai"));
            config.setAllowedModels(Map.of("OpenAI", List.of("gpt-4o-mini")));

            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            "openai", "gpt-4o-mini", true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", "openai", "gpt-4o-mini", null, null);

            assertTrue(result.contains("✅"));
        }

        @Test
        void createSubAgent_modelAllowed_providerOmitted_positiveCase() throws Exception {
            // BEHAVIOUR CHANGE (deliberate). This used to pass: a model appearing in ANY
            // provider's list was accepted with no provider named, and then paired with
            // the DEFAULT provider. Here that produced an *anthropic* agent running
            // openai's "gpt-4o-mini" — a combination that fails at model load and that
            // the operator, who restricted only openai, never authorised.
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o-mini")));

            String result = tool.createSubAgent("Test", "prompt", null, "gpt-4o-mini", null, null);

            assertTrue(result.contains("⚠️"), result);
            assertTrue(result.contains("without naming a provider"), result);
        }

        @Test
        @DisplayName("naming the provider makes the same model/provider pair succeed")
        void createSubAgent_modelAllowed_providerNamed() throws Exception {
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o-mini")));

            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, "gpt-4o-mini", true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", "openai", "gpt-4o-mini", null, null);

            assertTrue(result.contains("✅"), result);
        }

        @Test
        @DisplayName("allowedProviders is enforced against the EFFECTIVE provider, not the requested one")
        void createSubAgent_allowedProvidersNotBypassableByOmittingIt() {
            // With inheritParentModel off and no provider argument, nothing is
            // inherited and the requested provider stays null. Guarding that value
            // skipped the check entirely, and AgentSetupService then substituted its
            // default — so a group restricting allowedProviders was bypassed by simply
            // omitting the parameter.
            config.setInheritParentModel(false);
            config.setAllowedProviders(List.of("ollama"));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("⚠️"), result);
            assertTrue(result.contains("not allowed"), result);
            assertTrue(result.contains(AgentSetupService.DEFAULT_PROVIDER), result);
        }

        @Test
        @DisplayName("the parent's vault reference is not handed to a different provider")
        void createSubAgent_credentialDoesNotCrossProviders() throws Exception {
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o")));
            // A vault reference names ONE provider's secret. Passing the parent's
            // anthropic reference into an openai config both breaks the sub-agent at
            // model load and stores a reference to the parent's secret in an unrelated
            // config.
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            tool.createSubAgent("Test", "prompt", "openai", "gpt-4o", null, null);

            var captor = org.mockito.ArgumentCaptor.forClass(SetupAgentRequest.class);
            verify(agentSetupService).setupAgent(captor.capture(), any());
            assertNull(captor.getValue().apiKey(), "the parent's anthropic vault reference must not reach an openai config");
            assertEquals("openai", captor.getValue().provider());
        }

        @Test
        @DisplayName("the parent's vault reference IS inherited when the provider matches")
        void createSubAgent_credentialInheritedForSameProvider() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            tool.createSubAgent("Test", "prompt", null, null, null, null);

            var captor = org.mockito.ArgumentCaptor.forClass(SetupAgentRequest.class);
            verify(agentSetupService).setupAgent(captor.capture(), any());
            assertEquals("${vault:parent.apiKey}", captor.getValue().apiKey(),
                    "inheritance is the whole point — create_sub_agent failed outright without it");
            assertEquals("anthropic", captor.getValue().provider());
            assertEquals("claude-sonnet-4-6", captor.getValue().model());
        }

        @Test
        void createSubAgent_configDisabled() {
            config.setEnabled(false);
            config.setAllowCreation(true);

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not enabled"));
        }

        @Test
        void createSubAgent_withInitialMessage_success() throws Exception {
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o-mini")));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            "openai", "gpt-4o-mini", true, "ready", null, null, null, null, null, null));

            // Stub startConversation
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));

            // Stub say() — callback with snapshot containing output
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId("conv-123");
            snapshot.setConversationState(ConversationState.READY);
            var output = new ConversationOutput();
            output.put("output", List.of("Hello from sub-agent!"));
            snapshot.setConversationOutputs(List.of(output));

            doAnswer(invocation -> {
                IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = tool.createSubAgent("Test", "prompt", "openai", "gpt-4o-mini", "hi", null);

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("conv-123"));
            assertTrue(result.contains("Hello from sub-agent!"));
            assertTrue(result.contains("Provider: openai"));
            assertTrue(result.contains("Model: gpt-4o-mini"));
        }

        @Test
        void createSubAgent_withInitialMessage_failure() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            // Stub startConversation to throw
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenThrow(new RuntimeException("Not deployed"));

            String result = tool.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("✅")); // Agent was created successfully
            assertTrue(result.contains("Initial message failed"));
        }

        @Test
        void createSubAgent_noProviderNoModel_omitsFromResult() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("✅"));
            assertFalse(result.contains("Provider:"));
            assertFalse(result.contains("Model:"));
        }

        @Test
        void createSubAgent_unexpectedException() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenThrow(new RuntimeException("Unexpected"));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(result.contains("❌"));
            assertTrue(result.contains("Unexpected"));
        }

        @Test
        void createSubAgent_blankName() {
            String result = tool.createSubAgent("  ", "prompt", null, null, null, null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("name is required"));
        }

        @Test
        void createSubAgent_blankPrompt() {
            String result = tool.createSubAgent("Test", "  ", null, null, null, null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("prompt is required"));
        }

        @Test
        void createSubAgent_emptyProviderAllowList() throws Exception {
            // Empty (not null) allow list should not restrict
            config.setAllowedProviders(List.of());
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));

            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            "anthropic", null, true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", "anthropic", null, null, null);
            assertTrue(result.contains("✅"));
        }

        @Test
        void createSubAgent_emptyModelAllowList() throws Exception {
            // BEHAVIOUR CHANGE (deliberate). An empty model allow-list is no policy, and
            // without a policy a sub-agent runs on the parent's model only — it used to
            // accept any model, so a steered model could pick the provider's most
            // expensive one on the parent's key.
            config.setAllowedModels(Map.of());
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));

            String result = tool.createSubAgent("Test", "prompt", null, "any-model", null, null);
            assertTrue(result.contains("⚠️"), result);
            assertTrue(result.contains("parent's own model"), result);
            verify(agentSetupService, never()).setupAgent(any(), any());
        }

        @Test
        @DisplayName("without allowedModels, an omitted model is the parent's model and a different one is refused")
        void createSubAgent_noModelPolicy_defaultsToParentModel() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            String expensive = tool.createSubAgent("Test", "prompt", "anthropic", "claude-opus-4-1", null, null);
            assertTrue(expensive.contains("⚠️"), expensive);
            assertTrue(expensive.contains("allowedModels"), expensive);
            String otherProvider = tool.createSubAgent("Test", "prompt", "openai", null, null, null);
            assertTrue(otherProvider.contains("⚠️"), otherProvider);
            verify(agentSetupService, never()).setupAgent(any(), any());

            tool.createSubAgent("Test", "prompt", null, null, null, null);

            var captor = ArgumentCaptor.forClass(SetupAgentRequest.class);
            verify(agentSetupService).setupAgent(captor.capture(), any());
            assertEquals("anthropic", captor.getValue().provider());
            assertEquals("claude-sonnet-4-6", captor.getValue().model());
        }

        @Test
        @DisplayName("without allowedModels and an unreadable parent, an explicit model is refused")
        void createSubAgent_noModelPolicy_unreadableParentRefusesExplicitModel() throws Exception {
            String result = tool.createSubAgent("Test", "prompt", "openai", "some-large-model", null, null);

            assertTrue(result.contains("⚠️"), result);
            assertTrue(result.contains("could not be read"), result);
            verify(agentSetupService, never()).setupAgent(any(), any());
        }

        @Test
        @DisplayName("a model-chosen restricted provider is refused, even when allowedModels lists it; the parent's own passes")
        void createSubAgent_restrictedProviderOnlyAsParents() throws Exception {
            config.setAllowedModels(Map.of("bedrock", List.of("big-model"), "Bedrock", List.of("big-model")));

            String chosen = tool.createSubAgent("Test", "prompt", " Bedrock ", "big-model", null, null);
            assertTrue(chosen.contains("restricted"), chosen);
            verify(agentSetupService, never()).setupAgent(any(), any());

            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("bedrock", "big-model", null));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());
            String inherited = tool.createSubAgent("Test", "prompt", null, null, null, null);
            assertTrue(inherited.contains("✅"), inherited);
        }

        @Test
        @DisplayName("the parent's own restricted provider is refused up front when the LLM store would refuse the turn's caller")
        void createSubAgent_parentsRestrictedProviderNeedsAnAdminTurn() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("bedrock", "big-model", null));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());
            tool.withAuthoringCheck(new CreateSubAgentTool.AuthoringCheck() {
                @Override
                public boolean refusesProvider(String provider) {
                    return "bedrock".equals(provider);
                }

                @Override
                public boolean refusesContentLogging() {
                    return false;
                }
            });

            String refused = tool.createSubAgent("Test", "prompt", null, null, null, null);

            assertTrue(refused.contains("⚠️"), refused);
            assertTrue(refused.contains("administrator"), refused);
            verify(agentSetupService, never()).setupAgent(any(), any());
        }

        @Test
        @DisplayName("with content logging in setup, a caller who may not set it is refused up front; one who may is not")
        void createSubAgent_contentLoggingNeedsAnAdminTurn() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());
            when(agentSetupService.logsConversationContent()).thenReturn(true);
            AtomicBoolean refuses = new AtomicBoolean(true);
            tool.withAuthoringCheck(new CreateSubAgentTool.AuthoringCheck() {
                @Override
                public boolean refusesProvider(String provider) {
                    return false;
                }

                @Override
                public boolean refusesContentLogging() {
                    return refuses.get();
                }
            });

            String refused = tool.createSubAgent("Test", "prompt", null, null, null, null);
            assertTrue(refused.contains("content logging"), refused);
            verify(agentSetupService, never()).setupAgent(any(), any());

            refuses.set(false);
            String created = tool.createSubAgent("Test", "prompt", null, null, null, null);
            assertTrue(created.contains("✅"), created);
        }

        @Test
        @DisplayName("an explicit allowedModels entry still permits another model")
        void createSubAgent_explicitAllowListStillWorks() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            config.setAllowedModels(Map.of("anthropic", List.of("claude-sonnet-4-6", "claude-haiku-4-5")));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            String result = tool.createSubAgent("Test", "prompt", "anthropic", "claude-haiku-4-5", null, null);

            assertTrue(result.contains("✅"), result);
        }

        @Test
        @DisplayName("inheritParentModel=false hands over no key, even for the parent's provider")
        void createSubAgent_noInheritance_noKey() throws Exception {
            config.setInheritParentModel(false);
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            tool.createSubAgent("Test", "prompt", "anthropic", "claude-sonnet-4-6", null, null);

            var captor = ArgumentCaptor.forClass(SetupAgentRequest.class);
            verify(agentSetupService).setupAgent(captor.capture(), any());
            assertNull(captor.getValue().apiKey(), "the parent's key must not be inherited when inheritance is off");
            assertEquals("claude-sonnet-4-6", captor.getValue().model());
        }

        @Test
        @DisplayName("the initial message carries the creator's remaining allowance and its spend is charged back")
        void createSubAgent_initialMessage_ceilingAndChargeBack() throws Exception {
            var budget = new RecordingBudget(0.25);
            var budgeted = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", null, budget);
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-agent-1").build());
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationCost(0.1);
            var input = ArgumentCaptor.forClass(InputData.class);
            doAnswer(invocation -> {
                IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());

            budgeted.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertEquals("0.25", input.getValue().getContext().get(ClientContextGuard.KEY_DELEGATION_MAX_COST).getValue());
            assertEquals(0.1, budget.charged, 1e-9);
        }

        @Test
        @DisplayName("settling a timed-out delegation: $10 allowance, $2 start, $3 recorded — $3 charged, $7 held")
        void settleUnfinishedHoldsOriginalAllowanceMinusCharged() throws Exception {
            var budget = new RecordingBudget(10.0);
            double[] kept = {-1};
            var hold = new DelegationBudget.Hold() {
                @Override
                public OptionalDouble allowance() {
                    return OptionalDouble.of(10.0);
                }

                @Override
                public void release() {
                    kept[0] = 0.0;
                }

                @Override
                public void keep(double usd) {
                    kept[0] = usd;
                }
            };
            var started = new ConversationMemory("abcdef0123456789abcdef01", "sub-agent-1", 1, "user-1");
            started.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 3.0));
            when(conversationService.getConversationMemorySnapshot("conv-123"))
                    .thenReturn(ConversationMemoryUtilities.convertConversationMemory(started));

            // The start ($2) is part of the $3 recorded: the ORIGINAL $10 is settled, not
            // the $8 message allowance.
            DelegationBudget.settleUnfinished(budget, hold, conversationService, "conv-123", 0.0, OptionalDouble.of(10.0), true);

            assertEquals(3.0, budget.charged, 1e-9);
            assertEquals(7.0, kept[0], 1e-9);
        }

        @Test
        @DisplayName("retain=true is stamped on the created agent's own origin")
        void createSubAgent_retainStampedOnOrigin() throws Exception {
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").build());

            tool.createSubAgent("Keeper", "prompt", null, null, null, true);

            var origin = ArgumentCaptor.forClass(DynamicOrigin.class);
            verify(agentSetupService).setupAgent(any(SetupAgentRequest.class), origin.capture());
            assertTrue(origin.getValue().isRetained());
        }

        @Test
        @DisplayName("a start turn that spent before the initial message failed is still charged")
        void createSubAgent_failedMessageChargesTheStart() throws Exception {
            var budget = new RecordingBudget(0.5);
            var budgeted = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", null, budget);
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-agent-1").build());
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));
            var started = new ConversationMemory("abcdef0123456789abcdef01", "sub-agent-1", 1, "user-1");
            started.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.2));
            when(conversationService.getConversationMemorySnapshot("conv-123"))
                    .thenReturn(ConversationMemoryUtilities.convertConversationMemory(started));
            doThrow(new IllegalStateException("message failed")).when(conversationService)
                    .say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = budgeted.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("Initial message failed"), result);
            assertEquals(0.2, budget.charged, 1e-9);
        }

        @Test
        @DisplayName("a start turn that spent before the initial message failed is charged even when the settlement read fails")
        void createSubAgent_failedMessageAndFailedSettlementReadChargeTheStart() throws Exception {
            var budget = new RecordingBudget(0.5);
            var budgeted = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", null, budget);
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-agent-1").build());
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));
            var started = new ConversationMemory("abcdef0123456789abcdef01", "sub-agent-1", 1, "user-1");
            started.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.2));
            when(conversationService.getConversationMemorySnapshot("conv-123"))
                    .thenReturn(ConversationMemoryUtilities.convertConversationMemory(started))
                    .thenThrow(new IllegalStateException("store down"));
            doThrow(new IllegalStateException("message failed")).when(conversationService)
                    .say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = budgeted.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("Initial message failed"), result);
            assertEquals(0.2, budget.charged, 1e-9);
        }

        @Test
        @DisplayName("an unreadable start-turn cost is not charged: the initial message is not sent and nothing is charged")
        void createSubAgent_unreadableStartCostIsNotCharged() throws Exception {
            var budget = new RecordingBudget(0.5);
            var budgeted = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", null, budget);
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-agent-1").build());
            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));
            when(conversationService.getConversationMemorySnapshot("conv-123")).thenThrow(new IllegalStateException("store down"));

            String result = budgeted.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("could not be read"), result);
            assertEquals(0.0, budget.charged, 1e-9, "unknown is not charged");
            verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("with the creator's ceiling reached, the initial message is not sent")
        void createSubAgent_initialMessage_notSentPastCeiling() throws Exception {
            var budgeted = new CreateSubAgentTool(agentSetupService, conversationService, "parent-agent-1", "user-1", config,
                    createdAgentIds, retainedAgentIds, "conv-parent", null, new RecordingBudget(0.0));
            when(agentSetupService.resolveParentLlmProfile("parent-agent-1"))
                    .thenReturn(new AgentSetupService.ParentLlmProfile("anthropic", "claude-sonnet-4-6", "${vault:parent.apiKey}"));
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-agent-1").build());

            String result = budgeted.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("cost ceiling"), result);
            verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
        }

        @Test
        void createSubAgent_retainFalse_notTracked() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            String result = tool.createSubAgent("Test", "prompt", null, null, null, false);

            assertTrue(result.contains("✅"));
            assertFalse(result.contains("retained"));
            assertTrue(retainedAgentIds.isEmpty());
        }

        @Test
        void createSubAgent_withInitialMessage_extractResponseMapFormat() throws Exception {
            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            when(conversationService.startConversation(any(Environment.class), eq("sub-agent-1"), eq("user-1"), anyMap()))
                    .thenReturn(new ConversationResult("conv-123", null));

            // Snapshot with Map-format output items ("text" key)
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId("conv-123");
            snapshot.setConversationState(ConversationState.READY);
            var output = new ConversationOutput();
            output.put("output", List.of(Map.of("text", "Map-format response")));
            snapshot.setConversationOutputs(List.of(output));

            doAnswer(invocation -> {
                IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = tool.createSubAgent("Test", "prompt", null, null, "hi", null);

            assertTrue(result.contains("Map-format response"));
        }

        // --- Null-safety tests (Copilot PR review fixes) ---

        @Test
        @DisplayName("Fix 2: null DynamicAgentConfig defaults to disabled config")
        void createSubAgent_nullConfig_defaultsToDisabled() {
            // Construct with null config — should not NPE
            var toolWithNullConfig = new CreateSubAgentTool(agentSetupService,
                    conversationService, "parent-1", "user-1", null, createdAgentIds, retainedAgentIds);

            // Default DynamicAgentConfig has enabled=false, so creation should be blocked
            String result = toolWithNullConfig.createSubAgent("Test", "prompt", null, null, null, null);
            assertTrue(result.contains("⚠️"), "Null config should default to disabled");
            assertTrue(result.contains("not enabled"), "Should indicate feature is not enabled");
        }

        @Test
        @DisplayName("Fix 3: null entries in allowedProviders list don't cause NPE")
        void createSubAgent_nullEntryInProviderAllowList() {
            // Simulates malformed JSON config with null entries
            var providers = new ArrayList<String>();
            providers.add(null);
            providers.add("openai");
            config.setAllowedProviders(providers);

            String result = tool.createSubAgent("Test", "prompt", "anthropic", null, null, null);
            assertTrue(result.contains("⚠️"), "Should still enforce allow-list");
            assertTrue(result.contains("not allowed"));
        }

        @Test
        @DisplayName("Fix 4: null values in allowedModels map don't cause NPE (with provider)")
        void createSubAgent_nullModelListInAllowedModels_withProvider() throws Exception {
            // Map with a provider key mapping to null list
            var models = new HashMap<String, List<String>>();
            models.put("openai", null); // null list for provider
            config.setAllowedModels(models);
            config.setAllowedProviders(List.of("openai"));

            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            "openai", "gpt-4o", true, "ready", null, null, null, null, null, null));

            // Should not NPE — null list is filtered, so model check is skipped
            String result = tool.createSubAgent("Test", "prompt", "openai", "gpt-4o", null, null);
            assertTrue(result.contains("✅"), "Null model list should be treated as no restriction");
        }

        @Test
        @DisplayName("Fix 4: null values in allowedModels map don't cause NPE (without provider)")
        void createSubAgent_nullModelListInAllowedModels_noProvider() {
            // Map with a provider key mapping to null list
            var models = new HashMap<String, List<String>>();
            models.put("openai", null);
            config.setAllowedModels(models);

            // Without provider, the check iterates ALL provider values.stream().flatMap()
            // A null list would cause NPE without the Objects::nonNull filter.
            String result = tool.createSubAgent("Test", "prompt", null, "some-model", null, null);
            // Should not NPE; model not found in any list → blocked
            assertTrue(result.contains("⚠️"));
        }

        @Test
        @DisplayName("Fix 4: null model entries in allowedModels list don't cause NPE")
        void createSubAgent_nullModelEntryInList() {
            var modelList = new ArrayList<String>();
            modelList.add(null);
            modelList.add("gpt-4o");
            config.setAllowedModels(Map.of("openai", modelList));

            // Provider omitted — checks all values; null entries should be filtered
            String result = tool.createSubAgent("Test", "prompt", null, "unknown-model", null, null);
            assertTrue(result.contains("⚠️"), "Should still enforce allow-list despite null entries");
        }

        @Test
        @DisplayName("Constructor with null tracking lists defaults to empty collections")
        void createSubAgent_nullTrackingLists() throws Exception {
            var toolNullLists = new CreateSubAgentTool(agentSetupService,
                    conversationService, "parent-1", "user-1", config, null, null);

            when(agentSetupService.setupAgent(any(SetupAgentRequest.class), any()))
                    .thenReturn(new SetupResult("created", "sub-agent-1", "parent-agent-1/Test",
                            null, null, true, "ready", null, null, null, null, null, null));

            // Should not NPE
            String result = toolNullLists.createSubAgent("Test", "prompt", null, null, null, null);
            assertTrue(result.contains("✅"));
        }
    }

    // === ConverseWithAgentTool ===

    @Nested
    @DisplayName("ConverseWithAgentTool")
    class ConverseWithAgentToolTest {

        private IConversationService conversationService;
        private ConverseWithAgentTool tool;

        private static final String USER_ID = "test-user-1";
        private static final String AGENT_ID = "target-agent-1";
        private static final String CONVERSATION_ID = "conv-12345";

        @BeforeEach
        void setUp() throws Exception {
            conversationService = mock(IConversationService.class);
            // A supplied conversationId is ownership-checked before it is driven, and
            // a conversation that records no owner is refused; these tests continue a
            // conversation the bound user owns.
            var ownSnapshot = new ConversationMemorySnapshot();
            ownSnapshot.setUserId(USER_ID);
            ownSnapshot.setAgentId(AGENT_ID);
            lenient().when(conversationService.getConversationMemorySnapshot(anyString())).thenReturn(ownSnapshot);
            tool = new ConverseWithAgentTool(conversationService, USER_ID);
        }

        /**
         * Helper: create a snapshot with the given outputs and conversation state.
         */
        private SimpleConversationMemorySnapshot createSnapshot(ConversationState state,
                                                                List<String> outputTexts) {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(state);

            if (outputTexts != null && !outputTexts.isEmpty()) {
                var output = new ConversationOutput();
                output.put("output", outputTexts);
                snapshot.setConversationOutputs(List.of(output));
            }

            return snapshot;
        }

        /**
         * Helper: stub conversationService.say() to invoke the callback with the given
         * snapshot.
         */
        private void stubSayWithSnapshot(SimpleConversationMemorySnapshot snapshot) throws Exception {
            doAnswer(invocation -> {
                ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("New conversation: starts conversation + sends message + returns response")
        void converseWithAgent_newConversation_success() throws Exception {
            // Arrange — startConversation returns a new conversation
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conversations/" + CONVERSATION_ID)));

            var snapshot = createSnapshot(ConversationState.READY, List.of("Hello from agent!"));
            stubSayWithSnapshot(snapshot);

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Hi there", null);

            // Assert
            assertTrue(result.contains("✅"), "Should contain success marker");
            assertTrue(result.contains(CONVERSATION_ID), "Should contain conversation ID");
            assertTrue(result.contains("Hello from agent!"), "Should contain agent response text");

            verify(conversationService).startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap());
            verify(conversationService).say(
                    any(), eq(AGENT_ID), eq(CONVERSATION_ID), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("Existing conversation: reuses conversationId, does not start new")
        void converseWithAgent_existingConversation_success() throws Exception {
            // Arrange — provide an existing conversation ID
            var snapshot = createSnapshot(ConversationState.READY, List.of("Follow-up response"));
            stubSayWithSnapshot(snapshot);

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Follow-up question", CONVERSATION_ID);

            // Assert
            assertTrue(result.contains("✅"), "Should contain success marker");
            assertTrue(result.contains(CONVERSATION_ID), "Should contain conversation ID");
            assertTrue(result.contains("Follow-up response"), "Should contain agent response text");

            // Must NOT start a new conversation
            verify(conversationService, never()).startConversation(any(), any(), any(), any());
            verify(conversationService).say(
                    any(), eq(AGENT_ID), eq(CONVERSATION_ID), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("Null agentId returns warning")
        void converseWithAgent_nullAgentId_returnsWarning() {
            String result = tool.converseWithAgent(null, "Hello", null);

            assertTrue(result.contains("⚠️"), "Should contain warning marker");
            assertTrue(result.contains("Agent ID is required"), "Should mention agent ID required");
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("Null message returns warning")
        void converseWithAgent_nullMessage_returnsWarning() {
            String result = tool.converseWithAgent(AGENT_ID, null, null);

            assertTrue(result.contains("⚠️"), "Should contain warning marker");
            assertTrue(result.contains("Message is required"), "Should mention message required");
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("Timeout waiting for agent response returns warning")
        void converseWithAgent_timeout_returnsWarning() throws Exception {
            // Arrange — startConversation succeeds but say() never invokes the callback
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conversations/" + CONVERSATION_ID)));

            // say() does NOT invoke the callback — the CompletableFuture will time out.
            // We simulate this by making say() throw a TimeoutException wrapped in
            // ExecutionException
            // Actually the production code calls responseFuture.get(60, TimeUnit.SECONDS)
            // which throws TimeoutException.
            // We need say() to simply not call the handler. But we can't wait 60s in a
            // test.
            // Instead, we make say() throw an exception that gets caught as
            // TimeoutException.
            doAnswer(invocation -> {
                // Don't invoke the handler — but we can't wait 60s.
                // Instead, let's directly throw to simulate the scenario via the outer catch.
                throw new TimeoutException("Simulated timeout");
            }).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);

            // Assert — the outer catch handles TimeoutException
            assertTrue(result.contains("⚠️") || result.contains("❌"),
                    "Should contain a warning or error marker");
            assertTrue(result.toLowerCase().contains("timeout") || result.toLowerCase().contains("error"),
                    "Should mention timeout or error");
        }

        @Test
        @DisplayName("Agent ID required")
        void converseWithAgent_agentIdRequired() {
            String result = tool.converseWithAgent(null, "Hello", null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("Agent ID is required"));
        }

        @Test
        @DisplayName("Blank agent ID rejected")
        void converseWithAgent_blankAgentId() {
            String result = tool.converseWithAgent("  ", "Hello", null);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        @DisplayName("Message required")
        void converseWithAgent_messageRequired() {
            String result = tool.converseWithAgent(AGENT_ID, null, null);
            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("Message is required"));
        }

        @Test
        @DisplayName("Blank message rejected")
        void converseWithAgent_blankMessage() {
            String result = tool.converseWithAgent(AGENT_ID, "  ", null);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        @DisplayName("Map-format output items extracted")
        void converseWithAgent_mapFormatOutput() throws Exception {
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conv")));

            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.READY);
            var output = new ConversationOutput();
            output.put("output", List.of(Map.of("text", "Map text")));
            snapshot.setConversationOutputs(List.of(output));
            stubSayWithSnapshot(snapshot);

            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);
            assertTrue(result.contains("Map text"));
        }

        @Test
        @DisplayName("Non-string/non-map items in output list are skipped")
        void converseWithAgent_mixedOutputItems() throws Exception {
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conv")));

            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.READY);
            var output = new ConversationOutput();
            output.put("output", List.of("text1", 42, Map.of("text", "text2"), Map.of("other", "no-text-key")));
            snapshot.setConversationOutputs(List.of(output));
            stubSayWithSnapshot(snapshot);

            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);
            assertTrue(result.contains("text1"));
            assertTrue(result.contains("text2"));
            assertFalse(result.contains("42"));
        }

        @Test
        @DisplayName("Null snapshot returns no response")
        void converseWithAgent_nullSnapshot() throws Exception {
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conv")));

            doAnswer(invocation -> {
                ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(null);
                return null;
            }).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);
            assertTrue(result.contains("[no response]"));
        }

        @Test
        @DisplayName("Output with no 'output' key returns no response")
        void converseWithAgent_noOutputKey() throws Exception {
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conv")));

            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.READY);
            var output = new ConversationOutput();
            output.put("someOtherKey", "value");
            snapshot.setConversationOutputs(List.of(output));
            stubSayWithSnapshot(snapshot);

            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);
            assertTrue(result.contains("[no response]"));
        }

        @Test
        @DisplayName("General exception during say returns error")
        void converseWithAgent_generalException() throws Exception {
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenReturn(new ConversationResult(CONVERSATION_ID, URI.create("/conv")));

            doThrow(new RuntimeException("Connection lost")).when(conversationService).say(
                    any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);
            assertTrue(result.contains("❌"));
            assertTrue(result.contains("Connection lost"));
        }

        @Test
        @DisplayName("startConversation failure returns error message")
        void converseWithAgent_startConversationFails_returnsError() throws Exception {
            // Arrange — startConversation throws
            when(conversationService.startConversation(any(Environment.class), eq(AGENT_ID), eq(USER_ID), anyMap()))
                    .thenThrow(new RuntimeException("Agent not deployed"));

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Hello", null);

            // Assert
            assertTrue(result.contains("❌"), "Should contain error marker");
            assertTrue(result.contains("Agent not deployed"), "Should contain the exception message");
            assertTrue(result.contains(AGENT_ID), "Should mention the agent ID");

            // say() should never be called since startConversation failed
            verify(conversationService, never()).say(
                    any(Environment.class), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("ERROR conversation state returns error message")
        void converseWithAgent_errorState_returnsErrorMessage() throws Exception {
            // Arrange — provide existing conversation ID, snapshot with ERROR state and no
            // output
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.ERROR);
            snapshot.setConversationOutputs(new LinkedList<>()); // empty outputs

            stubSayWithSnapshot(snapshot);

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Hello", CONVERSATION_ID);

            // Assert — an ERROR without output is a failure, reported as one. It used to
            // be a "✅ Agent response" wrapping the placeholder "[Agent failed to produce
            // output — ...]", which the delegating model could take for the other agent's
            // answer. Now: the tool's failure marker and a fixed text that says outright
            // there is no answer.
            assertEquals("❌ Agent '" + AGENT_ID + "' failed to produce an answer: its conversation (" + CONVERSATION_ID
                    + ") ended in ERROR. This is not the agent's answer; retry later or proceed without it.", result);
            assertFalse(result.contains("✅"), "a failed delegation must not carry the success marker");
            assertFalse(result.contains("Agent response"), "nothing may read as the other agent's answer");
        }

        @Test
        @DisplayName("ERROR conversation state with an empty-string output is still a failure")
        void converseWithAgent_errorStateEmptyOutput_returnsErrorMessage() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.ERROR);
            var output = new ConversationOutput();
            output.put("output", List.of(""));
            snapshot.setConversationOutputs(List.of(output));

            stubSayWithSnapshot(snapshot);

            String result = tool.converseWithAgent(AGENT_ID, "Hello", CONVERSATION_ID);

            assertTrue(result.startsWith("❌ Agent '" + AGENT_ID + "' failed to produce an answer"), result);
            assertFalse(result.contains("[no response]"), result);
        }

        @Test
        @DisplayName("Empty response (no output in snapshot) is handled gracefully")
        void converseWithAgent_emptyResponse_handledGracefully() throws Exception {
            // Arrange — snapshot with READY state but no conversation outputs
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(CONVERSATION_ID);
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationOutputs(new LinkedList<>()); // no outputs

            stubSayWithSnapshot(snapshot);

            // Act
            String result = tool.converseWithAgent(AGENT_ID, "Hello", CONVERSATION_ID);

            // Assert — extractResponse returns null for empty outputs (C5 fix),
            // so the tool correctly shows "[no response]"
            assertTrue(result.contains("✅"), "Should contain success marker");
            assertTrue(result.contains(CONVERSATION_ID), "Should contain conversation ID");
            assertTrue(result.contains("[no response]"),
                    "Null response from extractResponse should trigger [no response] placeholder");
        }
    }

    // === FindAgentsByCapabilityTool ===

    @Nested
    class FindAgentsByCapabilityToolTest {

        private CapabilityRegistryService registryService;
        private FindAgentsByCapabilityTool tool;

        @BeforeEach
        void setUp() {
            registryService = mock(CapabilityRegistryService.class);
            tool = new FindAgentsByCapabilityTool(registryService);
        }

        @Test
        void findAgentsByCapability_found() {
            when(registryService.findBySkill("translation", "highest_confidence"))
                    .thenReturn(List.of(
                            new CapabilityMatch("agent-1", "translation", "high", Map.of("languages", "de,en")),
                            new CapabilityMatch("agent-2", "translation", "medium", Map.of())));

            String result = tool.findAgentsByCapability("translation", null);

            assertTrue(result.contains("🔍"));
            assertTrue(result.contains("2 agent(s)"));
            assertTrue(result.contains("agent-1"));
            assertTrue(result.contains("agent-2"));
            assertTrue(result.contains("languages=de,en"));
        }

        @Test
        void findAgentsByCapability_noneFound() {
            when(registryService.findBySkill("nonexistent", "highest_confidence"))
                    .thenReturn(List.of());

            String result = tool.findAgentsByCapability("nonexistent", null);

            assertTrue(result.contains("No agents found"));
        }

        @Test
        void findAgentsByCapability_skillRequired() {
            String result = tool.findAgentsByCapability(null, null);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        void findAgentsByCapability_blankSkill() {
            String result = tool.findAgentsByCapability("  ", null);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        void findAgentsByCapability_nullResult() {
            when(registryService.findBySkill("test", "highest_confidence")).thenReturn(null);

            String result = tool.findAgentsByCapability("test", null);
            assertTrue(result.contains("No agents found"));
        }

        @Test
        void findAgentsByCapability_noConfidence() {
            when(registryService.findBySkill("test", "highest_confidence"))
                    .thenReturn(List.of(new CapabilityMatch("agent-1", "test", null, Map.of())));

            String result = tool.findAgentsByCapability("test", null);
            assertTrue(result.contains("agent-1"));
            assertFalse(result.contains("Confidence:"));
        }

        @Test
        void findAgentsByCapability_blankConfidence() {
            when(registryService.findBySkill("test", "highest_confidence"))
                    .thenReturn(List.of(new CapabilityMatch("agent-1", "test", "  ", Map.of())));

            String result = tool.findAgentsByCapability("test", null);
            assertFalse(result.contains("Confidence:"));
        }

        @Test
        void findAgentsByCapability_nullAttributes() {
            when(registryService.findBySkill("test", "highest_confidence"))
                    .thenReturn(List.of(new CapabilityMatch("agent-1", "test", "high", null)));

            String result = tool.findAgentsByCapability("test", null);
            assertFalse(result.contains("Attributes:"));
        }

        @Test
        void findAgentsByCapability_exception() {
            when(registryService.findBySkill("test", "highest_confidence"))
                    .thenThrow(new RuntimeException("Registry down"));

            String result = tool.findAgentsByCapability("test", null);
            assertTrue(result.contains("❌"));
            assertTrue(result.contains("Registry down"));
        }

        @Test
        void findAgentsByCapability_customStrategy() {
            when(registryService.findBySkill("code-review", "round_robin"))
                    .thenReturn(List.of(new CapabilityMatch("agent-1", "code-review", "high", Map.of())));

            String result = tool.findAgentsByCapability("code-review", "round_robin");

            assertTrue(result.contains("round_robin"));
            assertTrue(result.contains("agent-1"));
        }
    }

    // === TeardownAgentTool ===

    @Nested
    class TeardownAgentToolTest {

        private IAgentFactory agentFactory;
        private IAgentStore agentStore;
        private IDeploymentStore deploymentStore;
        private List<String> createdAgentIds;
        private Set<String> retainedAgentIds;
        private TeardownAgentTool tool;

        @BeforeEach
        void setUp() throws Exception {
            agentFactory = mock(IAgentFactory.class);
            agentStore = mock(IAgentStore.class);
            AgentStorePrimaryReads.fromStubs(agentStore);
            deploymentStore = mock(IDeploymentStore.class);
            createdAgentIds = new CopyOnWriteArrayList<>(List.of("created-1", "created-2"));
            retainedAgentIds = ConcurrentHashMap.newKeySet();
            tool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds,
                    ConcurrentHashMap.newKeySet(), TEARDOWN_CONVERSATION_ID, null);
            // Both tracked agents carry the marker create_sub_agent stamps, naming this
            // conversation — the second proof teardown requires.
            stubOrigin("created-1", new DynamicOrigin("parent", TEARDOWN_CONVERSATION_ID, null, "user"));
            stubOrigin("created-2", new DynamicOrigin("parent", TEARDOWN_CONVERSATION_ID, null, "user"));
        }

        private static final String TEARDOWN_CONVERSATION_ID = "conv-teardown";

        private static DynamicOrigin originHere(boolean retained) {
            var origin = new DynamicOrigin("parent", TEARDOWN_CONVERSATION_ID, null, "user");
            origin.setRetained(retained);
            return origin;
        }

        private void stubOrigin(String agentId, DynamicOrigin origin) throws Exception {
            IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
            when(current.getVersion()).thenReturn(1);
            when(agentStore.getCurrentResourceId(agentId)).thenReturn(current);
            when(agentStore.hasCurrentVersionOnPrimary(agentId)).thenReturn(true);
            var configuration = new AgentConfiguration();
            configuration.setDynamicOrigin(origin);
            when(agentStore.read(agentId, 1)).thenReturn(configuration);
        }

        @Test
        void teardownAgent_undeploy() throws Exception {
            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("undeployed"));
            verify(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());
            verify(agentStore, never()).deleteAllPermanently(any());
        }

        @Test
        void teardownAgent_undeployAndDelete() throws Exception {
            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("deleted"));
            // Once before the delete, once after it (dropFromRuntimeAfterDelete).
            verify(agentFactory, times(2)).undeployAgent(any(Environment.class), eq("created-1"), isNull());
            verify(agentStore).deleteAllPermanently("created-1");
        }

        @Test
        @DisplayName("an agent a deployment sweep publishes while its configuration is being deleted is dropped from the runtime afterwards")
        void teardownAgent_deleteDropsAnAgentPublishedDuringTheDelete() throws Exception {
            Set<String> served = new HashSet<>(Set.of("created-1"));
            doAnswer(inv -> served.remove((String) inv.getArgument(1))).when(agentFactory).undeployAgent(any(Environment.class), eq("created-1"),
                    isNull());
            // A sweep that claimed its slot after the undeploy and loaded the config just
            // before it was deleted publishes the agent while the delete runs.
            doAnswer(inv -> served.add("created-1")).when(agentStore).deleteAllPermanently("created-1");

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("deleted"), result);
            assertFalse(served.contains("created-1"), "a deleted agent must not stay served");
        }

        @Test
        void teardownAgent_deleteAlsoRetiresDeploymentRecords() throws Exception {
            // This path deletes the Agent directly, not through RestAgentStore.
            // So it has to clear the deployment record itself.
            tool.teardownAgent("created-1", true);

            verify(deploymentStore).deleteDeploymentInfos("created-1");
        }

        @Test
        void teardownAgent_failedDeletePreservesDeploymentRecords() throws Exception {
            // The Agent is still there if the delete threw, so its records must stay.
            doThrow(new RuntimeException("store down")).when(agentStore).deleteAllPermanently("created-1");

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("deletion failed"));
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
        }

        private TeardownAgentTool toolWithPendingDeletes(PendingSubAgentDeletes pending) {
            return toolWithPendingDeletes(pending, null);
        }

        private TeardownAgentTool toolWithPendingDeletes(PendingSubAgentDeletes pending, IConversationLeaseManager leases) {
            when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
            when(pending.clearRestoreRecords(anyString())).thenReturn(true);
            return new TeardownAgentTool(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds,
                    ConcurrentHashMap.newKeySet(), TEARDOWN_CONVERSATION_ID, null, leases, pending);
        }

        /**
         * A clustered lease manager whose fenced lease is lost once {@code lost} is
         * set.
         */
        private IConversationLeaseManager leasesLostWhen(AtomicBoolean lost) {
            IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
            when(leases.isClustered()).thenReturn(true);
            LeaseHandle handle = mock(LeaseHandle.class);
            when(handle.fence()).thenReturn(7L);
            when(handle.isLost()).thenAnswer(invocation -> lost.get());
            when(leases.acquireKey(anyString(), any(Duration.class))).thenReturn(CompletableFuture.completedFuture(handle));
            return leases;
        }

        @Test
        @DisplayName("a delete that removed the configuration but not the history is reported deleted, forgotten, and leaves a pending delete")
        void teardownAgent_partialDeleteRecordsAPendingDelete() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            when(pending.record("created-1", true, false)).thenReturn(true);
            doAnswer(invocation -> {
                // MongoDB: the current version went, the history delete failed.
                when(agentStore.getCurrentResourceId("created-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
                when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenReturn(false);
                throw new IllegalStateException("history delete failed");
            }).doThrow(new IllegalStateException("still failing")).when(agentStore).deleteAllPermanently("created-1");

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertTrue(result.contains("permanently deleted"), result);
            assertTrue(result.contains("background cleanup"), result);
            verify(pending).record("created-1", true, false);
            verify(pending, never()).clearIntent(anyString(), anyString());
            // Configuration gone: the records are cleared and the id is no longer tracked.
            verify(deploymentStore).deleteDeploymentInfos("created-1");
            assertFalse(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a partial delete whose retry succeeds leaves nothing pending: the intent is cleared")
        void teardownAgent_partialDeleteWhoseRetrySucceeds() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doAnswer(invocation -> {
                when(agentStore.getCurrentResourceId("created-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
                when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenReturn(false);
                throw new IllegalStateException("history delete failed");
            }).doNothing().when(agentStore).deleteAllPermanently("created-1");

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertEquals("✅ Agent 'created-1' has been undeployed and permanently deleted.", result);
            verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
            verify(pending).clearIntent(eq("created-1"), anyString());
        }

        @Test
        @DisplayName("a partial delete is recognised from the primary even while the nearest member still shows the configuration")
        void teardownAgent_partialDeleteIsJudgedFromThePrimary() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doAnswer(invocation -> {
                // A lagging secondary still answers getCurrentResourceId; the primary has the
                // delete.
                when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenReturn(false);
                throw new IllegalStateException("history delete failed");
            }).doNothing().when(agentStore).deleteAllPermanently("created-1");

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertEquals("✅ Agent 'created-1' has been undeployed and permanently deleted.", result);
            verify(deploymentStore).deleteDeploymentInfos("created-1");
            assertFalse(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a delete whose deployment records cannot be cleared leaves a pending delete for the records, owned by the sweep")
        void teardownAgent_failedRecordClearRecordsAPendingDelete() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doThrow(new IllegalStateException("records down")).when(deploymentStore).deleteDeploymentInfos("created-1");

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            verify(pending).record("created-1", false, true);
            // Even if that update fails (the mock answers false), the intent written before
            // the delete hands it to the sweep.
            assertTrue(result.contains("background cleanup"), result);
        }

        @Test
        @DisplayName("the intent is written before the delete, superseding what an earlier teardown left to put back")
        void teardownAgent_intentIsWrittenAheadAndSupersedes() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            InOrder order = inOrder(pending, agentStore);
            order.verify(pending).recordIntent(eq("created-1"), anyString(), eq(List.of()), eq(true));
            order.verify(agentStore).deleteAllPermanently("created-1");
            order.verify(pending).clearIntent(eq("created-1"), anyString());
        }

        @Test
        @DisplayName("an intent that cannot be written changes nothing: not undeployed, no record flipped, not deleted, still tracked")
        void teardownAgent_intentFailureChangesNothing() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            TeardownAgentTool teardown = toolWithPendingDeletes(pending);
            when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(false);
            DeploymentInfo deployed = new DeploymentInfo();
            deployed.setAgentId("created-1");
            deployed.setAgentVersion(1);
            deployed.setEnvironment(Environment.production);
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed));

            String result = teardown.teardownAgent("created-1", true);

            assertTrue(result.contains("nothing was changed"), result);
            assertTrue(result.startsWith("❌"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(deploymentStore, never()).setDeploymentInfo(any(), anyString(), any(), any());
            verify(agentStore, never()).deleteAllPermanently(anyString());
            // Nothing of this call's for an earlier teardown's restore records to undo.
            verify(pending, never()).clearRestoreRecords(anyString());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("the intent is written before the undeploy: the restore records it supersedes never outlive an undeploy")
        void teardownAgent_intentIsWrittenBeforeTheUndeploy() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            InOrder order = inOrder(pending, agentFactory, agentStore);
            order.verify(pending).recordIntent(eq("created-1"), anyString(), eq(List.of()), eq(true));
            order.verify(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());
            order.verify(agentStore).deleteAllPermanently("created-1");
        }

        @Test
        @DisplayName("an undeploy that fails after the intent was written withdraws the intent and deletes nothing")
        void teardownAgent_undeployFailureWithdrawsTheIntent() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doThrow(new RuntimeException("registry down")).when(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertTrue(result.contains("Failed to undeploy"), result);
            ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
            verify(pending).recordIntent(eq("created-1"), intent.capture(), eq(List.of()), eq(true));
            verify(pending).withdrawIntent("created-1", intent.getValue());
            verify(agentStore, never()).deleteAllPermanently(anyString());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a guard lost during the undeploy starts no delete and withdraws the intent")
        void teardownAgent_guardLostAfterTheUndeployStartsNoDelete() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            AtomicBoolean lost = new AtomicBoolean();
            doAnswer(invocation -> {
                lost.set(true);
                return null;
            }).when(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());

            String result = toolWithPendingDeletes(pending, leasesLostWhen(lost)).teardownAgent("created-1", true);

            assertTrue(result.contains("deletion was not started"), result);
            ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
            verify(pending).recordIntent(eq("created-1"), intent.capture(), eq(List.of()), eq(true));
            verify(pending).withdrawIntent("created-1", intent.getValue());
            verify(agentStore, never()).deleteAllPermanently(anyString());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a guard already lost when the teardown starts changes nothing")
        void teardownAgent_guardLostBeforeAnythingChangesNothing() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            String result = toolWithPendingDeletes(pending, leasesLostWhen(new AtomicBoolean(true))).teardownAgent("created-1", true);

            assertTrue(result.contains("not torn down"), result);
            verify(pending, never()).recordIntent(anyString(), anyString(), any(), anyBoolean());
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(agentStore, never()).deleteAllPermanently(anyString());
        }

        @Test
        @DisplayName("a failed delete with the configuration intact withdraws the intent and keeps the agent tracked")
        void teardownAgent_keptAgentWithdrawsTheIntent() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doThrow(new IllegalStateException("delete failed")).when(agentStore).deleteAllPermanently("created-1");
            when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenReturn(true);

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertTrue(result.contains("deletion failed"), result);
            verify(pending).withdrawIntent(eq("created-1"), anyString());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("an undeploy-only teardown cancels any redeploy an earlier failed teardown left for the sweep")
        void teardownAgent_undeployOnlySupersedesEarlierRestores() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", false);

            assertTrue(result.contains("undeployed successfully"), result);
            InOrder order = inOrder(pending, agentFactory);
            order.verify(pending).clearRestoreRecords("created-1");
            order.verify(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());
            verify(pending, never()).recordIntent(anyString(), anyString(), any(), anyBoolean());
        }

        @Test
        @DisplayName("an explicit teardown clears an earlier teardown's restore tokens before it undeploys")
        void teardownAgent_clearsEarlierRestoreTokensOnUndeployedRecords() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", false);

            assertTrue(result.contains("undeployed successfully"), result);
            InOrder order = inOrder(pending, deploymentStore, agentFactory);
            order.verify(pending).clearRestoreRecords("created-1");
            // A sweep that read the marker before the cancellation finds no token left.
            order.verify(deploymentStore).clearWriteTokensOfUndeployed("created-1");
            order.verify(agentFactory).undeployAgent(any(Environment.class), eq("created-1"), isNull());
        }

        @Test
        @DisplayName("a delete supersedes earlier restores the same way, after its intent")
        void teardownAgent_deleteClearsEarlierRestoreTokensAfterItsIntent() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);

            toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            InOrder order = inOrder(pending, deploymentStore, agentFactory);
            order.verify(pending).recordIntent(eq("created-1"), anyString(), eq(List.of()), eq(true));
            order.verify(deploymentStore).clearWriteTokensOfUndeployed("created-1");
            // Undeployed, then dropped from the runtime once more after the delete.
            order.verify(agentFactory, atLeastOnce()).undeployAgent(any(Environment.class), eq("created-1"), isNull());
        }

        @Test
        @DisplayName("a guard lost while the intent is written changes no deployment record and withdraws the intent")
        void teardownAgent_guardLostAfterTheIntentChangesNothing() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            AtomicBoolean lost = new AtomicBoolean();
            TeardownAgentTool teardown = toolWithPendingDeletes(pending, leasesLostWhen(lost));
            when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenAnswer(invocation -> {
                lost.set(true);
                return true;
            });

            String result = teardown.teardownAgent("created-1", true);

            assertTrue(result.contains("not torn down"), result);
            ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
            verify(pending).recordIntent(eq("created-1"), intent.capture(), eq(List.of()), eq(true));
            verify(pending).withdrawIntent("created-1", intent.getValue());
            verify(deploymentStore, never()).setDeploymentInfo(any(), anyString(), any(), any());
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(agentStore, never()).deleteAllPermanently(anyString());
        }

        @Test
        @DisplayName("the stored retain flag is read under the guard, from the primary: a retain the turn has not seen is refused")
        void teardownAgent_retainStoredByAnotherTurnIsRefused() throws Exception {
            // The nearest read (and this turn's list) still say not retained.
            stubOrigin("created-1", originHere(false));
            var onPrimary = new AgentConfiguration();
            onPrimary.setDynamicOrigin(originHere(true));
            doReturn(new IAgentStore.CurrentAgent(2, onPrimary)).when(agentStore).readCurrentOnPrimary("created-1");

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("retained"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(agentStore, never()).deleteAllPermanently(anyString());
        }

        @Test
        @DisplayName("an agent the primary cannot answer for is not torn down")
        void teardownAgent_unreadablePrimaryIsRefused() throws Exception {
            doThrow(new IResourceStore.ResourceStoreException("primary unreachable")).when(agentStore).readCurrentOnPrimary("created-1");

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("could not be verified"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        }

        @Test
        @DisplayName("an un-retain stored on the agent wins over this turn's stale retained list")
        void teardownAgent_storedUnretainWinsOverTheTurnList() throws Exception {
            stubOrigin("created-1", originHere(false));
            retainedAgentIds.add("created-1");

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("undeployed successfully"), result);
        }

        @Test
        @DisplayName("an agent without a stored retain flag falls back to this turn's retained list")
        void teardownAgent_legacyAgentUsesTheTurnList() throws Exception {
            retainedAgentIds.add("created-1");

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("retained"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        }

        @Test
        @DisplayName("an undeploy-only teardown whose earlier restores cannot be cancelled changes nothing and says so")
        void teardownAgent_undeployOnlyRefusedWhenRestoresCannotBeCancelled() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            TeardownAgentTool teardown = toolWithPendingDeletes(pending);
            when(pending.clearRestoreRecords("created-1")).thenReturn(false);

            String result = teardown.teardownAgent("created-1", false);

            assertTrue(result.startsWith("❌"), result);
            assertTrue(result.contains("nothing was changed"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(deploymentStore, never()).setDeploymentInfo(any(), anyString(), any(), any());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a teardown whose agent guard is held elsewhere is refused: nothing undeployed, nothing deleted")
        void teardownAgent_guardHeldElsewhereIsRefused() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            TeardownAgentTool teardown = toolWithPendingDeletes(pending);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Thread holder = new Thread(() -> {
                SubAgentLocks.lockFor("created-1").lock();
                try {
                    locked.countDown();
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    SubAgentLocks.lockFor("created-1").unlock();
                }
            });
            holder.start();
            String result;
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                result = teardown.teardownAgent("created-1", true);
            } finally {
                release.countDown();
                holder.join();
            }

            assertTrue(result.contains("being changed elsewhere"), result);
            verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
            verify(agentStore, never()).deleteAllPermanently(anyString());
            verify(pending, never()).recordIntent(anyString(), anyString(), any(), anyBoolean());
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a failed delete whose outcome cannot be read leaves the intent for the sweep, keeps the agent tracked and reports it")
        void teardownAgent_unreadableOutcomeLeavesTheIntent() throws Exception {
            PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
            doAnswer(invocation -> {
                when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenThrow(new IllegalStateException("primary unreachable"));
                throw new IllegalStateException("delete failed");
            }).when(agentStore).deleteAllPermanently("created-1");

            String result = toolWithPendingDeletes(pending).teardownAgent("created-1", true);

            assertTrue(result.contains("could not be confirmed"), result);
            // The undeploy was asked for: nothing to put back if the agent survived.
            verify(pending).recordIntent(eq("created-1"), anyString(), eq(List.of()), eq(true));
            verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
            verify(pending, never()).clearIntent(anyString(), anyString());
            verify(pending, never()).withdrawIntent(anyString(), anyString());
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
            verify(deploymentStore, never()).setDeploymentInfo(any(), eq("created-1"), any(), eq(DeploymentInfo.DeploymentStatus.deployed));
            assertTrue(createdAgentIds.contains("created-1"), "still tracked, so the end-of-discussion cleanup retries it");
        }

        @Test
        @DisplayName("without a pending-delete recorder, a failed delete whose outcome cannot be read is reported as a failed delete")
        void teardownAgent_unreadableOutcomeWithoutARecorder() throws Exception {
            doAnswer(invocation -> {
                when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenThrow(new IllegalStateException("primary unreachable"));
                throw new IllegalStateException("delete failed");
            }).when(agentStore).deleteAllPermanently("created-1");

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("deletion failed"), result);
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a tracked agent confirmed gone on the primary is no longer tracked, so it frees its creation slot")
        void teardownAgent_goneAgentIsForgotten() throws Exception {
            when(agentStore.getCurrentResourceId("created-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.hasCurrentVersionOnPrimary("created-1")).thenReturn(false);

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("no such agent"), result);
            assertFalse(createdAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("a tracked agent not found on a lagging member but present on the primary stays tracked")
        void teardownAgent_notFoundOnlyOnASecondaryStaysTracked() throws Exception {
            when(agentStore.getCurrentResourceId("created-1")).thenThrow(new IResourceStore.ResourceNotFoundException("lagging"));

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("no such agent"), result);
            assertTrue(createdAgentIds.contains("created-1"));
        }

        @Test
        void teardownAgent_undeployOnlyLeavesDeploymentRecordsAlone() throws Exception {
            // Undeploy without delete: the Agent still exists, so its records must survive.
            tool.teardownAgent("created-1", false);

            verify(deploymentStore, never()).deleteDeploymentInfos(any());
        }

        @Test
        void teardownAgent_undeployMarksTheDeploymentRecordsUndeployed() throws Exception {
            // A record left saying deployed is redeployed by the next deployment sweep,
            // which deploys what is recorded and no longer served.
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(record("created-1", 1, Environment.production), record("created-1", 1, Environment.test),
                            record("created-2", 1, Environment.production)));

            tool.teardownAgent("created-1", false);

            verify(deploymentStore).setDeploymentInfo("production", "created-1", 1, DeploymentInfo.DeploymentStatus.undeployed);
            verify(deploymentStore, never()).setDeploymentInfo(eq("test"), any(), any(), any());
            verify(deploymentStore, never()).setDeploymentInfo(any(), eq("created-2"), any(), any());
        }

        @Test
        void teardownAgent_flipsTheRecordBeforeLeavingTheRegistry() throws Exception {
            // The sweep deploys what is recorded deployed and not served: a sweep
            // between a registry drop and the record write would deploy it again.
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(record("created-1", 1, Environment.production)));

            tool.teardownAgent("created-1", false);

            var order = inOrder(deploymentStore, agentFactory);
            order.verify(deploymentStore).setDeploymentInfo("production", "created-1", 1, DeploymentInfo.DeploymentStatus.undeployed);
            order.verify(agentFactory).undeployAgent(Environment.production, "created-1", null);
        }

        @Test
        void teardownAgent_failedRegistryRemovalPutsTheRecordsBack() throws Exception {
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(record("created-1", 1, Environment.production), record("created-1", 2, Environment.production)));
            doThrow(new IllegalStateException("boom")).when(agentFactory).undeployAgent(Environment.production, "created-1", null);

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("Failed to undeploy"), result);
            verify(deploymentStore).setDeploymentInfo("production", "created-1", 1, DeploymentInfo.DeploymentStatus.deployed);
            verify(deploymentStore).setDeploymentInfo("production", "created-1", 2, DeploymentInfo.DeploymentStatus.deployed);
        }

        private static DeploymentInfo record(String agentId, int version, Environment environment) {
            var info = new DeploymentInfo();
            info.setAgentId(agentId);
            info.setAgentVersion(version);
            info.setEnvironment(environment);
            return info;
        }

        @Test
        void teardownAgent_notCreatedByUs() {
            String result = tool.teardownAgent("external-agent", false);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not created"));
            verifyNoInteractions(agentFactory);
        }

        @Test
        void teardownAgent_retained() {
            retainedAgentIds.add("created-1");

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("retained"));
            verifyNoInteractions(agentFactory);
        }

        @Test
        void retainAgent_success() {
            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("retained"));
            assertTrue(retainedAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("retain_agent and unretain_agent write the flag on the agent itself — the authority cleanup reads")
        void retainAndUnretainWriteTheAgentsFlag() throws Exception {
            // The flag as each update carried it, captured at the call: the configuration
            // object is mutable, so a captor would show only its latest state.
            List<Boolean> writtenFlags = new ArrayList<>();
            doAnswer(invocation -> {
                writtenFlags.add(invocation.<AgentConfiguration>getArgument(2).getDynamicOrigin().getRetained());
                return 2;
            }).when(agentStore).update(eq("created-1"), eq(1), any(AgentConfiguration.class), eq(true));

            tool.retainAgent("created-1");
            tool.unretainAgent("created-1");

            assertEquals(List.of(true, false), writtenFlags, "retained, then un-retained on the agent too");
            assertFalse(retainedAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("retain while teardown holds the agent: refused as being torn down, nothing claims it retained")
        void retainAgent_whileTearingDown() throws Exception {
            var lock = SubAgentLocks.lockFor("created-1");
            lock.lock();
            SubAgentLocks.markTearingDown("created-1");
            try {
                String result = tool.retainAgent("created-1");

                assertTrue(result.contains("being torn down"), result);
                assertFalse(retainedAgentIds.contains("created-1"));
                verify(agentStore, never()).update(anyString(), anyInt(), any(AgentConfiguration.class), anyBoolean());
            } finally {
                SubAgentLocks.clearTearingDown("created-1");
                lock.unlock();
            }
        }

        @Test
        @DisplayName("a retain flag that cannot be stored is reported, and nothing claims the agent retained")
        void retainAgent_flagWriteFailure() throws Exception {
            when(agentStore.update(eq("created-1"), eq(1), any(AgentConfiguration.class), eq(true)))
                    .thenThrow(new IResourceStore.ResourceStoreException("down"));

            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("could not be stored"), result);
            assertFalse(retainedAgentIds.contains("created-1"));
        }

        @Test
        void retainAgent_notCreatedByUs() {
            String result = tool.retainAgent("external-agent");

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not created"));
            assertFalse(retainedAgentIds.contains("external-agent"));
        }

        @Test
        void retainAgent_alreadyRetained() {
            retainedAgentIds.add("created-1");

            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("already"));
        }

        @Test
        @DisplayName("retain on a stale retained set writes the agent's own flag when it says un-retained, so cleanup does not delete the agent")
        void retainAgent_staleRetainedSetRewritesTheStoredFlag() throws Exception {
            // An unretain_agent stored retained=false, but its turn was never saved: the
            // next turn restored the set that still names the agent.
            stubOrigin("created-1", originHere(false));
            retainedAgentIds.add("created-1");
            List<Boolean> writtenFlags = new ArrayList<>();
            doAnswer(invocation -> {
                writtenFlags.add(invocation.<AgentConfiguration>getArgument(2).getDynamicOrigin().getRetained());
                return 2;
            }).when(agentStore).update(eq("created-1"), eq(1), any(AgentConfiguration.class), eq(true));

            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("already"), result);
            assertEquals(List.of(true), writtenFlags);
            assertTrue(retainedAgentIds.contains("created-1"));
        }

        @Test
        @DisplayName("retain on a retained set whose agent already says retained writes nothing")
        void retainAgent_alreadyRetainedOnTheAgentWritesNothing() throws Exception {
            stubOrigin("created-1", originHere(true));
            retainedAgentIds.add("created-1");

            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("already"), result);
            verify(agentStore, never()).update(anyString(), anyInt(), any(AgentConfiguration.class), anyBoolean());
        }

        @Test
        @DisplayName("retain on a stale retained set whose flag cannot be stored reports the failure instead of claiming retention")
        void retainAgent_staleRetainedSetFlagWriteFailure() throws Exception {
            stubOrigin("created-1", originHere(false));
            retainedAgentIds.add("created-1");
            when(agentStore.update(eq("created-1"), eq(1), any(AgentConfiguration.class), eq(true)))
                    .thenThrow(new IResourceStore.ResourceStoreException("down"));

            String result = tool.retainAgent("created-1");

            assertTrue(result.contains("could not be stored"), result);
            assertFalse(result.contains("already"), result);
        }

        @Test
        void teardownAgent_agentIdRequired() {
            String result = tool.teardownAgent(null, false);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        void teardownAgent_undeployFailure() throws Exception {
            doThrow(new RuntimeException("Agent not found")).when(agentFactory)
                    .undeployAgent(any(Environment.class), eq("created-1"), isNull());

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("❌"));
            assertTrue(result.contains("Agent not found"));
        }

        @Test
        void teardownAgent_deleteFailure() throws Exception {
            doThrow(new RuntimeException("DB locked")).when(agentStore)
                    .deleteAllPermanently("created-1");

            String result = tool.teardownAgent("created-1", true);

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("undeployed"));
            assertTrue(result.contains("deletion failed"));
        }

        @Test
        void unretainAgent_success() {
            retainedAgentIds.add("created-1");

            String result = tool.unretainAgent("created-1");

            assertTrue(result.contains("✅"));
            assertTrue(result.contains("Retention flag removed"));
            assertFalse(retainedAgentIds.contains("created-1"));
        }

        @Test
        void unretainAgent_notRetained() {
            String result = tool.unretainAgent("created-1");

            assertTrue(result.contains("⚠️"));
            assertTrue(result.contains("not currently retained"));
        }

        @Test
        void unretainAgent_agentIdRequired() {
            String result = tool.unretainAgent(null);
            assertTrue(result.contains("⚠️"));
        }

        @Test
        @DisplayName("C3b: a tracked id is not enough — an agent with no dynamic origin is never torn down")
        void teardownAgent_trackedButNoOrigin_refused() throws Exception {
            // The attack: context:dynamicCreatedAgentIds seeded with a victim id. Even if
            // such a seed reached the list again, the victim — built by a person — carries
            // no marker, so neither undeploy nor delete may happen.
            createdAgentIds.add("victim");
            stubOrigin("victim", null);

            String result = tool.teardownAgent("victim", true);

            assertTrue(result.contains("not created by create_sub_agent"), result);
            verifyNoInteractions(agentFactory);
            verify(agentStore, never()).deleteAllPermanently(any());
            assertTrue(createdAgentIds.contains("victim"), "a refusal must not silently forget the id");
        }

        @Test
        @DisplayName("an agent created by a different conversation is refused")
        void teardownAgent_originFromOtherConversation_refused() throws Exception {
            stubOrigin("created-2", new DynamicOrigin("parent", "some-other-conversation", null, "user"));

            String result = tool.teardownAgent("created-2", true);

            assertTrue(result.contains("not created during this discussion"), result);
            verifyNoInteractions(agentFactory);
            verify(agentStore, never()).deleteAllPermanently(any());
        }

        @Test
        @DisplayName("a teardown frees its discussion-wide slot at once, so a replacement can be created in the same turn")
        void teardownAgent_freesTheLiveDiscussionSlotImmediately() throws Exception {
            var live = new GroupConversation();
            live.setCreatedAgentIds(new ArrayList<>(List.of("created-1")));
            assertFalse(live.tryReserveAgentCreation(1), "at the cap of 1 before the teardown");
            var memberTool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds,
                    ConcurrentHashMap.newKeySet(), TEARDOWN_CONVERSATION_ID, null).withLiveDiscussion(live);

            String result = memberTool.teardownAgent("created-1", false);

            assertTrue(result.contains("✅"), result);
            assertFalse(live.getCreatedAgentIds().contains("created-1"));
            assertTrue(live.tryReserveAgentCreation(1), "the slot is free before the member's turn ends");
        }

        @Test
        @DisplayName("another member of the same discussion may tear down an agent created in it")
        void teardownAgent_originFromSameDiscussion_allowed() throws Exception {
            var memberTool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds,
                    ConcurrentHashMap.newKeySet(), "member-b-conversation", "gc-1");
            stubOrigin("created-2", new DynamicOrigin("parent", "member-a-conversation", "gc-1", "user"));

            String result = memberTool.teardownAgent("created-2", true);

            assertTrue(result.contains("✅"), result);
            verify(agentStore).deleteAllPermanently("created-2");
        }

        @Test
        @DisplayName("an unreadable agent configuration fails closed")
        void teardownAgent_originUnreadable_refused() throws Exception {
            when(agentStore.getCurrentResourceId("created-1")).thenThrow(new RuntimeException("store down"));

            String result = tool.teardownAgent("created-1", false);

            assertTrue(result.contains("could not be verified"), result);
            verifyNoInteractions(agentFactory);
        }

        @Test
        void constructor_nullArgs_doesNotThrow() {
            // Null constructor args should produce safe fallback collections
            var safeTool = new TeardownAgentTool(agentFactory, agentStore, null, null, null, null, null, null);
            // teardownAgent with unknown agentId returns a warning (doesn't NPE)
            String result = safeTool.teardownAgent("non-existent", false);
            assertTrue(result.contains("⚠️"));
            // unretainAgent also doesn't throw (exercises retainedAgentIds fallback)
            String unretainResult = safeTool.unretainAgent("non-existent");
            assertTrue(unretainResult.contains("⚠️") || unretainResult.contains("not marked"));
        }
    }

    // === DynamicAgentConfig ===

    @Nested
    class DynamicAgentConfigTest {

        @Test
        void defaults() {
            var config = new DynamicAgentConfig();

            assertFalse(config.isEnabled());
            assertFalse(config.isAllowCreation());
            assertFalse(config.isAllowRecruitment());
            assertTrue(config.isAllowDelegation());
            assertEquals(5, config.getMaxCreatedAgentsPerDiscussion());
            assertEquals(10, config.getMaxRecruitedAgentsPerDiscussion());
            assertEquals(3, config.getMaxDelegationsPerTask());
            assertTrue(config.isInheritParentModel());
            assertEquals(AgentGroupConfiguration.LifecyclePolicy.EPHEMERAL, config.getLifecyclePolicy());
            assertNull(config.getAllowedProviders());
            assertNull(config.getAllowedModels());
        }

        @Test
        void setAndGet() {
            var config = new DynamicAgentConfig();
            config.setEnabled(true);
            config.setAllowCreation(true);
            config.setAllowRecruitment(true);
            config.setAllowDelegation(false);
            config.setMaxCreatedAgentsPerDiscussion(3);
            config.setMaxRecruitedAgentsPerDiscussion(7);
            config.setMaxDelegationsPerTask(2);
            config.setAllowedProviders(List.of("openai", "anthropic"));
            config.setAllowedModels(Map.of("openai", List.of("gpt-4o")));
            config.setInheritParentModel(false);
            config.setLifecyclePolicy(AgentGroupConfiguration.LifecyclePolicy.AGENT_DECIDES);

            assertTrue(config.isEnabled());
            assertTrue(config.isAllowCreation());
            assertTrue(config.isAllowRecruitment());
            assertFalse(config.isAllowDelegation());
            assertEquals(3, config.getMaxCreatedAgentsPerDiscussion());
            assertEquals(7, config.getMaxRecruitedAgentsPerDiscussion());
            assertEquals(2, config.getMaxDelegationsPerTask());
            assertEquals(List.of("openai", "anthropic"), config.getAllowedProviders());
            assertEquals(Map.of("openai", List.of("gpt-4o")), config.getAllowedModels());
            assertFalse(config.isInheritParentModel());
            assertEquals(AgentGroupConfiguration.LifecyclePolicy.AGENT_DECIDES, config.getLifecyclePolicy());
        }

        @Test
        void lifecyclePolicyNullSafe() {
            var config = new DynamicAgentConfig();
            config.setLifecyclePolicy(null);
            // null should be coerced to EPHEMERAL
            assertEquals(AgentGroupConfiguration.LifecyclePolicy.EPHEMERAL, config.getLifecyclePolicy());
        }
    }

    // === GroupConversation dynamic member fields ===

    @Nested
    class GroupConversationDynamicFieldsTest {

        @Test
        void addDynamicMember_threadSafe() {
            var gc = new GroupConversation();
            var member = new AgentGroupConfiguration.GroupMember(
                    "dynamic-1", "Dynamic Agent", 99, "specialist");

            gc.addDynamicMember(member);

            assertEquals(1, gc.getDynamicMembers().size());
            assertEquals("dynamic-1", gc.getDynamicMembers().get(0).agentId());
        }

        @Test
        void createdAgentIds_tracking() {
            var gc = new GroupConversation();

            gc.getCreatedAgentIds().add("agent-a");
            gc.getCreatedAgentIds().add("agent-b");

            assertEquals(2, gc.getCreatedAgentIds().size());
            assertTrue(gc.getCreatedAgentIds().contains("agent-a"));
        }

        @Test
        void retainedAgentIds_tracking() {
            var gc = new GroupConversation();

            gc.getRetainedAgentIds().add("agent-a");

            assertTrue(gc.getRetainedAgentIds().contains("agent-a"));
            assertFalse(gc.getRetainedAgentIds().contains("agent-b"));
        }

        @Test
        void setDynamicMembers_null_safe() {
            var gc = new GroupConversation();
            gc.setDynamicMembers(null);
            assertNotNull(gc.getDynamicMembers());
            assertTrue(gc.getDynamicMembers().isEmpty());
        }

        @Test
        void setCreatedAgentIds_null_safe() {
            var gc = new GroupConversation();
            gc.setCreatedAgentIds(null);
            assertNotNull(gc.getCreatedAgentIds());
            assertTrue(gc.getCreatedAgentIds().isEmpty());
        }

        @Test
        void setRetainedAgentIds_null_safe() {
            var gc = new GroupConversation();
            gc.setRetainedAgentIds(null);
            assertNotNull(gc.getRetainedAgentIds());
            assertTrue(gc.getRetainedAgentIds().isEmpty());
        }
    }

    /** A budget with a fixed remainder that records what is charged to it. */
    static final class RecordingBudget implements DelegationBudget {
        private final double remaining;
        double charged;

        RecordingBudget(double remaining) {
            this.remaining = remaining;
        }

        @Override
        public OptionalDouble remainingUsd() {
            return OptionalDouble.of(remaining);
        }

        @Override
        public void charge(double usd) {
            charged += usd;
        }
    }
}
