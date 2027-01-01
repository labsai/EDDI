/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.configs.variables.rest.RestGlobalVariableStore;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.rest.IRestSpaceResources;
import ai.labs.eddi.engine.security.spaces.rest.RestSpaceResources;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Each space has its own vault and variable tenant. What must hold: only
 * members reach it, two spaces never share one, and an agent cannot be deployed
 * against a space its deployer is not in.
 */
@DisplayName("space secrets and variables")
class SpaceResourcesTest {

    private static final String ENGINEERING = Subjects.teamSpace("engineering");
    private static final String FINANCE = Subjects.teamSpace("finance");

    private ResourceAccessGuard guard;

    @BeforeEach
    void setUp() {
        guard = mock(ResourceAccessGuard.class);
        when(guard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));
        when(guard.currentPrincipal()).thenReturn("alice");
        when(guard.settings()).thenReturn(new WorkspaceSettings(true, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
    }

    @Nested
    @DisplayName("tenant ids")
    class Tenants {

        @Test
        @DisplayName("are readable, valid for both stores, and recognisable")
        void readableAndValid() {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);

            assertTrue(tenant.startsWith("t.engineering."), tenant);
            assertTrue(tenant.matches("[a-zA-Z0-9._-]{1,128}"), "the vault refuses anything else: " + tenant);
            assertTrue(SpaceTenants.isSpaceTenant(tenant));
            assertFalse(SpaceTenants.isSpaceTenant("default"));
            assertTrue(SpaceTenants.tenantFor(Subjects.personalSpace("alice@example.com")).startsWith("u.alice_example_com."));
        }

        @Test
        @DisplayName("never coincide for two spaces whose names slug the same")
        void unique() {
            // Both slug to "eng_backend"; only the hash tells them apart, and it must.
            assertNotEquals(SpaceTenants.tenantFor(Subjects.teamSpace("eng/backend")), SpaceTenants.tenantFor(Subjects.teamSpace("eng.backend")));
            assertNotEquals(SpaceTenants.tenantFor(Subjects.teamSpace("alice")), SpaceTenants.tenantFor(Subjects.personalSpace("alice")));
        }

        @Test
        @DisplayName("are stable")
        void stable() {
            assertEquals(SpaceTenants.tenantFor(ENGINEERING), SpaceTenants.tenantFor(ENGINEERING));
        }
    }

    @Nested
    @DisplayName("the /spacestore endpoints")
    class Endpoints {

        private ISecretProvider vault;
        private IGlobalVariableStore variables;
        private SecretResolver resolver;
        private RestSpaceResources sut;

        @BeforeEach
        void setUp() throws Exception {
            vault = mock(ISecretProvider.class);
            when(vault.store(any(), any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(null, null));
            when(vault.isAvailable()).thenReturn(true);
            variables = mock(IGlobalVariableStore.class);
            resolver = mock(SecretResolver.class);
            sut = new RestSpaceResources(guard, vault, resolver, variables, mock(GlobalVariableResolver.class), "enforce");
        }

        @Test
        @DisplayName("a member stores a secret in the space's own tenant and gets back the reference to use")
        void memberStoresSecret() throws Exception {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);
            var reference = new SecretReference(tenant, "openai");
            when(vault.getStoredMetadata(reference))
                    .thenReturn(new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("*")));

            var response = sut.storeSecret(ENGINEERING, "openai", new IRestSpaceResources.SecretWrite("sk-test", "key", List.of("*")));

            verify(vault).store(reference, "sk-test", "key", List.of("*"), null);
            var stored = (IRestSpaceResources.SpaceSecret) response.getEntity();
            assertEquals("${vault:" + tenant + "/openai}", stored.reference());
        }

