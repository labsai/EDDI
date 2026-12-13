/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.AgentStorePrimaryReads;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.SetupResult;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import ai.labs.eddi.modules.llm.tools.TeardownAgentTool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Sub-agents {@code create_sub_agent} deploys outside a group discussion used
 * to stay deployed for good unless the model tore them down itself: the only
 * cleanup ran at the end of a discussion. A user opening conversations left
 * five production agents behind per conversation.
 */
@DisplayName("StandaloneDynamicAgents")
class StandaloneDynamicAgentsTest {

    private static final String CONVERSATION = "0123456789abcdef01234567";

    private IAgentStore agentStore;
    private IAgentFactory agentFactory;
    private IDeploymentStore deploymentStore;
    private IConversationMemoryStore memoryStore;

    @BeforeEach
    void setUp() {
        agentStore = mock(IAgentStore.class);
        AgentStorePrimaryReads.fromStubs(agentStore);
        agentFactory = mock(IAgentFactory.class);
        deploymentStore = mock(IDeploymentStore.class);
        // Records the tests stub as deployed flip, and records flipped back while they
        // still carry the teardown's token.
        when(deploymentStore.setUndeployedIfDeployed(anyString(), anyString(), any(), anyString())).thenReturn(true);
        when(deploymentStore.setDeployedIfUnchanged(anyString(), anyString(), any(), anyString())).thenReturn(true);
        memoryStore = mock(IConversationMemoryStore.class);
        // Every conversation is open unless a test says otherwise: the cap does not
        // count a non-retained agent of an ended one.
        when(memoryStore.getConversationState(anyString())).thenReturn(ConversationState.READY);
    }

