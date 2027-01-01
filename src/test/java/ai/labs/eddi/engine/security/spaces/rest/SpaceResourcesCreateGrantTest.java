/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.rest;

import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.Subjects;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.VaultGrantChecker.ReferenceCheck;
import ai.labs.eddi.secrets.VaultGrantCreatePolicy;
import ai.labs.eddi.secrets.VaultGrantImpactAnalyzer;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review of #1618: creating a space secret whose grant leaves out an agent
 * already deployed with a reference to it. The caller is a member of the space,
 * not an administrator, so what they are told names only the agents they may
 * view; and the create is refused unless every node enforces grants at
 * resolution.
 */
@DisplayName("space secret create checked against deployed agents")
class SpaceResourcesCreateGrantTest {

    private static final String SPACE = Subjects.teamSpace("engineering");
    private static final String TENANT = SpaceTenants.tenantFor(SPACE);
    private static final SecretReference REFERENCE = new SecretReference(TENANT, "openai");
    private static final IRestSpaceResources.SecretWrite WRITE = new IRestSpaceResources.SecretWrite("sk-test", "key", List.of("ownAgent"),
            List.of("api.openai.com"));

    private ResourceAccessGuard guard;
    private ISecretProvider vault;
    private VaultGrantChecker checker;
    private IAgentFactory agentFactory;
    private IDeploymentStore deploymentStore;
    private RestSpaceResources sut;

    @BeforeEach
    void setUp() throws Exception {
        guard = mock(ResourceAccessGuard.class);
        when(guard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));
        when(guard.currentPrincipal()).thenReturn("alice");
        when(guard.settings()).thenReturn(new WorkspaceSettings(true, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
        // alice may view her space's agent, not the other team's.
        when(guard.hasAccess("visibleAgent", AccessLevel.VIEW)).thenReturn(true);
        when(guard.hasAccess("hiddenAgent", AccessLevel.VIEW)).thenReturn(false);

        vault = mock(ISecretProvider.class);
        when(vault.store(any(), any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(null, null));
        when(vault.isAvailable()).thenReturn(true);
        when(vault.getStoredMetadata(REFERENCE)).thenThrow(new ISecretProvider.SecretNotFoundException("absent")).thenReturn(
                new SecretMetadata(TENANT, "openai", Instant.EPOCH, null, null, null, "key", List.of("ownAgent"), List.of("api.openai.com")));

        checker = mock(VaultGrantChecker.class);
        agentFactory = mock(IAgentFactory.class);
        when(agentFactory.getAllDeployedAgents(any())).thenReturn(List.of());
        // Built before the stubbing that returns them: a mock stubbed inside thenReturn
        // leaves Mockito's stubbing unfinished.
        List<IAgent> agents = List.of(deployed("visibleAgent"), deployed("hiddenAgent"));
        when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(agents);
        deploymentStore = mock(IDeploymentStore.class);
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());

        sut = new RestSpaceResources(guard, vault, mock(SecretResolver.class), mock(IGlobalVariableStore.class),
                mock(GlobalVariableResolver.class), "enforce");
    }

    private static IAgent deployed(String id) {
        IAgent agent = mock(IAgent.class);
        when(agent.getAgentId()).thenReturn(id);
        when(agent.getAgentVersion()).thenReturn(1);
        when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        return agent;
    }

    private void analyzer(VaultGrantCreatePolicy policy) {
        sut.grantImpactAnalyzer = new VaultGrantImpactAnalyzer(checker, agentFactory, deploymentStore, policy);
    }

    private static VaultGrantCreatePolicy everyNodeEnforces() {
        VaultGrantCreatePolicy policy = mock(VaultGrantCreatePolicy.class);
        when(policy.whyCreatesMustRefuse()).thenReturn(null);
        return policy;
    }

    @Test
    @DisplayName("refused by default (409), naming the agent the member may view and counting the other; nothing stored")
    void refusedNamingOnlyVisibleAgents() throws Exception {
        analyzer(null);
        when(checker.checkReferences(any(), anyInt(), eq(REFERENCE))).thenReturn(ReferenceCheck.REFERENCES);

        var refused = assertThrows(ClientErrorException.class, () -> sut.storeSecret(SPACE, "openai", WRITE));

        assertEquals(409, refused.getResponse().getStatus());
        assertTrue(refused.getMessage().contains("visibleAgent"), refused.getMessage());
        assertFalse(refused.getMessage().contains("hiddenAgent"), refused.getMessage());
        assertTrue(refused.getMessage().contains("1 other deployed agent(s) you may not view"), refused.getMessage());
        verify(vault, never()).store(any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("with every node enforcing, stored with an X-Eddi-Warnings header that names only the visible agent")
    void storedWithFilteredWarning() throws Exception {
        analyzer(everyNodeEnforces());
        when(checker.checkReferences(any(), anyInt(), eq(REFERENCE))).thenReturn(ReferenceCheck.REFERENCES);

        Response response = sut.storeSecret(SPACE, "openai", WRITE);

        assertEquals(200, response.getStatus());
        verify(vault).store(REFERENCE, "sk-test", "key", List.of("ownAgent"), List.of("api.openai.com"));
        String warning = response.getHeaderString(RestSpaceResources.WARNINGS_HEADER);
        assertNotNull(warning);
        assertTrue(warning.contains("visibleAgent"), warning);
        assertFalse(warning.contains("hiddenAgent"), warning);
    }

    @Test
    @DisplayName("under warn an omitted list is defaulted for a new row only, so a concurrent create keeps its grant")
    void warnDefaultAppliesToACreateOnly() throws Exception {
        when(vault.storeGrantingAllOnCreate(any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(null, null));
        sut = new RestSpaceResources(guard, vault, mock(SecretResolver.class), mock(IGlobalVariableStore.class),
                mock(GlobalVariableResolver.class), "warn");

        Response response = sut.storeSecret(SPACE, "openai", new IRestSpaceResources.SecretWrite("sk-test", "key", null));

        assertEquals(200, response.getStatus());
        verify(vault).storeGrantingAllOnCreate(REFERENCE, "sk-test", "key", null);
        verify(vault, never()).store(any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("an agent whose configuration could not be read is never named, even one the member may view")
    void unverifiedAgentIsNeverNamed() throws Exception {
        analyzer(null);
        when(checker.checkReferences(eq("visibleAgent"), anyInt(), eq(REFERENCE))).thenReturn(ReferenceCheck.UNKNOWN);
        when(checker.checkReferences(eq("hiddenAgent"), anyInt(), eq(REFERENCE))).thenReturn(ReferenceCheck.UNKNOWN);

        var refused = assertThrows(ClientErrorException.class, () -> sut.storeSecret(SPACE, "openai", WRITE));

        assertEquals(409, refused.getResponse().getStatus());
        assertFalse(refused.getMessage().contains("visibleAgent"), refused.getMessage());
        assertFalse(refused.getMessage().contains("hiddenAgent"), refused.getMessage());
        assertTrue(refused.getMessage().contains("2 deployed agent(s) could not be read"), refused.getMessage());
    }
}
