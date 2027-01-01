/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.modules.apicalls.impl.ApiCallVaultPlacementGuard.Placement;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.quarkus.runtime.StartupEvent;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The save-time refusal and the startup inventory of the placement rule. */
class ApiCallVaultPlacementGuardTest {

    private static final String ID = "68a1b2c3d4e5f60718293a4b";
    private static final URI RESOURCE = URI.create("eddi://ai.labs.apicalls/apicallstore/apicalls/" + ID + "?version=3");

    private ISecretProvider secretProvider;
    private IApiCallsStore store;
    private IDocumentDescriptorStore descriptors;
    private GlobalVariableResolver variables;

    @BeforeEach
    void setUp() throws Exception {
        secretProvider = mock(ISecretProvider.class);
        when(secretProvider.isAvailable()).thenReturn(true);
        when(secretProvider.getMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("none"));
        given("strict", false);
        given("sendable", true);
        doReturn(new SecretMetadata("default", "open", Instant.now(), null, null, null, "", List.of("*"))).when(secretProvider)
                .getMetadata(new SecretReference("default", "open"));

        store = mock(IApiCallsStore.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readDescriptors(anyString(), anyString(), anyInt(), any(), anyBoolean())).thenReturn(List.of());
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(RESOURCE);
        when(descriptors.readDescriptors("ai.labs.apicalls", "", 0, IDescriptorStore.NO_LIMIT, false)).thenReturn(List.of(descriptor));
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValueWithin(anyString(), anyInt()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).replace("${vars:indirect}", "${vault:strict}"));
    }

    private void given(String keyName, boolean sendAsData) throws Exception {
        doReturn(new SecretMetadata("default", keyName, Instant.now(), null, null, null, "", List.of("*"),
                List.of("api.example.com"), sendAsData)).when(secretProvider).getMetadata(new SecretReference("default", keyName));
    }

    private ApiCallVaultPlacementGuard guard(String mode) {
        return new ApiCallVaultPlacementGuard(new VaultDataPlacement(secretProvider, mode), secretProvider, descriptors, store, variables);
    }

    private static ApiCallsConfiguration config(String server, String path, String body) {
        var request = new Request();
        request.setPath(path);
        request.setBody(body);
        request.setHeaders(new LinkedHashMap<>(Map.of("Authorization", "Bearer ${vault:strict}")));
        request.setQueryParams(new LinkedHashMap<>(Map.of("key", "${vault:strict}")));
        var call = new ApiCall();
        call.setName("login");
        call.setRequest(request);
        var config = new ApiCallsConfiguration();
        config.setTargetServerUrl(server);
        config.setHttpCalls(List.of(call));
        return config;
    }

    @Test
    @DisplayName("save: a literal reference in body, path or server URL is a 400 naming the call, the field and the fix")
    void saveRefused() {
        var body = assertThrows(BadRequestException.class, () -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:strict}")));
        assertEquals(400, body.getResponse().getStatus());
        assertTrue(body.getMessage().contains("http call 'login' puts ${vault:strict} in the request body"), body.getMessage());
        assertTrue(body.getMessage().contains("/secretstore/secrets/default/strict/grant"), body.getMessage());

        for (var inPath : List.of(config("https://h", "/bot${vault:strict}/send", null), config("https://h/${vault:strict}", "/send", null))) {
            var path = assertThrows(BadRequestException.class, () -> guard("enforce").requireNone(inPath));
            assertTrue(path.getMessage().contains("in the request path"), path.getMessage());
        }
    }

    @Test
    @DisplayName("save: headers, query values, allowed secrets and secrets not stored yet pass")
    void saveAccepted() {
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a?k=${vault:strict}", "{}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:sendable}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:open}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:not-stored-yet}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone("another document"));
    }

    @Test
    @DisplayName("save: warn and off refuse nothing")
    void saveUnderOtherModes() {
        assertDoesNotThrow(() -> guard("warn").requireNone(config("https://h", "/a", "k=${vault:strict}")));
        assertDoesNotThrow(() -> guard("off").requireNone(config("https://h", "/a", "k=${vault:strict}")));
    }

    @Test
    @DisplayName("startup: names the stored configurations whose calls are refused, also through a variable")
    void inventory() throws Exception {
        when(store.read(ID, 3)).thenReturn(config("https://h", "/a", "a=${vars:indirect}&b=${vault:sendable}&c=${vault:open}"));

        var found = guard("enforce").scan();

        var expected = new Placement("login", VaultDataPlacement.BODY_FIELD, new SecretReference("default", "strict"));
        assertEquals(Map.of(RESOURCE.toString(), Set.of(expected)), found);
        String enforced = ApiCallVaultPlacementGuard.warning(found, Mode.ENFORCE);
        assertTrue(enforced.contains(RESOURCE + " call 'login': default/strict in the request body"), enforced);
        assertTrue(enforced.contains("REFUSED"), enforced);
        assertFalse(ApiCallVaultPlacementGuard.warning(found, Mode.WARN).contains("REFUSED"));
    }

    @Test
    @DisplayName("grant edit: names the stored calls that send one secret as data, whatever its grant says now")
    void callsPlacingOneSecret() throws Exception {
        when(store.read(ID, 3)).thenReturn(config("https://h", "/a", "a=${vault:strict}&c=${vault:open}"));

        var placing = guard("enforce").callsPlacing(new SecretReference("default", "open"));
        assertEquals(List.of(RESOURCE + " call 'login' in the request body"), placing.calls());
        assertTrue(placing.complete());
        assertTrue(guard("off").callsPlacing(new SecretReference("default", "open")).calls().isEmpty());

        when(store.read(ID, 3)).thenThrow(new IllegalStateException("unreadable"));
        assertFalse(guard("enforce").callsPlacing(new SecretReference("default", "open")).complete());
    }

    @Test
    @DisplayName("startup: nothing to name when every reference sits in a header or a query value")
    void inventoryClean() throws Exception {
        when(store.read(ID, 3)).thenReturn(config("https://h", "/a", "{}"));
        assertTrue(guard("enforce").scan().isEmpty());
    }

    @Test
    @DisplayName("startup: the list is bounded, the rest is counted")
    void inventoryIsBounded() {
        var found = new LinkedHashMap<String, Set<Placement>>();
        for (int i = 0; i < ApiCallVaultPlacementGuard.MAX_LISTED + 7; i++) {
            found.put("r" + i, new LinkedHashSet<>(Set.of(new Placement("c", VaultDataPlacement.BODY_FIELD, new SecretReference("t", "k")))));
        }
        String text = ApiCallVaultPlacementGuard.warning(found, Mode.ENFORCE);
        assertEquals(ApiCallVaultPlacementGuard.MAX_LISTED, text.lines().filter(line -> line.startsWith("  - ")).count());
        assertTrue(text.contains("and 7 more"), text);
    }

    @Test
    @DisplayName("startup: a mode that cannot be parsed fails the start, whether or not the vault is enabled")
    void unknownModeFailsStartup() {
        when(secretProvider.isAvailable()).thenReturn(false);
        // The container builds the bean behind its proxy at the first call, which is
        // where the constructor rejects the value.
        var placement = mock(VaultDataPlacement.class);
        when(placement.mode()).thenThrow(new IllegalArgumentException("Unknown eddi.vault.data-placement value"));
        var guard = new ApiCallVaultPlacementGuard(placement, secretProvider, descriptors, store, variables);

        assertThrows(IllegalArgumentException.class, () -> guard.onStartup(new StartupEvent()));
    }

    @Test
    @DisplayName("save: another tenant's secret is not judged, so the answer does not tell whether it exists")
    void saveDoesNotRevealOtherTenants() throws Exception {
        doReturn(new SecretMetadata("other-space", "k", Instant.now(), null, null, null, "", List.of("*"), List.of("h"))).when(secretProvider)
                .getMetadata(new SecretReference("other-space", "k"));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:other-space/k}")));
    }
}
