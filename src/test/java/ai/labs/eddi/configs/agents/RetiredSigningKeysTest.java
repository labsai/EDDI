/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.IAgentStore.CurrentAgent;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.InMemorySharedKv;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.internal.DeploymentListener;
import ai.labs.eddi.engine.runtime.model.DeploymentEvent;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RetiredSigningKeys}: which superseded keys lose their private half,
 * and that nothing is deleted when the answer cannot be known.
 */
class RetiredSigningKeysTest {

    private static final String TENANT = "default";
    private static final String AGENT_ID = "aabbccddee1122334455ff01";

    private IAgentStore agentStore;
    private IDeploymentStore deploymentStore;
    private IAgentFactory agentFactory;
    private AgentSigningService signing;
    private RetiredSigningKeys retired;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        deploymentStore = mock(IDeploymentStore.class);
        agentFactory = mock(IAgentFactory.class);
        signing = mock(AgentSigningService.class);
        retired = new RetiredSigningKeys(agentStore, deploymentStore, agentFactory, signing, TENANT);
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(resourceId(5));
    }

    private static IResourceStore.IResourceId resourceId(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return AGENT_ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static AgentPublicKey key(int version) {
        return new AgentPublicKey(version, "public-key-" + version, 0, 0);
    }

    private static AgentConfiguration agent(boolean signs, AgentPublicKey... keys) {
        var config = new AgentConfiguration();
        var security = new SecurityConfig();
        security.setSignInterAgentMessages(signs);
        config.setSecurity(security);
        var identity = new AgentIdentity();
        identity.setKeys(new ArrayList<>(List.of(keys)));
        config.setIdentity(identity);
        return config;
    }

    private void newest(AgentConfiguration config) throws Exception {
        when(agentStore.read(AGENT_ID, 5)).thenReturn(config);
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenReturn(new CurrentAgent(5, config));
    }

    private void deployed(int agentVersion, AgentConfiguration config) throws Exception {
        var info = new DeploymentInfo();
        info.setAgentId(AGENT_ID);
        info.setAgentVersion(agentVersion);
        info.setEnvironment(Deployment.Environment.production);
        // doReturn: a test may have stubbed either call to throw before.
        doReturn(List.of(info)).when(deploymentStore).readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        doReturn(config).when(agentStore).read(AGENT_ID, agentVersion);
    }

    @Test
    @DisplayName("an agent with no superseded key costs no deployment read and no vault call")
    void nothingSuperseded() throws Exception {
        newest(agent(true, key(1), key(2)));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        verify(deploymentStore, never()).readDeploymentInfosFromPrimary(any());
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("a superseded key no deployed version signs with is deleted; a current key never is")
    void deletesAnUnusedSupersededKey() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        deployed(4, agent(true, key(1), key(2)));

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

        verify(signing).withdrawKey(TENANT, AGENT_ID, 1);
        verify(signing, never()).withdrawKey(TENANT, AGENT_ID, 2);
    }

    @Test
    @DisplayName("a superseded key a deployed version still signs with is kept")
    void keepsAKeyADeployedVersionSignsWith() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        // Version 3 predates key 2: its newest key, the one it signs with, is key 1.
        deployed(3, agent(true, key(1)));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("a deployed version that declares the key but has signing off signs nothing with it")
    void aVersionWithSigningOffDoesNotKeepTheKey() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        deployed(3, agent(false, key(1)));

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));
    }

    @Test
    @DisplayName("the legacy key is version 0, kept while a deployed legacy-only version signs with it")
    void theLegacyKey() throws Exception {
        var newest = agent(true, key(1));
        newest.getIdentity().setPublicKey("legacy");
        newest.getIdentity().setPublicKeySupersededAtMs(10L);
        newest(newest);
        var legacyOnly = agent(true);
        legacyOnly.getIdentity().setPublicKey("legacy");
        deployed(2, legacyOnly);

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID), "the deployed version signs with the legacy key");

        when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        assertEquals(Set.of(0), retired.discardUnused(AGENT_ID));
        verify(signing).withdrawKey(TENANT, AGENT_ID, 0);
    }

    @Test
    @DisplayName("a key that is revoked as well is not this class's business: revoking deleted it already")
    void aRevokedKeyIsLeftToRevocation() throws Exception {
        newest(agent(true, key(1).supersede(10L).revoke(), key(2)));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
    }

    @Test
    @DisplayName("a version running on this node without a deployment record keeps its key")
    void anUnrecordedDeploymentOnThisNode() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        when(agentStore.read(AGENT_ID, 3)).thenReturn(agent(true, key(1)));
        IAgent running = mock(IAgent.class);
        when(running.getAgentId()).thenReturn(AGENT_ID);
        when(running.getAgentVersion()).thenReturn(3);
        when(agentFactory.getAllDeployedAgents(Deployment.Environment.test)).thenReturn(List.of(running));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
    }

    @Test
    @DisplayName("a deployment requested but not yet on the runtime keeps its key, also when the request arrives during the cleanup")
    void aRequestedDeploymentKeepsItsKey() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        when(agentStore.read(AGENT_ID, 3)).thenReturn(agent(true, key(1)));
        var listener = new DeploymentListener();
        retired.useRuntimeSources(null, listener);
        listener.registerAgentDeployment(AGENT_ID, 3);

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());

        // Finished without a deployment: nothing holds the key any more. A request
        // that arrives between the two looks is seen by the second, which puts it
        // back.
        listener.onDeploymentEvent(new DeploymentEvent(AGENT_ID, 3, Deployment.Environment.production, Deployment.Status.ERROR));
        var withdrawn = new AgentSigningService.WithdrawnKey(new SecretReference(TENANT, "k"), AGENT_ID, 1, "private");
        when(signing.withdrawKey(TENANT, AGENT_ID, 1)).thenAnswer(call -> {
            listener.registerAgentDeployment(AGENT_ID, 3);
            return Optional.of(withdrawn);
        });

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing).restoreKey(withdrawn);
    }

    private TransientDeployments cluster(ISharedKv kv) {
        retired.transientDeployments = new TransientDeployments(kv, Duration.ofMinutes(10), "node-a");
        return retired.transientDeployments;
    }

    @Test
    @DisplayName("in a cluster an undeployed version keeps its key while its tombstone lives: other nodes may still serve it")
    void aClusterUndeployIsDrainedFirst() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        when(agentStore.read(AGENT_ID, 3)).thenReturn(agent(true, key(1)));
        var now = new AtomicLong(1_000L);
        var transients = cluster(new InMemorySharedKv("DEPLOYMENTS", Duration.ofMinutes(10), now::get));
        // No deployment record and nothing running here: only the tombstone is left.
        transients.markUndeployed("production", AGENT_ID, 3);

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());

        now.addAndGet(Duration.ofMinutes(10).toMillis() + 1);
        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID), "the tombstone has expired");
    }

    @Test
    @DisplayName("in a cluster another node's unrecorded deployment keeps its key; another agent's record holds nothing")
    void aRemoteTransientDeploymentKeepsItsKey() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        when(agentStore.read(AGENT_ID, 3)).thenReturn(agent(true, key(1)));
        var transients = cluster(new InMemorySharedKv("DEPLOYMENTS", Duration.ofMinutes(10)));
        transients.markDeployed("test", "aabbccddee1122334455ff02", 3);
        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

        transients.markDeployed("test", AGENT_ID, 3);
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
    }

    @Test
    @DisplayName("in a cluster nothing is deleted while the shared records cannot be read")
    void anUnreadableClusterDeletesNothing() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        ISharedKv down = mock(ISharedKv.class);
        when(down.entries(anyString(), anyInt())).thenThrow(new ClusterUnavailableException("NATS down"));
        cluster(down);

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    /**
     * Fail safe: a key kept too long is deleted on the next run, a key deleted too
     * early cannot be brought back.
     */
    @Test
    @DisplayName("nothing is deleted when the deployment records, a deployed version, or the running agents cannot be read")
    void failsSafe() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));

        when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed))
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID), "deployment records");

        deployed(3, agent(true, key(2)));
        when(agentStore.read(AGENT_ID, 3)).thenThrow(new IResourceStore.ResourceStoreException("store down"));
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID), "a deployed version");

        deployed(3, agent(true, key(2)));
        when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenThrow(new ServiceException("runtime down"));
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID), "the running agents");

        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("never throws: an agent that is gone, or cannot be read, deletes nothing")
    void neverThrows() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(null);
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        when(agentStore.getCurrentResourceId(AGENT_ID)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        doThrow(new IllegalStateException("socket timeout")).when(agentStore).getCurrentResourceId(AGENT_ID);
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("a deployed version that cannot be read may be running: no key is deleted")
    void anUnreadableRunningVersionKeepsTheKeys() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        deployed(3, agent(true, key(1)));
        when(agentStore.read(AGENT_ID, 3)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(agentStore.readIncludingDeleted(AGENT_ID, 3)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    /** A soft delete removes the current row before the runtime is undeployed. */
    @Test
    @DisplayName("a soft-deleted version that still runs is read, and keeps the key it signs with")
    void aSoftDeletedRunningVersionKeepsItsKey() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        deployed(3, agent(true, key(1)));
        when(agentStore.read(AGENT_ID, 3)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
        when(agentStore.readIncludingDeleted(AGENT_ID, 3)).thenReturn(agent(true, key(1)));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
    }

    @Test
    @DisplayName("in a cluster a deployment record that cannot be decoded makes the census unknown: no key is deleted")
    void anUndecodableClusterRecordDeletesNothing() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        var kv = new InMemorySharedKv("DEPLOYMENTS", Duration.ofMinutes(10));
        cluster(kv);
        kv.put(TransientDeployments.keyOf("production", AGENT_ID, 3), "not a record".getBytes(StandardCharsets.UTF_8));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("in a cluster a deployment record with no usable agent id makes the census unknown: no key is deleted")
    void aClusterRecordWithoutAnAgentIdDeletesNothing() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        for (String agentId : new String[]{"", "\"agentId\":null,", "\"agentId\":\"\",", "\"agentId\":\"  \",", "\"agentId\":7,"}) {
            var kv = new InMemorySharedKv("DEPLOYMENTS", Duration.ofMinutes(10));
            cluster(kv);
            kv.put(TransientDeployments.keyOf("production", AGENT_ID, 3),
                    ("{\"env\":\"production\"," + agentId + "\"version\":3,\"state\":\"DEPLOYED\"}").getBytes(StandardCharsets.UTF_8));

            assertEquals(Set.of(), retired.discardUnused(AGENT_ID), agentId);
        }
        verify(signing, never()).withdrawKey(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("in a cluster a readable record of another agent does not hold the key back")
    void aClusterRecordOfAnotherAgentDoesNotBlock() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        var kv = new InMemorySharedKv("DEPLOYMENTS", Duration.ofMinutes(10));
        cluster(kv);
        kv.put(TransientDeployments.keyOf("production", "other-agent", 3),
                "{\"env\":\"production\",\"agentId\":\"other-agent\",\"version\":3,\"state\":\"DEPLOYED\"}".getBytes(StandardCharsets.UTF_8));

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));
    }

    /**
     * Version 3, older than the supersession, is deployed after the census of the
     * deployed versions and before the key is deleted (#1746).
     */
    @Test
    @DisplayName("a key a version deployed during the delete signs with is stored again, and signs")
    void aDeploymentDuringTheDeleteGetsItsKeyBack() throws Exception {
        var vault = SigningTestSupport.inMemoryVault();
        var realSigning = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
        int keyVersion = realSigning.generateKey(TENANT, AGENT_ID, 1, SignatureAlgorithm.ED25519).version();
        retired = new RetiredSigningKeys(agentStore, deploymentStore, agentFactory, realSigning, TENANT);
        newest(agent(true, key(keyVersion).supersede(10L), key(keyVersion + 1)));
        deployed(3, agent(true, key(keyVersion)));
        var records = deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        doReturn(List.of()).doReturn(records).when(deploymentStore).readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        var stored = new SecretReference(TENANT, "agent-signing-key:" + AGENT_ID + ":v" + keyVersion);
        assertDoesNotThrow(() -> vault.resolve(stored));
        assertDoesNotThrow(() -> realSigning.sign(TENANT, AGENT_ID, keyVersion, "payload"));
    }

    @Test
    @DisplayName("deployments that cannot be read after the delete put the key back")
    void anUnreadableSecondLookPutsTheKeyBack() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        var withdrawn = new AgentSigningService.WithdrawnKey(new SecretReference(TENANT, "k"), AGENT_ID, 1, "private");
        when(signing.withdrawKey(TENANT, AGENT_ID, 1)).thenReturn(Optional.of(withdrawn));
        when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of())
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));

        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));

        verify(signing).restoreKey(withdrawn);
    }

    /**
     * Key 1 is withdrawn, and version 3, which signs with it, is deployed by the
     * second look: the key would be put back.
     */
    private AgentSigningService.WithdrawnKey deployedDuringTheDelete() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        var withdrawn = new AgentSigningService.WithdrawnKey(new SecretReference(TENANT, "k"), AGENT_ID, 1, "private");
        when(signing.withdrawKey(TENANT, AGENT_ID, 1)).thenReturn(Optional.of(withdrawn));
        deployed(3, agent(true, key(1)));
        var records = deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        doReturn(List.of()).doReturn(records).when(deploymentStore).readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        return withdrawn;
    }

    private static CurrentAgent keyOneRevoked() {
        return new CurrentAgent(6, agent(true, key(1).supersede(10L).revoke(), key(2)));
    }

    @Test
    @DisplayName("a key revoked between the delete and the second look is not put back")
    void aKeyRevokedMeanwhileStaysDeleted() throws Exception {
        deployedDuringTheDelete();
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenReturn(keyOneRevoked());

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

        verify(signing, never()).restoreKey(any());
    }

    @Test
    @DisplayName("the legacy key revoked meanwhile is not put back: revoking removes it and leaves its supersession date")
    void theLegacyKeyRevokedMeanwhileStaysDeleted() throws Exception {
        var newest = agent(true, key(1));
        newest.getIdentity().setPublicKey("legacy");
        newest.getIdentity().setPublicKeySupersededAtMs(10L);
        newest(newest);
        var withdrawn = new AgentSigningService.WithdrawnKey(new SecretReference(TENANT, "k"), AGENT_ID, 0, "private");
        when(signing.withdrawKey(TENANT, AGENT_ID, 0)).thenReturn(Optional.of(withdrawn));
        var legacyOnly = agent(true);
        legacyOnly.getIdentity().setPublicKey("legacy");
        deployed(2, legacyOnly);
        var records = deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        doReturn(List.of()).doReturn(records).when(deploymentStore).readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed);
        var revoked = agent(true, key(1));
        revoked.getIdentity().setPublicKeySupersededAtMs(10L);
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenReturn(new CurrentAgent(6, revoked));

        assertEquals(Set.of(0), retired.discardUnused(AGENT_ID));

        verify(signing, never()).restoreKey(any());
    }

    /** A deployment record outlives the agent for a moment: its version is gone. */
    @Test
    @DisplayName("no key is put back for an agent deleted permanently between the delete and the second look")
    void aDeletedAgentsKeysStayDeleted() throws Exception {
        deployedDuringTheDelete();
        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(agentStore).read(AGENT_ID, 3);
        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(agentStore).readIncludingDeleted(AGENT_ID, 3);
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenReturn(null);

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

        verify(signing, never()).restoreKey(any());
    }

    @Test
    @DisplayName("a key revoked, or whose agent is deleted, while it is put back is deleted again")
    void aKeyRevokedDuringTheRestoreIsDeletedAgain() throws Exception {
        for (CurrentAgent after : new CurrentAgent[]{keyOneRevoked(), null}) {
            clearInvocations(signing);
            var withdrawn = deployedDuringTheDelete();
            var before = agentStore.readCurrentOnPrimary(AGENT_ID);
            when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenReturn(before, after);

            assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

            var order = inOrder(signing);
            order.verify(signing).restoreKey(withdrawn);
            order.verify(signing).discardKey(TENANT, AGENT_ID, 1);
        }
    }

    @Test
    @DisplayName("when the newest version cannot be read the key is put back, and deleted again if a second read says it was revoked")
    void anUnreadableNewestVersionPutsTheKeyBack() throws Exception {
        var withdrawn = deployedDuringTheDelete();
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenThrow(new IResourceStore.ResourceStoreException("store down"));
        assertEquals(Set.of(), retired.discardUnused(AGENT_ID));
        verify(signing).restoreKey(withdrawn);
        verify(signing, never()).discardKey(anyString(), anyString(), anyInt());

        reset(agentStore);
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(resourceId(5));
        deployedDuringTheDelete();
        when(agentStore.readCurrentOnPrimary(AGENT_ID)).thenThrow(new IResourceStore.ResourceStoreException("store down"))
                .thenReturn(keyOneRevoked());
        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));
        verify(signing).discardKey(TENANT, AGENT_ID, 1);
    }

    @Test
    @DisplayName("a key nobody signs with is not put back")
    void anUnusedKeyStaysDeleted() throws Exception {
        newest(agent(true, key(1).supersede(10L), key(2)));
        var withdrawn = new AgentSigningService.WithdrawnKey(new SecretReference(TENANT, "k"), AGENT_ID, 1, "private");
        when(signing.withdrawKey(TENANT, AGENT_ID, 1)).thenReturn(Optional.of(withdrawn));
        deployed(4, agent(true, key(2)));

        assertEquals(Set.of(1), retired.discardUnused(AGENT_ID));

        verify(signing, never()).restoreKey(any());
        assertFalse(withdrawn.toString().contains("private"));
    }
}