        /**
         * Security review 2026-10-17, H1: a space secret had no way to carry
         * allowedHosts at all, so every one of them could be sent wherever a member's
         * next configuration edit pointed it.
         */
        @Test
        @DisplayName("a create under enforce needs allowedHosts, and stores the list it is given")
        void createNeedsAllowedHosts() throws Exception {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);
            var reference = new SecretReference(tenant, "openai");
            when(vault.getStoredMetadata(reference)).thenThrow(new ISecretProvider.SecretNotFoundException("absent"))
                    .thenReturn(
                            new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("*"), List.of("api.openai.com")));

            var refused = assertThrows(BadRequestException.class,
                    () -> sut.storeSecret(ENGINEERING, "openai", new IRestSpaceResources.SecretWrite("sk-test", "key", List.of("*"))));
            assertTrue(refused.getMessage().contains("allowedHosts"), refused.getMessage());
            verify(vault, never()).store(any(), anyString(), any(), any(), any());

            when(vault.getStoredMetadata(reference)).thenThrow(new ISecretProvider.SecretNotFoundException("absent"))
                    .thenReturn(
                            new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("*"), List.of("api.openai.com")));
            var response = sut.storeSecret(ENGINEERING, "openai",
                    new IRestSpaceResources.SecretWrite("sk-test", "key", List.of("*"), List.of("API.openai.com")));

            verify(vault).store(reference, "sk-test", "key", List.of("*"), List.of("api.openai.com"));
            assertEquals(List.of("api.openai.com"), ((IRestSpaceResources.SpaceSecret) response.getEntity()).allowedHosts());
        }

        @Test
        @DisplayName("allowedHosts [\"*\"] creates a space secret with no destination restriction, said out loud")
        void createWithAnyHost() throws Exception {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);
            var reference = new SecretReference(tenant, "openai");
            when(vault.getStoredMetadata(reference)).thenThrow(new ISecretProvider.SecretNotFoundException("absent"))
                    .thenReturn(new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("*")));

            var response = sut.storeSecret(ENGINEERING, "openai", new IRestSpaceResources.SecretWrite("sk-test", "key", List.of("*"), List.of("*")));

            verify(vault).store(reference, "sk-test", "key", List.of("*"), List.of());
            assertEquals(List.of(), ((IRestSpaceResources.SpaceSecret) response.getEntity()).allowedHosts());
        }

        @Test
        @DisplayName("a new value can be stored while the secret's grant awaits confirmation, and the answer says it is still not used")
        void storeWhileTheGrantAwaitsConfirmation() throws Exception {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);
            var reference = new SecretReference(tenant, "openai");
            when(vault.getMetadata(reference)).thenThrow(new ISecretProvider.GrantIntegrityException("cannot be verified"));
            when(vault.getStoredMetadata(reference))
                    .thenReturn(new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("agent-a")));
            when(vault.isGrantUnverified(reference)).thenReturn(true, false);
            var write = new IRestSpaceResources.SecretWrite("sk-new", "key", null);

            var response = sut.storeSecret(ENGINEERING, "openai", write);

            verify(vault).store(reference, "sk-new", "key", null, null);
            assertEquals(200, response.getStatus());
            assertTrue(String.valueOf(response.getHeaderString("X-Eddi-Warnings")).contains("confirms its allowed agents"));
            assertNull(sut.storeSecret(ENGINEERING, "openai", write).getHeaderString("X-Eddi-Warnings"));
        }

        @Test
        @DisplayName("storing an existing secret with lists is recorded as an edit of its grant by the caller; without lists it is not")
        void storeWithListsIsRecorded() throws Exception {
            String tenant = SpaceTenants.tenantFor(ENGINEERING);
            var before = new SecretMetadata(tenant, "openai", Instant.EPOCH, null, null, null, "key", List.of("agent-a"), List.of("a.example.com"));
            when(vault.getStoredMetadata(new SecretReference(tenant, "openai"))).thenReturn(before);
            VaultGrantService grants = mock(VaultGrantService.class);
            Field field = RestSpaceResources.class.getDeclaredField("grantService");
            field.setAccessible(true);
            field.set(sut, grants);

            sut.storeSecret(ENGINEERING, "openai", new IRestSpaceResources.SecretWrite("v", null, null));
            verifyNoInteractions(grants);
            clearInvocations(resolver);

            var written = new ISecretProvider.GrantWrite(before, before);
            when(vault.store(any(), any(), any(), any(), any())).thenReturn(written);
            var write = new IRestSpaceResources.SecretWrite("v", null, List.of("agent-b"));
            // The ledger does not take the first entry: stored all the same, and said.
            when(grants.recordGrantEdit(written, "alice", "space")).thenReturn(false, true);
            var lost = sut.storeSecret(ENGINEERING, "openai", write);
            assertEquals(200, lost.getStatus());
            assertEquals(VaultGrantService.AUDIT_LOST_WARNING, lost.getHeaderString("X-Eddi-Warnings"));
            assertNull(sut.storeSecret(ENGINEERING, "openai", write).getHeaderString("X-Eddi-Warnings"));
            verify(grants, times(2)).recordGrantEdit(written, "alice", "space");
            // The caches first: a slow ledger keeps no revoked agent in use.
            var order = inOrder(resolver, grants);
            for (int i = 0; i < 2; i++) {
                order.verify(resolver).invalidateCache(any());
                order.verify(grants).recordGrantEdit(written, "alice", "space");
            }

            doThrow(new ISecretProvider.SecretProviderException("read failed"))
                    .doThrow(new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true))
                    .when(vault).store(any(), any(), any(), any(), any());
            assertThrows(InternalServerErrorException.class, () -> sut.storeSecret(ENGINEERING, "openai", write));
            verifyNoMoreInteractions(grants);
            assertThrows(InternalServerErrorException.class, () -> sut.storeSecret(ENGINEERING, "openai", write));
            order.verify(resolver).invalidateCache(any());
            order.verify(grants).recordAttemptedGrantEdit(new SecretReference(tenant, "openai"), List.of("agent-b"), null, "alice", "space");

            doReturn(written).when(vault).store(any(), any(), any(), any(), any());
            doThrow(new IllegalStateException("eviction failed")).when(resolver).invalidateCache(any());
            assertThrows(IllegalStateException.class, () -> sut.storeSecret(ENGINEERING, "openai", write));
            verify(grants, times(3)).recordGrantEdit(written, "alice", "space");
        }

        @Test
        @DisplayName("a store whose outcome is unknown drops the cached copies, and is what the caller hears of even if that fails")
        void anUnknownOutcomeEvicts() throws Exception {
            var unknown = new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true);
            doThrow(unknown).when(vault).store(any(), any(), any(), any(), any());
            doThrow(new IllegalStateException("eviction failed")).when(resolver).invalidateCache(any());

            assertThrows(InternalServerErrorException.class,
                    () -> sut.storeSecret(ENGINEERING, "openai", new IRestSpaceResources.SecretWrite("v", null, List.of("*"), List.of("*"))));

            verify(resolver).invalidateCache(new SecretReference(SpaceTenants.tenantFor(ENGINEERING), "openai"));
            assertEquals(1, unknown.getSuppressed().length);
        }

        @Test
        @DisplayName("a non-member reaches nothing — administrators included")
        void nonMemberRefused() throws Exception {
            assertThrows(ForbiddenException.class, () -> sut.listSecrets(FINANCE));
            assertThrows(ForbiddenException.class, () -> sut.storeSecret(FINANCE, "k", new IRestSpaceResources.SecretWrite("v", null, null)));
            assertThrows(ForbiddenException.class, () -> sut.listVariables(FINANCE));
            assertThrows(ForbiddenException.class, () -> sut.storeVariable(FINANCE, "k", new IRestSpaceResources.VariableWrite("v", null)));

            verify(vault, never()).store(any(), anyString(), any(), any(), any());
            verify(variables, never()).upsert(any());
        }

        /**
         * Security review 2026-11, B9: a space id is opaque and may contain {@code %}.
         * Sent raw as {@code ?space=team:a%7Cb}, it is decoded once on the way in and
         * arrives as {@code team:a|b} — which matches none of the caller's spaces. That
         * stays a 403; the message used to tell a member they were not one.
         */
        @Test
        @DisplayName("an id that arrives decoded is refused, saying it matches none of the caller's spaces and how to send it")
        void undecodedIdIsRefusedWithAnExplanation() {
            when(guard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/a|b")));
            String listed = Subjects.teamSpace("a|b");
            assertEquals("team:a%7Cb", listed, "the id GET /workspaces lists");
            assertDoesNotThrow(() -> sut.listVariables(listed));

            var refused = assertThrows(ForbiddenException.class, () -> sut.listVariables("team:a|b"));

            String message = refused.getMessage();
            assertTrue(message.contains("None of your spaces has the id 'team:a|b'"), message);
            assertTrue(message.contains("encodeURIComponent"), message);
            assertTrue(message.contains("GET /workspaces"), message);
            assertFalse(message.contains("not a member"), message);
            assertFalse(message.contains("team:a%7Cb"), "the caller's own spaces are not listed: " + message);
        }

        @Test
        @DisplayName("the received id is echoed only sanitised and shortened")
        void echoedIdIsSanitised() {
            var refused = assertThrows(ForbiddenException.class, () -> sut.listVariables("team:x\r\ninjected" + "y".repeat(500)));

            String message = refused.getMessage();
            assertFalse(message.contains("\n") || message.contains("\r"), message);
            assertTrue(message.contains("team:x__injected"), message);
            assertTrue(message.length() < 600, "a 500-character id is cut: " + message.length());
        }

        @Test
        @DisplayName("a space variable is stored non-exportable, in the space's tenant")
        void variableIsSpaceScoped() {
            sut.storeVariable(ENGINEERING, "model", new IRestSpaceResources.VariableWrite("gpt-x", null));

            verify(variables).upsert(new GlobalVariable(SpaceTenants.tenantFor(ENGINEERING), "model", "gpt-x", null, false));
        }

        @Test
        @DisplayName("a member may not point a space variable at a secret — the deploy check would never see it")
        void variableMayNotReferenceASecret() {
            // ${vars:...} resolves before ${vault:...}, and space membership is checked
            // when an agent is deployed. A variable edited afterwards to hold a vault
            // or connection reference would redirect a running agent's credentials.
            for (String value : List.of("${vault:t.finance.00000000/openai}", "${eddivault:openai}", "${connection:crm}")) {
                assertThrows(ForbiddenException.class,
                        () -> sut.storeVariable(ENGINEERING, "key", new IRestSpaceResources.VariableWrite(value, null)), value);
            }
            verify(variables, never()).upsert(any());

            when(guard.isAdmin()).thenReturn(true);
            sut.storeVariable(ENGINEERING, "key", new IRestSpaceResources.VariableWrite("${vault:t.finance.00000000/openai}", null));
            verify(variables).upsert(any());
        }
    }

    @Nested
    @DisplayName("deployment-wide variables under enforcement")
    class GlobalVariables {

        private IGlobalVariableStore store;
        private RestGlobalVariableStore sut;

        @BeforeEach
        void setUp() {
            store = mock(IGlobalVariableStore.class);
            sut = new RestGlobalVariableStore(store, mock(GlobalVariableResolver.class), guard);
        }

        @Test
        @DisplayName("an editor can no longer overwrite what every team reads")
        void editorCannotWriteDefault() {
            assertThrows(ForbiddenException.class, () -> sut.upsertVariable("default", "model", new GlobalVariable("model", "mine")));
            assertThrows(ForbiddenException.class, () -> sut.deleteVariable("default", "model"));
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("but still reads them, and writes their own space's by tenant id")
        void editorReadsDefaultAndWritesOwnSpace() {
            assertDoesNotThrow(() -> sut.listVariables("default"));
            String own = SpaceTenants.tenantFor(ENGINEERING);
            assertDoesNotThrow(() -> sut.upsertVariable(own, "model", new GlobalVariable("model", "ours")));
        }

        @Test
        @DisplayName("another team's tenant is neither readable nor writable here")
        void otherTeamsTenantRefused() {
            String theirs = SpaceTenants.tenantFor(FINANCE);
            assertThrows(ForbiddenException.class, () -> sut.listVariables(theirs));
            assertThrows(ForbiddenException.class, () -> sut.upsertVariable(theirs, "x", new GlobalVariable("x", "y")));
        }

        @Test
        @DisplayName("an administrator is not restricted")
        void adminUnrestricted() {
            when(guard.isAdmin()).thenReturn(true);
            assertDoesNotThrow(() -> sut.upsertVariable("default", "model", new GlobalVariable("model", "v")));
        }

        @Test
        @DisplayName("nothing changes without enforcement")
        void noEnforcementNoChange() {
            when(guard.settings()).thenReturn(new WorkspaceSettings(false, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
            assertDoesNotThrow(() -> sut.upsertVariable("default", "model", new GlobalVariable("model", "v")));
        }
    }

    @Nested
    @DisplayName("deploying an agent that references a space")
    class Deploying {

        private VaultGrantChecker checker;
        private SpaceReferenceGuard sut;

        @BeforeEach
        void setUp() {
            checker = mock(VaultGrantChecker.class);
            sut = new SpaceReferenceGuard(checker, guard);
        }

        @Test
        @DisplayName("is allowed for a member of every referenced space")
        void memberDeploys() {
            when(checker.referencedTenants("agent", 1)).thenReturn(Set.of(SpaceTenants.tenantFor(ENGINEERING), "default"));

            assertDoesNotThrow(() -> sut.requireMayDeploy("agent", 1));
        }

        @Test
        @DisplayName("is refused when any referenced space is not the deployer's — naming it")
        void nonMemberRefused() {
            String theirs = SpaceTenants.tenantFor(FINANCE);
            when(checker.referencedTenants("agent", 1)).thenReturn(Set.of(SpaceTenants.tenantFor(ENGINEERING), theirs));

            // Quarkus's ForbiddenException, not the JAX-RS one imported above — both
            // map to 403; asserting on RuntimeException keeps the two out of one file.
            var refusal = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent", 1));
            assertTrue(refusal.getClass().getSimpleName().contains("Forbidden"), refusal.getClass().getName());
            assertTrue(refusal.getMessage().contains(theirs));
        }

        @Test
        @DisplayName("is refused when what the agent references cannot be read")
        void unverifiableRefused() {
            when(checker.referencedTenants("agent-1", 1)).thenThrow(new VaultGrantChecker.UnverifiableReferencesException("workflow w"));

            // Quarkus's ForbiddenException, as in nonMemberRefused.
            var refusal = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent-1", 1));
            assertTrue(refusal.getClass().getSimpleName().contains("Forbidden"), refusal.getClass().getName());
        }

        @Test
        @DisplayName("needs use access to every connection the agent names, and names all that fail at once")
        void connectionsNeedUseAccess() throws Exception {
            IConnectionStore connections = mock(IConnectionStore.class);
            sut.connectionStore = connections;
            when(checker.referencedConnections("agent", 1)).thenReturn(new LinkedHashSet<>(List.of(new ConnectionReference("default", "crm"),
                    new ConnectionReference("default", "tickets"), new ConnectionReference("default", "shared"),
                    new ConnectionReference("default", "no-such"))));
            when(connections.idOfName("default", "crm")).thenReturn("id-crm");
            when(connections.idOfName("default", "tickets")).thenReturn("id-tickets");
            when(connections.idOfName("default", "shared")).thenReturn("id-shared");
            // The access guard's own refusal (Quarkus's ForbiddenException, which this
            // file cannot name next to the JAX-RS one): taken from the guard under test.
            when(checker.referencedTenantsOf(any())).thenReturn(Set.of(SpaceTenants.tenantFor(FINANCE)));
            RuntimeException forbidden = assertThrows(RuntimeException.class, () -> sut.requireSpaceMember("probe", "probe"));
            doThrow(forbidden).when(guard).requireUseAccess("id-crm", "connection");
            doThrow(forbidden).when(guard).requireUseAccess("id-tickets", "connection");

            var refusal = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent", 1));

            assertTrue(refusal.getClass().getSimpleName().contains("Forbidden"), refusal.getClass().getName());
            assertTrue(refusal.getMessage().contains("'crm', 'no-such', 'tickets'"), refusal.getMessage());
            assertFalse(refusal.getMessage().contains("shared'"), "a usable connection is not listed: " + refusal.getMessage());
            assertTrue(refusal.getMessage().contains("administrator"), refusal.getMessage());
        }

        @Test
        @DisplayName("names a space the deployer is no member of and the connections they may not use in one refusal")
        void spacesAndConnectionsAreReportedTogether() throws Exception {
            String theirs = SpaceTenants.tenantFor(FINANCE);
            when(checker.referencedTenants("agent", 1)).thenReturn(Set.of(theirs));
            when(checker.referencedConnections("agent", 1)).thenReturn(Set.of(new ConnectionReference("default", "crm")));
            sut.connectionStore = mock(IConnectionStore.class);

            var refusal = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent", 1));

            assertTrue(refusal.getMessage().contains(theirs) && refusal.getMessage().contains("'crm'"), refusal.getMessage());
        }

        @Test
        @DisplayName("deploys when every named connection may be used")
        void usableConnectionsDeploy() throws Exception {
            IConnectionStore connections = mock(IConnectionStore.class);
            sut.connectionStore = connections;
            when(checker.referencedConnections("agent", 1)).thenReturn(Set.of(new ConnectionReference("default", "crm")));
            when(connections.idOfName("default", "crm")).thenReturn("id-crm");

            assertDoesNotThrow(() -> sut.requireMayDeploy("agent", 1));
            verify(guard).requireUseAccess("id-crm", "connection");
        }

        @Test
        @DisplayName("is refused when the connections cannot be read or looked up")
        void unverifiableConnectionsRefused() throws Exception {
            IConnectionStore connections = mock(IConnectionStore.class);
            sut.connectionStore = connections;
            when(checker.referencedConnections("agent", 1)).thenThrow(new VaultGrantChecker.UnverifiableReferencesException("variable x"));
            var unreadable = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent", 1));
            assertTrue(unreadable.getClass().getSimpleName().contains("Forbidden"), unreadable.getClass().getName());

            doReturn(Set.of(new ConnectionReference("default", "crm"))).when(checker).referencedConnections("agent", 1);
            when(connections.idOfName("default", "crm")).thenThrow(new IResourceStore.ResourceStoreException("down"));
            var lookup = assertThrows(RuntimeException.class, () -> sut.requireMayDeploy("agent", 1));
            assertTrue(lookup.getClass().getSimpleName().contains("Forbidden"), lookup.getClass().getName());
        }

        @Test
        @DisplayName("is not checked for an administrator, or without enforcement")
        void exemptions() {
            when(checker.referencedConnections("agent", 1)).thenReturn(Set.of(new ConnectionReference("default", "crm")));
            when(checker.referencedTenants("agent", 1)).thenReturn(Set.of(SpaceTenants.tenantFor(FINANCE)));

            when(guard.isAdmin()).thenReturn(true);
            assertDoesNotThrow(() -> sut.requireMayDeploy("agent", 1));

            when(guard.isAdmin()).thenReturn(false);
            when(guard.settings()).thenReturn(new WorkspaceSettings(false, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
            assertDoesNotThrow(() -> sut.requireMayDeploy("agent", 1));
        }
    }
}
