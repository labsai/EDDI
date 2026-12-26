/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agenttests.rest;

import ai.labs.eddi.configs.agenttests.IAgentTestSuiteStore;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.agenttests.AgentTestSecrets;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.model.SecretMetadata;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What saving a test suite says about the secrets its cases name. */
class RestAgentTestSuiteStoreSecretsTest {

    private final IAgentTestSuiteStore suiteStore = mock(IAgentTestSuiteStore.class);
    private final SpaceReferenceGuard spaceGuard = mock(SpaceReferenceGuard.class);

    private final ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);

    private RestAgentTestSuiteStore store(List<String> allowedHosts) {
        var checker = mock(VaultGrantChecker.class);
        when(checker.metadataOf(any()))
                .thenReturn(new SecretMetadata("default", "crm-key", null, null, null, null, null, List.of("*"), allowedHosts));
        return new RestAgentTestSuiteStore(suiteStore, mock(IDocumentDescriptorStore.class), accessGuard,
                new AgentTestSecrets(mock(SecretResolver.class), checker), spaceGuard);
    }

    private static AgentTestSuite suite() {
        var suite = mock(AgentTestSuite.class);
        when(suite.cases()).thenReturn(List.of(new TestCase("c", null, null, null, List.of(), null, Map.of("ref", "${vault:crm-key}"))));
        return suite;
    }

    /** Whatever the mocked stores answer, the suite got as far as being stored. */
    private void assertStored(Runnable save, AgentTestSuite suite) throws Exception {
        try {
            save.run();
        } catch (RuntimeException e) {
            assertTrue(!(e instanceof BadRequestException), String.valueOf(e));
        }
        verify(suiteStore).create(suite);
    }

    @Test
    @DisplayName("a suite naming a secret limited to particular hosts is refused when it is saved, with the way out")
    void restrictedSecretIsRefusedOnSave() throws Exception {
        var store = store(List.of("api.example.com"));

        var created = assertThrows(BadRequestException.class, () -> store.createTestSuite(suite()));
        var updated = assertThrows(BadRequestException.class, () -> store.updateTestSuite("id", 1, suite()));

        for (var refused : List.of(created, updated)) {
            assertTrue(refused.getMessage().contains("${vault:crm-key}") && refused.getMessage().contains("without a host restriction"),
                    refused.getMessage());
        }
        verify(suiteStore, never()).create(any());
        verify(suiteStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("somebody who may not edit the suite is refused for that, not told about the secret")
    void theSuiteIsCheckedBeforeItsSecrets() {
        doThrow(new ForbiddenException("not an editor")).when(accessGuard).requireAccess(any(), any(), any());

        assertThrows(ForbiddenException.class, () -> store(List.of("api.example.com")).updateTestSuite("id", 1, suite()));
        verify(spaceGuard, never()).requireMayUse(any(), any());
    }

    @Test
    @DisplayName("a secret without a host list is saved")
    void openSecretIsSaved() throws Exception {
        var suite = suite();
        assertStored(() -> store(List.of()).createTestSuite(suite), suite);
    }

    @Test
    @DisplayName("an author who may not use the secret is told nothing about it")
    void foreignSecretIsNotDescribed() throws Exception {
        doThrow(new ForbiddenException("not a member")).when(spaceGuard).requireMayUse(any(), any());
        var suite = suite();
        assertStored(() -> store(List.of("api.example.com")).createTestSuite(suite), suite);
    }
}
