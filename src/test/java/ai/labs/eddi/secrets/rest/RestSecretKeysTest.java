/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.rest.SecretKeyView.State;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RestSecretKeys")
class RestSecretKeysTest {

    private static final String AGENT = "0123456789abcdef01234567";
    private static final String OTHER_AGENT = "fedcba9876543210fedcba98";
    private static final List<String> ALL = List.of("*");
    private static final List<String> HOST = List.of("api.anthropic.com");

    private final ISecretProvider provider = mock(ISecretProvider.class);
    private final ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
    private final WorkspaceSettings settings = mock(WorkspaceSettings.class);
    private final RestSecretKeys rest = new RestSecretKeys(provider, guard, "enforce");

    @BeforeEach
    void setUp() {
        when(provider.isAvailable()).thenReturn(true);
        when(guard.settings()).thenReturn(settings);
    }

    @Test
    @DisplayName("admits administrators and editors, while the store stays admin-only")
    void roles() {
        assertEquals(List.of("eddi-admin", "eddi-editor"), List.of(IRestSecretKeys.class.getAnnotation(RolesAllowed.class).value()));
        assertEquals(List.of("eddi-admin"), List.of(IRestSecretStore.class.getAnnotation(RolesAllowed.class).value()));
    }

    @Test
    @DisplayName("a key open to every agent and limited to hosts is available, the others are locked")
    void states() throws Exception {
        stored(key("restricted", List.of(OTHER_AGENT), HOST), key("open", ALL, HOST), key("anywhere", ALL, List.of()),
                key("legacy", null, null));

        assertEquals(List.of(new SecretKeyView("anywhere", State.NO_HOST_LIMIT, null), new SecretKeyView("legacy", State.NO_HOST_LIMIT, null),
                new SecretKeyView("open", State.AVAILABLE, "note on open"), new SecretKeyView("restricted", State.AGENT_NOT_GRANTED, null)),
                list(null).keys());
        assertFalse(list(null).incomplete());
    }

    @Test
    @DisplayName("a key granted to the asking agent is available, unless it has no host limit")
    void grantedToAgent() throws Exception {
        when(guard.hasAccess(AGENT, AccessLevel.EDIT)).thenReturn(true);
        stored(key("mine", List.of(OTHER_AGENT, AGENT), HOST), key("mine-anywhere", List.of(OTHER_AGENT, AGENT), null));

        assertEquals(List.of(State.AVAILABLE, State.NO_HOST_LIMIT), list(AGENT).keys().stream().map(SecretKeyView::state).toList());
        assertEquals(State.AGENT_NOT_GRANTED, list(null).keys().getFirst().state());
    }

    @Test
    @DisplayName("an agent the caller may not edit counts as no agent")
    void foreignAgent() throws Exception {
        when(guard.hasAccess(AGENT, AccessLevel.EDIT)).thenReturn(false);
        stored(key("theirs", List.of(OTHER_AGENT, AGENT), HOST));

        assertEquals(State.AGENT_NOT_GRANTED, list(AGENT).keys().getFirst().state());
    }

    @Test
    @DisplayName("with workspaces enforced an editor does not learn the names of locked keys")
    void lockedKeysHiddenWhenEnforcing() throws Exception {
        when(settings.isEnforcing()).thenReturn(true);
        stored(key("restricted", List.of(OTHER_AGENT), HOST), key("anywhere", ALL, null), key("open", ALL, HOST));

        assertEquals(List.of("open"), list(null).keys().stream().map(SecretKeyView::keyName).toList());
        assertTrue(list(null).incomplete());

        when(guard.isAdmin()).thenReturn(true);
        assertEquals(3, list(null).keys().size());
        assertFalse(list(null).incomplete());
    }

    @Test
    @DisplayName("secrets users typed into a conversation are never listed, not even to their agent's editor")
    void conversationSecrets() throws Exception {
        when(guard.hasAccess(AGENT, AccessLevel.EDIT)).thenReturn(true);
        stored(key(AutoVaultedSecrets.newSlotName(AGENT, "user-1", "token"), List.of(AGENT), HOST), key(AGENT + ".token", List.of(AGENT), HOST),
                key(AGENT + ".widened", ALL, HOST), key(AutoVaultedSecrets.newSlotName("agent-1", "user-1", "token"), ALL, HOST),
                key("0f8fad5b-d9cb-469f-a165-70867728950e.token", ALL, HOST), key("open", ALL, HOST));

        assertEquals(List.of("open"), list(AGENT).keys().stream().map(SecretKeyView::keyName).toList());
        assertTrue(list(AGENT).incomplete(), "a reference to one of them must not be reported as missing");
    }

    @Test
    @DisplayName("agents' private signing keys are never listed, not even to an administrator or with hosts set")
    void signingKeys() throws Exception {
        when(guard.hasAccess(AGENT, AccessLevel.EDIT)).thenReturn(true);
        when(guard.isAdmin()).thenReturn(true);
        stored(key("agent-signing-key:" + AGENT, List.of(AGENT), HOST), key("agent-signing-key:" + AGENT + ":v1", List.of(AGENT), null));

        assertEquals(List.of(), list(AGENT).keys());
    }