    private StandaloneDynamicAgents service(int cap) {
        return new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, cap, (IConversationLeaseManager) null);
    }

    /**
     * A lease store shared by every "node" of a test: a key held by one cannot be
     * acquired by another until released. Not reentrant, like the cluster
     * implementations.
     */
    private static DynamicOrigin released() {
        var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        origin.setRetained(false);
        return origin;
    }

    /** A degraded-mode handle: unfenced (Mockito would answer 0 for the Long). */
    private static LeaseHandle unfencedHandle() {
        LeaseHandle handle = mock(LeaseHandle.class);
        when(handle.fence()).thenReturn(null);
        return handle;
    }

    private static IConversationLeaseManager sharedLeases(Set<String> held) {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        // A healthy cluster: clustered, and every granted handle fenced — so the
        // two-node tests pass the check that a clustered handle carries a fence.
        when(leases.isClustered()).thenReturn(true);
        AtomicLong fences = new AtomicLong();
        when(leases.acquireKey(anyString(), any(Duration.class))).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            if (!held.add(key)) {
                return CompletableFuture.failedFuture(new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, "other-node", key));
            }
            LeaseHandle handle = mock(LeaseHandle.class);
            when(handle.key()).thenReturn(key);
            when(handle.fence()).thenReturn(fences.incrementAndGet());
            return CompletableFuture.completedFuture(handle);
        });
        doAnswer(invocation -> {
            LeaseHandle handle = invocation.getArgument(0);
            held.remove(handle.key());
            return null;
        }).when(leases).release(any(LeaseHandle.class));
        when(leases.tryAcquireKey(anyString())).thenReturn(Optional.empty());
        return leases;
    }

    private void agent(String agentId, DynamicOrigin origin) throws Exception {
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(agentStore.getCurrentResourceId(agentId)).thenReturn(current);
        when(agentStore.hasCurrentVersionOnPrimary(agentId)).thenReturn(true);
        var configuration = new AgentConfiguration();
        configuration.setDynamicOrigin(origin);
        when(agentStore.read(agentId, 1)).thenReturn(configuration);
    }

    private ConversationMemory memoryThatCreated(List<String> created, Set<String> retained) {
        var memory = new ConversationMemory(CONVERSATION, "parent", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, new ArrayList<>(created)));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS, retained));
        return memory;
    }

    @Test
    @DisplayName("an ended conversation's own, non-retained sub-agents are undeployed and deleted")
    void tearsDownOwnAgents() throws Exception {
        agent("sub-1", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        agent("sub-kept", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1", "sub-kept"), Set.of("sub-kept")));

        // Once before the delete, once after it (dropFromRuntime).
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "sub-1", null);
        verify(agentStore).deleteAllPermanently("sub-1");
        verify(deploymentStore).deleteDeploymentInfos("sub-1");
        verify(agentFactory, never()).undeployAgent(any(), eq("sub-kept"), any());
    }

    @Test
    @DisplayName("an agent a deployment sweep publishes while its configuration is being deleted is dropped from the runtime afterwards")
    void agentPublishedDuringTheDeleteIsDropped() throws Exception {
        agent("sub-1", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        Set<String> served = ConcurrentHashMap.newKeySet();
        served.add("sub-1");
        doAnswer(inv -> served.remove((String) inv.getArgument(1))).when(agentFactory).undeployAgent(any(), eq("sub-1"), any());
        // A sweep that read the record as deployed before the flip, claimed a fresh
        // slot after the undeploy and loaded the config before the delete publishes
        // the agent while the delete runs.
        doAnswer(inv -> served.add("sub-1")).when(agentStore).deleteAllPermanently("sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore).deleteAllPermanently("sub-1");
        assertFalse(served.contains("sub-1"), "a deleted sub-agent must not stay served");
    }

    @Test
    @DisplayName("a discussion's agent, another conversation's, or one without origin is left alone")
    void leavesForeignAgentsAlone() throws Exception {
        agent("group-agent", new DynamicOrigin("parent", CONVERSATION, "gc-1", "user-1"));
        agent("other-conv", new DynamicOrigin("parent", "fedcba9876543210fedcba98", null, "user-1"));
        agent("no-origin", null);

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("group-agent", "other-conv", "no-origin"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("a conversation that is gone leaves nothing to do")
    void missingConversationIsNoOp() throws Exception {
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        service(20).cleanup(CONVERSATION);

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
    }

    @Test
    @DisplayName("the per-user cap counts only that user's deployed standalone sub-agents")
    void capCountsLiveStandaloneAgents() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("a1"), deployed("a2"), deployed("g1"), deployed("o1"), deployed("plain")));
        agent("a1", new DynamicOrigin("parent", "c1", null, "user-1"));
        agent("a2", new DynamicOrigin("parent", "c2", null, "user-1"));
        agent("g1", new DynamicOrigin("parent", "c3", "gc-1", "user-1"));
        agent("o1", new DynamicOrigin("parent", "c4", null, "user-2"));
        agent("plain", null);

        assertNull(service(3).capRefusal("user-1"), "two live, cap three");
        String refusal = service(2).capRefusal("user-1");
        assertNotNull(refusal);
        assertTrue(refusal.contains("teardown_agent"), refusal);
        assertNull(service(0).capRefusal("user-1"), "0 switches the cap off");
    }

    @Test
    @DisplayName("the cap leaves out a non-retained agent whose conversation is stored as ended; retained, gone, open and unreadable ones count")
    void capLeavesOutLeftoversOfEndedConversations() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("ended-1"),
                deployed("ended-2"), deployed("gone"), deployed("kept"), deployed("open"), deployed("unreadable"), deployed("no-conv")));
        agent("ended-1", new DynamicOrigin("parent", "c-ended", null, "user-1"));
        agent("ended-2", new DynamicOrigin("parent", "c-ended", null, "user-1"));
        agent("gone", new DynamicOrigin("parent", "c-gone", null, "user-1"));
        var retained = new DynamicOrigin("parent", "c-ended", null, "user-1");
        retained.setRetained(true);
        agent("kept", retained);
        agent("open", new DynamicOrigin("parent", "c-open", null, "user-1"));
        agent("unreadable", new DynamicOrigin("parent", "c-unreadable", null, "user-1"));
        agent("no-conv", new DynamicOrigin("parent", null, null, "user-1"));
        when(memoryStore.getConversationState("c-ended")).thenReturn(ConversationState.ENDED);
        when(memoryStore.getConversationState("c-gone")).thenReturn(null);
        when(memoryStore.loadConversationMemorySnapshot("c-gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(memoryStore.getConversationState("c-unreadable")).thenThrow(new IllegalStateException("down"));

        assertEquals(5, service(20).liveStandaloneAgents("user-1"), "kept, gone, open, unreadable and no-conv");
        verify(memoryStore, times(1)).getConversationState("c-ended");
        assertNotNull(service(5).capRefusal("user-1"));
        assertNull(service(6).capRefusal("user-1"));
    }

    @Test
    @DisplayName("at the cap, a creation retires a non-retained agent whose conversation is gone; one without a retain flag stays and counts")
    void reserveRetiresNonRetainedAgentsOfGoneConversations() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("sub-gone"), deployed("sub-legacy")));
        var notRetained = new DynamicOrigin("parent", "c-gone", null, "user-1");
        notRetained.setRetained(false);
        agent("sub-gone", notRetained);
        recordDeployed(Environment.production, "sub-gone");
        // Created before the retain flag existed: its retention was in the deleted
        // conversation's memory only.
        agent("sub-legacy", new DynamicOrigin("parent", "c-gone", null, "user-1"));
        when(memoryStore.getConversationState("c-gone")).thenReturn(null);
        when(memoryStore.loadConversationMemorySnapshot("c-gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        doAnswer(invocation -> {
            when(agentStore.getCurrentResourceId("sub-gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.hasCurrentVersionOnPrimary("sub-gone")).thenReturn(false);
            return null;
        }).when(agentStore).deleteAllPermanently("sub-gone");
        var standalone = service(2);

        assertNotNull(standalone.capRefusal("user-1"), "both count: a conversation that is gone was not read as ended");
        assertNull(standalone.reserveCreation("user-1"), "retiring the non-retained one frees a slot");
        verify(agentStore).deleteAllPermanently("sub-gone");
        verify(agentStore, never()).deleteAllPermanently("sub-legacy");
        assertNotNull(standalone.reserveCreation("user-1"), "the agent without a flag and the new reservation fill the cap");
        verify(agentStore, never()).deleteAllPermanently("sub-legacy");
    }

    private static final URI WORKFLOW = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-cap?version=1");
    private static final URI LLM = URI.create("eddi://ai.labs.llm/llmstore/llmconfigs/llm-cap?version=1");

    /**
     * A service that can read the agent {@code agentId} v1 of the stored
     * conversation: one workflow with one LLM task, {@code task}.
     */
    private StandaloneDynamicAgents serviceReading(String agentId, LlmConfiguration.Task task) throws Exception {
        WorkflowTraversal.clearCache();
        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(List.of(WORKFLOW));
        when(agentStore.read(agentId, 1)).thenReturn(agentConfig);
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.llm"));
        step.setConfig(Map.of("uri", LLM.toString()));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(new ArrayList<>(List.of(step)));
        var service = service(20);
        service.workflowStore = mock(IWorkflowStore.class);
        when(service.workflowStore.read("wf-cap", 1)).thenReturn(workflow);
        service.resourceClientLibrary = mock(IResourceClientLibrary.class);
        if (task != null) {
            when(service.resourceClientLibrary.getResource(LLM, LlmConfiguration.class)).thenReturn(new LlmConfiguration(List.of(task)));
        } else {
            when(service.resourceClientLibrary.getResource(LLM, LlmConfiguration.class)).thenThrow(new ServiceException("down"));
        }
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, agentId, 1, "user-1")));
        return service;
    }

    private static LlmConfiguration.Task task(Boolean builtIns, List<String> whitelist) {
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(builtIns);
        task.setBuiltInToolsWhitelist(whitelist);
        return task;
    }

    @Test
    @DisplayName("the end of a conversation whose agent cannot create sub-agents reads no deployed agent")
    void endWithoutSubAgentCapabilitySkipsTheOriginScan() throws Exception {
        var service = serviceReading("agent-no-subagents", task(true, List.of("calculator")));

        service.cleanup(CONVERSATION);

        verify(deploymentStore, never()).readDeploymentInfos(any());
    }

    @Test
    @DisplayName("the origin scan still runs when the agent may create sub-agents, created some, or cannot be read")
    void originScanRunsWhenItCanFindSomething() throws Exception {
        serviceReading("agent-whitelisted", task(true, List.of("create_sub_agent"))).cleanup(CONVERSATION);
        verify(deploymentStore, times(1)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);

        serviceReading("agent-omitted", task(true, null)).cleanup(CONVERSATION);
        verify(deploymentStore, times(2)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);

        serviceReading("agent-unreadable", null).cleanup(CONVERSATION);
        verify(deploymentStore, times(3)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);

        var created = serviceReading("agent-created", task(false, null));
        // The agent cannot create sub-agents (any more), but the conversation did.
        var stored = new ConversationMemory(CONVERSATION, "agent-created", 1, "user-1");
        stored.getCurrentStep().storeData(new Data<>(MemoryKeys.DYNAMIC_TORN_DOWN_AGENT_IDS, new ArrayList<>(List.of("sub-gone"))));
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(ConversationMemoryUtilities.convertConversationMemory(stored));
        created.cleanup(CONVERSATION);
        verify(deploymentStore, times(4)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
    }

    @Test
    @DisplayName("the origin scan still runs when the conversation moved to a version that cannot create sub-agents but ran on one that could")
    void originScanRunsForAVersionTheConversationLeft() throws Exception {
        var service = serviceReading("agent-moved", task(true, List.of("create_sub_agent")));
        URI workflow2 = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-cap2?version=1");
        URI llm2 = URI.create("eddi://ai.labs.llm/llmstore/llmconfigs/llm-cap2?version=1");
        var agentV2 = new AgentConfiguration();
        agentV2.setWorkflows(List.of(workflow2));
        when(agentStore.read("agent-moved", 2)).thenReturn(agentV2);
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.llm"));
        step.setConfig(Map.of("uri", llm2.toString()));
        var wf2 = new WorkflowConfiguration();
        wf2.setWorkflowSteps(new ArrayList<>(List.of(step)));
        when(service.workflowStore.read("wf-cap2", 1)).thenReturn(wf2);
        when(service.resourceClientLibrary.getResource(llm2, LlmConfiguration.class))
                .thenReturn(new LlmConfiguration(List.of(task(true, List.of("calculator")))));
        // Version 2 stored no sub-agent record; the first stored step records the move
        // from 1.
        var stored = new ConversationMemory(CONVERSATION, "agent-moved", 2, "user-1");
        stored.getCurrentStep().set(MemoryKeys.AGENT_VERSION, 2);
        stored.getCurrentStep().set(MemoryKeys.AGENT_VERSION_CHANGE, Map.of("from", 1, "to", 2));
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(ConversationMemoryUtilities.convertConversationMemory(stored));

        service.cleanup(CONVERSATION);

        verify(deploymentStore, times(1)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
    }

    @Test
    @DisplayName("deployments that cannot be counted refuse creation")
    void capFailsClosed() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenThrow(new IResourceStore.ResourceStoreException("down"));

        assertNotNull(service(20).capRefusal("user-1"));
    }

    @Test
    @DisplayName("create_sub_agent refuses with the cap's message and sets nothing up")
    void toolHonoursTheGate() throws Exception {
        var setup = mock(AgentSetupService.class);
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        var tool = new CreateSubAgentTool(setup, mock(IConversationService.class), "parent", "user-1", config, null, null, CONVERSATION,
                null, null, () -> "cap reached: tear one down with teardown_agent");

        String result = tool.createSubAgent("Helper", "You help", null, null, null, null);

        assertTrue(result.contains("cap reached"), result);
        verify(setup, never()).setupAgent(any(), any());
    }

    private static DeploymentInfo deployed(String agentId) {
        var info = new DeploymentInfo();
        info.setAgentId(agentId);
        info.setAgentVersion(1);
        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        return info;
    }

    @Test
    @DisplayName("an agent whose origin cannot be read makes the cap refuse, rather than leaving it out of the count")
    void capFailsClosedOnUnreadableAgent() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("a1")));
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(agentStore.getCurrentResourceId("a1")).thenReturn(current);
        when(agentStore.read("a1", 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));

        assertNotNull(service(20).capRefusal("user-1"));
    }

    @Test
    @DisplayName("the end's cleanup also finds a deployed agent whose origin names the conversation but the snapshot does not list")
    void endCleanupFindsOriginTaggedAgentMissingFromSnapshot() throws Exception {
        var stored = new ConversationMemory(CONVERSATION, "parent", 1, "user-1");
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(ConversationMemoryUtilities.convertConversationMemory(stored));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("unstored"), deployed("groups"), deployed("someone-else")));
        agent("unstored", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        agent("groups", new DynamicOrigin("parent", CONVERSATION, "gc-1", "user-1"));
        agent("someone-else", new DynamicOrigin("parent", "fedcba9876543210fedcba98", null, "user-1"));

        service(20).cleanup(CONVERSATION);

        verify(agentFactory, times(2)).undeployAgent(Environment.production, "unstored", null);
        verify(agentStore).deleteAllPermanently("unstored");
        verify(agentFactory, never()).undeployAgent(any(), eq("groups"), any());
        verify(agentFactory, never()).undeployAgent(any(), eq("someone-else"), any());
    }

    @Test
    @DisplayName("an ended conversation creates no sub-agent, and one created while it ended is torn down; a cancelled one keeps creating")
    void creationAfterEnd() throws Exception {
        agent("late", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(ConversationState.ENDED);

        assertNotNull(service(20).endedRefusal(CONVERSATION));
        assertTrue(service(20).tearDownIfEnded(CONVERSATION, "late"));
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "late", null);
        verify(agentStore).deleteAllPermanently("late");

        // A plain cancel leaves the conversation open: creation goes ahead.
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(ConversationState.EXECUTION_INTERRUPTED);
        assertNull(service(20).endedRefusal(CONVERSATION));
        assertFalse(service(20).tearDownIfEnded(CONVERSATION, "late"));
    }

    @Test
    @DisplayName("create_sub_agent tears down an agent the conversation ended under, and reports it")
    void toolTearsDownAfterCreateWhenEnded() throws Exception {
        var setup = mock(AgentSetupService.class);
        when(setup.setupAgent(any(), any())).thenReturn(SetupResult.builder().action("setup_complete").agentId("late").build());
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        var created = new ArrayList<String>();
        var tool = new CreateSubAgentTool(setup, mock(IConversationService.class), "parent", "user-1", config, created, null, CONVERSATION,
                null, null, null, agentId -> CreateSubAgentTool.AfterCreate.TORN_DOWN);

        String result = tool.createSubAgent("Helper", "You help", null, null, null, null);

        assertTrue(result.contains("torn down"), result);
        assertTrue(created.isEmpty(), "a torn-down agent is not tracked");
    }

    @Test
    @DisplayName("the opening turn, before the conversation has an id, creates no standalone sub-agent")
    void openingTurnCreatesNoStandaloneAgent() throws Exception {
        var setup = mock(AgentSetupService.class);
        when(setup.setupAgent(any(), any())).thenReturn(SetupResult.builder().action("setup_complete").agentId("child").build());
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        var provider = new DynamicAgentToolsProvider(setup, mock(CapabilityRegistryService.class), mock(IConversationService.class),
                agentFactory, agentStore, deploymentStore, new LiveDiscussionRegistry(), mock(IAgentGroupStore.class), null);
        provider.standaloneAgents = service(20);
        List<Object> tools = new ArrayList<>();
        // CONVERSATION_START: the store has not assigned the id yet.
        provider.addDynamicAgentTools(tools, List.of("create_sub_agent"), new ConversationMemory("parent", 1, "user-1"));

        String result = ((CreateSubAgentTool) tools.get(0)).createSubAgent("Helper", "You help", null, null, null, null);

        assertEquals(DynamicAgentToolsProvider.NO_CONVERSATION_ID_YET, result);
        verify(setup, never()).setupAgent(any(), any());
    }

    @Test
    @DisplayName("create_sub_agent says an agent whose teardown was skipped is still there, not that it was torn down")
    void toolReportsASkippedTeardownAsPending() throws Exception {
        var setup = mock(AgentSetupService.class);
        when(setup.setupAgent(any(), any())).thenReturn(SetupResult.builder().action("setup_complete").agentId("late").build());
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        var tool = new CreateSubAgentTool(setup, mock(IConversationService.class), "parent", "user-1", config, new ArrayList<>(), null,
                CONVERSATION, null, null, null, agentId -> CreateSubAgentTool.AfterCreate.LEFT_FOR_CLEANUP);

        String result = tool.createSubAgent("Helper", "You help", null, null, null, null);

        assertFalse(result.contains("torn down and"), result);
        assertTrue(result.contains("could not be torn down yet"), result);
    }

    @Test
    @DisplayName("a retained agent whose conversation state could not be confirmed is in the retained set and not promised a teardown")
    void unconfirmedRetainedAgentIsTrackedAsRetained() throws Exception {
        var setup = mock(AgentSetupService.class);
        when(setup.setupAgent(any(), any())).thenReturn(SetupResult.builder().action("setup_complete").agentId("kept").build());
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        Set<String> retained = ConcurrentHashMap.newKeySet();
        var tool = new CreateSubAgentTool(setup, mock(IConversationService.class), "parent", "user-1", config, new ArrayList<>(), retained,
                CONVERSATION, null, null, null, agentId -> CreateSubAgentTool.AfterCreate.UNCONFIRMED);

        String result = tool.createSubAgent("Helper", "You help", null, null, null, true);

        assertEquals(Set.of("kept"), retained);
        assertFalse(result.contains("torn down when the conversation ends"), result);
        assertTrue(result.contains("retained"), result);

        Set<String> notRetained = ConcurrentHashMap.newKeySet();
        var plain = new CreateSubAgentTool(setup, mock(IConversationService.class), "parent", "user-1", config, new ArrayList<>(), notRetained,
                CONVERSATION, null, null, null, agentId -> CreateSubAgentTool.AfterCreate.UNCONFIRMED);
        assertTrue(plain.createSubAgent("Helper", "You help", null, null, null, false).contains("torn down when the conversation ends"));
        assertTrue(notRetained.isEmpty());
    }

    @Test
    @DisplayName("creation gate passed, then a purge deletes the conversation, then setup completes: the new agent is torn down")
    void purgedWhileSettingUp() throws Exception {
        agent("late", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        var standalone = service(20);
        // The gate: the conversation still exists.
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(ConversationState.READY);
        assertNull(standalone.endedRefusal(CONVERSATION));
        // The purge deletes it while setup runs: both reads now find nothing.
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(null);
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertTrue(standalone.tearDownIfEnded(CONVERSATION, "late"));
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "late", null);
        verify(agentStore).deleteAllPermanently("late");
        assertNotNull(standalone.endedRefusal(CONVERSATION), "a gone conversation creates no further agents");
    }

    @Test
    @DisplayName("a store that fails to answer is not a gone conversation: nothing is torn down")
    void storeFailureTearsNothingDown() throws Exception {
        agent("late", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(null);
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenThrow(new IResourceStore.ResourceStoreException("down"));

        assertFalse(service(20).tearDownIfEnded(CONVERSATION, "late"));
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());

        when(memoryStore.getConversationState(CONVERSATION)).thenThrow(new IllegalStateException("down"));
        assertFalse(service(20).tearDownIfEnded(CONVERSATION, "late"));
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
    }

    @Test
    @DisplayName("when the conversation cannot be read, retention is unknown, so the origin search deletes nothing")
    void unreadableConversationSkipsOriginTeardown() throws Exception {
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("retained")));
        agent("retained", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));

        service(20).cleanup(CONVERSATION);

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("the cap reserves its slot: a second creation before the first finishes setup is refused, and released afterwards")
    void capReservationIsAtomic() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        var standalone = service(1);

        assertNull(standalone.reserveCreation("user-1"), "the first creation takes the only slot");
        assertNotNull(standalone.reserveCreation("user-1"), "a concurrent second creation is refused while the first is pending");
        standalone.releaseCreation("user-1");
        assertNull(standalone.reserveCreation("user-1"), "released once setup finished");
    }

    @Test
    @DisplayName("an agent created with retain=true survives the end's origin search, even if the creating turn was never stored")
    void retainedOriginSurvivesEndCleanup() throws Exception {
        var stored = new ConversationMemory(CONVERSATION, "parent", 1, "user-1");
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(ConversationMemoryUtilities.convertConversationMemory(stored));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("kept")));
        var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        origin.setRetained(true);
        agent("kept", origin);
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(ConversationState.ENDED);

        service(20).cleanup(CONVERSATION);
        assertFalse(service(20).tearDownIfEnded(CONVERSATION, "kept"));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("retained during the turn that never got stored: the end's snapshot path reads the agent's flag and keeps it")
    void retainedFlagIsTheAuthorityForTheSnapshotPath() throws Exception {
        var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        origin.setRetained(true);
        agent("kept", origin);
        // The stored memory predates retain_agent: it lists the agent, but not as
        // retained.
        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("kept"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("an agent whose flag cannot be read is kept, not deleted")
    void unreadableFlagKeepsTheAgent() throws Exception {
        when(agentStore.getCurrentResourceId("unreadable")).thenThrow(new IllegalStateException("store down"));

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("unreadable"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("unretain_agent in the active turn wins over the stale stored list: the agent is removed at the end")
    void liveUnretainWinsOverStaleMemory() throws Exception {
        var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        origin.setRetained(false);
        agent("released", origin);

        // The stored memory still lists it as retained.
        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("released"), Set.of("released")));

        verify(agentFactory, times(2)).undeployAgent(Environment.production, "released", null);
        verify(agentStore).deleteAllPermanently("released");
    }

    @Test
    @DisplayName("an agent created before the flag existed (absent, not false) keeps memory's retention")
    void legacyAgentFallsBackToMemory() throws Exception {
        agent("legacy", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("legacy"), Set.of("legacy")));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
    }

    @Test
    @DisplayName("teardown marks the agent as being torn down while it undeploys and deletes, and clears the mark after")
    void teardownMarksTheAgent() throws Exception {
        agent("sub-1", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        var markedDuringUndeploy = new AtomicBoolean();
        doAnswer(invocation -> {
            markedDuringUndeploy.set(SubAgentLocks.isTearingDown("sub-1"));
            return null;
        }).when(agentFactory).undeployAgent(Environment.production, "sub-1", null);

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        assertTrue(markedDuringUndeploy.get(), "a retain arriving meanwhile is refused");
        assertFalse(SubAgentLocks.isTearingDown("sub-1"), "cleared once teardown is over");
    }

    @Test
    @DisplayName("while teardown holds the agent's cluster lease, a retain on another node is refused, and the lease is released after")
    void teardownLeaseRefusesRetainElsewhere() throws Exception {
        Set<String> held = ConcurrentHashMap.newKeySet();
        IConversationLeaseManager leases = sharedLeases(held);
        agent("sub-1", released());
        // Node B: the same conversation's retain tool, sharing only the lease store.
        var retainTool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, new CopyOnWriteArrayList<>(List.of("sub-1")),
                ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), CONVERSATION, null, leases);
        var retainReply = new AtomicReference<String>();
        // The retain lands while teardown (node A) is reading the flag — after it took
        // the lease, before it marked the agent; only the lease can refuse it here.
        doAnswer(invocation -> {
            if (retainReply.get() == null) {
                retainReply.set("pending");
                retainReply.set(retainTool.retainAgent("sub-1"));
            }
            var configuration = new AgentConfiguration();
            configuration.setDynamicOrigin(released());
            return configuration;
        }).when(agentStore).read("sub-1", 1);
        var nodeA = new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, 20, leases);

        nodeA.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        assertTrue(retainReply.get().contains("changed elsewhere"), retainReply.get());
        verify(agentStore, never()).update(eq("sub-1"), any(), any(), anyBoolean());
        verify(agentStore).deleteAllPermanently("sub-1");
        assertTrue(held.isEmpty(), "teardown released the lease");
    }

    @Test
    @DisplayName("a lease lost after undeploy (past its validity) stops the delete: the agent is kept, undeployed")
    void leaseLostBeforeDeleteKeepsTheAgent() throws Exception {
        Set<String> held = ConcurrentHashMap.newKeySet();
        var lost = new AtomicBoolean();
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        LeaseHandle handle = mock(LeaseHandle.class);
        when(handle.key()).thenReturn(SubAgentLocks.LEASE_PREFIX + "sub-1");
        when(handle.fence()).thenReturn(7L);
        when(handle.isLost()).thenAnswer(invocation -> lost.get());
        when(leases.acquireKey(anyString(), any(Duration.class))).thenAnswer(invocation -> {
            held.add(invocation.getArgument(0));
            return CompletableFuture.completedFuture(handle);
        });
        agent("sub-1", released());
        doAnswer(invocation -> {
            lost.set(true);
            return null;
        }).when(agentFactory).undeployAgent(Environment.production, "sub-1", null);

        new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, 20, leases)
                .cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentFactory).undeployAgent(Environment.production, "sub-1", null);
        verify(agentStore, never()).deleteAllPermanently(anyString());
        verify(leases).release(handle);
    }

    @Test
    @DisplayName("an agent retained or changed while it was undeployed is not deleted")
    void retainedDuringUndeployIsNotDeleted() throws Exception {
        agent("sub-1", released());
        doAnswer(invocation -> {
            var configuration = new AgentConfiguration();
            var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
            origin.setRetained(true);
            configuration.setDynamicOrigin(origin);
            when(agentStore.read("sub-1", 1)).thenReturn(configuration);
            return null;
        }).when(agentFactory).undeployAgent(Environment.production, "sub-1", null);

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("one origin index serves every conversation a sweep ends: each deployed agent is read once, and each tagged agent is torn down")
    void originIndexReadsEachAgentOncePerSweep() throws Exception {
        String other = "fedcba9876543210fedcba98";
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(memoryStore.loadConversationMemorySnapshot(other))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(other, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("first"), deployed("second"), deployed("groups")));
        agent("first", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        agent("second", new DynamicOrigin("parent", other, null, "user-1"));
        agent("groups", new DynamicOrigin("parent", CONVERSATION, "gc-1", "user-1"));
        var service = service(20);
        var index = service.newOriginIndex();

        service.cleanupInSweep(CONVERSATION, index);
        service.cleanupInSweep(other, index);

        verify(agentStore).deleteAllPermanently("first");
        verify(agentStore).deleteAllPermanently("second");
        verify(agentFactory, never()).undeployAgent(any(), eq("groups"), any());
        verify(agentStore, times(1)).read("groups", 1);
    }

    private static DeploymentInfo deployedIn(Environment environment, String agentId) {
        var info = deployed(agentId);
        info.setEnvironment(environment);
        return info;
    }

    private void recordDeployed(Environment environment, String agentId) throws Exception {
        when(deploymentStore.getDeploymentInfo(environment.toString(), agentId, 1)).thenReturn(deployedIn(environment, agentId));
    }

    @Test
    @DisplayName("teardown marks the deployment record undeployed before it drops the agent from the registry")
    void teardownFlipsTheRecordBeforeUndeploying() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        InOrder order = inOrder(deploymentStore, agentFactory, agentStore);
        order.verify(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1), anyString());
        order.verify(agentFactory).undeployAgent(Environment.production, "sub-1", null);
        order.verify(agentStore).deleteAllPermanently("sub-1");
        order.verify(deploymentStore).deleteDeploymentInfos("sub-1");
        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), eq("sub-1"), any(), anyString());
        // The child's own records, read by key: never a scan of every deployed row.
        verify(deploymentStore, never()).readDeploymentInfos(any());
        verify(deploymentStore, never()).readDeploymentInfos();
    }

    @Test
    @DisplayName("a child an administrator also deployed to test is undeployed there too, its record flipped first, before the delete")
    void teardownCoversEveryEnvironment() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        recordDeployed(Environment.test, "sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        InOrder order = inOrder(deploymentStore, agentFactory, agentStore);
        order.verify(deploymentStore).setUndeployedIfDeployed(eq("test"), eq("sub-1"), eq(1), anyString());
        order.verify(agentFactory).undeployAgent(Environment.test, "sub-1", null);
        order.verify(agentStore).deleteAllPermanently("sub-1");
        verify(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1), anyString());
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "sub-1", null);
    }

    @Test
    @DisplayName("a record that cannot be read stops the teardown before anything is flipped or undeployed")
    void failedRecordReadKeepsTheAgent() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        when(deploymentStore.getDeploymentInfo("test", "sub-1", 1)).thenThrow(new IResourceStore.ResourceStoreException("store down"));

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        verify(deploymentStore, never()).setUndeployedIfDeployed(anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("a record that cannot be flipped stops the teardown: nothing undeployed, the records already flipped put back")
    void failedRecordFlipKeepsTheAgent() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        recordDeployed(Environment.test, "sub-1");
        doThrow(new IllegalStateException("store down")).when(deploymentStore).setUndeployedIfDeployed(eq("test"), eq("sub-1"), eq(1), anyString());

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        InOrder order = inOrder(deploymentStore);
        order.verify(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1), anyString());
        order.verify(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1), anyString());
    }

    @Test
    @DisplayName("an agent retained when the sweep's index was built and unretained since is still found, and its own flag decides")
    void indexDoesNotFilterOnTheCachedRetainFlag() throws Exception {
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("flipped")));
        var retained = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        retained.setRetained(true);
        agent("flipped", retained);
        var service = service(20);
        var index = service.newOriginIndex();
        // Loaded now, while the agent is retained.
        service.cleanupInSweep(CONVERSATION, index);
        verify(agentStore, never()).deleteAllPermanently(anyString());

        // unretain_agent stores retained=false; the same index still names the agent.
        agent("flipped", released());
        service.cleanupInSweep(CONVERSATION, index);

        verify(agentStore).deleteAllPermanently("flipped");
    }

    @Test
    @DisplayName("an agent kept after it was undeployed gets its deployment record back as deployed")
    void keptAgentGetsItsRecordBack() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            var configuration = new AgentConfiguration();
            var origin = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
            origin.setRetained(true);
            configuration.setDynamicOrigin(origin);
            when(agentStore.read("sub-1", 1)).thenReturn(configuration);
            return null;
        }).when(agentFactory).undeployAgent(Environment.production, "sub-1", null);

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore, never()).deleteAllPermanently(anyString());
        InOrder order = inOrder(deploymentStore, agentFactory);
        order.verify(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1), anyString());
        order.verify(agentFactory).undeployAgent(Environment.production, "sub-1", null);
        order.verify(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1), anyString());
    }

    @Test
    @DisplayName("clustered but degraded (an unfenced handle): teardown keeps the agent and retain is refused, its flag not written")
    void degradedHandleSkipsTeardownAndRefusesRetain() throws Exception {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        when(leases.acquireKey(anyString(), any(Duration.class)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(unfencedHandle()));
        agent("sub-1", released());

        new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, 20, leases)
                .cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());

        var retainTool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, new CopyOnWriteArrayList<>(List.of("sub-1")),
                ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), CONVERSATION, null, leases);
        String reply = retainTool.retainAgent("sub-1");

        assertTrue(reply.contains("cluster coordination is unavailable"), reply);
        verify(agentStore, never()).update(eq("sub-1"), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("an agent set up after the end whose teardown was skipped is reported left deployed, not torn down")
    void skippedTeardownAfterEndIsReportedLeftDeployed() throws Exception {
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(ConversationState.ENDED);
        agent("late", released());
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        when(leases.acquireKey(anyString(), any(Duration.class)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(unfencedHandle()));
        var degraded = new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, 20, leases);

        assertEquals(StandaloneDynamicAgents.AfterSetup.LEFT_DEPLOYED, degraded.afterSetup(CONVERSATION, "late"));
        assertTrue(degraded.tearDownIfEnded(CONVERSATION, "late"), "still not to be used: the conversation ended");
        verify(agentStore, never()).deleteAllPermanently(anyString());

        // With the lease available, the same agent is gone.
        assertEquals(StandaloneDynamicAgents.AfterSetup.TORN_DOWN, service(20).afterSetup(CONVERSATION, "late"));
        verify(agentStore).deleteAllPermanently("late");
    }

    @Test
    @DisplayName("clustering off: the local lease manager's unfenced handle is no obstacle — retain writes its flag")
    void unclusteredUnfencedHandleAllowsRetain() throws Exception {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(false);
        when(leases.acquireKey(anyString(), any(Duration.class)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(unfencedHandle()));
        agent("sub-1", released());
        var retainTool = new TeardownAgentTool(agentFactory, agentStore, deploymentStore, new CopyOnWriteArrayList<>(List.of("sub-1")),
                ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), CONVERSATION, null, leases);

        String reply = retainTool.retainAgent("sub-1");

        assertFalse(reply.contains("coordination"), reply);
        verify(agentStore).update(eq("sub-1"), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("a teardown that cannot get the agent's lease (a retain holds it elsewhere) skips the agent this time")
    void leaseHeldElsewhereSkipsTeardown() throws Exception {
        Set<String> held = ConcurrentHashMap.newKeySet();
        held.add(SubAgentLocks.LEASE_PREFIX + "sub-1");
        agent("sub-1", released());
        agent("sub-2", released());
        var service = new StandaloneDynamicAgents(agentStore, agentFactory, deploymentStore, memoryStore, 20, sharedLeases(held));

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1", "sub-2"), Set.of()));

        verify(agentFactory, never()).undeployAgent(any(), eq("sub-1"), any());
        verify(agentStore, never()).deleteAllPermanently("sub-1");
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "sub-2", null);
        assertEquals(Set.of(SubAgentLocks.LEASE_PREFIX + "sub-1"), held, "the other node's lease is untouched, ours released");
    }

    @Test
    @DisplayName("a lease granted after the guard gave up waiting (interrupted) is released, not left held and renewed")
    void lateGrantIsReleased() throws Exception {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        var pending = new CompletableFuture<LeaseHandle>();
        when(leases.acquireKey(anyString(), any(Duration.class))).thenReturn(pending);
        var reply = new AtomicReference<String>();
        var waiter = new Thread(() -> reply.set(SubAgentLocks.withGuard(leases, "sub-late", held -> "ran", () -> "unavailable")));
        waiter.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (waiter.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }

        waiter.interrupt();
        waiter.join(5_000);
        LeaseHandle late = mock(LeaseHandle.class);
        pending.complete(late);

        assertEquals("unavailable", reply.get());
        verify(leases).release(late);
    }

    @Test
    @DisplayName("creation is refused while the conversation's state cannot be read; nothing is torn down on it")
    void unreadableStateRefusesCreation() throws Exception {
        agent("late", released());
        when(memoryStore.getConversationState(CONVERSATION)).thenThrow(new IllegalStateException("down"));
        var standalone = service(20);

        String refusal = standalone.endedRefusal(CONVERSATION);

        assertNotNull(refusal, "unknown is not open: the agent would be deployed before any later check");
        assertTrue(refusal.contains("could not be checked"), refusal);
        assertFalse(standalone.tearDownIfEnded(CONVERSATION, "late"), "and unknown is not ended either");
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
    }

    @Test
    @DisplayName("a child being torn down keeps its slot under the cap until its deletion is final")
    void childBeingTornDownKeepsItsSlot() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        // Once its record is flipped the deployment scan no longer counts it.
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        var standalone = service(1);
        AtomicReference<String> duringTeardown = new AtomicReference<>();
        doAnswer(invocation -> {
            duringTeardown.set(standalone.reserveCreation("user-1"));
            return null;
        }).when(agentFactory).undeployAgent(eq(Environment.production), eq("sub-1"), any());

        standalone.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        assertNotNull(duringTeardown.get(), "the slot is still taken while the teardown can roll back");
        verify(agentStore).deleteAllPermanently("sub-1");
        assertNull(standalone.capRefusal("user-1"), "free once the child is deleted");
    }

    @Test
    @DisplayName("an admission racing a teardown on the same node never sees the child in neither the records nor the teardown count")
    void admissionAndTeardownShareTheUserMonitor() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        var standalone = service(1);
        CountDownLatch admissionCounting = new CountDownLatch(1);
        CountDownLatch teardownStarted = new CountDownLatch(1);
        CountDownLatch flipped = new CountDownLatch(1);
        AtomicReference<Thread> tearing = new AtomicReference<>();
        // The admission has read the teardown count (0) and now reads the records. It
        // answers once the teardown has either flipped the record (it got past the
        // monitor: the admission sees no record, and must still see the count) or is
        // blocked entering the shared monitor in teardownLocked. No timeout picks the
        // answer: one only fails a stalled test.
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenAnswer(invocation -> {
            admissionCounting.countDown();
            assertTrue(teardownStarted.await(5, TimeUnit.SECONDS), "the teardown never started");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (flipped.getCount() > 0 && !blockedInTeardown(tearing.get())) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("the teardown neither flipped the record nor blocked on the admission monitor");
                }
                Thread.onSpinWait();
            }
            return flipped.getCount() == 0 ? List.of() : List.of(deployed("sub-1"));
        });
        doAnswer(invocation -> {
            flipped.countDown();
            return true;
        }).when(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1), anyString());
        AtomicReference<String> admission = new AtomicReference<>();
        Thread admitting = new Thread(() -> admission.set(standalone.reserveCreation("user-1")));
        admitting.start();
        assertTrue(admissionCounting.await(5, TimeUnit.SECONDS));

        Thread teardown = new Thread(() -> standalone.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of())));
        tearing.set(teardown);
        teardown.start();
        teardownStarted.countDown();
        admitting.join(10_000);
        teardown.join(10_000);

        assertNotNull(admission.get(), "the only slot is the child's until its deletion is final");
    }

    /** Whether {@code thread} waits to enter a monitor inside the teardown. */
    private static boolean blockedInTeardown(Thread thread) {
        if (thread == null || thread.getState() != Thread.State.BLOCKED) {
            return false;
        }
        for (StackTraceElement frame : thread.getStackTrace()) {
            if ("teardownLocked".equals(frame.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("an origin index whose first load fails is read again by a later lookup of the same sweep")
    void failedOriginIndexLoadIsRetried() throws Exception {
        String other = "fedcba9876543210fedcba98";
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(memoryStore.loadConversationMemorySnapshot(other))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(other, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenThrow(new IResourceStore.ResourceStoreException("blip"))
                .thenReturn(List.of(deployed("second")));
        agent("second", new DynamicOrigin("parent", other, null, "user-1"));
        var service = service(20);
        var index = service.newOriginIndex();

        service.cleanupInSweep(CONVERSATION, index);
        service.cleanupInSweep(other, index);

        verify(agentStore).deleteAllPermanently("second");
    }

    @Test
    @DisplayName("an agent whose origin could not be read is not cached out of the index: a later lookup of the same sweep reads it again")
    void originIndexWithAnUnreadableAgentIsReadAgain() throws Exception {
        String other = "fedcba9876543210fedcba98";
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(memoryStore.loadConversationMemorySnapshot(other))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(other, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("second")));
        agent("second", new DynamicOrigin("parent", other, null, "user-1"));
        var configuration = agentStore.read("second", 1);
        when(agentStore.read("second", 1)).thenThrow(new IResourceStore.ResourceStoreException("blip")).thenReturn(configuration);
        var service = service(20);
        var index = service.newOriginIndex();

        service.cleanupInSweep(CONVERSATION, index);
        service.cleanupInSweep(other, index);

        verify(agentStore).deleteAllPermanently("second");
    }

    @Test
    @DisplayName("a reread that cannot read an agent an earlier load found keeps that agent's entry: alternating read failures lose no origin")
    void originIndexRereadKeepsAnEarlierReadOrigin() throws Exception {
        String other = "fedcba9876543210fedcba98";
        String third = "abcdefabcdefabcdefabcdef";
        for (String conversationId : List.of(CONVERSATION, other, third)) {
            when(memoryStore.loadConversationMemorySnapshot(conversationId)).thenReturn(
                    ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(conversationId, "parent", 1, "user-1")));
        }
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("a"), deployed("b")));
        agent("a", new DynamicOrigin("parent", other, null, "user-1"));
        agent("b", new DynamicOrigin("parent", third, null, "user-1"));
        var configurationA = agentStore.read("a", 1);
        var configurationB = agentStore.read("b", 1);
        // First load: a read, b not. Second load: b read, a not. Third load: a still
        // not — its entry from the first load must survive both rereads.
        when(agentStore.read("a", 1)).thenReturn(configurationA).thenThrow(new IResourceStore.ResourceStoreException("blip"))
                .thenThrow(new IResourceStore.ResourceStoreException("blip")).thenReturn(configurationA);
        when(agentStore.read("b", 1)).thenThrow(new IResourceStore.ResourceStoreException("blip")).thenReturn(configurationB);
        var service = service(20);
        var index = service.newOriginIndex();

        service.cleanupInSweep(CONVERSATION, index);
        service.cleanupInSweep(third, index);
        service.cleanupInSweep(other, index);

        verify(agentStore).deleteAllPermanently("b");
        verify(agentStore).deleteAllPermanently("a");
    }

    @Test
    @DisplayName("an agent that stays unreadable does not cost the others: the index still serves every agent it could read, within the bounded reads")
    void persistentlyUnreadableAgentLeavesTheRestOfTheIndex() throws Exception {
        String other = "fedcba9876543210fedcba98";
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(memoryStore.loadConversationMemorySnapshot(other))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(other, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("broken"), deployed("second")));
        agent("broken", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        when(agentStore.read("broken", 1)).thenThrow(new IResourceStore.ResourceStoreException("corrupt"));
        agent("second", new DynamicOrigin("parent", other, null, "user-1"));
        var service = service(20);
        var index = service.newOriginIndex();

        for (int i = 0; i < 5; i++) {
            service.cleanupInSweep(CONVERSATION, index);
        }
        service.cleanupInSweep(other, index);

        verify(agentStore).deleteAllPermanently("second");
        verify(deploymentStore, times(StandaloneDynamicAgents.OriginIndex.MAX_LOADS)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
    }

    @Test
    @DisplayName("an origin index that keeps failing is given up after a bounded number of reads")
    void originIndexRetriesAreBounded() throws Exception {
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenThrow(new IResourceStore.ResourceStoreException("down"));
        var service = service(20);
        var index = service.newOriginIndex();

        for (int i = 0; i < 5; i++) {
            service.cleanupInSweep(CONVERSATION, index);
        }

        verify(deploymentStore, times(StandaloneDynamicAgents.OriginIndex.MAX_LOADS)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
    }

    @Test
    @DisplayName("a conversation with no state of its own whose snapshot says ENDED is ended, not open")
    void stateLessSnapshotThatEndedIsEnded() throws Exception {
        when(memoryStore.getConversationState(CONVERSATION)).thenReturn(null);
        var ended = ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1"));
        ended.setConversationState(ConversationState.ENDED);
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(ended);

        assertTrue(service(20).isEndedOrGone(CONVERSATION));
        assertNotNull(service(20).endedRefusal(CONVERSATION));
    }

    @Test
    @DisplayName("a permanent delete that removed the current version and then failed keeps the records undeployed and retries the history")
    void partialPermanentDeleteKeepsTheRecordsUndeployed() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            // MongoDB: the current version went, the history delete failed.
            when(agentStore.getCurrentResourceId("sub-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(false);
            throw new IllegalStateException("history delete failed");
        }).doNothing().when(agentStore).deleteAllPermanently("sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), eq("sub-1"), any(), anyString());
        verify(agentStore, times(2)).deleteAllPermanently("sub-1");
        verify(deploymentStore).deleteDeploymentInfos("sub-1");
        // The current version is gone, so it is dropped from the runtime again, as
        // after a full delete.
        verify(agentFactory, times(2)).undeployAgent(Environment.production, "sub-1", null);
    }

    @Test
    @DisplayName("a partial delete is recognised from the primary even while the nearest member still shows the configuration")
    void partialDeleteIsJudgedFromThePrimary() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            // A lagging secondary still answers getCurrentResourceId; the primary has
            // the delete.
            when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(false);
            throw new IllegalStateException("history delete failed");
        }).doNothing().when(agentStore).deleteAllPermanently("sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), eq("sub-1"), any(), anyString());
        verify(deploymentStore).deleteDeploymentInfos("sub-1");
    }

    @Test
    @DisplayName("a permanent delete that failed with the agent still there puts its records back")
    void failedPermanentDeleteWithAgentIntactRestoresTheRecords() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            throw new IllegalStateException("store down");
        }).when(agentStore).deleteAllPermanently("sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1), anyString());
        verify(agentStore, times(1)).deleteAllPermanently("sub-1");
        // Not deleted: no second drop; the restored records let the sweep deploy it
        // again.
        verify(agentFactory, times(1)).undeployAgent(Environment.production, "sub-1", null);
    }

    @Test
    @DisplayName("a child whose deployment is still loading on this node keeps its slot after setup stopped waiting for it")
    void deploymentStillLoadingKeepsItsSlot() throws Exception {
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        agent("loading", new DynamicOrigin("parent", "c1", null, "user-1"));
        agent("someone-else", new DynamicOrigin("parent", "c2", null, "user-2"));
        IAgent loading = mock(IAgent.class);
        when(loading.getAgentId()).thenReturn("loading");
        when(loading.getDeploymentStatus()).thenReturn(Deployment.Status.IN_PROGRESS);
        IAgent other = mock(IAgent.class);
        when(other.getAgentId()).thenReturn("someone-else");
        when(other.getDeploymentStatus()).thenReturn(Deployment.Status.IN_PROGRESS);
        IAgent failed = mock(IAgent.class);
        when(failed.getAgentId()).thenReturn("failed");
        when(failed.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(loading, other, failed));

        assertNotNull(service(1).capRefusal("user-1"), "no record yet, but it is being deployed");
        assertNull(service(2).capRefusal("user-1"), "one slot taken, one free");
        verify(agentStore, never()).getCurrentResourceId("failed");
    }

    @Test
    @DisplayName("a conversation whose state stays unreadable after setup: the child is neither used nor torn down")
    void unreadableStateAfterSetupIsUnconfirmed() throws Exception {
        agent("late", released());
        when(memoryStore.getConversationState(CONVERSATION)).thenThrow(new IllegalStateException("down"));

        assertEquals(StandaloneDynamicAgents.AfterSetup.UNCONFIRMED, service(20).afterSetup(CONVERSATION, "late"));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("a state read that fails once and then answers open: the child is used")
    void transientStateFailureIsRetried() throws Exception {
        agent("late", released());
        when(memoryStore.getConversationState(CONVERSATION)).thenThrow(new IllegalStateException("blip")).thenReturn(ConversationState.READY);

        assertEquals(StandaloneDynamicAgents.AfterSetup.OPEN, service(20).afterSetup(CONVERSATION, "late"));
    }

    @Test
    @DisplayName("a bulk end tears its conversations' sub-agents down after the last end, from one read of the deployed agents")
    void batchedCleanupsShareOneOriginIndex() throws Exception {
        String other = "fedcba9876543210fedcba98";
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(CONVERSATION, "parent", 1, "user-1")));
        when(memoryStore.loadConversationMemorySnapshot(other))
                .thenReturn(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory(other, "parent", 1, "user-1")));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("first"), deployed("second")));
        agent("first", new DynamicOrigin("parent", CONVERSATION, null, "user-1"));
        agent("second", new DynamicOrigin("parent", other, null, "user-1"));
        var service = service(20);

        service.batchCleanups(() -> {
            service.cleanup(CONVERSATION);
            service.cleanup(other);
            verify(agentStore, never()).deleteAllPermanently(anyString());
        });

        verify(agentStore).deleteAllPermanently("first");
        verify(agentStore).deleteAllPermanently("second");
        verify(deploymentStore, times(1)).readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
    }

    @Test
    @DisplayName("each cleanup outcome is counted, without conversation or user labels")
    void cleanupOutcomesAreCounted() throws Exception {
        agent("sub-1", released());
        var kept = new DynamicOrigin("parent", CONVERSATION, null, "user-1");
        kept.setRetained(true);
        agent("sub-kept", kept);
        var standalone = service(20);
        var registry = new SimpleMeterRegistry();
        standalone.meterRegistry = registry;

        standalone.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1", "sub-kept"), Set.of()));

        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "deleted").count());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "retained").count());
        assertEquals(1, registry.find(StandaloneDynamicAgents.CLEANUP_METRIC).counter().getId().getTags().size());
    }

    private StandaloneDynamicAgents serviceWithPendingDeletes(PendingSubAgentDeletes pending) {
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        StandaloneDynamicAgents service = service(20);
        service.pendingDeletes = pending;
        return service;
    }

    @Test
    @DisplayName("a partial delete whose history retry also fails is still deleted, and records a pending delete for the history")
    void partialDeleteWithFailedHistoryRetryRecordsAPendingDelete() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            when(agentStore.getCurrentResourceId("sub-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(false);
            throw new IllegalStateException("history delete failed");
        }).doThrow(new IllegalStateException("still failing")).when(agentStore).deleteAllPermanently("sub-1");
        var registry = new SimpleMeterRegistry();
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);
        service.meterRegistry = registry;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(pending).record("sub-1", true, false);
        verify(pending, never()).clearIntent(anyString(), anyString());
        verify(pending, never()).withdrawIntent(anyString(), anyString());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "deleted").count());
    }

    @Test
    @DisplayName("a partial delete whose records cannot be cleared records a pending delete for both leftovers")
    void partialDeleteWithFailedRecordsRecordsBoth() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            when(agentStore.getCurrentResourceId("sub-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(false);
            throw new IllegalStateException("history delete failed");
        }).doThrow(new IllegalStateException("still failing")).when(agentStore).deleteAllPermanently("sub-1");
        doAnswer(invocation -> {
            throw new IllegalStateException("records down");
        }).when(deploymentStore).deleteDeploymentInfos("sub-1");

        serviceWithPendingDeletes(pending).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(pending).record("sub-1", true, true);
    }

    @Test
    @DisplayName("a full delete whose deployment records cannot be cleared records a pending delete for the records")
    void fullDeleteWithFailedRecordClearRecordsAPendingDelete() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            throw new IllegalStateException("records down");
        }).when(deploymentStore).deleteDeploymentInfos("sub-1");

        serviceWithPendingDeletes(pending).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore).deleteAllPermanently("sub-1");
        verify(pending).record("sub-1", false, true);
        verify(pending, never()).clearIntent(anyString(), anyString());
    }

    @Test
    @DisplayName("the intent is written before anything changes, names each record with the token stamped on it, and is cleared after a "
            + "clean delete")
    void intentIsWrittenAheadAndClearedAfterACleanDelete() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(pending, deploymentStore, agentFactory, agentStore);
        order.verify(pending).recordIntent(eq("sub-1"), intent.capture(), any(), eq(false));
        order.verify(deploymentStore).setUndeployedIfDeployed("production", "sub-1", 1, intent.getValue());
        order.verify(agentStore).deleteAllPermanently("sub-1");
        order.verify(pending).clearIntent("sub-1", intent.getValue());
        verify(pending).recordIntent("sub-1", intent.getValue(),
                List.of(PendingSubAgentDeletes.deploymentRecord(Environment.production, 1, intent.getValue())), false);
        verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
        verify(pending, never()).withdrawIntent(anyString(), anyString());
    }

    @Test
    @DisplayName("an intent that cannot be written changes nothing: no record flipped, no undeploy, no delete")
    void intentWriteFailureStartsNothing() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        var registry = new SimpleMeterRegistry();
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(false);
        service.meterRegistry = registry;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore, never()).setUndeployedIfDeployed(anyString(), anyString(), any(), anyString());
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "failed").count());
    }

    @Test
    @DisplayName("a delete that fails with the configuration intact puts the records back and withdraws the intent")
    void keptAgentWithdrawsTheIntent() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doThrow(new IllegalStateException("delete failed")).when(agentStore).deleteAllPermanently("sub-1");
        when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(true);
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        verify(pending).recordIntent(eq("sub-1"), intent.capture(), any(), eq(false));
        InOrder order = inOrder(deploymentStore, pending);
        // The token stamped on the row: a rollback passing any other would be refused
        // by the real store and leave the row undeployed.
        order.verify(deploymentStore).setDeployedIfUnchanged("production", "sub-1", 1, intent.getValue());
        order.verify(pending).withdrawIntent("sub-1", intent.getValue());
        verify(pending, never()).clearIntent(anyString(), anyString());
    }

    @Test
    @DisplayName("a deleted sub-agent's descriptor is flagged and recorded as a permanent delete")
    void deletedAgentRetiresItsDescriptor() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(descriptors.getCurrentResourceId("sub-1")).thenReturn(current);
        when(descriptors.readDescriptorWithHistory("sub-1", 1)).thenReturn(new DocumentDescriptor());
        StandaloneDynamicAgents service = service(20);
        service.descriptorStore = descriptors;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore).deleteAllPermanently("sub-1");
        verify(descriptors).setDescriptor(eq("sub-1"), eq(1), any(DocumentDescriptor.class), eq(ChangeKind.DELETE_PERMANENT));
    }

    @Test
    @DisplayName("a record whose flip commits and then throws is put back with the flip's token")
    void flipThatThrowsAfterCommitIsPutBack() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        // Cluster mode: the store commits the flip, then publishing the change throws.
        doThrow(new IllegalStateException("event bus down")).when(deploymentStore).setUndeployedIfDeployed(eq("production"), eq("sub-1"), eq(1),
                anyString());
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        verify(pending).recordIntent(eq("sub-1"), intent.capture(), any(), eq(false));
        verify(deploymentStore).setDeployedIfUnchanged("production", "sub-1", 1, intent.getValue());
        verify(pending).withdrawIntent("sub-1", intent.getValue());
        verify(agentStore, never()).deleteAllPermanently(anyString());
    }

    @Test
    @DisplayName("the retain flag is read from the primary: one a lagging replica does not show yet keeps the agent")
    void retainSeenOnlyOnThePrimaryKeepsTheAgent() throws Exception {
        // The ordinary (nearest) read still answers the version before retain_agent.
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        DynamicOrigin retained = released();
        retained.setRetained(true);
        AgentConfiguration onPrimary = new AgentConfiguration();
        onPrimary.setDynamicOrigin(retained);
        doReturn(new IAgentStore.CurrentAgent(2, onPrimary)).when(agentStore).readCurrentOnPrimary("sub-1");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StandaloneDynamicAgents service = service(20);
        service.meterRegistry = registry;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore, never()).setUndeployedIfDeployed(anyString(), anyString(), any(), anyString());
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "retained").count());
    }

    @Test
    @DisplayName("a retain stored on the primary while the agent was undeployed keeps it, whatever a replica answers")
    void retainOnThePrimaryBeforeTheDeleteKeepsTheAgent() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        AgentConfiguration before = new AgentConfiguration();
        before.setDynamicOrigin(released());
        DynamicOrigin retained = released();
        retained.setRetained(true);
        AgentConfiguration after = new AgentConfiguration();
        after.setDynamicOrigin(retained);
        doReturn(new IAgentStore.CurrentAgent(1, before), new IAgentStore.CurrentAgent(2, after)).when(agentStore).readCurrentOnPrimary("sub-1");
        StandaloneDynamicAgents service = service(20);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(agentStore, never()).deleteAllPermanently(anyString());
        verify(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1), anyString());
    }

    @Test
    @DisplayName("an agent the primary cannot answer for is kept and nothing is changed")
    void unreadablePrimaryKeepsTheAgent() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doThrow(new IResourceStore.ResourceStoreException("primary unreachable")).when(agentStore).readCurrentOnPrimary("sub-1");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StandaloneDynamicAgents service = service(20);
        service.meterRegistry = registry;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore, never()).setUndeployedIfDeployed(anyString(), anyString(), any(), anyString());
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(anyString());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "failed").count());
    }

    @Test
    @DisplayName("a kept agent whose record cannot be put back keeps the intent, so the sweep puts it back")
    void keptAgentWithAnUnrestoredRecordKeepsTheIntent() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doThrow(new IllegalStateException("delete failed")).when(agentStore).deleteAllPermanently("sub-1");
        when(agentStore.hasCurrentVersionOnPrimary("sub-1")).thenReturn(true);
        doThrow(new IllegalStateException("store down")).when(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1),
                anyString());
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(pending, never()).withdrawIntent(anyString(), anyString());
        verify(pending, never()).clearIntent(anyString(), anyString());
    }

    @Test
    @DisplayName("a marker update that fails after the delete leaves the intent in place for the sweep")
    void failedMarkerUpdateKeepsTheIntent() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        doAnswer(invocation -> {
            throw new IllegalStateException("records down");
        }).when(deploymentStore).deleteDeploymentInfos("sub-1");
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);
        when(pending.record(anyString(), anyBoolean(), anyBoolean())).thenReturn(false);

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(pending).record("sub-1", false, true);
        verify(pending, never()).clearIntent(anyString(), anyString());
        verify(pending, never()).withdrawIntent(anyString(), anyString());
    }

    private void deleteFailsWithItsOutcomeUnreadable(String agentId) throws Exception {
        doAnswer(invocation -> {
            when(agentStore.hasCurrentVersionOnPrimary(agentId)).thenThrow(new IllegalStateException("primary unreachable"));
            throw new IllegalStateException("delete failed");
        }).when(agentStore).deleteAllPermanently(agentId);
    }

    @Test
    @DisplayName("a failed delete whose outcome cannot be read leaves the records undeployed and the intent for the sweep")
    void unreadableOutcomeIsLeftToTheSweep() throws Exception {
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        deleteFailsWithItsOutcomeUnreadable("sub-1");
        var registry = new SimpleMeterRegistry();
        StandaloneDynamicAgents service = serviceWithPendingDeletes(pending);
        service.meterRegistry = registry;

        service.cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(pending).recordIntent(eq("sub-1"), anyString(), any(), eq(false));
        verify(deploymentStore, never()).setDeployedIfUnchanged(anyString(), eq("sub-1"), any(), anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos("sub-1");
        verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
        verify(pending, never()).clearIntent(anyString(), anyString());
        verify(pending, never()).withdrawIntent(anyString(), anyString());
        assertEquals(1.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "pending").count());
        assertEquals(0.0, registry.counter(StandaloneDynamicAgents.CLEANUP_METRIC, "outcome", "deleted").count());
    }

    @Test
    @DisplayName("without a pending-delete recorder, a failed delete whose outcome cannot be read puts the records back")
    void unreadableOutcomeWithoutARecorderRestoresTheRecords() throws Exception {
        agent("sub-1", released());
        recordDeployed(Environment.production, "sub-1");
        deleteFailsWithItsOutcomeUnreadable("sub-1");

        service(20).cleanup(CONVERSATION, memoryThatCreated(List.of("sub-1"), Set.of()));

        verify(deploymentStore).setDeployedIfUnchanged(eq("production"), eq("sub-1"), eq(1), anyString());
    }
}
