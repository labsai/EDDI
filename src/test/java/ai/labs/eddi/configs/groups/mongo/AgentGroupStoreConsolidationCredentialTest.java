/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LessonConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LessonConsolidationConfig;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * {@code lessonConfig.consolidation.parameters} is held to the rule a SERVICE
 * judge's parameters already follow: a new plaintext credential is refused at
 * save, so a group config cannot become a plaintext key store. Where the stored
 * version already holds one, a literal is carried over, so no stored group
 * stops saving; both versions are compared as a redacted read shows them.
 */
@DisplayName("AgentGroupStore — plaintext credentials in lesson consolidation parameters")
class AgentGroupStoreConsolidationCredentialTest {

    private static final String ID = "group-1";
    private static final String LITERAL = "sk-consolidation-literal-0123456789";

    private AgentGroupStore store;

    @BeforeEach
    void setUp() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        store = spy(new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class)));
    }

    private static AgentGroupConfiguration withParameters(Map<String, String> parameters) {
        var config = new AgentGroupConfiguration();
        config.setName("team");
        config.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        config.setLessonConfig(new LessonConfig(null, null, null,
                new LessonConsolidationConfig("openai", "gpt-5-mini", parameters, null, null, null, null, null, null, null)));
        return config;
    }

    @Test
    @DisplayName("a new literal apiKey is refused on create, naming the field but not the value")
    void literalRefusedOnCreate() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> store.validateConsolidationCredentials(null, null, withParameters(Map.of("apiKey", LITERAL))));
        assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters.apiKey"), e.getMessage());
        assertFalse(e.getMessage().contains(LITERAL), e.getMessage());
    }

    @Test
    @DisplayName("a vault or vars reference is accepted")
    void referenceAccepted() {
        assertDoesNotThrow(() -> store.validateConsolidationCredentials(null, null,
                withParameters(Map.of("apiKey", "${vault:consolidation-key}", "accessKey", "${vars:aws-access}"))));
    }

    @Test
    @DisplayName("a new ${connection:...} reference is refused, as for a SERVICE judge; a stored one is carried over")
    void connectionReferenceRefused() throws Exception {
        var e = assertThrows(IllegalArgumentException.class,
                () -> store.validateConsolidationCredentials(null, null, withParameters(Map.of("apiKey", "${connection:crm}"))));
        assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters.apiKey") && e.getMessage().contains("connection"),
                e.getMessage());

        doReturn(withParameters(Map.of("apiKey", "${connection:crm}"))).when(store).read(ID, 1);
        assertDoesNotThrow(() -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("apiKey", "${connection:crm}"))));
    }

    @Test
    @DisplayName("a literal the stored version already holds under the same key is carried over on update")
    void carriedOverLiteralAccepted() throws Exception {
        doReturn(withParameters(Map.of("apiKey", LITERAL))).when(store).read(ID, 1);

        assertDoesNotThrow(() -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("apiKey", LITERAL, "temperature", "0"))));
    }

    @Test
    @DisplayName("where the stored version holds a literal, another one is carried over too")
    void anotherLiteralUnderTheSameKeyAccepted() throws Exception {
        doReturn(withParameters(Map.of("apiKey", LITERAL, "accessKey", LITERAL))).when(store).read(ID, 1);

        assertDoesNotThrow(() -> store.validateConsolidationCredentials(ID, 1,
                withParameters(Map.of("apiKey", LITERAL + "-changed", "accessKey", "another"))));
    }

    @Test
    @DisplayName("a literal under a key the stored version has no literal for is refused on update")
    void newLiteralRefusedOnUpdate() throws Exception {
        doReturn(withParameters(Map.of("apiKey", LITERAL, "accessKey", "${vault:access}"))).when(store).read(ID, 1);

        for (String key : List.of("secretKey", "accessKey")) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("apiKey", LITERAL, key, "another"))));
            assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters." + key), e.getMessage());
            assertFalse(e.getMessage().contains("parameters.apiKey"), e.getMessage());
        }
    }

    @Test
    @DisplayName("a literal that also names a ${connection:...} is refused whatever the stored version holds")
    void literalWithConnectionReferenceRefused() throws Exception {
        String mixed = LITERAL + " ${connection:crm}";
        for (String storedValue : List.of(mixed, LITERAL)) {
            doReturn(withParameters(Map.of("apiKey", storedValue))).when(store).read(ID, 1);
            assertThrows(IllegalArgumentException.class,
                    () -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("apiKey", mixed))));
        }
    }

    @Test
    @DisplayName("a URL holding a password and a ${connection:...} is refused whatever the stored version holds")
    void urlWithPasswordAndConnectionReferenceRefused() throws Exception {
        String url = "https://user:%s@llm.example/v1?route=${connection:crm}";
        for (String storedPassword : List.of("first-password", "second-password")) {
            doReturn(withParameters(Map.of("baseUrl", url.formatted(storedPassword)))).when(store).read(ID, 1);
            var e = assertThrows(IllegalArgumentException.class, () -> store.validateConsolidationCredentials(ID, 1,
                    withParameters(Map.of("baseUrl", url.formatted("first-password")))));
            assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters.baseUrl"), e.getMessage());
            assertFalse(e.getMessage().contains("first-password"), e.getMessage());
        }
    }

    @Test
    @DisplayName("a stored URL with a ${connection:...} and no credential is carried over")
    void urlWithConnectionReferenceCarriedOver() throws Exception {
        String url = "https://llm.example/v1?route=${connection:crm}";
        doReturn(withParameters(Map.of("baseUrl", url))).when(store).read(ID, 1);

        assertDoesNotThrow(() -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("baseUrl", url))));
    }

    @Test
    @DisplayName("the redaction marker is not carried over in place of a stored literal")
    void redactionMarkerRefused() throws Exception {
        doReturn(withParameters(Map.of("apiKey", LITERAL))).when(store).read(ID, 1);

        assertThrows(IllegalArgumentException.class, () -> store.validateConsolidationCredentials(ID, 1,
                withParameters(Map.of("apiKey", ConfigSecretRedactor.REDACTED))));
    }

    @Test
    @DisplayName("a stored version that cannot be read counts as holding nothing (fail closed)")
    void unreadableStoredVersionFailsClosed() throws Exception {
        doThrow(new IResourceStore.ResourceStoreException("down")).when(store).read(ID, 1);

        assertThrows(IllegalArgumentException.class,
                () -> store.validateConsolidationCredentials(ID, 1, withParameters(Map.of("apiKey", LITERAL))));
    }

    @Test
    @DisplayName("create() runs the check")
    void createRunsTheCheck() {
        var e = assertThrows(IllegalArgumentException.class, () -> store.create(withParameters(Map.of("apiKey", LITERAL))));
        assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters.apiKey"), e.getMessage());
    }
}
