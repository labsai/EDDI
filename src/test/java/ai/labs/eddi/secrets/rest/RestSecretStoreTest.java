/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import ai.labs.eddi.modules.apicalls.impl.ApiCallVaultPlacementGuard;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.UnrestrictedSecretsCheck;
import ai.labs.eddi.secrets.VaultGrantImpactAnalyzer;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.ws.rs.core.Response;
import ai.labs.eddi.secrets.impl.VaultSecretProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.ClientProxy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.stubbing.Answer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestSecretStore}. Mocks the {@link ISecretProvider} and
 * {@link SecretResolver} to verify HTTP status codes, validation, and error
 * handling for all REST endpoints.
 */
class RestSecretStoreTest {

    private ISecretProvider secretProvider;
    private SecretResolver secretResolver;
    private VaultGrantImpactAnalyzer grantImpactAnalyzer;
    private RestSecretStore rest;

    @BeforeEach
    void setUp() throws Exception {
        secretProvider = mock(ISecretProvider.class);
        when(secretProvider.store(any(), any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(null, null));
        secretResolver = mock(SecretResolver.class);
        grantImpactAnalyzer = mock(VaultGrantImpactAnalyzer.class);
        when(secretProvider.isAvailable()).thenReturn(true);
        when(grantImpactAnalyzer.agentsLosingAccess(any(), any()))
                .thenReturn(new VaultGrantImpactAnalyzer.GrantImpact(List.of(), true));
        when(grantImpactAnalyzer.checkCreate(any(), any(), any(), any())).thenReturn(new VaultGrantImpactAnalyzer.CreateCheck(false, null));
        rest = new RestSecretStore(secretProvider, secretResolver, grantImpactAnalyzer);
    }

    // ─── storeSecret ───

    @Test
    void storeSecret_creates201WhenNew() throws Exception {
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.storeSecret("default", "myKey",
                new IRestSecretStore.SecretRequest("secret123", "desc", List.of("*"), List.of("api.example.com")));

        assertEquals(201, resp.getStatus());
        verify(secretProvider).store(any(SecretReference.class), eq("secret123"), eq("desc"), eq(List.of("*")), eq(List.of("api.example.com")));
    }

    @Test
    void storeSecret_invalidatesCacheOnNewCreation() throws Exception {
        // Bug regression: invalidateCache must fire on NEW creation, not just updates.
        // A model may have been cached with a failed (passthrough) vault reference,
        // so creating the secret must evict that stale cache entry.
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        rest.storeSecret("default", "myKey", new IRestSecretStore.SecretRequest("secret123", null, List.of("*"), List.of("*")));

        verify(secretResolver).invalidateCache(any(SecretReference.class));
    }

    @Test
    void storeSecret_returns200WhenUpdating() throws Exception {
        var stored = new SecretMetadata("default", "myKey", Instant.now(), null, null, "cs", null, null);
        when(secretProvider.getStoredMetadata(any())).thenReturn(stored);
        when(secretProvider.store(any(), any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(stored, stored));

        Response resp = rest.storeSecret("default", "myKey", new IRestSecretStore.SecretRequest("newVal", null, null));

        assertEquals(200, resp.getStatus());
        verify(secretResolver).invalidateCache(any(SecretReference.class));
    }

    @Test
    void storeSecret_returns400WhenValueEmpty() {
        Response resp = rest.storeSecret("default", "myKey", new IRestSecretStore.SecretRequest("", null, null));
        assertEquals(400, resp.getStatus());
    }

    @Test
    void storeSecret_returns400WhenBodyNull() {
        Response resp = rest.storeSecret("default", "myKey", null);
        assertEquals(400, resp.getStatus());
    }

    @Test
    void storeSecret_returns400ForTheReservedAutoVaultShape() throws Exception {
        // GDPR erasure deletes a user's auto-vaulted slots by name — a manual key in
        // that shape would be erased with them.
        String reserved = AutoVaultedSecrets.newSlotName("agent", "user-1", "apiKey");

        Response resp = rest.storeSecret("default", reserved, new IRestSecretStore.SecretRequest("val", null, null));

        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).store(any(), any(), any(), any(), any());
    }

    @Test
    void storeSecret_returns400WhenKeyNameInvalid() {
        Response resp = rest.storeSecret("default", "../etc/passwd", new IRestSecretStore.SecretRequest("val", null, null));
        assertEquals(400, resp.getStatus());
    }

    @Test
    void storeSecret_returns503WhenVaultUnavailable() {
        when(secretProvider.isAvailable()).thenReturn(false);
        Response resp = rest.storeSecret("default", "key", new IRestSecretStore.SecretRequest("val", null, null));
        assertEquals(503, resp.getStatus());
    }

    // ─── updateGrant ───

    /** Metadata for an existing secret granted to {@code allowedAgents}. */
    private static SecretMetadata existing(List<String> allowedAgents) {
        return new SecretMetadata("default", "llm-api-key", Instant.parse("2024-01-01T00:00:00Z"), null, null, "checksum-abc",
                "LLM provider key", allowedAgents);
    }

    /**
     * Makes the provider behave like a real one: the secret exists, and an update
     * echoes back the grant it was given.
     */
    @SuppressWarnings("unchecked")
    private void givenSecretGrantedTo(List<String> allowedAgents) throws Exception {
        SecretMetadata before = existing(allowedAgents);
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(before);
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any())).thenAnswer(invocation -> {
            List<String> grant = invocation.getArgument(1);
            String description = invocation.getArgument(2);
            return new ISecretProvider.GrantWrite(before, new SecretMetadata(before.tenantId(), before.keyName(), before.createdAt(),
                    before.lastAccessedAt(), before.lastRotatedAt(), before.checksum(), description != null ? description : before.description(),
                    grant));
        });
    }

    @Test
    void updateGrant_widensWithoutAValue() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne", "agentTwo", "agentThree"), null));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentOne", "agentTwo", "agentThree")), isNull());
        // The whole point: nothing on this path can write a value.
        verify(secretProvider, never()).store(any(), any(), any(), any(), any());

        Map<String, Object> body = entityOf(resp);
        assertEquals(List.of("agentOne", "agentTwo", "agentThree"), body.get("allowedAgents"));
        assertEquals(List.of("agentOne", "agentTwo"), body.get("previousAllowedAgents"));
        assertEquals(Boolean.FALSE, body.get("grantsAllAgents"));
        assertFalse(body.containsKey("warning"));
    }

    @Test
    @DisplayName("saving the agent list confirms nothing the request did not carry, and says what is still open")
    void updateGrant_doesNotConfirmTheListItDidNotSend() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        when(secretProvider.isGrantUnverified(any(SecretReference.class))).thenReturn(true);

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null));

        assertEquals(200, resp.getStatus());
        verify(secretProvider, never()).acceptStoredGrants(any(), any());
        verify(secretProvider, never()).updateAllowedHosts(any(), any());
        Map<String, Object> body = entityOf(resp);
        assertEquals(Boolean.TRUE, body.get("grantUnverified"));
        assertTrue(String.valueOf(body.get("grantUnverifiedNote")).contains("/grant/accept"), String.valueOf(body));
    }

    @Test
    @DisplayName("a grant save on a verified secret carries no such mark")
    void updateGrant_noMarkWhenVerified() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Map<String, Object> body = entityOf(rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null)));

        assertFalse(body.containsKey("grantUnverified"));
        assertFalse(body.containsKey("grantUnverifiedNote"));
    }

    /** A {@code updateSendAsData} that answers like the vault. */
    private void givenSendAsData(boolean stored) throws Exception {
        when(secretProvider.updateSendAsData(any(), anyBoolean())).thenAnswer(invocation -> {
            boolean allowed = invocation.getArgument(1);
            return new ISecretProvider.GrantWrite(withSendAsData(stored), withSendAsData(allowed));
        });
    }

    private static SecretMetadata withSendAsData(boolean sendAsData) {
        return new SecretMetadata("default", "llm-api-key", Instant.parse("2024-01-01T00:00:00Z"), null, null, null, "", List.of("agentOne"),
                List.of("api.example.com"), sendAsData);
    }

    private static IRestSecretStore.GrantRequest sendAsData(Boolean allowed) {
        return new IRestSecretStore.GrantRequest(List.of("agentOne"), null, null, List.of("api.example.com"), null, allowed);
    }

    @Test
    @DisplayName("the permission to be sent as data is given last and withdrawn first, and only when the request says so")
    void updateGrant_sendAsData() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        when(secretProvider.updateAllowedHosts(any(), any()))
                .thenReturn(new ISecretProvider.GrantWrite(withSendAsData(false), withSendAsData(false)));
        givenSendAsData(false);

        assertEquals(Boolean.FALSE, entityOf(rest.updateGrant("default", "llm-api-key", false, sendAsData(null))).get("sendAsData"));
        verify(secretProvider, never()).updateSendAsData(any(), anyBoolean());

        assertEquals(Boolean.TRUE, entityOf(rest.updateGrant("default", "llm-api-key", true, sendAsData(true))).get("sendAsData"));
        verify(secretProvider, never()).updateSendAsData(any(), anyBoolean());

        clearInvocations(secretProvider);
        assertEquals(Boolean.TRUE, entityOf(rest.updateGrant("default", "llm-api-key", false, sendAsData(true))).get("sendAsData"));
        var given = inOrder(secretProvider);
        given.verify(secretProvider).updateGrant(any(SecretReference.class), any(), any());
        given.verify(secretProvider).updateSendAsData(any(), eq(true));

        givenSendAsData(true);
        clearInvocations(secretProvider);
        assertEquals(Boolean.FALSE, entityOf(rest.updateGrant("default", "llm-api-key", false, sendAsData(false))).get("sendAsData"));
        var withdrawn = inOrder(secretProvider);
        withdrawn.verify(secretProvider).updateSendAsData(any(), eq(false));
        withdrawn.verify(secretProvider).updateAllowedHosts(any(), any());
    }

    @Test
    @DisplayName("a withdrawn permission is reported when a later write of the same edit fails")
    void updateGrant_withdrawnThenFails() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        givenSendAsData(true);
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any())).thenThrow(new ISecretProvider.SecretProviderException("down"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null, null, null, null, false));

        assertEquals(500, resp.getStatus());
        assertEquals(Boolean.TRUE, entityOf(resp).get("sendAsDataWithdrawn"));
    }

    @Test
    @DisplayName("when only the permission could not be written, the answer says the grant is stored")
    void updateGrant_sendAsDataFails() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        when(secretProvider.updateSendAsData(any(), anyBoolean())).thenThrow(new ISecretProvider.SecretProviderException("down"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null, null, null, null, true));

        assertEquals(200, resp.getStatus());
        assertEquals(Boolean.FALSE, entityOf(resp).get("sendAsData"));
        assertTrue(String.valueOf(entityOf(resp).get("warning")).contains("sendAsData could not be set"));
    }

    @Test
    @DisplayName("pinning a secret to hosts names the httpcalls that send it as data and are refused from then on")
    void updateGrant_namesCallsCutOff() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        var pinned = withSendAsData(false);
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(new ISecretProvider.GrantWrite(existing(List.of("agentOne")), pinned));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any())).thenReturn(new ISecretProvider.GrantWrite(pinned, pinned));
        givenSendAsData(false);
        rest.apiCallPlacementGuard = mock(ApiCallVaultPlacementGuard.class);
        when(rest.apiCallPlacementGuard.callsPlacing(any()))
                .thenReturn(new ApiCallVaultPlacementGuard.PlacingCalls(List.of("eddi://x call 'login' in the request body"), true));

        for (boolean dryRun : new boolean[]{true, false}) {
            Map<String, Object> body = entityOf(rest.updateGrant("default", "llm-api-key", dryRun, sendAsData(null)));
            assertEquals(List.of("eddi://x call 'login' in the request body"), body.get("configurationsSendingAsData"));
            assertTrue(String.valueOf(body.get("warning")).contains(dryRun ? "would be refused" : "are now refused"), String.valueOf(body));
        }

        // Allowed in the same request, or restricted already: nothing is cut off.
        assertFalse(entityOf(rest.updateGrant("default", "llm-api-key", false, sendAsData(true))).containsKey("configurationsSendingAsData"));
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(pinned);
        assertFalse(entityOf(rest.updateGrant("default", "llm-api-key", false, sendAsData(null))).containsKey("configurationsSendingAsData"));

        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(existing(List.of("agentOne")));
        when(rest.apiCallPlacementGuard.callsPlacing(any())).thenThrow(new IllegalStateException("down"));
        Response stored = rest.updateGrant("default", "llm-api-key", false, sendAsData(null));
        assertEquals(200, stored.getStatus());
        assertEquals(Boolean.FALSE, entityOf(stored).get("configurationsSendingAsDataComplete"));
    }

    @Test
    @DisplayName("a stale grant edit does not touch the permission")
    void updateGrant_staleKeepsSendAsData() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("*"), null, List.of("agentTwo"), null, null, false));

        assertEquals(409, resp.getStatus());
        verify(secretProvider, never()).updateSendAsData(any(), anyBoolean());
    }

    @Test
    @DisplayName("a create may give the permission with the value; when that second write fails the answer says so")
    void storeSecret_sendAsData() throws Exception {
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("new"));
        givenSendAsData(false);
        var request = new IRestSecretStore.SecretRequest("value", "", List.of("*"), List.of("api.example.com"), true);

        assertEquals(201, rest.storeSecret("default", "llm-api-key", request).getStatus());
        verify(secretProvider).updateSendAsData(any(), eq(true));

        when(secretProvider.updateSendAsData(any(), anyBoolean())).thenThrow(new ISecretProvider.SecretProviderException("down"));
        Response partial = rest.storeSecret("default", "llm-api-key", request);
        assertEquals(201, partial.getStatus());
        assertTrue(String.valueOf(entityOf(partial).get("warning")).contains("sendAsData could not be set"));
    }

    @Test
    @DisplayName("a withdrawal that was written is reported when the new value could not be stored")
    void storeSecret_withdrawalSurvivesAFailedStore() throws Exception {
        givenSendAsData(true);
        when(secretProvider.getStoredMetadata(any())).thenReturn(withSendAsData(true));
        when(secretProvider.store(any(), any(), any(), any(), any())).thenThrow(new ISecretProvider.SecretProviderException("down"));

        Response failed = rest.storeSecret("default", "llm-api-key",
                new IRestSecretStore.SecretRequest("value", "", List.of("*"), List.of("api.example.com"), false));
        assertEquals(500, failed.getStatus());
        assertEquals(Boolean.TRUE, entityOf(failed).get("sendAsDataWithdrawn"));

        Response without = rest.storeSecret("default", "llm-api-key",
                new IRestSecretStore.SecretRequest("value", "", List.of("*"), List.of("api.example.com"), null));
        assertEquals(500, without.getStatus());
        assertFalse(entityOf(without).containsKey("sendAsDataWithdrawn"));
    }

    @Test
    void updateGrant_tightens() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentOne")), isNull());
        assertEquals(List.of("agentOne"), entityOf(resp).get("allowedAgents"));
    }

    @Test
    void updateGrant_setsTheWildcard() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("*"), null));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("*")), isNull());
        assertEquals(Boolean.TRUE, entityOf(resp).get("grantsAllAgents"));
    }

    @Test
    void updateGrant_clearsTheWildcard() throws Exception {
        givenSecretGrantedTo(List.of("*"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne", "agentTwo"), null));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentOne", "agentTwo")), isNull());
        Map<String, Object> body = entityOf(resp);
        assertEquals(Boolean.FALSE, body.get("grantsAllAgents"));
        assertEquals(List.of("*"), body.get("previousAllowedAgents"));
    }

    @Test
    void updateGrant_collapsesAWildcardMixedWithAgentIdsOntoTheWildcardAlone() throws Exception {
        // ["*", "agentOne"] already means "everyone" to VaultGrantChecker. Storing it
        // verbatim would read to the next operator as a narrow grant.
        givenSecretGrantedTo(List.of("agentOne"));

        rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("*", "agentOne"), null));

        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("*")), isNull());
    }

    @Test
    void updateGrant_dropsDuplicatesButKeepsOrder() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentTwo", "agentOne", "agentTwo"), null));

        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentTwo", "agentOne")), isNull());
    }

    @Test
    void updateGrant_replacesTheDescriptionWhenOneIsGiven() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), "LLM provider key (production)"));

        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentOne")), eq("LLM provider key (production)"));
        assertEquals("LLM provider key (production)", entityOf(resp).get("description"));
    }

    @Test
    void updateGrant_returns404WhenTheSecretDoesNotExist() throws Exception {
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.updateGrant("default", "no-such-key", false, new IRestSecretStore.GrantRequest(List.of("*"), null));

        assertEquals(404, resp.getStatus());
        // A grant edit must never conjure a secret: a typo has to fail, not create a
        // valueless entry that later fails to decrypt.
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns404WhenTheSecretIsDeletedMidFlight() throws Exception {
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(existing(List.of("agentOne")));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any()))
                .thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("*"), null));

        assertEquals(404, resp.getStatus());
    }

    @Test
    void updateGrant_returns400WhenAllowedAgentsIsOmitted() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        // storeSecret defaults a missing list to ["*"]. On an EDIT that would silently
        // open a narrowed secret to every agent because a field was left out.
        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(null, "still here"));

        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400OnAnEmptyList() throws Exception {
        // [] means "everyone" everywhere else. On an edit, a client that filtered its
        // list down to nothing must not open the secret with a 200.
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of(), null));

        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400WhenBodyIsNull() throws Exception {
        Response resp = rest.updateGrant("default", "llm-api-key", false, null);
        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400OnABlankEntry() throws Exception {
        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(Arrays.asList("agentOne", "  "), null));
        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400OnAnEntryThatIsNotAnAgentId() throws Exception {
        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("../etc/passwd"), null));
        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400OnAnAbsurdlyLongList() throws Exception {
        List<String> tooMany = IntStream.range(0, 501).mapToObj(i -> "agent" + i).toList();

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(tooMany, null));

        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns400OnAnInvalidKeyName() throws Exception {
        Response resp = rest.updateGrant("default", "../etc/passwd", false, new IRestSecretStore.GrantRequest(List.of("*"), null));
        assertEquals(400, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns503WhenVaultUnavailable() throws Exception {
        when(secretProvider.isAvailable()).thenReturn(false);
        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("*"), null));
        assertEquals(503, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void updateGrant_returns500OnAProviderFailure() throws Exception {
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(existing(List.of("agentOne")));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any()))
                .thenThrow(new ISecretProvider.SecretProviderException("boom"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("*"), null));

        assertEquals(500, resp.getStatus());
    }

    @Test
    void updateGrant_aFailedWriteStillEvictsTheGrant() throws Exception {
        // The write may have committed and only its acknowledgement been lost: a
        // narrowed grant left in this node's cache would keep admitting the removed
        // agent.
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenReturn(existing(List.of("agentOne", "agentTwo")));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any()))
                .thenThrow(new ISecretProvider.SecretProviderException("acknowledgement lost"));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null));

        assertEquals(500, resp.getStatus());
        verify(secretResolver).invalidateGrant(new SecretReference("default", "llm-api-key"));
    }

    @Test
    void updateGrant_aConflictEvictsNothing() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any(), any()))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agentTwo")));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null, List.of("agentOne", "agentTwo")));

        assertEquals(409, resp.getStatus());
        verify(secretResolver, never()).invalidateGrant(any());
        verify(secretResolver, never()).invalidateCache(any());
    }

    @Test
    void updateGrant_invalidatesTheSecretCache() throws Exception {
        // The resolver checks the grant at every resolution against a cached copy
        // (#1179): a grant change must evict it, on every node, or a narrowed grant
        // keeps admitting the removed agent until the TTL. The grant only: the value
        // and the clients built from it are unchanged, and a full invalidation would
        // close every other agent's MCP sessions.
        givenSecretGrantedTo(List.of("agentOne"));

        rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne", "agentTwo"), null));

        verify(secretResolver).invalidateGrant(new SecretReference("default", "llm-api-key"));
        verify(secretResolver, never()).invalidateCache(any());
        verify(secretResolver, never()).invalidateAll();
    }

    @Test
    void updateGrant_dryRunInvalidatesNothing() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Response response = rest.updateGrant("default", "llm-api-key", true,
                new IRestSecretStore.GrantRequest(List.of("agentOne", "agentTwo"), null));

        assertEquals(200, response.getStatus());
        verify(secretResolver, never()).invalidateCache(any());
        verify(secretResolver, never()).invalidateGrant(any());
        verify(secretResolver, never()).invalidateAll();
    }

    @Test
    void updateGrant_warnsAboutDeployedAgentsThatWouldLoseAccess() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(grantImpactAnalyzer.agentsLosingAccess(any(), eq(List.of("agentOne")))).thenReturn(new VaultGrantImpactAnalyzer.GrantImpact(
                List.of(new VaultGrantImpactAnalyzer.AffectedAgent("agentTwo", 3, "production")), true));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null));

        assertEquals(200, resp.getStatus());
        Map<String, Object> body = entityOf(resp);
        assertEquals(List.of(new VaultGrantImpactAnalyzer.AffectedAgent("agentTwo", 3, "production")), body.get("agentsLosingAccess"));
        assertTrue(String.valueOf(body.get("warning")).contains("next deployment"),
                () -> "the warning should say what actually breaks, got: " + body.get("warning"));
    }

    @Test
    void updateGrant_reportsAnIncompleteImpactScanRatherThanAnEmptyOne() throws Exception {
        // "Could not tell" must not arrive looking like "nothing breaks".
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(grantImpactAnalyzer.agentsLosingAccess(any(), any()))
                .thenReturn(new VaultGrantImpactAnalyzer.GrantImpact(List.of(), false));

        Map<String, Object> body = entityOf(
                rest.updateGrant("default", "llm-api-key", true, new IRestSecretStore.GrantRequest(List.of("agentOne"), null)));

        assertEquals(Boolean.FALSE, body.get("agentsLosingAccessComplete"));
        assertTrue(String.valueOf(body.get("warning")).contains("may be short"), () -> "got: " + body.get("warning"));
    }

    @Test
    void updateGrant_marksACompleteImpactScanAsComplete() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));

        Map<String, Object> body = entityOf(
                rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null)));

        assertEquals(Boolean.TRUE, body.get("agentsLosingAccessComplete"));
        assertFalse(body.containsKey("warning"));
    }

    @Test
    void updateGrant_dryRunWritesNothingButStillReportsTheImpact() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(grantImpactAnalyzer.agentsLosingAccess(any(), eq(List.of("agentOne")))).thenReturn(new VaultGrantImpactAnalyzer.GrantImpact(
                List.of(new VaultGrantImpactAnalyzer.AffectedAgent("agentTwo", 3, "production")), true));

        Response resp = rest.updateGrant("default", "llm-api-key", true,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), "would-be description"));

        assertEquals(200, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
        Map<String, Object> body = entityOf(resp);
        assertEquals(Boolean.TRUE, body.get("dryRun"));
        // The projection, not the current state — otherwise the preview shows the
        // operator what they already have.
        assertEquals(List.of("agentOne"), body.get("allowedAgents"));
        assertEquals(List.of("agentOne", "agentTwo"), body.get("previousAllowedAgents"));
        assertEquals("would-be description", body.get("description"));
        assertEquals(1, ((List<?>) body.get("agentsLosingAccess")).size());
    }

    @Test
    void updateGrant_dryRunStill404sForAnUnknownKey() throws Exception {
        when(secretProvider.getStoredMetadata(any(SecretReference.class))).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.updateGrant("default", "no-such-key", true, new IRestSecretStore.GrantRequest(List.of("*"), null));

        assertEquals(404, resp.getStatus());
    }

    @Test
    void updateGrant_reportsTimestampsUnchanged() throws Exception {
        // Echoed into the response so the operator can see for themselves that a
        // grant edit was not a rotation.
        givenSecretGrantedTo(List.of("agentOne"));

        Map<String, Object> body = entityOf(
                rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne", "agentTwo"), null)));

        assertEquals(Instant.parse("2024-01-01T00:00:00Z"), body.get("createdAt"));
        assertNull(body.get("lastRotatedAt"));
    }

    // ─── S6: expectedAllowedAgents precondition ───

    @Test
    void updateGrant_passesThePreconditionToTheProvider() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any(), any()))
                .thenReturn(new ISecretProvider.GrantWrite(existing(List.of("agentOne", "agentTwo")), existing(List.of("agentOne"))));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null, List.of("agentOne", "agentTwo")));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateGrant(any(SecretReference.class), eq(List.of("agentOne")), isNull(), eq(List.of("agentOne", "agentTwo")));
    }

    @Test
    void updateGrant_returns409WithTheCurrentGrantOnAConflict() throws Exception {
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any(), any()))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agentTwo")));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne", "agentThree"), null, List.of("agentOne", "agentTwo")));

        assertEquals(409, resp.getStatus());
        assertEquals(List.of("agentTwo"), entityOf(resp).get("allowedAgents"));
    }

    @Test
    void updateGrant_aConflictAfterTheHostListWasWrittenStillEvictsCachedClients() throws Exception {
        // The host list is written first and stays written when the conditional grant
        // write is refused, so clients built under the wider list must still go.
        givenSecretGrantedTo(List.of("agentOne", "agentTwo"));
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(write(List.of("agentTwo"), List.of("api.openai.com")));
        when(secretProvider.updateGrant(any(SecretReference.class), any(), any(), any()))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agentTwo")));

        Response resp = rest.updateGrant("default", "llm-api-key", false, new IRestSecretStore.GrantRequest(List.of("agentOne"), null,
                List.of("agentOne", "agentTwo"), List.of("api.openai.com")));

        assertEquals(409, resp.getStatus());
        verify(secretProvider).updateAllowedHosts(any(SecretReference.class), any());
        verify(secretResolver).invalidateCache(any(SecretReference.class));
    }

    @Test
    void updateGrant_aStalePreconditionWritesNoHostList() throws Exception {
        // The 409 says nothing was written. With the host list written first, a stale
        // request could still clear or widen where the key may be sent.
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", false,
                new IRestSecretStore.GrantRequest(List.of("agentOne"), null, List.of("agentOne", "agentTwo"), List.of("*")));

        assertEquals(409, resp.getStatus());
        assertEquals(List.of("agentOne"), entityOf(resp).get("allowedAgents"));
        verify(secretProvider, never()).updateAllowedHosts(any(), any());
        verify(secretProvider, never()).updateGrant(any(), any(), any(), any());
    }

    @Test
    void updateGrant_dryRunAnswersAStalePreconditionWith409() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));

        Response resp = rest.updateGrant("default", "llm-api-key", true,
                new IRestSecretStore.GrantRequest(List.of("agentOne", "agentThree"), null, List.of("agentOne", "agentTwo")));

        assertEquals(409, resp.getStatus());
        verify(secretProvider, never()).updateGrant(any(), any(), any(), any());
        verify(secretProvider, never()).updateGrant(any(), any(), any());
    }

    @Test
    void grantRequest_deserializesWithAndWithoutThePrecondition() throws Exception {
        var mapper = new ObjectMapper();

        var withPrecondition = mapper.readValue("{\"allowedAgents\":[\"a\"],\"expectedAllowedAgents\":[\"a\",\"b\"]}",
                IRestSecretStore.GrantRequest.class);
        var without = mapper.readValue("{\"allowedAgents\":[\"a\"],\"description\":\"d\"}", IRestSecretStore.GrantRequest.class);

        assertEquals(List.of("a", "b"), withPrecondition.expectedAllowedAgents());
        assertNull(without.expectedAllowedAgents());
        assertEquals("d", without.description());
    }

    // ─── B1: adopt-master-key ───

    @Test
    void adoptMasterKey_requiresConfirmation() throws Exception {
        Response resp = rest.adoptMasterKey(false);

        assertEquals(400, resp.getStatus());
        assertTrue(String.valueOf(entityOf(resp).get("action")).contains("rotate-kek"));
    }

    @Test
    void adoptMasterKey_reportsTheTenantsNeedingReset() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.adoptCurrentMasterKey()).thenReturn(new VaultSecretProvider.MasterKeyAdoption(List.of("acme"), true, true));
        var vaultRest = new RestSecretStore(vault, secretResolver, grantImpactAnalyzer);

        Response resp = vaultRest.adoptMasterKey(true);

        assertEquals(200, resp.getStatus());
        assertEquals(List.of("acme"), entityOf(resp).get("tenantsNeedingReset"));
        assertEquals(Boolean.TRUE, entityOf(resp).get("systemValuesReset"));
        assertEquals(Boolean.TRUE, entityOf(resp).get("checksumKeyReset"));
        assertEquals(Boolean.FALSE, entityOf(resp).get("grantsNeedConfirmation"));
        assertFalse(String.valueOf(entityOf(resp).get("message")).contains("accept-stored-grants"));
        verify(secretResolver).invalidateAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an adoption that could not confirm every grant says so, and names the call that finishes it")
    void adoptMasterKey_saysWhenGrantsAreStillToBeConfirmed() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.adoptCurrentMasterKey()).thenReturn(new VaultSecretProvider.MasterKeyAdoption(List.of(), false, true, true,
                new ISecretProvider.StoredGrantConfirmations(List.of(TAGGED), List.of(TAGGED), true)));
        var vaultRest = new RestSecretStore(vault, secretResolver, grantImpactAnalyzer);
        vaultRest.grantService = mock(VaultGrantService.class);

        Response resp = vaultRest.adoptMasterKey(true);

        assertEquals(200, resp.getStatus());
        assertEquals(Boolean.TRUE, entityOf(resp).get("grantsNeedConfirmation"));
        assertEquals(Boolean.TRUE, entityOf(resp).get("checksumKeyReset"), "the existing fields are as before");
        assertTrue(String.valueOf(entityOf(resp).get("message")).contains("POST /secretstore/secrets/admin/accept-stored-grants"));
        // The lists as accept-stored-grants returns them, and what else is to be done.
        List<SecretMetadata> accepted = (List<SecretMetadata>) entityOf(resp).get("accepted");
        assertEquals(List.of("api.example.com"), accepted.getFirst().allowedHosts());
        assertNull(accepted.getFirst().checksum());
        assertEquals(1, ((List<SecretMetadata>) entityOf(resp).get("unresolved")).size());
        assertTrue(String.valueOf(entityOf(resp).get("message")).contains("Restart every other EDDI server"));
        verify(vaultRest.grantService).recordConfirmation(eq(TAGGED), any(), eq("adopt-master-key"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entityOf(Response response) {
        return (Map<String, Object>) response.getEntity();
    }

    // ─── deleteSecret ───

    @Test
    void deleteSecret_returns204() throws Exception {
        Response resp = rest.deleteSecret("default", "myKey");
        assertEquals(204, resp.getStatus());
        verify(secretProvider).delete(any(SecretReference.class));
        verify(secretResolver).invalidateCache(any(SecretReference.class));
    }

    @Test
    void deleteSecret_returns404WhenNotFound() throws Exception {
        doThrow(new ISecretProvider.SecretNotFoundException("not found")).when(secretProvider).delete(any(SecretReference.class));
        Response resp = rest.deleteSecret("default", "myKey");
        assertEquals(404, resp.getStatus());
    }

    @Test
    void deleteSecret_returns400WhenInvalidId() {
        Response resp = rest.deleteSecret("default", "key with spaces");
        assertEquals(400, resp.getStatus());
        // Max length 128 chars
        Response resp2 = rest.deleteSecret("default", "a".repeat(200));
        assertEquals(400, resp2.getStatus());
    }

    // ─── getSecretMetadata ───

    @Test
    void getMetadata_returns200WithMetadata() throws Exception {
        Instant now = Instant.now();
        when(secretProvider.getStoredMetadata(any()))
                .thenReturn(new SecretMetadata("default", "apiKey", now, now, null, "cs123", "my key", List.of("*")));

        Response resp = rest.getSecretMetadata("default", "apiKey");
        assertEquals(200, resp.getStatus());
        assertNotNull(resp.getEntity());
    }

    @Test
    void getMetadata_redactsChecksumFromResponse() throws Exception {
        Instant now = Instant.now();
        when(secretProvider.getStoredMetadata(any()))
                .thenReturn(new SecretMetadata("default", "apiKey", now, now, null, "h1:deadbeef", "my key", List.of("*")));

        Response resp = rest.getSecretMetadata("default", "apiKey");
        assertEquals(200, resp.getStatus());
        // The checksum must never cross the API boundary — it is a keyed value an
        // attacker could otherwise test guesses against.
        assertNull(((SecretMetadata) resp.getEntity()).checksum());
    }

    @Test
    @SuppressWarnings("unchecked")
    void listSecrets_redactsChecksumFromEveryRow() throws Exception {
        when(secretProvider.listKeys("default"))
                .thenReturn(List.of(new SecretMetadata("default", "key1", Instant.now(), null, null, "h1:aaa", "d1", List.of("*")),
                        new SecretMetadata("default", "key2", Instant.now(), null, null, "abc123", "d2", List.of("agent1"))));

        Response resp = rest.listSecrets("default");
        assertEquals(200, resp.getStatus());
        List<SecretListing> list = (List<SecretListing>) resp.getEntity();
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(list);
        assertFalse(json.contains("checksum"), "no listed row may carry a checksum: " + json);
        assertFalse(json.contains("h1:aaa"), json);
        assertFalse(json.contains("abc123"), json);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("H1 residual (2026-10-17): the listing marks an open destination and names the configs that reference it")
    void listSecrets_marksUnrestrictedDestinationAndReferences() throws Exception {
        when(secretProvider.listKeys("default")).thenReturn(List.of(
                new SecretMetadata("default", "open", Instant.now(), null, null, null, "d", List.of("*"), null),
                new SecretMetadata("default", "narrow", Instant.now(), null, null, null, "d", List.of("*"), List.of("api.openai.com"))));
        var check = mock(UnrestrictedSecretsCheck.class);
        when(check.referencedBy(new SecretReference("default", "open")))
                .thenReturn(Optional.of(List.of("eddi://ai.labs.llm/llmstore/llms/68a1b2c3d4e5f60718293a4b?version=1")));
        when(check.referencedBy(new SecretReference("default", "narrow"))).thenReturn(Optional.of(List.of()));
        rest.unrestrictedSecretsCheck = check;

        List<SecretListing> list = (List<SecretListing>) rest.listSecrets("default").getEntity();

        assertTrue(list.get(0).unrestrictedDestination());
        assertEquals(List.of("eddi://ai.labs.llm/llmstore/llms/68a1b2c3d4e5f60718293a4b?version=1"), list.get(0).referencedBy());
        assertFalse(list.get(1).unrestrictedDestination());
        assertEquals(List.of(), list.get(1).referencedBy());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the listing marks a secret whose grant awaits confirmation, and only that one")
    void listSecrets_marksAnUnverifiedGrant() throws Exception {
        when(secretProvider.listKeys("default")).thenReturn(List.of(
                new SecretMetadata("default", "changed", Instant.now(), null, null, null, "d", List.of("*"), null),
                new SecretMetadata("default", "fine", Instant.now(), null, null, null, "d", List.of("*"), null)));
        when(secretProvider.unverifiedGrantKeys("default")).thenReturn(Set.of("changed"));

        List<SecretListing> list = (List<SecretListing>) rest.listSecrets("default").getEntity();

        assertEquals(Boolean.TRUE, list.get(0).grantUnverified());
        assertNull(list.get(1).grantUnverified(), "absent, not false: an unmarked row serialises as before");
        assertFalse(new ObjectMapper().findAndRegisterModules().writeValueAsString(list.get(1)).contains("grantUnverified"));
    }

    private static final SecretReference CHANGED_KEY = new SecretReference("default", "changed");
    private static final SecretMetadata TAGGED = new SecretMetadata("default", "changed", Instant.now(), null, null, "h1:x", "d",
            List.of("agent-a"), List.of("api.example.com"));

    private static ISecretProvider.GrantConfirmation outcome(ISecretProvider.GrantAcceptance outcome) {
        return new ISecretProvider.GrantConfirmation(outcome, outcome == ISecretProvider.GrantAcceptance.ACCEPTED ? TAGGED : null);
    }

    @Test
    @DisplayName("each confirmed grant is recorded with the call it came from, also when the follow-up read fails or the bulk call stopped")
    void confirmationsAreRecorded() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED));
        when(secretProvider.getStoredMetadata(CHANGED_KEY)).thenThrow(new ISecretProvider.SecretProviderException("store unreachable"));
        when(secretProvider.acceptStoredGrants(null, null))
                .thenReturn(new ISecretProvider.StoredGrantConfirmations(List.of(TAGGED), List.of(), true));

        rest.acceptStoredGrant("default", "changed", null);
        verify(rest.grantService).recordConfirmation(eq(TAGGED), any(), eq("grant/accept"));
        rest.acceptStoredGrants();
        verify(rest.grantService).recordConfirmation(eq(TAGGED), any(), eq("accept-stored-grants"));
    }

    @Test
    @DisplayName("a grant whose list holds an entry that is not text is answered 409 with the edit that replaces it, and is not recorded")
    void acceptStoredGrant_malformedNamesTheEdit() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.MALFORMED));

        Response resp = rest.acceptStoredGrant("default", "changed", null);

        assertEquals(409, resp.getStatus());
        assertEquals("grantMalformed", entityOf(resp).get("conflict"));
        assertTrue(String.valueOf(entityOf(resp).get("error")).contains("PUT /secretstore/secrets/default/changed/grant"));
        verify(rest.grantService, never()).recordConfirmation(any(), any(), any());
    }

    @Test
    @DisplayName("a stored list with an entry that is not text can be replaced by an edit that names it as it was shown")
    void updateGrant_repairsAListWithANullEntry() throws Exception {
        List<String> stored = Arrays.asList("agent-a", null);
        List<String> storedHosts = Arrays.asList("api.example.com", null);
        givenStoredGrant(stored, storedHosts);
        when(secretProvider.updateGrant(any(), any(), any(), any())).thenReturn(new ISecretProvider.GrantWrite(TAGGED, TAGGED));

        Response resp = rest.updateGrant("default", "changed", false,
                new IRestSecretStore.GrantRequest(List.of("agent-a"), null, stored, List.of("api.example.com"), storedHosts));

        assertEquals(200, resp.getStatus());
        verify(secretProvider).updateAllowedHosts(CHANGED_KEY, List.of("api.example.com"), storedHosts);
        verify(secretProvider).updateGrant(CHANGED_KEY, List.of("agent-a"), null, stored);
    }

    /** A write as the provider tells it, with lists no earlier read showed. */
    private static ISecretProvider.GrantWrite write(List<String> agents, List<String> hosts) {
        return new ISecretProvider.GrantWrite(
                new SecretMetadata("default", "changed", null, null, null, null, null, List.of("agent-x"), List.of("x.example.com")),
                new SecretMetadata("default", "changed", null, null, null, null, null, agents, hosts));
    }

    @Test
    @DisplayName("each write of a grant edit is recorded as that write tells it, also when the eviction fails; a dry run is not")
    void updateGrant_isRecorded() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var hostsWrite = write(List.of("agent-x"), List.of("eu.example.com"));
        var grantWrite = write(List.of("agent-b"), List.of("eu.example.com"));
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(hostsWrite);
        when(secretProvider.updateGrant(any(), any(), any())).thenReturn(grantWrite);
        doThrow(new IllegalStateException("eviction failed")).when(secretResolver).invalidateCache(any());

        rest.updateGrant("default", "changed", true, new IRestSecretStore.GrantRequest(List.of("agent-b"), null));
        verifyNoInteractions(rest.grantService);

        assertThrows(IllegalStateException.class, () -> rest.updateGrant("default", "changed", false,
                new IRestSecretStore.GrantRequest(List.of("agent-b"), null, null, List.of("eu.example.com"), null)));
        verify(rest.grantService).recordGrantEdit(same(hostsWrite), any(), eq("rest"));
        verify(rest.grantService).recordGrantEdit(same(grantWrite), any(), eq("rest"));
        verifyNoMoreInteractions(rest.grantService);
    }

    @Test
    @DisplayName("a host list that was written is recorded whatever becomes of the agent list; a write that failed is recorded as attempted, one that never ran is not")
    void updateGrant_recordsWhatWasWritten() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var hostsWrite = write(List.of("agent-x"), List.of("eu.example.com"));
        var lost = new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true);
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(hostsWrite, hostsWrite, hostsWrite).thenThrow(lost);
        when(secretProvider.updateGrant(any(), any(), any(), any()))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agent-x")))
                .thenThrow(new ISecretProvider.SecretProviderException("read failed"))
                .thenThrow(lost);
        var request = new IRestSecretStore.GrantRequest(List.of("agent-b"), null, List.of("agent-a"), List.of("eu.example.com"), null);

        assertEquals(409, rest.updateGrant("default", "changed", false, request).getStatus());
        assertEquals(500, rest.updateGrant("default", "changed", false, request).getStatus());
        verify(rest.grantService, times(2)).recordGrantEdit(same(hostsWrite), any(), eq("rest"));
        verifyNoMoreInteractions(rest.grantService);

        assertEquals(500, rest.updateGrant("default", "changed", false, request).getStatus());
        verify(rest.grantService, times(3)).recordGrantEdit(same(hostsWrite), any(), eq("rest"));
        verify(rest.grantService).recordAttemptedGrantEdit(eq(CHANGED_KEY), eq(List.of("agent-b")), isNull(), any(), eq("rest"));

        assertEquals(500, rest.updateGrant("default", "changed", false, request).getStatus());
        verify(rest.grantService).recordAttemptedGrantEdit(eq(CHANGED_KEY), isNull(), eq(List.of("eu.example.com")), any(), eq("rest"));
        verifyNoMoreInteractions(rest.grantService);
    }

    @Test
    @DisplayName("storing a secret with lists is recorded by what the write replaced; without lists, or when it replaced nothing, it is not")
    void storeWithLists_isRecorded() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var stored = write(List.of("agent-b"), List.of("x.example.com"));
        when(secretProvider.store(any(), any(), any(), any(), any())).thenReturn(stored);

        rest.storeSecret("default", "changed", new IRestSecretStore.SecretRequest("v", null, null, null));
        verifyNoInteractions(rest.grantService);

        doThrow(new IllegalStateException("eviction failed")).when(secretResolver).invalidateCache(any());
        assertThrows(IllegalStateException.class,
                () -> rest.storeSecret("default", "changed", new IRestSecretStore.SecretRequest("v", null, List.of("agent-b"), null)));
        verify(rest.grantService).recordGrantEdit(same(stored), any(), eq("rest"));

        doThrow(new ISecretProvider.SecretProviderException("read failed"))
                .doThrow(new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true))
                .when(secretProvider).store(any(), any(), any(), any(), any());
        var hostsOnly = new IRestSecretStore.SecretRequest("v", null, null, List.of("eu.example.com"));
        assertEquals(500, rest.storeSecret("default", "changed", hostsOnly).getStatus());
        verifyNoMoreInteractions(rest.grantService);
        assertEquals(500, rest.storeSecret("default", "changed", hostsOnly).getStatus());
        verify(rest.grantService).recordAttemptedGrantEdit(eq(CHANGED_KEY), isNull(), eq(List.of("eu.example.com")), any(), eq("rest"));
        verifyNoMoreInteractions(rest.grantService);
    }

    @Test
    @DisplayName("a store whose outcome is unknown drops the cached copies; a failure before the write does not")
    void store_unknownOutcomeEvicts() throws Exception {
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        doThrow(new ISecretProvider.SecretProviderException("read failed"))
                .doThrow(new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true))
                .when(secretProvider).store(any(), any(), any(), any(), any());
        doThrow(new IllegalStateException("eviction failed")).when(secretResolver).invalidateCache(any());
        var request = new IRestSecretStore.SecretRequest("v", null, List.of("agent-b"), null);

        assertEquals(500, rest.storeSecret("default", "changed", request).getStatus());
        verify(secretResolver, never()).invalidateCache(any());

        assertEquals(500, rest.storeSecret("default", "changed", request).getStatus());
        verify(secretResolver).invalidateCache(CHANGED_KEY);
    }

    @Test
    @DisplayName("a host list whose write has an unknown outcome reaches clients already built; an agent list needs the grant cache only")
    void updateGrant_unknownHostWriteEvictsClients() throws Exception {
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var unknown = new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true);
        when(secretProvider.updateAllowedHosts(any(), any())).thenThrow(unknown);
        when(secretProvider.updateGrant(any(), any(), any())).thenThrow(unknown);
        doThrow(new IllegalStateException("eviction failed")).when(secretResolver).invalidateCache(any());

        assertEquals(500, rest.updateGrant("default", "changed", false,
                new IRestSecretStore.GrantRequest(List.of("agent-b"), null, null, List.of("eu.example.com"), null)).getStatus());
        verify(secretResolver).invalidateCache(CHANGED_KEY);
        verify(secretResolver, never()).invalidateGrant(any());

        assertEquals(500, rest.updateGrant("default", "changed", false, new IRestSecretStore.GrantRequest(List.of("agent-b"), null)).getStatus());
        verify(secretResolver).invalidateGrant(CHANGED_KEY);
        verify(secretResolver, times(1)).invalidateCache(any());
    }

    @Test
    @DisplayName("whether an unknown store is recorded as an attempted edit follows from the write, not from the read before it")
    void store_attemptIsRecordedByWhatTheWriteWas() throws Exception {
        rest.grantService = mock(VaultGrantService.class);
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not there yet"));
        doThrow(new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, false))
                .doThrow(new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true))
                .when(secretProvider).store(any(), any(), any(), any(), any());
        var request = new IRestSecretStore.SecretRequest("v", null, List.of("*"), List.of("*"));

        assertEquals(500, rest.storeSecret("default", "changed", request).getStatus());
        verifyNoInteractions(rest.grantService);
        assertEquals(500, rest.storeSecret("default", "changed", request).getStatus());
        verify(rest.grantService).recordAttemptedGrantEdit(eq(CHANGED_KEY), eq(List.of("*")), any(), any(), eq("rest"));
    }

    @Test
    @DisplayName("a change whose entry the ledger did not take stays a success, and the answer says that the entry is missing")
    void aMissingLedgerEntryIsAWarning() throws Exception {
        VaultGrantService grants = mock(VaultGrantService.class);
        rest.grantService = grants;
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var write = write(List.of("agent-b"), List.of("api.example.com"));
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(write);
        when(secretProvider.updateGrant(any(), any(), any())).thenReturn(write);
        when(secretProvider.store(any(), any(), any(), any(), any())).thenReturn(write);
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED));
        when(secretProvider.acceptStoredGrants(null, null))
                .thenReturn(new ISecretProvider.StoredGrantConfirmations(List.of(TAGGED), List.of()));
        when(grants.grantAgent(any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new VaultGrantService.AppendResult(TAGGED, TAGGED, true, false),
                        new VaultGrantService.AppendResult(TAGGED, TAGGED, true));
        List<Supplier<Response>> calls = List.of(
                () -> rest.updateGrant("default", "changed", false,
                        new IRestSecretStore.GrantRequest(List.of("agent-b"), null, null, List.of("api.example.com"), null)),
                () -> rest.storeSecret("default", "changed", new IRestSecretStore.SecretRequest("v", null, List.of("agent-b"), null)),
                () -> rest.grantAgent("default", "changed", "agent-b", false),
                () -> rest.acceptStoredGrant("default", "changed", null), () -> rest.acceptStoredGrants());

        for (var call : calls) {
            Response lost = call.get(); // The mocked service answers false: not taken.
            assertEquals(200, lost.getStatus());
            assertTrue(String.valueOf(entityOf(lost).get("warning")).contains(VaultGrantService.AUDIT_LOST_WARNING));
        }
        // One of two entries is enough.
        when(grants.recordGrantEdit(any(), any(), any())).thenReturn(false, true);
        assertTrue(entityOf(calls.getFirst().get()).containsKey("warning"));

        when(grants.recordGrantEdit(any(), any(), any())).thenReturn(true);
        when(grants.recordConfirmation(any(), any(), any())).thenReturn(true);
        for (var call : calls) {
            assertFalse(entityOf(call.get()).containsKey("warning"));
        }
    }

    @Test
    @DisplayName("bulk confirmations and an adoption are recorded also when evicting the caches fails")
    void confirmationsAreRecordedThoughEvictionFails() throws Exception {
        doThrow(new IllegalStateException("eviction failed")).when(secretResolver).invalidateAll();
        var confirmed = new ISecretProvider.StoredGrantConfirmations(List.of(TAGGED), List.of());
        rest.grantService = mock(VaultGrantService.class);
        when(secretProvider.acceptStoredGrants(null, null)).thenReturn(confirmed);

        assertThrows(IllegalStateException.class, () -> rest.acceptStoredGrants());
        verify(rest.grantService).recordConfirmation(eq(TAGGED), any(), eq("accept-stored-grants"));

        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.adoptCurrentMasterKey()).thenReturn(new VaultSecretProvider.MasterKeyAdoption(List.of(), false, true, false, confirmed));
        var vaultRest = new RestSecretStore(vault, secretResolver, grantImpactAnalyzer);
        vaultRest.grantService = mock(VaultGrantService.class);

        assertThrows(IllegalStateException.class, () -> vaultRest.adoptMasterKey(true));
        verify(vaultRest.grantService).recordConfirmation(eq(TAGGED), any(), eq("adopt-master-key"));
    }

    @Test
    @DisplayName("cached copies are dropped before the ledger is asked, on every path that changes or confirms a grant")
    void cachesGoBeforeTheLedger() throws Exception {
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var write = write(List.of("agent-b"), List.of("api.example.com"));
        var unknown = new ISecretProvider.WriteOutcomeUnknownException("acknowledgement lost", null, true);
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(write);
        when(secretProvider.updateGrant(any(), any(), any())).thenReturn(write, write).thenThrow(unknown);
        when(secretProvider.store(any(), any(), any(), any(), any())).thenReturn(write).thenThrow(unknown);
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED));
        var confirmed = new ISecretProvider.StoredGrantConfirmations(List.of(TAGGED), List.of());
        when(secretProvider.acceptStoredGrants(null, null)).thenReturn(confirmed);
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.adoptCurrentMasterKey()).thenReturn(new VaultSecretProvider.MasterKeyAdoption(List.of(), false, true, false, confirmed));
        var vaultRest = new RestSecretStore(vault, secretResolver, grantImpactAnalyzer);
        var agents = new IRestSecretStore.GrantRequest(List.of("agent-b"), null);
        var both = new IRestSecretStore.GrantRequest(List.of("agent-b"), null, null, List.of("api.example.com"), null);
        var stored = new IRestSecretStore.SecretRequest("v", null, List.of("agent-b"), null);
        List<Supplier<Response>> calls = List.of(() -> rest.updateGrant("default", "changed", false, both),
                () -> rest.updateGrant("default", "changed", false, agents), () -> rest.updateGrant("default", "changed", false, agents),
                () -> rest.storeSecret("default", "changed", stored), () -> rest.storeSecret("default", "changed", stored),
                () -> rest.acceptStoredGrant("default", "changed", null), () -> rest.acceptStoredGrants(), () -> vaultRest.adoptMasterKey(true));

        for (int i = 0; i < calls.size(); i++) {
            var order = new ArrayList<String>();
            Answer<Object> evicted = invocation -> {
                order.add("evicted");
                return null;
            };
            doAnswer(evicted).when(secretResolver).invalidateCache(any());
            doAnswer(evicted).when(secretResolver).invalidateGrant(any());
            doAnswer(evicted).when(secretResolver).invalidateAll();
            VaultGrantService grants = mock(VaultGrantService.class, invocation -> {
                order.add("ledger");
                return invocation.getMethod().getReturnType() == boolean.class ? true : null;
            });
            rest.grantService = grants;
            vaultRest.grantService = grants;

            calls.get(i).get();

            assertEquals("evicted", order.getFirst(), "call " + i);
            assertTrue(order.contains("ledger"), "call " + i);
        }
    }

    @Test
    @DisplayName("whatever ends an edit after its host list was written, the clients built under the old list are dropped")
    void updateGrant_everyWayOutAfterTheHostListEvicts() throws Exception {
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var request = new IRestSecretStore.GrantRequest(List.of("agent-b"), null, null, List.of("eu.example.com"), null);
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(write(List.of("agent-a"), List.of("eu.example.com")));
        var error = new StackOverflowError("simulated");
        doThrow(new ISecretProvider.SecretNotFoundException("deleted meanwhile"))
                .doThrow(new IllegalStateException("simulated")).doThrow(error)
                .when(secretProvider).updateGrant(any(), any(), any());
        doThrow(new IllegalArgumentException("eviction failed")).when(secretResolver).invalidateCache(any());

        assertEquals(404, rest.updateGrant("default", "changed", false, request).getStatus());
        verify(secretResolver, times(1)).invalidateCache(CHANGED_KEY);
        assertThrows(IllegalStateException.class, () -> rest.updateGrant("default", "changed", false, request));
        verify(secretResolver, times(2)).invalidateCache(CHANGED_KEY);
        assertSame(error, assertThrows(StackOverflowError.class, () -> rest.updateGrant("default", "changed", false, request)));
        verify(secretResolver, times(3)).invalidateCache(CHANGED_KEY);
        assertEquals(1, error.getSuppressed().length);
    }

    @Test
    @DisplayName("an edit that stopped after its host list says so, and passes on that the ledger did not take that entry")
    void updateGrant_saysWhatWasWritten() throws Exception {
        rest.grantService = mock(VaultGrantService.class); // Answers false: not taken.
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        when(secretProvider.updateAllowedHosts(any(), any())).thenReturn(write(List.of("agent-a"), List.of("eu.example.com")));
        when(secretProvider.updateGrant(any(), any(), any(), any()))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agent-x")))
                .thenThrow(new ISecretProvider.SecretProviderException("read failed"))
                .thenThrow(new ISecretProvider.GrantConflictException("changed", List.of("agent-x")));
        var both = new IRestSecretStore.GrantRequest(List.of("agent-b"), null, List.of("agent-a"), List.of("eu.example.com"), null);

        for (int status : new int[]{409, 500}) {
            Response stopped = rest.updateGrant("default", "changed", false, both);
            assertEquals(status, stopped.getStatus());
            assertEquals(true, entityOf(stopped).get("hostsWritten"));
            assertEquals(VaultGrantService.AUDIT_LOST_WARNING, entityOf(stopped).get("warning"));
            assertFalse(String.valueOf(entityOf(stopped).get("action")).contains("Nothing was written"));
        }

        Map<String, Object> agentsOnly = entityOf(rest.updateGrant("default", "changed", false,
                new IRestSecretStore.GrantRequest(List.of("agent-b"), null, List.of("agent-a"))));
        assertEquals(false, agentsOnly.get("hostsWritten"));
        assertTrue(String.valueOf(agentsOnly.get("action")).contains("Nothing was written"));
        assertFalse(agentsOnly.containsKey("warning"));
    }

    private SecretMetadata givenStoredGrant(List<String> agents, List<String> hosts) throws Exception {
        SecretMetadata stored = new SecretMetadata("default", "changed", Instant.now(), null, null, "h1:x", "d", agents, hosts);
        when(secretProvider.getStoredMetadata(CHANGED_KEY)).thenReturn(stored);
        return stored;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("confirming a secret's grant passes on the lists that were shown, answers with the grant, and drops cached values")
    void acceptStoredGrant_confirmsWhatWasShown() throws Exception {
        givenStoredGrant(List.of("agent-a"), List.of("api.example.com"));
        var shown = new ISecretProvider.ShownGrant(List.of("agent-a"), List.of("api.example.com"));
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, shown)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED));

        Response resp = rest.acceptStoredGrant("default", "changed",
                new IRestSecretStore.GrantShown(List.of("agent-a"), List.of("api.example.com")));

        assertEquals(200, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals(true, body.get("accepted"));
        SecretMetadata answered = (SecretMetadata) body.get("secret");
        assertEquals(List.of("api.example.com"), answered.allowedHosts());
        assertNull(answered.checksum(), "the checksum is withheld here as everywhere else");
        // This secret only: what uses another secret keeps its clients and caches.
        verify(secretResolver).invalidateCache(CHANGED_KEY);
        verify(secretResolver, never()).invalidateAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("lists that are no longer the stored ones are answered 409 with the current lists, and nothing is confirmed")
    void acceptStoredGrant_changedSinceShownIsAConflict() throws Exception {
        givenStoredGrant(List.of("agent-a"), null);
        when(secretProvider.acceptStoredGrant(eq(CHANGED_KEY), any())).thenReturn(outcome(ISecretProvider.GrantAcceptance.CHANGED));

        Response resp = rest.acceptStoredGrant("default", "changed",
                new IRestSecretStore.GrantShown(List.of("agent-a"), List.of("api.example.com")));

        assertEquals(409, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals(List.of("agent-a"), body.get("allowedAgents"));
        assertEquals(List.of(), body.get("allowedHosts"), "the list as it is now: no restriction");
        assertTrue(String.valueOf(body.get("error")).contains("Nothing was confirmed"), String.valueOf(body));
        assertEquals("grantChanged", body.get("conflict"));
        verify(secretResolver, never()).invalidateAll();
        verify(secretResolver, never()).invalidateCache(any());
    }

    @Test
    @DisplayName("cached values are dropped before the grant is read back, and again when a repeat finds it verified already")
    void acceptStoredGrant_invalidatesBeforeTheFollowUpRead() throws Exception {
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED),
                outcome(ISecretProvider.GrantAcceptance.NOTHING_TO_CONFIRM));
        // The confirmation is stored; reading the grant back for the answer fails.
        when(secretProvider.getStoredMetadata(CHANGED_KEY)).thenThrow(new ISecretProvider.SecretProviderException("store unreachable"));

        assertEquals(500, rest.acceptStoredGrant("default", "changed", null).getStatus());

        InOrder first = inOrder(secretProvider, secretResolver);
        first.verify(secretProvider).acceptStoredGrant(CHANGED_KEY, null);
        first.verify(secretResolver).invalidateCache(CHANGED_KEY);
        first.verify(secretProvider).getStoredMetadata(CHANGED_KEY);

        // The administrator repeats the call: nothing is left to confirm, and what
        // was cached before the confirmation still has to go.
        doReturn(new SecretMetadata("default", "changed", Instant.now(), null, null, "h1:x", "d", List.of("*"), null)).when(secretProvider)
                .getStoredMetadata(CHANGED_KEY);
        assertEquals(200, rest.acceptStoredGrant("default", "changed", null).getStatus());
        verify(secretResolver, times(2)).invalidateCache(CHANGED_KEY);
        verify(secretResolver, never()).invalidateAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("without a body the stored grant is confirmed as it is; a verified secret needs nothing; an unknown key is 404")
    void acceptStoredGrant_withoutBodyNothingToConfirmAndNotFound() throws Exception {
        givenStoredGrant(List.of("*"), null);
        when(secretProvider.acceptStoredGrant(CHANGED_KEY, null)).thenReturn(outcome(ISecretProvider.GrantAcceptance.ACCEPTED),
                outcome(ISecretProvider.GrantAcceptance.NOTHING_TO_CONFIRM));

        assertEquals(true, ((Map<String, Object>) rest.acceptStoredGrant("default", "changed", null).getEntity()).get("accepted"));
        Response again = rest.acceptStoredGrant("default", "changed", null);
        assertEquals(200, again.getStatus());
        assertEquals(false, ((Map<String, Object>) again.getEntity()).get("accepted"));

        when(secretProvider.acceptStoredGrant(eq(new SecretReference("default", "typo")), any()))
                .thenThrow(new ISecretProvider.SecretNotFoundException("not found"));
        assertEquals(404, rest.acceptStoredGrant("default", "typo", null).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("when nothing can be confirmed the answer carries what to do, not a bare server error; the listing still works")
    void acceptStoredGrant_saysWhatToDoWhenNothingCanBeChecked() throws Exception {
        String wayBack = "No grant can be confirmed right now. … POST /secretstore/secrets/admin/adopt-master-key?confirm=true …";
        when(secretProvider.acceptStoredGrant(any(), any())).thenThrow(new ISecretProvider.GrantIntegrityException(wayBack));
        when(secretProvider.acceptStoredGrants(null, null)).thenThrow(new ISecretProvider.GrantIntegrityException(wayBack));
        // Told apart from "the lists changed": a client must show this message, not ask
        // for another review.
        assertEquals("tagKeyUnavailable", ((Map<String, Object>) rest.acceptStoredGrant("default", "changed", null).getEntity()).get("conflict"));

        Response one = rest.acceptStoredGrant("default", "changed", null);
        assertEquals(409, one.getStatus());
        assertEquals(wayBack, ((Map<String, Object>) one.getEntity()).get("error"));
        Response all = rest.acceptStoredGrants();
        assertEquals(409, all.getStatus());
        assertEquals(wayBack, ((Map<String, Object>) all.getEntity()).get("error"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("confirming all stored grants returns what was confirmed and, apart from it, what could not be")
    void acceptStoredGrants_returnsConfirmedAndUnresolved() throws Exception {
        when(secretProvider.acceptStoredGrants(null, null)).thenReturn(new ISecretProvider.StoredGrantConfirmations(
                List.of(new SecretMetadata("default", "a", Instant.now(), null, null, "h1:x", "d", List.of("*"), null)),
                List.of(new SecretMetadata("team", "b", Instant.now(), null, null, "h1:y", "d", List.of("agent-1"), List.of("api.example.com")))));

        Response resp = rest.acceptStoredGrants();

        assertEquals(200, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        List<SecretMetadata> accepted = (List<SecretMetadata>) body.get("accepted");
        List<SecretMetadata> unresolved = (List<SecretMetadata>) body.get("unresolved");
        assertEquals(List.of("a"), accepted.stream().map(SecretMetadata::keyName).toList());
        assertEquals(List.of("b"), unresolved.stream().map(SecretMetadata::keyName).toList());
        assertTrue(unresolved.stream().allMatch(metadata -> metadata.checksum() == null));
        assertTrue(String.valueOf(body.get("message")).startsWith("1 secret(s) changed while"), String.valueOf(body.get("message")));
        verify(secretResolver).invalidateAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a bulk confirmation that failed part-way answers 500 and still names what it confirmed, and drops cached values")
    void acceptStoredGrants_interruptedStillNamesWhatWasConfirmed() throws Exception {
        when(secretProvider.acceptStoredGrants(null, null)).thenReturn(new ISecretProvider.StoredGrantConfirmations(
                List.of(new SecretMetadata("default", "a", Instant.now(), null, null, "h1:x", "d", List.of("*"), List.of("api.example.com"))),
                List.of(), true));

        Response resp = rest.acceptStoredGrants();

        assertEquals(500, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        List<SecretMetadata> accepted = (List<SecretMetadata>) body.get("accepted");
        assertEquals(List.of("a"), accepted.stream().map(SecretMetadata::keyName).toList());
        assertEquals(List.of("api.example.com"), accepted.getFirst().allowedHosts());
        assertNull(accepted.getFirst().checksum());
        String message = String.valueOf(body.get("message"));
        assertTrue(message.contains("1 stored grant(s) were confirmed") && message.contains("Repeat the call"), message);
        verify(secretResolver).invalidateAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("with nothing unresolved the bulk answer does not claim more than it did")
    void acceptStoredGrants_nothingUnresolved() throws Exception {
        when(secretProvider.acceptStoredGrants(null, null)).thenReturn(new ISecretProvider.StoredGrantConfirmations(List.of(), List.of()));

        Map<String, Object> body = (Map<String, Object>) rest.acceptStoredGrants().getEntity();

        assertEquals(List.of(), body.get("unresolved"));
        assertTrue(String.valueOf(body.get("message")).startsWith("Nothing to confirm"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a host list sent with the list it was loaded as is written on that condition; a stale one is 409 with the current hosts")
    void updateGrant_hostListIsConditionalOnTheListThatWasLoaded() throws Exception {
        givenSecretGrantedTo(List.of("agentOne"));
        var request = new IRestSecretStore.GrantRequest(List.of("agentOne"), null, null, List.of("api.example.com"), List.of("api.example.com"));

        assertEquals(200, rest.updateGrant("default", "llm-api-key", false, request).getStatus());
        verify(secretProvider).updateAllowedHosts(any(SecretReference.class), eq(List.of("api.example.com")), eq(List.of("api.example.com")));
        verify(secretProvider, never()).updateAllowedHosts(any(), any());

        when(secretProvider.updateAllowedHosts(any(SecretReference.class), any(), any()))
                .thenThrow(new ISecretProvider.HostsConflictException("changed", List.of("eu.example.com")));
        Response stale = rest.updateGrant("default", "llm-api-key", false, request);

        assertEquals(409, stale.getStatus());
        Map<String, Object> body = (Map<String, Object>) stale.getEntity();
        assertEquals(List.of("eu.example.com"), body.get("allowedHosts"));
        assertEquals("allowedHosts", body.get("conflict"));
        assertFalse(body.containsKey("allowedAgents"), "a client reads allowedAgents as a moved agent grant");
        // Once, by the first request: the refused one wrote no agent grant either.
        verify(secretProvider, times(1)).updateGrant(any(), any(), any());
    }

    @Test
    @DisplayName("an administrator can look at a secret whose grant is not believed: the single read is the stored one")
    void getMetadata_readsTheStoredGrant() throws Exception {
        when(secretProvider.getStoredMetadata(any()))
                .thenReturn(new SecretMetadata("default", "changed", Instant.now(), null, null, "cs", "d", List.of("*"), null));

        assertEquals(200, rest.getSecretMetadata("default", "changed").getStatus());
        verify(secretProvider, never()).getMetadata(any());
    }

    @Test
    void getMetadata_returns404WhenNotFound() throws Exception {
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));
        Response resp = rest.getSecretMetadata("default", "missing");
        assertEquals(404, resp.getStatus());
    }

    // ─── listSecrets ───

    @Test
    @SuppressWarnings("unchecked")
    void listSecrets_returnsListForTenant() throws Exception {
        when(secretProvider.listKeys("default"))
                .thenReturn(List.of(new SecretMetadata("default", "key1", Instant.now(), null, null, "cs1", "desc1", List.of("*")),
                        new SecretMetadata("default", "key2", Instant.now(), null, null, "cs2", "desc2", List.of("agent1"))));

        Response resp = rest.listSecrets("default");
        assertEquals(200, resp.getStatus());
        List<SecretListing> list = (List<SecretListing>) resp.getEntity();
        assertEquals(2, list.size());
        assertNull(list.get(0).referencedBy(), "no scan has run in a unit test");
    }

    @Test
    void listSecrets_returns400ForInvalidTenantId() {
        Response resp = rest.listSecrets("../bad");
        assertEquals(400, resp.getStatus());
    }

    // ─── healthCheck ───

    @Test
    @SuppressWarnings("unchecked")
    void healthCheck_returns200WhenUp() {
        Response resp = rest.healthCheck();
        assertEquals(200, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals("UP", body.get("status"));
    }

    @Test
    void healthCheck_returns503WhenDown() {
        when(secretProvider.isAvailable()).thenReturn(false);
        Response resp = rest.healthCheck();
        assertEquals(503, resp.getStatus());
    }

    /**
     * Under ArC the injected {@code @ApplicationScoped} provider is a client proxy,
     * so {@code getClass().getSimpleName()} on it answered
     * {@code VaultSecretProvider_ClientProxy} instead of the documented
     * {@code VaultSecretProvider}. The health body has to name the bean behind the
     * proxy.
     */
    @Test
    @SuppressWarnings("unchecked")
    void healthCheck_namesTheProviderBehindTheClientProxy() {
        VaultSecretProvider real = mock(VaultSecretProvider.class);
        ISecretProvider proxy = mock(ISecretProvider.class, withSettings().extraInterfaces(ClientProxy.class));
        when(proxy.isAvailable()).thenReturn(true);
        when(((ClientProxy) proxy).arc_contextualInstance()).thenReturn(real);

        Response resp = new RestSecretStore(proxy, secretResolver, grantImpactAnalyzer).healthCheck();

        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals("VaultSecretProvider", body.get("provider"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void healthCheck_namesAnUnproxiedProviderByItsOwnClass() {
        VaultSecretProvider real = mock(VaultSecretProvider.class);
        when(real.isAvailable()).thenReturn(true);

        Response resp = new RestSecretStore(real, secretResolver, grantImpactAnalyzer).healthCheck();

        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals("VaultSecretProvider", body.get("provider"));
    }

    // ─── rotateDek ───

    @Test
    @SuppressWarnings("unchecked")
    void rotateDek_returns200WithCount() throws Exception {
        when(secretProvider.rotateDek("default")).thenReturn(3);

        Response resp = rest.rotateDek("default");
        assertEquals(200, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals(3, body.get("secretsReEncrypted"));
        verify(secretResolver).invalidateAll();
    }

    @Test
    void rotateDek_returns400ForInvalidTenantId() {
        Response resp = rest.rotateDek("../bad");
        assertEquals(400, resp.getStatus());
    }

    @Test
    void rotateDek_returns500OnFailure() throws Exception {
        when(secretProvider.rotateDek("default")).thenThrow(new ISecretProvider.SecretProviderException("No DEK found"));
        Response resp = rest.rotateDek("default");
        assertEquals(500, resp.getStatus());
    }

    @Test
    void rotateDek_returns503WhenVaultUnavailable() {
        when(secretProvider.isAvailable()).thenReturn(false);
        Response resp = rest.rotateDek("default");
        assertEquals(503, resp.getStatus());
    }

    // ─── rotateKek ───

    @Test
    void rotateKek_returns400WhenBodyNull() {
        Response resp = rest.rotateKek(null);
        assertEquals(400, resp.getStatus());
    }

    @Test
    void rotateKek_returns400WhenKeysEmpty() {
        Response resp = rest.rotateKek(new IRestSecretStore.KekRotationRequest("", "newkey"));
        assertEquals(400, resp.getStatus());
    }

    @Test
    void rotateKek_returns400WhenNewKeyTooShort() {
        Response resp = rest.rotateKek(new IRestSecretStore.KekRotationRequest("oldkey", "short"));
        assertEquals(400, resp.getStatus());
    }

    // ─── reference format ───

    @Test
    @SuppressWarnings("unchecked")
    void storeSecret_returnsShortFormRefForDefaultTenant() throws Exception {
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.storeSecret("default", "openaiKey",
                new IRestSecretStore.SecretRequest("sk-xxx", "OpenAI key", List.of("*"), List.of("api.openai.com")));

        assertEquals(201, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals("${vault:openaiKey}", body.get("reference"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void storeSecret_returnsFullFormRefForCustomTenant() throws Exception {
        when(secretProvider.getStoredMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("not found"));

        Response resp = rest.storeSecret("acme-corp", "dbPassword", new IRestSecretStore.SecretRequest("pass123", null, List.of("*"), List.of("*")));

        assertEquals(201, resp.getStatus());
        Map<String, Object> body = (Map<String, Object>) resp.getEntity();
        assertEquals("${vault:acme-corp/dbPassword}", body.get("reference"));
    }

    // ─── storeSecret — error paths ───

    @Nested
    @DisplayName("storeSecret error paths")
    class StoreSecretErrors {

        @Test
        @DisplayName("should return 500 when store throws SecretProviderException")
        void returns500OnProviderException() throws Exception {
            when(secretProvider.getStoredMetadata(any()))
                    .thenThrow(new ISecretProvider.SecretNotFoundException("not found"));
            doThrow(new ISecretProvider.SecretProviderException("IO error"))
                    .when(secretProvider).store(any(), any(), any(), any(), any());

            Response resp = rest.storeSecret("default", "myKey",
                    new IRestSecretStore.SecretRequest("secret123", "desc", List.of("*"), List.of("*")));

            assertEquals(500, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 when tenantId is null")
        void returns400ForNullTenantId() {
            Response resp = rest.storeSecret(null, "key",
                    new IRestSecretStore.SecretRequest("val", null, null));
            assertEquals(400, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 when value is null in body")
        void returns400ForNullValue() {
            Response resp = rest.storeSecret("default", "key",
                    new IRestSecretStore.SecretRequest(null, null, null));
            assertEquals(400, resp.getStatus());
        }
    }

    // ─── deleteSecret — additional error paths ───

    @Nested
    @DisplayName("deleteSecret additional paths")
    class DeleteSecretAdditional {

        @Test
        @DisplayName("should return 503 when vault is unavailable")
        void returns503WhenUnavailable() {
            when(secretProvider.isAvailable()).thenReturn(false);
            Response resp = rest.deleteSecret("default", "myKey");
            assertEquals(503, resp.getStatus());
        }

        @Test
        @DisplayName("should return 500 when delete throws SecretProviderException")
        void returns500OnProviderException() throws Exception {
            doThrow(new ISecretProvider.SecretProviderException("IO error"))
                    .when(secretProvider).delete(any());

            Response resp = rest.deleteSecret("default", "myKey");
            assertEquals(500, resp.getStatus());
        }
    }

    // ─── getSecretMetadata — additional paths ───

    @Nested
    @DisplayName("getSecretMetadata additional paths")
    class GetMetadataAdditional {

        @Test
        @DisplayName("should return 503 when vault is unavailable")
        void returns503WhenUnavailable() {
            when(secretProvider.isAvailable()).thenReturn(false);
            Response resp = rest.getSecretMetadata("default", "myKey");
            assertEquals(503, resp.getStatus());
        }

        @Test
        @DisplayName("should return 500 when getMetadata throws SecretProviderException")
        void returns500OnProviderException() throws Exception {
            when(secretProvider.getStoredMetadata(any()))
                    .thenThrow(new ISecretProvider.SecretProviderException("corrupt data"));

            Response resp = rest.getSecretMetadata("default", "myKey");
            assertEquals(500, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 for invalid tenantId")
        void returns400ForInvalidTenantId() {
            Response resp = rest.getSecretMetadata("../evil", "myKey");
            assertEquals(400, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 for invalid keyName")
        void returns400ForInvalidKeyName() {
            Response resp = rest.getSecretMetadata("default", "key with spaces");
            assertEquals(400, resp.getStatus());
        }
    }

    // ─── listSecrets — additional paths ───

    @Nested
    @DisplayName("listSecrets additional paths")
    class ListSecretsAdditional {

        @Test
        @DisplayName("should return 503 when vault is unavailable")
        void returns503WhenUnavailable() {
            when(secretProvider.isAvailable()).thenReturn(false);
            Response resp = rest.listSecrets("default");
            assertEquals(503, resp.getStatus());
        }

        @Test
        @DisplayName("should return 500 when listKeys throws SecretProviderException")
        void returns500OnProviderException() throws Exception {
            when(secretProvider.listKeys("default"))
                    .thenThrow(new ISecretProvider.SecretProviderException("DB error"));

            Response resp = rest.listSecrets("default");
            assertEquals(500, resp.getStatus());
        }
    }

    // ─── rotateKek — additional paths ───

    @Nested
    @DisplayName("rotateKek additional paths")
    class RotateKekAdditional {

        @Test
        @DisplayName("should return 503 when vault is unavailable")
        void returns503WhenUnavailable() {
            when(secretProvider.isAvailable()).thenReturn(false);
            Response resp = rest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("oldkey123", "test-new-master-key"));
            assertEquals(503, resp.getStatus());
        }

        @Test
        @DisplayName("should return 500 when provider is not VaultSecretProvider")
        void returns500WhenNotVaultProvider() {
            // Default mock is ISecretProvider (not VaultSecretProvider)
            Response resp = rest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("oldkey123", "test-new-master-key"));
            assertEquals(500, resp.getStatus());
        }

        @Test
        @DisplayName("should return 200 on successful KEK rotation with VaultSecretProvider")
        @SuppressWarnings("unchecked")
        void returns200OnSuccess() throws Exception {
            var vaultProvider = mock(VaultSecretProvider.class);
            when(vaultProvider.isAvailable()).thenReturn(true);
            when(vaultProvider.rotateKek("oldkey123", "test-new-master-key")).thenReturn(5);
            var vaultRest = new RestSecretStore(vaultProvider, secretResolver, grantImpactAnalyzer);

            Response resp = vaultRest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("oldkey123", "test-new-master-key"));

            assertEquals(200, resp.getStatus());
            Map<String, Object> body = (Map<String, Object>) resp.getEntity();
            assertEquals(5, body.get("deksReEncrypted"));
            verify(secretResolver).invalidateAll();
        }

        @Test
        @DisplayName("should return 500 when VaultSecretProvider.rotateKek throws")
        void returns500OnRotateKekFailure() throws Exception {
            var vaultProvider = mock(VaultSecretProvider.class);
            when(vaultProvider.isAvailable()).thenReturn(true);
            when(vaultProvider.rotateKek(any(), any()))
                    .thenThrow(new ISecretProvider.SecretProviderException("Key derivation failed"));
            var vaultRest = new RestSecretStore(vaultProvider, secretResolver, grantImpactAnalyzer);

            Response resp = vaultRest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("oldkey123", "test-new-master-key"));

            assertEquals(500, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 when newMasterKey is null")
        void returns400WhenNewKeyNull() {
            Response resp = rest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("oldkey123", null));
            assertEquals(400, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 when oldMasterKey is blank")
        void returns400WhenOldKeyBlank() {
            Response resp = rest.rotateKek(
                    new IRestSecretStore.KekRotationRequest("   ", "test-new-master-key"));
            assertEquals(400, resp.getStatus());
        }
    }

    // ─── resetTenant ───

    @Nested
    @DisplayName("resetTenant")
    class ResetTenantTests {

        @Test
        @DisplayName("should return 200 with secretsDeleted count on success")
        @SuppressWarnings("unchecked")
        void returns200OnSuccess() throws Exception {
            when(secretProvider.resetTenant("default")).thenReturn(3);

            Response resp = rest.resetTenant("default", true);

            assertEquals(200, resp.getStatus());
            Map<String, Object> body = (Map<String, Object>) resp.getEntity();
            assertEquals(3, body.get("secretsDeleted"));
            assertNotNull(body.get("message"));
            assertEquals("default", body.get("tenantId"));
        }

        @Test
        @DisplayName("should return 503 when vault is unavailable")
        void returns503WhenUnavailable() {
            when(secretProvider.isAvailable()).thenReturn(false);

            Response resp = rest.resetTenant("default", true);

            assertEquals(503, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 for path-traversal tenantId")
        void returns400ForPathTraversalTenantId() {
            Response resp = rest.resetTenant("../etc/passwd", true);

            assertEquals(400, resp.getStatus());
        }

        @Test
        @DisplayName("should return 400 for blank tenantId")
        void returns400ForBlankTenantId() {
            Response resp = rest.resetTenant(" ", true);

            assertEquals(400, resp.getStatus());
        }

        @Test
        @DisplayName("should return 500 when provider throws SecretProviderException")
        void returns500OnProviderException() throws Exception {
            when(secretProvider.resetTenant("default"))
                    .thenThrow(new ISecretProvider.SecretProviderException("DEK corrupted"));

            Response resp = rest.resetTenant("default", true);

            assertEquals(500, resp.getStatus());
        }

        @Test
        @DisplayName("should invalidate all cached secrets on success")
        void invalidatesCacheOnSuccess() throws Exception {
            when(secretProvider.resetTenant("default")).thenReturn(2);

            rest.resetTenant("default", true);

            verify(secretResolver).invalidateAll();
        }

        @Test
        @DisplayName("L11 (2026-10-17): without confirm=true it is a 400 naming the flag, and nothing is deleted")
        @SuppressWarnings("unchecked")
        void refusesWithoutConfirm() throws Exception {
            Response resp = rest.resetTenant("default", false);

            assertEquals(400, resp.getStatus());
            Map<String, Object> body = (Map<String, Object>) resp.getEntity();
            assertEquals("confirm=true is required", body.get("error"));
            verify(secretProvider, never()).resetTenant(anyString());
            verify(secretResolver, never()).invalidateAll();
        }
    }
}
