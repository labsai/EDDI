/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.patch.ConfigJsonPatcher;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every write door of the LLM store asks whether the caller may use the
 * configurations the document names.
 */
class RestLlmStoreReferenceAccessTest {

    private static final String ID = "5f1c0f3a9d8e4b2a7c6d1e0f";

    private final ObjectMapper mapper = new ObjectMapper();
    private ILlmStore llmStore;
    private ConfigurationReferenceAccess access;
    private LlmConfiguration stored;
    private RestLlmStore rest;

    @BeforeEach
    void setUp() throws Exception {
        llmStore = mock(ILlmStore.class);
        access = mock(ConfigurationReferenceAccess.class);
        doThrow(new ForbiddenException("not yours")).when(access).requireMayReference(any(), any(), anyBoolean());
        stored = mapper.readValue("{\"tasks\":[{\"actions\":[\"help\"],\"id\":\"t1\",\"type\":\"openai\"}]}", LlmConfiguration.class);
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(ID);
        when(current.getVersion()).thenReturn(1);
        when(llmStore.getCurrentResourceId(ID)).thenReturn(current);
        when(llmStore.read(ID, 1)).thenReturn(stored);
        rest = new RestLlmStore(llmStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class), mock(ResourceAccessGuard.class));
        rest.jsonPatcher = new ConfigJsonPatcher(mapper, new StrictConfigurationParser(mapper));
        rest.referenceAccess = access;
    }

    @Test
    @DisplayName("create, update, patch and duplicate; only an update and a patch carry the stored version's references over")
    void everyDoor() throws Exception {
        var candidate = new LlmConfiguration(stored.tasks());
        String patch = "[{\"op\":\"add\",\"path\":\"/tasks/0/documents\",\"value\":{\"index\":{\"rag\":\"" + ID + "\"}}}]";

        assertThrows(ForbiddenException.class, () -> rest.createLlm(candidate));
        verify(access).requireMayReference(same(candidate), isNull(), eq(false));
        assertThrows(ForbiddenException.class, () -> rest.updateLlm(ID, 1, candidate));
        verify(access).requireMayReference(same(candidate), same(stored), eq(false));
        assertThrows(ForbiddenException.class, () -> rest.duplicateLlm(ID, 1));
        verify(access).requireMayReference(same(stored), isNull(), eq(true));
        assertThrows(ForbiddenException.class, () -> rest.patchLlm(ID, 1, patch));

        verify(llmStore, never()).create(any());
        verify(llmStore, never()).update(anyString(), any(), any());
    }

    @Test
    @DisplayName("the rollback of an import puts back what was stored without asking about its references again")
    void restoreAsksNothing() throws Exception {
        when(llmStore.update(ID, 1, stored)).thenReturn(2);

        assertEquals(200, rest.restoreLlm(ID, 1, stored).getStatus());

        verify(access, never()).requireMayReference(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("the rollback still asks who may author a provider, and a refusal writes nothing")
    void restoreAsksTheProviderPolicy() throws Exception {
        var previous = new LlmConfiguration(stored.tasks());
        rest.llmProviderAuthorPolicy = mock(LlmProviderAuthorPolicy.class);
        doThrow(new ForbiddenException("restricted")).when(rest.llmProviderAuthorPolicy).requireMayAuthor(same(previous), same(stored), anyString());

        assertThrows(ForbiddenException.class, () -> rest.restoreLlm(ID, 1, previous));

        verify(llmStore, never()).update(anyString(), any(), any());
    }
}