    @Test
    @DisplayName("a key agent setup named after an agent is hidden with workspaces enforced, and its description always")
    void setupKeys() throws Exception {
        String generated = "setup.project-x.1766500000000-0a1b2c3d.apiKey";
        stored(new SecretMetadata("default", generated, Instant.EPOCH, null, null, null, "Auto-vaulted by AgentSetupService for agent: Project X",
                ALL,
                HOST), key("setup.project-x.1766500000000.apiKey", ALL, HOST), key("setup.project-x.1766500000000-0a1b2c3d.apiAuth", ALL, HOST),
                key("setup.shared", ALL, HOST));

        assertTrue(list(null).keys().contains(new SecretKeyView(generated, State.AVAILABLE, null)));

        when(settings.isEnforcing()).thenReturn(true);
        assertEquals(List.of("setup.shared"), list(null).keys().stream().map(SecretKeyView::keyName).toList());
    }

    @Test
    @DisplayName("where grants are not enforced, a grant does not lock a key")
    void grantsNotEnforced() throws Exception {
        stored(key("restricted", List.of(OTHER_AGENT), HOST));
        for (String mode : List.of("warn", "off")) {
            var response = new RestSecretKeys(provider, guard, mode).listKeys(null, null);
            assertEquals(State.AVAILABLE, ((SecretKeyView.Listing) response.getEntity()).keys().getFirst().state(), mode);
        }
    }

    @Test
    @DisplayName("the JSON carries no agents, hosts or checksum, and only the shared tenant is read")
    void nothingElseLeaks() throws Exception {
        stored(key("restricted", List.of(OTHER_AGENT), HOST), key("open", ALL, HOST));

        String json = new ObjectMapper().writeValueAsString(list(null));
        assertFalse(json.contains(OTHER_AGENT), json);
        assertFalse(json.contains("anthropic"), json);
        assertFalse(json.contains("checksum"), json);
        assertFalse(json.contains("note on restricted"), json);
        verify(provider).listKeys("default");
        verify(provider, never()).listKeys("other");
    }

    @Test
    @DisplayName("without a vault the answer is 503, and a failing vault is a 500 without details")
    void failures() throws Exception {
        when(provider.listKeys(any())).thenThrow(new ISecretProvider.SecretProviderException("jdbc:postgresql://db"));
        var failed = rest.listKeys(null, null);
        assertEquals(500, failed.getStatus());
        assertFalse(failed.getEntity().toString().contains("jdbc"));

        when(provider.isAvailable()).thenReturn(false);
        assertEquals(503, rest.listKeys(null, null).getStatus());
    }

    @Test
    @DisplayName("what one caller was shown is not kept by a cache for the next")
    void notCached() throws Exception {
        stored(key("open", ALL, HOST));

        assertEquals("private, no-store", rest.listKeys(null, null).getHeaderString("Cache-Control"));
    }

    @Test
    @DisplayName("a blank agent id is not looked up")
    void blankAgent() throws Exception {
        stored(key("open", ALL, HOST));
        assertNull(list(" ").keys().stream().filter(k -> k.state() != State.AVAILABLE).findFirst().orElse(null));
        verify(guard, never()).hasAccess(any(), any());
    }

    @Test
    @DisplayName("each usage applies its own checks")
    void usages() throws Exception {
        when(guard.hasAccess(AGENT, AccessLevel.EDIT)).thenReturn(true);
        stored(key("granted", List.of(AGENT), HOST), key("anywhere", List.of(AGENT), null));

        assertEquals(List.of(State.NO_HOST_LIMIT, State.AVAILABLE), states("agent"));
        assertEquals(List.of(State.AGENT_NOT_GRANTED, State.AGENT_NOT_GRANTED), states("knowledge-base"));
        assertEquals(List.of(State.NO_HOST_LIMIT, State.AVAILABLE), states("channel"));
        assertEquals(List.of(State.AVAILABLE, State.AVAILABLE), states("signing"));
        assertEquals(400, rest.listKeys(null, "other").getStatus());
    }

    @Test
    @DisplayName("naming another usage does not reveal a key reserved for someone else's agent")
    void usageDoesNotReveal() throws Exception {
        when(settings.isEnforcing()).thenReturn(true);
        stored(key("reserved", List.of(OTHER_AGENT), HOST), key("webhook-secret", ALL, null));

        for (String usage : List.of("agent", "knowledge-base", "channel")) {
            assertEquals(List.of(), list(null, usage).keys(), usage);
        }
        for (String mode : List.of("warn", "off")) {
            var response = new RestSecretKeys(provider, guard, mode).listKeys(null, "signing");
            assertEquals(List.of("webhook-secret"),
                    ((SecretKeyView.Listing) response.getEntity()).keys().stream().map(SecretKeyView::keyName).toList(), mode);
        }
        assertEquals(List.of("webhook-secret"), list(null, "signing").keys().stream().map(SecretKeyView::keyName).toList());
        assertTrue(list(null).workspacesEnforced());
    }

    private List<State> states(String usage) {
        return list(AGENT, usage).keys().stream().map(SecretKeyView::state).toList();
    }

    private SecretKeyView.Listing list(String agentId) {
        return list(agentId, null);
    }

    private SecretKeyView.Listing list(String agentId, String usage) {
        var response = rest.listKeys(agentId, usage);
        assertEquals(200, response.getStatus());
        return (SecretKeyView.Listing) response.getEntity();
    }

    private void stored(SecretMetadata... secrets) throws Exception {
        when(provider.listKeys("default")).thenReturn(List.of(secrets));
    }

    private static SecretMetadata key(String name, List<String> agents, List<String> hosts) {
        return new SecretMetadata("default", name, Instant.EPOCH, null, null, "checksum", "note on " + name, agents, hosts);
    }
}
