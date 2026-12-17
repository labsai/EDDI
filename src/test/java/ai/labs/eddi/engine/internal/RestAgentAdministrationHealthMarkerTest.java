/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.health.HealthChangeMarkers;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Agent Health DEPLOYMENT marker is a change users saw: a production deploy
 * of a version the deployment store did not already list as deployed.
 * Agent-test runs deploy to {@code test} on every node after every restart, and
 * a node that merely had not loaded an already-live version is no change
 * either.
 */
@DisplayName("RestAgentAdministration — Agent Health deployment markers")
class RestAgentAdministrationHealthMarkerTest {

    private static final String AGENT_ID = "0123456789abcdef01234567";

    private IAgentFactory agentFactory;
    private IDeploymentStore deploymentStore;
    private HealthChangeMarkers markers;
    private RestAgentAdministration admin;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        IRuntime runtime = mock(IRuntime.class);
        // Runs the deploy at once, on the test thread.
        lenient().when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(invocation -> {
            ((Callable<?>) invocation.getArgument(0)).call();
            return CompletableFuture.completedFuture(null);
        });
        agentFactory = mock(IAgentFactory.class);
        lenient().when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of());
        // Not loaded on this node (getAgent answers null), then deployed READY.
        doAnswer(invocation -> {
            ((IAgentFactory.DeploymentProcess) invocation.getArgument(3)).completed(Deployment.Status.READY);
            return null;
        }).when(agentFactory).deployAgent(any(), eq(AGENT_ID), eq(3), any());
        deploymentStore = mock(IDeploymentStore.class);
        lenient().when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
        TenantQuotaService quota = mock(TenantQuotaService.class);
        lenient().when(quota.checkAgentQuota(any(), anyInt())).thenReturn(QuotaCheckResult.OK);
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        lenient().when(guard.hasAccess(any(), eq(AccessLevel.EDIT))).thenReturn(true);
        admin = new RestAgentAdministration(runtime, agentFactory, mock(IAgentStore.class), deploymentStore, mock(IConversationMemoryStore.class),
                mock(IRestConversationStore.class), mock(IDocumentDescriptorStore.class), mock(IDeploymentListener.class),
                mock(IScheduleStore.class), quota, guard);
        markers = mock(HealthChangeMarkers.class);
        Instance<HealthChangeMarkers> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(markers);
        admin.healthMarkers = instance;
    }

    @Test
    @DisplayName("a production deploy of a version not yet recorded deployed writes the marker")
    void productionDeployMarks() {
        admin.deployAgent(Deployment.Environment.production, AGENT_ID, 3, true, false);

        verify(markers).deployed(AGENT_ID, 3, "production");
    }

    @Test
    @DisplayName("an agent-test deploy to the test environment writes none")
    void testEnvironmentDoesNotMark() {
        admin.deployAgent(Deployment.Environment.test, AGENT_ID, 3, false, false);

        verify(markers, never()).deployed(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("a node loading a version the store already lists as deployed writes none")
    void alreadyRecordedDoesNotMark() throws Exception {
        var recorded = new DeploymentInfo();
        recorded.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        when(deploymentStore.getDeploymentInfo("production", AGENT_ID, 3)).thenReturn(recorded);

        admin.deployAgent(Deployment.Environment.production, AGENT_ID, 3, true, false);

        verify(markers, never()).deployed(anyString(), any(), anyString());
    }
}
