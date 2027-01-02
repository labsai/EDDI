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
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.modules.apicalls.impl.ApiCallVaultPlacementGuard.Placement;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.CredentialPlacement;
import ai.labs.eddi.secrets.CredentialPlacement.DataUse;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
    private ILlmStore llmStore;
    private GlobalVariableResolver variables;
    private DeployedConfigurations deployed;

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
        llmStore = mock(ILlmStore.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readDescriptors(anyString(), anyString(), anyInt(), any(), anyBoolean())).thenReturn(List.of());
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(RESOURCE);
        when(descriptors.readDescriptors("ai.labs.apicalls", "", 0, IDescriptorStore.NO_LIMIT, false)).thenReturn(List.of(descriptor));
        deployed = mock(DeployedConfigurations.class);
        when(deployed.find()).thenReturn(new DeployedConfigurations.Found(List.of(), true));
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValueWithin(anyString(), anyInt()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).replace("${vars:indirect}", "${vault:strict}"));
    }

    private void given(String keyName, boolean sendAsData) throws Exception {
        doReturn(new SecretMetadata("default", keyName, Instant.now(), null, null, null, "", List.of("*"),
                List.of("api.example.com"), sendAsData)).when(secretProvider).getMetadata(new SecretReference("default", keyName));
    }

    private ApiCallVaultPlacementGuard guard(String mode) {
        return new ApiCallVaultPlacementGuard(new VaultDataPlacement(secretProvider, mode), secretProvider, descriptors, store, llmStore, variables,
                deployed);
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
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a?key=${vault:strict}", "{}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:sendable}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:open}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", "k=${vault:not-stored-yet}")));
        assertDoesNotThrow(() -> guard("enforce").requireNone("another document"));
    }

    private static ApiCallsConfiguration with(String path, Map<String, String> headers, Map<String, String> queryParams) {
        var config = config("https://h", path, null);
        config.getHttpCalls().getFirst().getRequest().setHeaders(new LinkedHashMap<>(headers));
        config.getHttpCalls().getFirst().getRequest().setQueryParams(new LinkedHashMap<>(queryParams));
        return config;
    }

    @Test
    @DisplayName("save: a header or query parameter that is not a credential is a 400 naming it")
    void saveRefusesDataInHeadersAndQuery() {
        for (var refused : Map.of(
                "query parameter 'text'", with("/a", Map.of(), Map.of("text", "${vault:strict}")),
                "query parameter 'q'", with("/a?q=${vault:strict}", Map.of(), Map.of()),
                "header 'X-Title'", with("/a", Map.of("X-Title", "${vault:strict}"), Map.of()),
                "header 'Authorization'", with("/a", Map.of("Authorization", "Token a=1\r\nX-Title: ${vault:strict}"), Map.of()),
                "header 'X-Amp-Id'", with("/a", Map.of("X-Amp-Id", "${vault:strict}"), Map.of()),
                "header 'X-Key'", with("/a", Map.of("X-Key", "my key is ${vault:strict}"), Map.of())).entrySet()) {
            var error = assertThrows(BadRequestException.class, () -> guard("enforce").requireNone(refused.getValue()), refused.getKey());
            assertTrue(error.getMessage().contains("in " + refused.getKey()), error.getMessage());
        }
    }

    @Test
    @DisplayName("save: never refuses what may be sent at run time")
    void saveLeavesTheUndecidedToRunTime() {
        var undecided = List.of(
                with("${vars:endpoint}&key=${vault:strict}", Map.of(), Map.of()),
                with("/a?{properties.more}&text={#if properties.on}${vault:strict}{/if}", Map.of(), Map.of()),
                with("/a", Map.of("Authorization", "${vars:scheme} ${vault:strict}"), Map.of("key", "{properties.none}${vault:strict}")),
                with("/a", Map.of("Authorization", "{#if properties.b}Bearer {/if}${vault:strict}"), Map.of()));
        for (var config : undecided) {
            assertDoesNotThrow(() -> guard("enforce").requireNone(config));
        }
        for (String body : List.of("{! was ${vault:strict} !}{}", "{#if properties.never}${vault:strict}{/if}",
                "{properties.x ?: '${vault:strict}'}")) {
            assertDoesNotThrow(() -> guard("enforce").requireNone(config("https://h", "/a", body)), body);
        }
    }

    @Test
    @DisplayName("a '?' inside an expression does not start the query, at save and in the inventory")
    void questionMarkInsideAnExpression() throws Exception {
        var config = with("/v1/{properties.x ?: 'a'}/${vault:strict}", Map.of(), Map.of());
        assertThrows(BadRequestException.class, () -> guard("enforce").requireNone(config));
        when(store.read(ID, 3)).thenReturn(config);
        assertEquals(1, guard("enforce").scan().size());
    }

    @Test
    @DisplayName("startup: judges headers and query values with their variables expanded")
    void inventoryOfHeadersAndQuery() throws Exception {
        when(variables.resolveValueWithin(anyString(), anyInt())).thenAnswer(inv -> ((String) inv.getArgument(0))
                .replace("${vars:scheme}", "Bearer").replace("${vars:text}", "see").replace("${vars:endpoint}", "/v1?x=1"));
        when(store.read(ID, 3)).thenReturn(with("${vars:endpoint}&key=${vault:strict}",
                Map.of("Authorization", "${vars:scheme} ${vault:strict}", "X-Api-Key", "{properties.scheme} ${vault:strict}"), Map.of()));
        assertTrue(guard("enforce").scan().isEmpty());

        when(store.read(ID, 3)).thenReturn(with("/a", Map.of("X-Note", "${vars:text} the ${vault:strict}"), Map.of("q", "${vault:strict}")));
        var fields = guard("enforce").scan().get(RESOURCE.toString()).stream().map(found -> found.use().field()).toList();
        assertEquals(List.of("header 'X-Note'", "query parameter 'q'"), fields);
    }

    @Test
    @DisplayName("an older version that a deployed agent runs is read too, and what could not be read is said")
    void deployedVersion() throws Exception {
        URI old = URI.create("eddi://ai.labs.apicalls/apicallstore/apicalls/" + ID + "?version=1");
        when(store.read(ID, 1)).thenReturn(config("https://h", "/a", "k=${vault:strict}"));
        when(store.read(ID, 3)).thenReturn(config("https://h", "/a", "{}"));
        when(deployed.find()).thenReturn(new DeployedConfigurations.Found(List.of(old, RESOURCE), true));

        assertEquals(Set.of(old.toString()), guard("enforce").scan().keySet());
        var placing = guard("enforce").callsPlacing(new SecretReference("default", "strict"));
        assertEquals(List.of(old + " call 'login' in the request body"), placing.calls());
        assertTrue(placing.complete());

        when(deployed.find()).thenReturn(new DeployedConfigurations.Found(List.of(), false));
        assertFalse(guard("enforce").callsPlacing(new SecretReference("default", "strict")).complete());
    }

    @Test
    @DisplayName("an authorization scheme with parameters passes at save and in the inventory, unless a template writes part of it")
    void authorizationParameters() throws Exception {
        var written = with("/a", Map.of("Authorization", "Token token=${vault:strict}"), Map.of());
        var templated = with("/a", Map.of("Authorization", "Token user={properties.u} token=${vault:strict}"), Map.of());
        assertDoesNotThrow(() -> guard("enforce").requireNone(written));
        assertDoesNotThrow(() -> guard("enforce").requireNone(templated), "left to run time");

        when(store.read(ID, 3)).thenReturn(written);
        assertTrue(guard("enforce").scan().isEmpty());
        when(store.read(ID, 3)).thenReturn(templated);
        assertEquals(1, guard("enforce").scan().size());
    }

    @Test
    @DisplayName("startup: reads the custom headers of LLM configurations too, cascade steps included")
    void inventoryOfModels() throws Exception {
        URI llm = URI.create("eddi://ai.labs.llm/llmstore/llms/68a1b2c3d4e5f60718293a4d?version=2");
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(llm);
        when(descriptors.readDescriptors("ai.labs.llm", "", 0, IDescriptorStore.NO_LIMIT, false)).thenReturn(List.of(descriptor));
        var step = new LlmConfiguration.CascadeStep();
        step.setParameters(Map.of("customHeaders", "{\"X-Title\":\"${vars:indirect}\",\"X-Api-Key\":\"${vault:strict}\"}"));
        var cascade = new LlmConfiguration.ModelCascadeConfig();
        cascade.setSteps(List.of(step));
        var task = new LlmConfiguration.Task();
        task.setType("openai");
        task.setParameters(Map.of("customQueryParams", "{\"api-key\":\"${vault:strict}\"}"));
        task.setModelCascade(cascade);
        when(llmStore.read("68a1b2c3d4e5f60718293a4d", 2)).thenReturn(new LlmConfiguration(List.of(task)));

        var expected = new Placement("tasks[0].modelCascade.steps[0].parameters",
                new DataUse("header 'X-Title'", new SecretReference("default", "strict")));
        assertEquals(Map.of(llm.toString(), Set.of(expected)), guard("enforce").scan());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{#if a}${vault:strict}{/if}                                | false",
            "{#if a}Bearer {/if}${vault:strict}                         | false",
            "{#if a}${vault:strict}{#else}Bearer ${vault:strict}{/if}   | false",
            "{#if a}{#if b}${vault:strict}{/if}{/if}                    | false",
            "{#if a}{! note !}${vault:strict}{#else}anonymous{/if}      | false",
            "{#if a}prefix-${vault:strict}{/if}                         | true",
            "{#if a}${vault:strict}{#else}two words ${vault:strict}{/if} | true",
            "{#if a}{#if b}prefix-{/if}${vault:strict}{/if}             | true",
            "{#switch a}{#case 1}${vault:strict}{#case 2}x-${vault:strict}{/switch} | true",
            "prefix-{#if a}${vault:strict}{/if}                         | true"})
    @DisplayName("startup: a credential header is judged for what each branch of its template sends")
    void inventoryOfBranches(String header, boolean data) {
        var found = ApiCallVaultPlacementGuard.placements(with("/a", Map.of("X-Api-Key", header), Map.of()), value -> value);

        assertEquals(data ? List.of(new DataUse("header 'X-Api-Key'", new SecretReference("default", "strict"))) : List.of(),
                found.stream().map(Placement::use).toList());
    }

    @Test
    @DisplayName("startup: a variable may hold the whole customHeaders object of a model")
    void inventoryOfModelsThroughAVariable() {
        var task = new LlmConfiguration.Task();
        task.setType("openai");
        task.setParameters(Map.of("customHeaders", "${vars:hdrs}"));

        var found = ApiCallVaultPlacementGuard.placements(new LlmConfiguration(List.of(task)),
                value -> value.replace("${vars:hdrs}", "{\"X-Title\":\"${vault:strict}\",\"X-Api-Key\":\"${vault:strict}\"}"));

        assertEquals(List.of(new DataUse("header 'X-Title'", new SecretReference("default", "strict"))),
                found.stream().map(Placement::use).toList());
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

        var expected = new Placement("call 'login'", new DataUse(CredentialPlacement.BODY_FIELD, new SecretReference("default", "strict")));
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
            found.put("r" + i,
                    new LinkedHashSet<>(Set.of(new Placement("c", new DataUse(CredentialPlacement.BODY_FIELD, new SecretReference("t", "k"))))));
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
        var guard = new ApiCallVaultPlacementGuard(placement, secretProvider, descriptors, store, llmStore, variables, deployed);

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
