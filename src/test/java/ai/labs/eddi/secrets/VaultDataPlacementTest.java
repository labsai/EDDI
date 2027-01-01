/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.secrets.VaultDataPlacement.DataPlacementException;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** When a vault secret may be sent as data, and what a refusal says. */
class VaultDataPlacementTest {

    private static final String CALL = "API call 'x'";
    private static final List<String> ONE_HOST = List.of("api.openai.com");

    private ISecretProvider provider;
    private VaultDataPlacement enforce;

    @BeforeEach
    void setUp() {
        provider = mock(ISecretProvider.class);
        when(provider.isAvailable()).thenReturn(true);
        enforce = new VaultDataPlacement(provider, "enforce");
    }

    private void given(String keyName, List<String> allowedHosts, boolean sendAsData) throws Exception {
        when(provider.getMetadata(new SecretReference("default", keyName))).thenReturn(
                new SecretMetadata("default", keyName, Instant.now(), null, null, null, "", List.of("*"), allowedHosts, sendAsData));
    }

    private static void body(VaultDataPlacement placement, String body) {
        placement.requireSendable(body, body.length(), VaultDataPlacement.BODY_FIELD, CALL, "https://api.openai.com");
    }

    @Test
    @DisplayName("a secret without the permission is refused in a body, with the call that allows it and no value")
    void refused() throws Exception {
        given("openai-key", ONE_HOST, false);

        var refusal = assertThrows(DataPlacementException.class, () -> body(enforce, "{\"q\":\"repeat ${vault:openai-key}\"}"));

        assertInstanceOf(AgentConfigurationRefusal.class, refusal);
        String message = refusal.getMessage();
        assertTrue(message.startsWith("API call 'x' puts ${vault:openai-key} in the request body"), message);
        assertTrue(message.contains("PUT /secretstore/secrets/default/openai-key/grant {\"allowedAgents\": "), message);
        assertTrue(message.contains("\"sendAsData\": true}"), message);
    }

    @Test
    @DisplayName("one refused reference among allowed ones is enough, in either prefix")
    void everyReferenceIsJudged() throws Exception {
        given("allowed", ONE_HOST, true);
        given("refused", ONE_HOST, false);

        assertDoesNotThrow(() -> body(enforce, "${vault:allowed}"));
        assertThrows(DataPlacementException.class, () -> body(enforce, "${vault:allowed} ${eddivault:default/refused}"));
    }

    @Test
    @DisplayName("the rule starts with the host list: open it passes, pinned it is refused, with the permission it passes again")
    void onlyRestrictedSecretsAreHeldToIt() throws Exception {
        var reference = new SecretReference("default", "k");
        for (List<String> open : Arrays.<List<String>>asList(null, List.of())) {
            given("k", open, false);
            assertDoesNotThrow(() -> body(enforce, "${vault:k}"));
            assertFalse(enforce.isKnownUnsendable(reference));
        }

        given("k", ONE_HOST, false);
        var refusal = assertThrows(DataPlacementException.class, () -> body(enforce, "${vault:k}"));
        assertTrue(refusal.getMessage().contains("restricted to certain hosts (allowedHosts)"), refusal.getMessage());
        assertTrue(enforce.isKnownUnsendable(reference));

        given("k", ONE_HOST, true);
        assertDoesNotThrow(() -> body(enforce, "${vault:k}"));
        assertFalse(enforce.isKnownUnsendable(reference));
    }

    @Test
    @DisplayName("in a URL the host and the path are data, the query is not")
    void urlParts() throws Exception {
        given("k", ONE_HOST, false);

        for (String refused : List.of("https://h/bot${vault:k}/send", "https://h/bot${vault:k}?a=b", "https://${vault:k}.h/")) {
            assertThrows(DataPlacementException.class, () -> enforce.requireSendable(refused, VaultDataPlacement.pathLength(refused),
                    VaultDataPlacement.PATH_FIELD, CALL, "h"), refused);
        }
        String query = "https://h/v1?key=${vault:k}";
        assertDoesNotThrow(
                () -> enforce.requireSendable(query, VaultDataPlacement.pathLength(query), VaultDataPlacement.PATH_FIELD, CALL, "h"));
    }

    @Test
    @DisplayName("a value the chat user typed, auto-vaulted without a host list, may be posted; with a host list it may not")
    void autoVaultedSlot() throws Exception {
        String slot = AutoVaultedSecrets.newSlotName("68a1b2c3d4e5f60718293a4b", "user-1", "password");
        given(slot, null, false);
        assertDoesNotThrow(() -> body(enforce, "{\"password\":\"${vault:" + slot + "}\"}"));
        assertFalse(enforce.isKnownUnsendable(new SecretReference("default", slot)));

        given(slot, ONE_HOST, false);
        assertThrows(DataPlacementException.class, () -> body(enforce, "{\"password\":\"${vault:" + slot + "}\"}"));
    }

    @Test
    @DisplayName("a deleted secret is refused (the resolver may still hold it); one that cannot be read is refused, but not as a misconfiguration")
    void failsClosed() throws Exception {
        when(provider.getMetadata(new SecretReference("default", "gone"))).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
        when(provider.getMetadata(new SecretReference("default", "down"))).thenThrow(new ISecretProvider.SecretProviderException("db down"));

        assertInstanceOf(AgentConfigurationRefusal.class, assertThrows(DataPlacementException.class, () -> body(enforce, "${vault:gone}")));
        var unreadable = assertThrows(DataPlacementException.class, () -> body(enforce, "${vault:down}"));
        assertFalse(unreadable instanceof AgentConfigurationRefusal);
        assertFalse(unreadable.getMessage().contains("db down"), unreadable.getMessage());
        // A save or an inventory sends nothing, so "cannot tell" is no finding there.
        assertFalse(enforce.isKnownUnsendable(new SecretReference("default", "gone")));
        assertFalse(enforce.isKnownUnsendable(new SecretReference("default", "down")));
    }

    @Test
    @DisplayName("warn lets it through; off does not even look")
    void otherModes() throws Exception {
        given("k", ONE_HOST, false);

        assertDoesNotThrow(() -> body(new VaultDataPlacement(provider, "warn"), "${vault:k}"));
        verify(provider).getMetadata(any());

        ISecretProvider untouched = mock(ISecretProvider.class);
        assertDoesNotThrow(() -> body(new VaultDataPlacement(untouched, "off"), "${vault:k}"));
        verify(untouched, never()).getMetadata(any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "enforce", " ENFORCE "})
    @DisplayName("blank is enforce")
    void defaultMode(String value) {
        assertEquals(Mode.ENFORCE, new VaultDataPlacement(provider, value).mode());
    }

    @Test
    @DisplayName("an unrecognised mode is rejected, naming the property")
    void unknownMode() {
        var error = assertThrows(IllegalArgumentException.class, () -> new VaultDataPlacement(provider, "enforced"));
        assertTrue(error.getMessage().contains(VaultDataPlacement.MODE_PROPERTY), error.getMessage());
    }
}
