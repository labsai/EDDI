/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.mongo;

import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A {@code documents} key that is not available in this version cannot be
 * stored — through create or update (a JSON patch ends in update;
 * RestLlmStoreDocumentsPatchTest) — and never reaches the storage; a
 * configuration without the block is unaffected.
 */
@DisplayName("LlmStore — documents validation")
class LlmStoreDocumentsValidationTest {

    private static final String ID = "5f1c0f3a9d8e4b2a7c6d1e0f";
    private static final String NOT_LIVE = "langchain.task[0].documents.embeddedFiles.mimeTypes is not available in this version";

    private LlmStore store;
    private IResourceStorage<LlmConfiguration> storage;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.<LlmConfiguration>create(anyString(), any(), any(Class.class))).thenReturn(storage);
        store = new LlmStore(factory, mock(IDocumentBuilder.class));
    }

    private static LlmConfiguration withDelegation() {
        var embedded = new DocumentsConfig.EmbeddedFiles();
        embedded.setMimeTypes(List.of("application/xml"));
        var documents = new DocumentsConfig();
        documents.setEmbeddedFiles(embedded);
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        task.setDocuments(documents);
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("create refuses a key that is not available")
    void createRefuses() {
        var e = assertThrows(IllegalArgumentException.class, () -> store.create(withDelegation()));
        assertEquals(NOT_LIVE, e.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("update refuses a key that is not available")
    void updateRefuses() {
        var e = assertThrows(IllegalArgumentException.class, () -> store.update(ID, 1, withDelegation()));
        assertEquals(NOT_LIVE, e.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("an empty documents block saves")
    @SuppressWarnings("unchecked")
    void emptyBlockSaves() throws Exception {
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        // A task the save-time LLM checks accept, so only the documents block is under
        // test.
        task.setType("openai");
        task.setParameters(Map.of("modelName", "gpt-4o"));
        task.setDocuments(new DocumentsConfig());
        var config = new LlmConfiguration(List.of(task));
        IResourceStorage.IResource<LlmConfiguration> resource = mock(IResourceStorage.IResource.class);
        when(storage.newResource(config)).thenReturn(resource);

        assertSame(resource, store.create(config));
        verify(storage).store(resource);
    }

    private static LlmConfiguration withBridgeKey(String apiKey) {
        var model = new DocumentsConfig.Bridge.AudioModel();
        model.setType("openai");
        model.setParameters(Map.of("modelName", "whisper-1", "apiKey", apiKey));
        var bridge = new DocumentsConfig.Bridge();
        bridge.setAudio(model);
        var documents = new DocumentsConfig();
        documents.setBridge(bridge);
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        task.setType("openai");
        task.setParameters(Map.of("modelName", "gpt-4o"));
        task.setDocuments(documents);
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("WP-8.2: a bridge model with a literal credential is refused on create and update, and nothing is stored")
    void bridgeLiteralCredentialRefused() {
        var create = assertThrows(IllegalArgumentException.class, () -> store.create(withBridgeKey("sk-live-0123456789")));
        assertTrue(create.getMessage().startsWith("langchain.task[0].documents.bridge.audio.parameters.apiKey must be a vault reference"),
                create.getMessage());
        assertThrows(IllegalArgumentException.class, () -> store.update(ID, 1, withBridgeKey("sk-live-0123456789")));
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("WP-8.2: a bridge model with a vault reference saves")
    @SuppressWarnings("unchecked")
    void bridgeWithVaultReferenceSaves() throws Exception {
        var config = withBridgeKey("${vault:openai-api-key}");
        IResourceStorage.IResource<LlmConfiguration> resource = mock(IResourceStorage.IResource.class);
        when(storage.newResource(config)).thenReturn(resource);

        assertSame(resource, store.create(config));
        verify(storage).store(resource);
    }
}
