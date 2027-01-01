/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.RetiredSigningKeys;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A superseded signing key stays in the vault while a deployed version of the
 * agent still signs with it. Deploying or undeploying a version is what changes
 * that, so both ask {@link RetiredSigningKeys} to look again — after the
 * deployment change has succeeded, and never when it has not.
 */
class RestAgentAdministrationRetiredKeysTest {

    // Hex ids of 18+ characters, and one per test class: other tests share statics
    // keyed on the agent id.
    private static final String AGENT_ID = "aabbccddee1122334455ee01";

    private IRuntime runtime;
    private IAgentFactory agentFactory;
    private IConversationMemoryStore conversationMemoryStore;
    private RetiredSigningKeys retiredSigningKeys;
    private RestAgentAdministration admin;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        runtime = mock(IRuntime.class);
        agentFactory = mock(IAgentFactory.class);
        IDeploymentStore deploymentStore = mock(IDeploymentStore.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        TenantQuotaService tenantQuotaService = mock(TenantQuotaService.class);
        ResourceAccessGuard resourceAccessGuard = mock(ResourceAccessGuard.class);
        lenient().when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
        lenient().when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of());
        lenient().when(tenantQuotaService.reserveAgentSlot(any(), any())).thenReturn(AgentSlotReservation.NOT_NEEDED);
        lenient().when(resourceAccessGuard.currentLevel(any())).thenReturn(AccessLevel.OWN);
        // The deployment and undeployment run as submitted callables: run them here.
        when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(invocation -> {
            invocation.<Callable<Void>>getArgument(0).call();
            return CompletableFuture.completedFuture(null);
        });
        admin = new RestAgentAdministration(runtime, agentFactory, mock(IAgentStore.class), deploymentStore, conversationMemoryStore,
                mock(IRestConversationStore.class), mock(IDocumentDescriptorStore.class), mock(IDeploymentListener.class),
                mock(IScheduleStore.class), tenantQuotaService, resourceAccessGuard);
        retiredSigningKeys = mock(RetiredSigningKeys.class);
        admin.retiredSigningKeys = retiredSigningKeys;
    }

    @Test
    @DisplayName("a version that deployed asks for the agent's retired keys to be looked at again")
    void aDeploymentLooksAtRetiredKeys() throws Exception {
        var agent = mock(IAgent.class);
        when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

        admin.deployAgent(Deployment.Environment.test, AGENT_ID, 1, true, true);

        verify(retiredSigningKeys).discardUnused(AGENT_ID);
    }

    @Test
    @DisplayName("a deployment that did not come up leaves the keys alone")
    void aFailedDeploymentDoesNotLook() throws Exception {
        var agent = mock(IAgent.class);
        when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
        when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

        try {
            admin.deployAgent(Deployment.Environment.test, AGENT_ID, 1, true, false);
        } catch (RuntimeException expected) {
            // However the endpoint reports a failed deployment, what matters here is
            // below.
        }

        verify(retiredSigningKeys, never()).discardUnused(anyString());
    }

    @Test
    @DisplayName("a version that was undeployed asks for the agent's retired keys to be looked at again")
    void anUndeploymentLooksAtRetiredKeys() throws Exception {
        when(conversationMemoryStore.getActiveConversationCount(AGENT_ID, 1)).thenReturn(0L);

        admin.undeployAgent(Deployment.Environment.test, AGENT_ID, 1, false, false);

        verify(agentFactory).undeployAgent(Deployment.Environment.test, AGENT_ID, 1);
        verify(retiredSigningKeys).discardUnused(AGENT_ID);
    }

    @Test
    @DisplayName("an undeployment that failed leaves the keys alone: the version is still served, and still signs")
    void aFailedUndeploymentDoesNotLook() throws Exception {
        when(conversationMemoryStore.getActiveConversationCount(AGENT_ID, 1)).thenReturn(0L);
        doThrow(new IllegalStateException("still in use")).when(agentFactory).undeployAgent(Deployment.Environment.test, AGENT_ID, 1);

        try {
            admin.undeployAgent(Deployment.Environment.test, AGENT_ID, 1, false, false);
        } catch (RuntimeException expected) {
            // The undeploy reports its own failure.
        }

        verify(retiredSigningKeys, never()).discardUnused(anyString());
    }
}
