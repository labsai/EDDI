/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.SigningTestSupport;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.configs.agents.rest.RestAgentStore.MinimumSignatureAlgorithm;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.internal.DeploymentListener;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The signing-key endpoints across algorithms: choosing one, refusing a
 * downgrade, superseding a key, and the minimum signature algorithm. Real keys
 * over an in-memory vault; the agent store holds one stored version, which each
 * read copies as the real store deserialises one, and which a write replaces.
 */
class RestAgentStoreSigningAlgorithmTest {

    // extractResourceId wants 18+ hex characters.
    private static final String AGENT_ID = "aabbccddee1122334455cc01";
    private static final String TENANT = "default";
    private static final long GRACE_MS = Duration.ofMinutes(2).toMillis();

    private IAgentStore agentStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IDeploymentStore deploymentStore;
    private IAgentFactory agentFactory;
    private ISecretProvider vault;
    private AgentSigningService signing;
    private RestAgentStore store;
    /** What the agent store holds as version 1, the current one. */
    private AgentConfiguration stored;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        deploymentStore = mock(IDeploymentStore.class);
        agentFactory = mock(IAgentFactory.class);
        vault = SigningTestSupport.inMemoryVault();
        signing = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
        store = storeOver(signing);
        stored = new AgentConfiguration();
        stored.setWorkflows(new ArrayList<>());
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(resourceId(1));
        when(agentStore.read(AGENT_ID, 1)).thenAnswer(invocation -> copyOf(stored));
        // What is written becomes what is read next: the deferred delete of a
        // superseded key reads the agent back after the write. (The version number
        // stays 1 here, which nothing in these tests depends on.)
        when(agentStore.update(eq(AGENT_ID), eq(1), any(), anyBoolean())).thenAnswer(invocation -> {
            stored = invocation.getArgument(2);
            return 2;
        });
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create(IRestAgentStore.resourceURI + AGENT_ID + "?version=1"));
        when(documentDescriptorStore.readDescriptor(AGENT_ID, 1)).thenReturn(descriptor);
    }

    private RestAgentStore storeOver(AgentSigningService service) {
        return new RestAgentStore(agentStore, mock(IRestWorkflowStore.class), documentDescriptorStore, mock(IJsonSchemaCreator.class),
                mock(IScheduleStore.class), mock(CapabilityRegistryService.class), deploymentStore, mock(ResourceAccessGuard.class), service,
                agentFactory, TENANT, mock(AgentCascadeService.class), mock(VaultGrantService.class));
    }

    private AgentSigningService withDeploymentMinimum(String minimum) {
        return SigningTestSupport.signingService(vault, new SimpleMeterRegistry(), minimum, Duration.ofMillis(GRACE_MS));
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

    private static AgentConfiguration copyOf(AgentConfiguration config) {
        var copy = new AgentConfiguration();
        copy.setWorkflows(new ArrayList<>(config.getWorkflows()));
        if (config.getSecurity() != null) {
            var security = new SecurityConfig();
            security.setSignInterAgentMessages(config.getSecurity().isSignInterAgentMessages());
            security.setRequirePeerVerification(config.getSecurity().isRequirePeerVerification());
            security.setMinimumSignatureAlgorithm(config.getSecurity().getMinimumSignatureAlgorithm());
            copy.setSecurity(security);
        }
        if (config.getIdentity() != null) {
            var identity = new AgentIdentity(config.getIdentity().getAgentDid(), config.getIdentity().getPublicKey());
            identity.setKeys(new ArrayList<>(config.getIdentity().getKeys()));
            identity.setPublicKeySupersededAtMs(config.getIdentity().getPublicKeySupersededAtMs());
            copy.setIdentity(identity);
        }
        return copy;
    }

    /** What the endpoint wrote as the agent's next version. */
    private AgentConfiguration written() throws Exception {
        var captor = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).update(eq(AGENT_ID), eq(1), captor.capture(), anyBoolean());
        return captor.getValue();
    }

    private void nothingWritten() throws Exception {
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    /** Generates key {@code version} in the vault and returns its declaration. */
    private AgentPublicKey key(int version, SignatureAlgorithm algorithm) throws Exception {
        var generated = signing.generateKey(TENANT, AGENT_ID, version, algorithm);
        return new AgentPublicKey(version, generated.publicKeyB64(), 0, 0, false, algorithm.id(), null);
    }

    private void storedKeys(AgentPublicKey... keys) {
        var identity = stored.getIdentity() != null ? stored.getIdentity() : new AgentIdentity();
        identity.setKeys(new ArrayList<>(List.of(keys)));
        stored.setIdentity(identity);
    }

    private void storedSecurity(boolean signs, String minimum) {
        var security = new SecurityConfig();
        security.setSignInterAgentMessages(signs);
        security.setMinimumSignatureAlgorithm(minimum);
        stored.setSecurity(security);
    }

    private boolean inVault(int keyVersion) throws Exception {
        String name = SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT_ID + (keyVersion > 0 ? ":v" + keyVersion : "");
        try {
            vault.resolve(new SecretReference(TENANT, name));
            return true;
        } catch (ISecretProvider.SecretNotFoundException e) {
            return false;
        }
    }

    private static DeploymentInfo deployed(int agentVersion) {
        var info = new DeploymentInfo();
        info.setAgentId(AGENT_ID);
        info.setAgentVersion(agentVersion);
        info.setEnvironment(Deployment.Environment.production);
        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        return info;
    }

    // =====================================================================

    @Nested
    @DisplayName("createSigningKey: choosing the algorithm")
    class ChoosingTheAlgorithm {

        @ParameterizedTest
        @EnumSource(SignatureAlgorithm.class)
        @DisplayName("generates a key of the algorithm asked for, declares it, and the vault key signs as it")
        void generatesTheAlgorithmAskedFor(SignatureAlgorithm algorithm) throws Exception {
            Response response = store.createSigningKey(AGENT_ID, 1, algorithm.id());

            assertEquals(200, response.getStatus());
            var key = (AgentPublicKey) response.getEntity();
            assertEquals(algorithm.id(), key.algorithm());
            assertEquals(algorithm, SignatureAlgorithm.ofPublicKey(key.publicKeyB64()), "and the key really is one");
            assertEquals(List.of(key), written().getIdentity().getKeys());
            assertEquals(AgentSigningService.SigningKeyStatus.USABLE, signing.checkSigningKey(TENANT, AGENT_ID, 1, key.publicKeyB64()));
        }

        @Test
        @DisplayName("an absent or empty algorithm is the default, ML-DSA-65")
        void theDefaultIsMlDsa65() throws Exception {
            var key = (AgentPublicKey) store.createSigningKey(AGENT_ID, 1, null).getEntity();

            assertEquals("ML-DSA-65", key.algorithm());
            assertEquals(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.ofPublicKey(key.publicKeyB64()));
        }

        @Test
        @DisplayName("an explicit Ed25519 is still Ed25519, and the default moves such an agent to ML-DSA-65")
        void ed25519IsStillAChoice() throws Exception {
            var chosen = (AgentPublicKey) store.createSigningKey(AGENT_ID, 1, "Ed25519").getEntity();
            assertEquals(SignatureAlgorithm.ED25519, SignatureAlgorithm.ofPublicKey(chosen.publicKeyB64()));

            storedKeys(chosen);
            var next = (AgentPublicKey) store.createSigningKey(AGENT_ID, 1, null).getEntity();
            assertEquals(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.ofPublicKey(next.publicKeyB64()));
        }

        /** An empty query parameter reaches a resource method as null or as "". */
        @Test
        @DisplayName("a blank algorithm is the default too")
        void aBlankAlgorithmIsTheDefault() throws Exception {
            var key = (AgentPublicKey) store.createSigningKey(AGENT_ID, 1, " ").getEntity();

            assertEquals(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.ofPublicKey(key.publicKeyB64()));
        }

        /**
         * Never a silent default: the caller asked for something, and another algorithm
         * in its place would be a choice nobody made.
         */
        @ParameterizedTest
        @ValueSource(strings = {"ML-DSA", "ML-DSA-44", "mldsa65", "RSA", "none"})
        @DisplayName("an algorithm that names none of the three is a 400, before the vault is touched")
        void anUnknownAlgorithmIsRefused(String algorithm) throws Exception {
            var e = assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, algorithm));

            assertTrue(e.getMessage().contains(algorithm), e.getMessage());
            verify(vault, never()).storeIfAbsent(any(), anyString(), any(), any());
            nothingWritten();
        }

        @Test
        @DisplayName("is admin-only, like the other key endpoints")
        void theNewEndpointsAreAdminOnly() throws Exception {
            for (String method : List.of("supersedeSigningKey", "setMinimumSignatureAlgorithm")) {
                var endpoint = List.of(IRestAgentStore.class.getMethods()).stream().filter(m -> m.getName().equals(method)).findFirst()
                        .orElseThrow();
                RolesAllowed roles = endpoint.getAnnotation(RolesAllowed.class);
                assertNotNull(roles, method + " declares its roles");
                assertEquals(List.of("eddi-admin"), List.of(roles.value()), method);
            }
        }
    }

    @Nested
    @DisplayName("createSigningKey: no downgrade")
    class NoDowngrade {

        @Test
        @DisplayName("refuses a key weaker than the agent's newest key")
        void refusesAKeyWeakerThanTheNewest() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ML_DSA_87));

            var e = assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, "Ed25519"));
            assertTrue(e.getMessage().contains("newest key"), e.getMessage());
            assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, null), "nor by the default");
            assertFalse(inVault(2), "nothing reached the vault");
            nothingWritten();
        }

        @Test
        @DisplayName("accepts a key as strong as the newest, or stronger")
        void acceptsAKeyAsStrongOrStronger() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ML_DSA_65));

            assertEquals("ML-DSA-65", ((AgentPublicKey) store.createSigningKey(AGENT_ID, 1, "ML-DSA-65").getEntity()).algorithm());
        }

        @Test
        @DisplayName("a revoked or superseded newest key still sets the bar")
        void aRetiredNewestKeyStillSetsTheBar() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ML_DSA_87).revoke());

            assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, "ML-DSA-65"));
        }

        /**
         * What is compared is the key, not its label: an ML-DSA-65 key relabelled
         * Ed25519 must not let an Ed25519 key in after it.
         */
        @Test
        @DisplayName("the newest key's strength is read from the key, not from what it declares")
        void theNewestKeysStrengthIsReadFromTheKey() throws Exception {
            AgentPublicKey mlDsa = key(1, SignatureAlgorithm.ML_DSA_65);
            storedKeys(new AgentPublicKey(1, mlDsa.publicKeyB64(), 0, 0, false, "Ed25519", null));

            assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, "Ed25519"));
        }

        @Test
        @DisplayName("refuses a key weaker than the agent's minimum signature algorithm")
        void refusesAKeyBelowTheAgentsMinimum() throws Exception {
            storedSecurity(false, "ML-DSA-65");

            var e = assertThrows(BadRequestException.class, () -> store.createSigningKey(AGENT_ID, 1, "Ed25519"));
            assertTrue(e.getMessage().contains("minimum signature algorithm"), e.getMessage());
            assertTrue(e.getMessage().contains("ML-DSA-65"), e.getMessage());
            assertFalse(inVault(1));
            nothingWritten();
        }

        @Test
        @DisplayName("refuses a key weaker than the deployment's minimum, whatever the agent says")
        void refusesAKeyBelowTheDeploymentsMinimum() throws Exception {
            storedSecurity(false, "Ed25519");
            RestAgentStore strict = storeOver(withDeploymentMinimum("ML-DSA-87"));

            assertThrows(BadRequestException.class, () -> strict.createSigningKey(AGENT_ID, 1, "ML-DSA-65"));
            assertEquals("ML-DSA-87", ((AgentPublicKey) strict.createSigningKey(AGENT_ID, 1, "ML-DSA-87").getEntity()).algorithm());
        }
    }

    @Nested
    @DisplayName("createSigningKey: the key it replaces")
    class Rotation {

        @Test
        @DisplayName("gives the previous key an expiry a grace ahead, and leaves older and revoked keys as they are")
        void theReplacedKeyGetsAnExpiry() throws Exception {
            AgentPublicKey oldest = key(1, SignatureAlgorithm.ED25519).withExpiry(5_000L);
            AgentPublicKey previous = key(2, SignatureAlgorithm.ED25519);
            storedKeys(oldest, previous);
            long before = System.currentTimeMillis();

            var created = (AgentPublicKey) store.createSigningKey(AGENT_ID, 1, "ML-DSA-65").getEntity();

            List<AgentPublicKey> keys = written().getIdentity().getKeys();
            assertEquals(3, keys.size());
            assertEquals(oldest, keys.get(0), "an expiry already set is kept");
            AgentPublicKey replaced = keys.get(1);
            assertEquals(2, replaced.version());
            assertTrue(replaced.validUntilMs() >= before + GRACE_MS && replaced.validUntilMs() <= System.currentTimeMillis() + GRACE_MS,
                    "validUntilMs " + replaced.validUntilMs());
            assertEquals(created.validFromMs() + GRACE_MS, replaced.validUntilMs());
            assertFalse(replaced.superseded(), "an expiry is hygiene; superseding is the admin's decision");
            assertEquals(created, keys.get(2));
            assertEquals(0, created.validUntilMs());
        }

        @Test
        @DisplayName("a first key leaves the legacy key, which has no window, alone")
        void theLegacyKeyHasNoWindow() throws Exception {
            var identity = new AgentIdentity();
            identity.setPublicKey("legacy-public-key");
            stored.setIdentity(identity);

            store.createSigningKey(AGENT_ID, 1, null);

            assertEquals("legacy-public-key", written().getIdentity().getPublicKey());
            assertNull(written().getIdentity().getPublicKeySupersededAtMs());
        }

        @Test
        @DisplayName("a revoked previous key keeps its window: it is trusted at no time anyway")
        void aRevokedPreviousKeyIsLeftAlone() throws Exception {
            AgentPublicKey revoked = key(1, SignatureAlgorithm.ED25519).revoke();
            storedKeys(revoked);

            store.createSigningKey(AGENT_ID, 1, null);

            assertEquals(revoked, written().getIdentity().getKeys().get(0));
        }
    }

    @Nested
    @DisplayName("supersedeSigningKey")
    class Supersede {

        private AgentPublicKey ed;
        private AgentPublicKey mlDsa;

        @BeforeEach
        void anAgentThatMovedToMlDsa() throws Exception {
            ed = key(1, SignatureAlgorithm.ED25519);
            mlDsa = key(2, SignatureAlgorithm.ML_DSA_65);
            storedKeys(ed, mlDsa);
            storedSecurity(true, null);
        }

        @Test
        @DisplayName("records the supersession in a new compatible version, closes the key's window, and deletes the private half")
        void supersedesTheKey() throws Exception {
            long before = System.currentTimeMillis();

            Response response = store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertEquals(200, response.getStatus());
            assertTrue(response.getLocation().toString().endsWith(AGENT_ID + "?version=2"), response.getLocation().toString());
            var answered = (AgentPublicKey) response.getEntity();
            assertTrue(answered.superseded());
            assertFalse(answered.revoked(), "superseded is not revoked");
            List<AgentPublicKey> keys = written().getIdentity().getKeys();
            assertEquals(answered, keys.get(0));
            assertTrue(keys.get(0).supersededAtMs() >= before && keys.get(0).supersededAtMs() <= System.currentTimeMillis());
            assertEquals(keys.get(0).supersededAtMs() + GRACE_MS, keys.get(0).validUntilMs());
            assertEquals(mlDsa, keys.get(1), "the newer key is untouched");
            verify(agentStore).update(eq(AGENT_ID), eq(1), any(), eq(true));
            verify(documentDescriptorStore).updateDescriptor(eq(AGENT_ID), eq(1), any(), eq(ChangeKind.UPDATE));
            assertFalse(inVault(1), "no deployed version signs with it");
            assertTrue(inVault(2));
        }

        /**
         * Version 1 is deployed and still declares v1 as its newest key: its audit
         * entries are signed with it. Deleting the private half now would leave every
         * one of them unsigned until a redeploy, which is revocation's outage on a key
         * nobody suspects.
         */
        @Test
        @DisplayName("records the state at once but keeps the private half while a deployed version signs with it")
        void keepsThePrivateHalfWhileADeployedVersionSignsWithIt() throws Exception {
            var deployedVersion = new AgentConfiguration();
            deployedVersion.setSecurity(stored.getSecurity());
            var deployedIdentity = new AgentIdentity();
            deployedIdentity.setKeys(new ArrayList<>(List.of(ed)));
            deployedVersion.setIdentity(deployedIdentity);
            when(agentStore.read(AGENT_ID, 7)).thenReturn(deployedVersion);
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed(7)));

            Response response = store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertEquals(200, response.getStatus());
            assertTrue(((AgentPublicKey) response.getEntity()).superseded(), "the state is recorded at once");
            assertTrue(written().getIdentity().getKeys().get(0).superseded());
            assertTrue(inVault(1), "the deployed version still signs with it");

            // The version is undeployed: calling again finds nothing signing with it.
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
            Response again = store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertEquals(200, again.getStatus());
            assertFalse(inVault(1));
            verify(agentStore, times(1)).update(eq(AGENT_ID), eq(1), any(), anyBoolean());
        }

        @Test
        @DisplayName("keeps the private half while a version running on this node, deployed without a record, signs with it")
        void keepsThePrivateHalfForAnUnrecordedDeploymentOnThisNode() throws Exception {
            var runningVersion = new AgentConfiguration();
            runningVersion.setSecurity(stored.getSecurity());
            var runningIdentity = new AgentIdentity();
            runningIdentity.setKeys(new ArrayList<>(List.of(ed)));
            runningVersion.setIdentity(runningIdentity);
            when(agentStore.read(AGENT_ID, 8)).thenReturn(runningVersion);
            IAgent running = mock(IAgent.class);
            when(running.getAgentId()).thenReturn(AGENT_ID);
            when(running.getAgentVersion()).thenReturn(8);
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(running));

            store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertTrue(inVault(1));
        }

        @Test
        @DisplayName("keeps the private half while a deployment of a version that signs with it is still waiting to start")
        void keepsThePrivateHalfForAQueuedDeployment() throws Exception {
            var queuedVersion = new AgentConfiguration();
            queuedVersion.setSecurity(stored.getSecurity());
            var queuedIdentity = new AgentIdentity();
            queuedIdentity.setKeys(new ArrayList<>(List.of(ed)));
            queuedVersion.setIdentity(queuedIdentity);
            when(agentStore.read(AGENT_ID, 9)).thenReturn(queuedVersion);
            var listener = new DeploymentListener();
            listener.registerAgentDeployment(AGENT_ID, 9);
            // What the container does: this class builds its key cleanup by hand.
            store.retiredKeySources(null, listener);

            store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertTrue(inVault(1));
        }

        @Test
        @DisplayName("a deployed version that declares the key but does not sign does not hold the delete back")
        void aDeployedVersionThatDoesNotSignDoesNotKeepTheKey() throws Exception {
            var deployedVersion = new AgentConfiguration();
            var deployedIdentity = new AgentIdentity();
            deployedIdentity.setKeys(new ArrayList<>(List.of(ed)));
            deployedVersion.setIdentity(deployedIdentity);
            when(agentStore.read(AGENT_ID, 7)).thenReturn(deployedVersion);
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed(7)));

            store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertFalse(inVault(1));
        }

        /**
         * A key kept too long can still be deleted on the next run; a key deleted too
         * early cannot be brought back.
         */
        @Test
        @DisplayName("keeps the private half when the deployment records cannot be read")
        void keepsThePrivateHalfWhenDeploymentsCannotBeRead() throws Exception {
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed))
                    .thenThrow(new IResourceStore.ResourceStoreException("store down"));

            Response response = store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertEquals(200, response.getStatus(), "the supersession itself succeeded");
            assertTrue(written().getIdentity().getKeys().get(0).superseded());
            assertTrue(inVault(1));
        }

        @Test
        @DisplayName("keeps the private half when a deployed version cannot be read")
        void keepsThePrivateHalfWhenADeployedVersionCannotBeRead() throws Exception {
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed(7)));
            when(agentStore.read(AGENT_ID, 7)).thenThrow(new IResourceStore.ResourceStoreException("store down"));

            store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertTrue(inVault(1));
        }

        @Test
        @DisplayName("keeps the private half when a deployed version cannot be found: it may still be running")
        void aDeployedVersionThatIsGoneKeepsTheKey() throws Exception {
            when(deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed(7)));
            when(agentStore.read(AGENT_ID, 7)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(agentStore.readIncludingDeleted(AGENT_ID, 7)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertTrue(inVault(1));
        }

        @Test
        @DisplayName("refuses the agent's newest key: nothing newer is current")
        void refusesTheNewestKey() throws Exception {
            var e = assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 2, 1));

            assertEquals(409, e.getResponse().getStatus());
            assertTrue(inVault(2));
            nothingWritten();
        }

        @Test
        @DisplayName("refuses while the newer key is revoked, superseded, expired, or has no private half that signs")
        void refusesWhileTheNewerKeyIsNotCurrent() throws Exception {
            storedKeys(ed, mlDsa.revoke());
            assertEquals(409, assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1)).getResponse()
                    .getStatus(), "revoked");

            storedKeys(ed, mlDsa.supersede(1_000L));
            assertEquals(409, assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1)).getResponse()
                    .getStatus(), "superseded");

            storedKeys(ed, mlDsa.withExpiry(1_000L));
            assertEquals(409, assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1)).getResponse()
                    .getStatus(), "expired");

            storedKeys(ed, mlDsa);
            signing.discardKey(TENANT, AGENT_ID, 2);
            var e = assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1));
            assertEquals(409, e.getResponse().getStatus(), "not in the vault");
            assertTrue(e.getMessage().contains("NOT_IN_VAULT"), e.getMessage());

            assertTrue(inVault(1), "the old key was never touched");
            nothingWritten();
        }

        @Test
        @DisplayName("refuses a revoked key: superseding must not soften a revocation")
        void refusesARevokedKey() throws Exception {
            storedKeys(ed.revoke(), mlDsa);

            var e = assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1));

            assertEquals(409, e.getResponse().getStatus());
            nothingWritten();
        }

        @Test
        @DisplayName("a key that is not declared is a 404, and a missing key version a 400")
        void unknownKeys() {
            assertThrows(NotFoundException.class, () -> store.supersedeSigningKey(AGENT_ID, 9, 1));
            assertThrows(NotFoundException.class, () -> store.supersedeSigningKey(AGENT_ID, 0, 1), "no legacy key is declared");
            assertThrows(BadRequestException.class, () -> store.supersedeSigningKey(AGENT_ID, null, 1));
        }

        @Test
        @DisplayName("refuses a version that is not the agent's current one, with nothing touched")
        void refusesAStaleVersion() throws Exception {
            when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(resourceId(3));

            var e = assertThrows(WebApplicationException.class, () -> store.supersedeSigningKey(AGENT_ID, 1, 1));

            assertEquals(409, e.getResponse().getStatus());
            assertTrue(inVault(1));
            nothingWritten();
        }

        @Test
        @DisplayName("superseding again writes nothing, keeps the first time, and retries the delete")
        void supersedingAgainWritesNothing() throws Exception {
            storedKeys(ed.supersede(4_000L), mlDsa);

            Response response = store.supersedeSigningKey(AGENT_ID, 1, 1);

            assertEquals(200, response.getStatus());
            assertEquals(4_000L, ((AgentPublicKey) response.getEntity()).supersededAtMs(), "the grace is not restarted");
            nothingWritten();
            assertFalse(inVault(1), "the deferred delete is retried");
        }

        @Test
        @DisplayName("supersedes the legacy key v0 through identity.publicKeySupersededAtMs, keeping the key declared")
        void supersedesTheLegacyKey() throws Exception {
            KeyPair legacy = SignatureAlgorithm.ED25519.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT_ID),
                    Base64.getEncoder().encodeToString(legacy.getPrivate().getEncoded()), "legacy", List.of(AGENT_ID));
            String legacyPublicKey = Base64.getEncoder().encodeToString(legacy.getPublic().getEncoded());
            stored.getIdentity().setPublicKey(legacyPublicKey);
            assertTrue(inVault(0));

            Response response = store.supersedeSigningKey(AGENT_ID, 0, 1);

            assertEquals(200, response.getStatus());
            var answered = (AgentPublicKey) response.getEntity();
            assertEquals(0, answered.version());
            assertTrue(answered.superseded());
            assertEquals("Ed25519", answered.algorithm());
            AgentIdentity written = written().getIdentity();
            assertEquals(legacyPublicKey, written.getPublicKey(), "still declared: what it signed must stay verifiable");
            assertNotNull(written.getPublicKeySupersededAtMs());
            assertEquals(written.getPublicKeySupersededAtMs(), written.supersededAtMs(0));
            assertFalse(inVault(0));
            assertTrue(inVault(1), "only the legacy key was retired");
        }

        @Test
        @DisplayName("an agent that signs can still be saved after its old key was superseded")
        void theAgentStillSavesAfterwards() throws Exception {
            storedKeys(ed.supersede(4_000L), mlDsa);
            var body = copyOf(stored);

            assertEquals(200, store.updateAgent(AGENT_ID, 1, body, false).getStatus());
        }
    }

    @Nested
    @DisplayName("The minimum signature algorithm on a save")
    class MinimumOnSave {

        private AgentConfiguration body(String minimum) {
            var body = copyOf(stored);
            var security = body.getSecurity() != null ? body.getSecurity() : new SecurityConfig();
            security.setMinimumSignatureAlgorithm(minimum);
            body.setSecurity(security);
            return body;
        }

        @Test
        @DisplayName("a save can set it and raise it, and writes the name the canonical way")
        void aSaveCanRaiseIt() throws Exception {
            store.updateAgent(AGENT_ID, 1, body("ml-dsa-65"), false);

            assertEquals("ML-DSA-65", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        /**
         * Every editor's PUT, an import merge, a sync and the cascade arrive at
         * updateAgent. If any could lower the floor, it would stop nobody who can save
         * the agent.
         */
        @ParameterizedTest
        @ValueSource(strings = {"Ed25519", "ML-DSA-65"})
        @DisplayName("a save never lowers it: a body that says less keeps the stored value")
        void aSaveNeverLowersIt(String lower) throws Exception {
            storedSecurity(false, "ML-DSA-87");

            assertEquals(200, store.updateAgent(AGENT_ID, 1, body(lower), false).getStatus());

            assertEquals("ML-DSA-87", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        /**
         * A body written before the field existed (an old client, an old ZIP) has no
         * minimum at all, and must not remove one.
         */
        @Test
        @DisplayName("a body with no minimum, or no security block at all, keeps the stored one")
        void anAbsentMinimumKeepsTheStoredOne() throws Exception {
            storedSecurity(false, "ML-DSA-65");
            var withoutSecurity = copyOf(stored);
            withoutSecurity.setSecurity(null);

            store.updateAgent(AGENT_ID, 1, withoutSecurity, false);

            assertEquals("ML-DSA-65", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        @Test
        @DisplayName("a body with no minimum keeps the stored one when the body has a security block")
        void aNullMinimumKeepsTheStoredOne() throws Exception {
            storedSecurity(false, "ML-DSA-65");

            store.updateAgent(AGENT_ID, 1, body(null), false);

            assertEquals("ML-DSA-65", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        @Test
        @DisplayName("a stored minimum that names no algorithm is kept as the strictest one, not dropped")
        void anUnreadableStoredMinimumFailsClosed() throws Exception {
            storedSecurity(false, "no-such-algorithm");

            store.updateAgent(AGENT_ID, 1, body("Ed25519"), false);

            assertEquals("ML-DSA-87", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        @ParameterizedTest
        @ValueSource(strings = {"ML-DSA", "ML-DSA-44", "none", "strongest"})
        @DisplayName("a value that names no algorithm is a 400 on update and on create")
        void anUnknownValueIsRefused(String value) throws Exception {
            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, body(value), false));
            assertTrue(e.getMessage().contains("minimumSignatureAlgorithm"), e.getMessage());
            assertThrows(BadRequestException.class, () -> store.createAgent(body(value)));
            nothingWritten();
        }

        @Test
        @DisplayName("an agent with no minimum stays without one")
        void noMinimumStaysNone() throws Exception {
            store.updateAgent(AGENT_ID, 1, body(null), false);

            assertNull(written().getSecurity().getMinimumSignatureAlgorithm());
        }

        @Test
        @DisplayName("a signing agent cannot be saved with a minimum its signing key does not meet")
        void aSigningAgentNeedsAKeyThatMeetsTheMinimum() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519));
            storedSecurity(true, null);

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, body("ML-DSA-65"), false));

            assertTrue(e.getMessage().contains("weaker than this agent's minimum signature algorithm ML-DSA-65"), e.getMessage());
            assertTrue(e.getMessage().contains("/agentstore/agents/{id}/signing-keys?algorithm=ML-DSA-65"), "names the way out: " + e.getMessage());
            nothingWritten();
        }

        @Test
        @DisplayName("with a key that meets it, the signing agent saves")
        void aSigningAgentWithAStrongEnoughKeySaves() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519), key(2, SignatureAlgorithm.ML_DSA_65));
            storedSecurity(true, null);

            assertEquals(200, store.updateAgent(AGENT_ID, 1, body("ML-DSA-65"), false).getStatus());
        }

        @Test
        @DisplayName("an agent that does not sign may carry any minimum")
        void anAgentThatDoesNotSignMayCarryAnyMinimum() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519));
            storedSecurity(false, null);

            assertEquals(200, store.updateAgent(AGENT_ID, 1, body("ML-DSA-87"), false).getStatus());
        }

        @Test
        @DisplayName("under a deployment minimum a signing agent with a weaker key is refused, and signingKeyProblem says why")
        void theDeploymentsMinimumAppliesToSaves() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519));
            storedSecurity(true, null);
            RestAgentStore strict = storeOver(withDeploymentMinimum("ML-DSA-65"));

            assertThrows(BadRequestException.class, () -> strict.updateAgent(AGENT_ID, 1, body(null), false));
            assertNotNull(strict.signingKeyProblem(AGENT_ID));
            assertNull(store.signingKeyProblem(AGENT_ID), "without the deployment minimum the agent can sign");
        }
    }

    @Nested
    @DisplayName("Keys must agree with themselves")
    class KeyDeclarations {

        private AgentConfiguration signingBody() {
            storedSecurity(true, null);
            return copyOf(stored);
        }

        @Test
        @DisplayName("a key that declares another algorithm than its own is refused")
        void aDeclarationThatDisagreesWithTheKeyIsRefused() throws Exception {
            AgentPublicKey ed = key(1, SignatureAlgorithm.ED25519);
            storedKeys(new AgentPublicKey(1, ed.publicKeyB64(), 0, 0, false, "ML-DSA-87", null));

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("declares algorithm 'ML-DSA-87' but is an Ed25519 key"), e.getMessage());
        }

        /** The two ML-DSA parameter sets parse with the same family key factory. */
        @Test
        @DisplayName("an ML-DSA-65 key declared as ML-DSA-87 is refused")
        void theParameterSetIsCompared() throws Exception {
            AgentPublicKey of65 = key(1, SignatureAlgorithm.ML_DSA_65);
            storedKeys(new AgentPublicKey(1, of65.publicKeyB64(), 0, 0, false, "ML-DSA-87", null));

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("declares algorithm 'ML-DSA-87' but is an ML-DSA-65 key"), e.getMessage());
        }

        @Test
        @DisplayName("a key that declares no algorithm, as every key stored before did, is accepted")
        void anAbsentDeclarationIsAccepted() throws Exception {
            AgentPublicKey ed = key(1, SignatureAlgorithm.ED25519);
            storedKeys(new AgentPublicKey(1, ed.publicKeyB64(), 0, 0));

            assertEquals(200, store.updateAgent(AGENT_ID, 1, signingBody(), false).getStatus());
        }

        @Test
        @DisplayName("an ML-DSA key the vault holds is accepted for signing")
        void anMlDsaKeyIsAccepted() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ML_DSA_87));

            assertEquals(200, store.updateAgent(AGENT_ID, 1, signingBody(), false).getStatus());
        }

        @Test
        @DisplayName("an ML-DSA-44 key is no key of a supported algorithm")
        void anUnsupportedParameterSetIsRefused() throws Exception {
            var of44 = KeyPairGenerator.getInstance("ML-DSA-44").generateKeyPair();
            storedKeys(new AgentPublicKey(1, Base64.getEncoder().encodeToString(of44.getPublic().getEncoded()), 0, 0));

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("is not a Base64 X.509 Ed25519 public key"), e.getMessage());
        }

        @Test
        @DisplayName("a non-Ed25519 key declared as the legacy key is refused")
        void theLegacyKeyMustBeEd25519() throws Exception {
            var identity = new AgentIdentity();
            identity.setPublicKey(key(1, SignatureAlgorithm.ML_DSA_65).publicKeyB64());
            stored.setIdentity(identity);

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("The legacy signing key (identity.publicKey) is not a Base64 X.509 Ed25519 public key"),
                    e.getMessage());
        }

        /**
         * The case where nothing else refuses the save: the vault's unversioned key is
         * the planted key's own private half, so the usual check (does the vault key
         * sign as the declared key?) passes.
         */
        @Test
        @DisplayName("a non-Ed25519 legacy key is refused even when the vault holds its private half")
        void theLegacyKeyMustBeEd25519EvenWithAMatchingVaultKey() throws Exception {
            KeyPair planted = SignatureAlgorithm.ML_DSA_65.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT_ID),
                    Base64.getEncoder().encodeToString(planted.getPrivate().getEncoded()), "planted", List.of(AGENT_ID));
            String plantedPublicKey = Base64.getEncoder().encodeToString(planted.getPublic().getEncoded());
            var identity = new AgentIdentity();
            identity.setPublicKey(plantedPublicKey);
            stored.setIdentity(identity);
            assertEquals(AgentSigningService.SigningKeyStatus.USABLE, signing.checkSigningKey(TENANT, AGENT_ID, 0, plantedPublicKey),
                    "the two halves are one key pair: only the algorithm is wrong");

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("The legacy signing key (identity.publicKey) is not a Base64 X.509 Ed25519 public key"),
                    e.getMessage());
            nothingWritten();
        }

        /**
         * Cannot arise through the API, which supersedes a key only while a newer one
         * is current; a stored document can still say it.
         */
        @Test
        @DisplayName("an agent whose newest key is superseded cannot be saved with signing on")
        void aSupersededSigningKeyCannotSign() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519).supersede(4_000L));

            var e = assertThrows(BadRequestException.class, () -> store.updateAgent(AGENT_ID, 1, signingBody(), false));

            assertTrue(e.getMessage().contains("Signing key v1 is superseded"), e.getMessage());
            nothingWritten();
        }
    }

    @Nested
    @DisplayName("setMinimumSignatureAlgorithm")
    class SetMinimum {

        @Test
        @DisplayName("raises the minimum in a new compatible version and answers the stored value")
        void raises() throws Exception {
            Response response = store.setMinimumSignatureAlgorithm(AGENT_ID, "ML-DSA-65", 1);

            assertEquals(200, response.getStatus());
            assertEquals(new MinimumSignatureAlgorithm("ML-DSA-65"), response.getEntity());
            assertTrue(response.getLocation().toString().endsWith(AGENT_ID + "?version=2"), response.getLocation().toString());
            assertEquals("ML-DSA-65", written().getSecurity().getMinimumSignatureAlgorithm());
            verify(agentStore).update(eq(AGENT_ID), eq(1), any(), eq(true));
            verify(documentDescriptorStore).updateDescriptor(eq(AGENT_ID), eq(1), any(), eq(ChangeKind.UPDATE));
        }

        @Test
        @DisplayName("is the way to lower the minimum, which a save cannot")
        void lowers() throws Exception {
            storedSecurity(false, "ML-DSA-87");

            Response response = store.setMinimumSignatureAlgorithm(AGENT_ID, "Ed25519", 1);

            assertEquals(new MinimumSignatureAlgorithm("Ed25519"), response.getEntity());
            assertEquals("Ed25519", written().getSecurity().getMinimumSignatureAlgorithm());
        }

        @Test
        @DisplayName("'none' removes the minimum")
        void removes() throws Exception {
            storedSecurity(true, "ML-DSA-65");

            Response response = store.setMinimumSignatureAlgorithm(AGENT_ID, "none", 1);

            assertEquals(new MinimumSignatureAlgorithm(null), response.getEntity());
            assertNull(written().getSecurity().getMinimumSignatureAlgorithm());
            assertTrue(written().getSecurity().isSignInterAgentMessages(), "nothing else in security changes");
        }

        @Test
        @DisplayName("lowering stays possible while the agent signs with a key below the old minimum")
        void loweringIsNotBlockedByTheKey() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519));
            storedSecurity(true, "ML-DSA-87");

            assertEquals(200, store.setMinimumSignatureAlgorithm(AGENT_ID, "ML-DSA-65", 1).getStatus());
        }

        @Test
        @DisplayName("refuses to raise the minimum above the key a signing agent signs with")
        void refusesToRaiseAboveTheSigningKey() throws Exception {
            storedKeys(key(1, SignatureAlgorithm.ED25519));
            storedSecurity(true, null);

            var e = assertThrows(BadRequestException.class, () -> store.setMinimumSignatureAlgorithm(AGENT_ID, "ML-DSA-65", 1));

            assertTrue(e.getMessage().contains("weaker than this agent's minimum signature algorithm"), e.getMessage());
            nothingWritten();
        }

        @Test
        @DisplayName("setting the value already stored writes nothing")
        void theSameValueWritesNothing() throws Exception {
            storedSecurity(false, "ML-DSA-65");

            assertEquals(200, store.setMinimumSignatureAlgorithm(AGENT_ID, "ML-DSA-65", 1).getStatus());
            assertEquals(200, store.setMinimumSignatureAlgorithm(AGENT_ID, "ml-dsa-65", 1).getStatus());
            nothingWritten();
        }

        @ParameterizedTest
        @ValueSource(strings = {"ML-DSA", "ML-DSA-44", "off", ""})
        @DisplayName("a value that is neither an algorithm nor 'none' is a 400")
        void anUnknownValueIsRefused(String value) throws Exception {
            assertThrows(BadRequestException.class, () -> store.setMinimumSignatureAlgorithm(AGENT_ID, value, 1));
            nothingWritten();
        }

        @Test
        @DisplayName("refuses a version that is not the agent's current one")
        void refusesAStaleVersion() throws Exception {
            when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(resourceId(3));

            var e = assertThrows(WebApplicationException.class, () -> store.setMinimumSignatureAlgorithm(AGENT_ID, "ML-DSA-65", 1));

            assertEquals(409, e.getResponse().getStatus());
            nothingWritten();
        }
    }
}
