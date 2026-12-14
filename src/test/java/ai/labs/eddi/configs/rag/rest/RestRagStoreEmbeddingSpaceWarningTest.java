/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.OperatorFailureException;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.modules.rag.VectorSpaceMismatchException;
import ai.labs.eddi.secrets.SecretResolver;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saving a knowledge base with another embedding model says what that means for
 * the vectors it already holds, instead of letting old and new mix without a
 * word.
 */
@DisplayName("RestRagStore — saving a changed embedding model")
class RestRagStoreEmbeddingSpaceWarningTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private IRagStore ragStore;
    private RestRagStore restRagStore;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class), mock(RagSourceIngestionService.class),
                new EmbeddingStoreFactory(mock(GlobalVariableResolver.class), mock(SecretResolver.class), 1000));
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(qdrant("emb-8", "docs"));
        when(ragStore.update(eq(KB_ID), anyInt(), any(RagConfiguration.class))).thenReturn(2);
    }

    private static RagConfiguration qdrant(String model, String collection) {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setStoreNamespace("id");
        config.setStoreType("qdrant");
        config.setStoreParameters(Map.of("host", "qdrant.internal", "collectionName", collection));
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", model));
        return config;
    }

    @Test
    @DisplayName("a changed model on the same store answers 200 with a warning that names both models and the way out")
    void changedModelWarns() {
        Response response = restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs"));

        assertEquals(200, response.getStatus());
        assertTrue(response.getLocation().toString().contains("version=2"), String.valueOf(response.getLocation()));
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertEquals("EMBEDDING_SPACE_CHANGED", body.get("code"));
        String warning = (String) ((List<?>) body.get("warnings")).get(0);
        assertTrue(warning.contains("emb-8") && warning.contains("other-8"), warning);
        assertTrue(warning.contains("/ragstore/rags/" + KB_ID + "/reembed?version=2"), warning);
    }

    /**
     * A guard that places a knowledge base the way the real one does, minus
     * variables.
     */
    private static VectorSpaceGuard guard() {
        var guard = mock(VectorSpaceGuard.class);
        when(guard.locationOf(anyString(), any(RagConfiguration.class)))
                .thenAnswer(call -> KnowledgeBaseStorage.vectorSpaceLocation(call.getArgument(0), call.getArgument(1)));
        return guard;
    }

    @Test
    @DisplayName("a host written as a variable and the host it resolves to are one location: the previous space is still recorded")
    void resolvedLocationIsComparedNotTheText() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        var written = qdrant("emb-8", "docs");
        written.setStoreParameters(Map.of("host", "${vars:db-host}", "collectionName", "docs"));
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(written);
        when(guard.locationOf(eq(KB_ID), any(RagConfiguration.class))).thenReturn("qdrant.internal|docs");

        restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs"));

        verify(guard).adoptPreviousIfAbsent(eq(KB_ID), any());
    }

    @Test
    @DisplayName("a location that cannot be resolved fails the update before the write instead of skipping the previous-space record")
    void unresolvableLocationFailsBeforeTheWrite() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        var written = qdrant("emb-8", "docs");
        written.setStoreParameters(Map.of("host", "${vars:db-host}", "collectionName", "docs"));
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(written);
        when(guard.locationOf(eq(KB_ID), any(RagConfiguration.class))).thenThrow(new IllegalStateException("variables unavailable"));

        assertThrows(IllegalStateException.class, () -> restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs")));

        verify(ragStore, never()).update(anyString(), anyInt(), any(RagConfiguration.class));
        verify(guard, never()).adoptPreviousIfAbsent(anyString(), any());
    }

    @Test
    @DisplayName("a save that keeps the model is not blocked by a location that cannot be resolved")
    void unresolvableLocationDoesNotBlockAnUnchangedModel() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        var written = qdrant("emb-8", "docs");
        written.setStoreParameters(Map.of("host", "${vars:db-host}", "collectionName", "docs"));
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(written);
        when(guard.locationOf(eq(KB_ID), any(RagConfiguration.class))).thenThrow(new IllegalStateException("variables unavailable"));

        restRagStore.updateRag(KB_ID, 1, qdrant("emb-8", "docs"));

        verify(ragStore).update(eq(KB_ID), anyInt(), any(RagConfiguration.class));
        verify(guard, never()).adoptPreviousIfAbsent(anyString(), any());
    }

    @Test
    @DisplayName("a model change is refused while a re-embed holds the rebuild mark: nothing is stored")
    void modelChangeRefusedDuringReembed() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        doThrow(new VectorSpaceMismatchException("being re-embedded")).when(guard).requireNoReembedInFlight(eq(KB_ID), any());

        assertThrows(VectorSpaceMismatchException.class, () -> restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs")));

        verify(ragStore, never()).update(anyString(), anyInt(), any(RagConfiguration.class));
        verify(guard, never()).adoptPreviousIfAbsent(anyString(), any());
    }

    @Test
    @DisplayName("a changed model records the previous space when none is recorded, so the first use refuses instead of adopting the new one")
    void changedModelRecordsThePreviousSpace() {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;

        restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs"));

        var previous = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(guard).adoptPreviousIfAbsent(eq(KB_ID), previous.capture());
        assertEquals("emb-8", previous.getValue().getEmbeddingParameters().get("model"));
    }

    @Test
    @DisplayName("a previous space that cannot be recorded leaves the old configuration in force: the update is not stored")
    void unrecordablePreviousSpaceRefusesTheUpdate() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        doThrow(new OperatorFailureException("state store down")).when(guard).adoptPreviousIfAbsent(eq(KB_ID), any());

        assertThrows(OperatorFailureException.class, () -> restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs")));

        verify(ragStore, never()).update(anyString(), anyInt(), any(RagConfiguration.class));
    }

    @Test
    @DisplayName("an explicit historical version records no space: the store refuses that write, so the old model must not be pinned")
    void historicalVersionRecordsNothing() throws Exception {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(3);
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(current);

        restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "docs"));

        verify(guard, never()).adoptPreviousIfAbsent(anyString(), any());
        verify(guard, never()).requireNoReembedInFlight(anyString(), any());
    }

    @Test
    @DisplayName("an unchanged model records nothing")
    void unchangedModelRecordsNothing() {
        var guard = guard();
        restRagStore.vectorSpaceGuard = guard;

        restRagStore.updateRag(KB_ID, 1, qdrant("emb-8", "docs"));

        verify(guard, never()).adoptPreviousIfAbsent(anyString(), any());
        verify(guard, never()).requireNoReembedInFlight(anyString(), any());
    }

    @Test
    @DisplayName("an update that keeps the model answers as before, with no body")
    void sameModelDoesNotWarn() {
        var updated = qdrant("emb-8", "docs");
        updated.setChunkSize(256);

        Response response = restRagStore.updateRag(KB_ID, 1, updated);

        assertEquals(200, response.getStatus());
        assertNull(response.getEntity());
    }

    @Test
    @DisplayName("a global variable that holds the stored model is the same model; one that holds another warns")
    void variablesAreResolvedBeforeComparing() {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        restRagStore.variables = variables;
        when(variables.resolveAll(Map.of("model", "emb-8"))).thenReturn(Map.of("model", "emb-8"));
        when(variables.resolveAll(Map.of("model", "${vars:embedding-model}"))).thenReturn(Map.of("model", "emb-8"));

        assertNull(restRagStore.updateRag(KB_ID, 1, qdrant("${vars:embedding-model}", "docs")).getEntity());

        when(variables.resolveAll(Map.of("model", "${vars:embedding-model}"))).thenReturn(Map.of("model", "other-8"));
        Map<?, ?> body = (Map<?, ?>) restRagStore.updateRag(KB_ID, 1, qdrant("${vars:embedding-model}", "docs")).getEntity();
        assertEquals("EMBEDDING_SPACE_CHANGED", body.get("code"));
    }

    @Test
    @DisplayName("moving the vectors somewhere else starts empty, so a new model there warns about nothing")
    void movedStoreDoesNotWarn() {
        Response response = restRagStore.updateRag(KB_ID, 1, qdrant("other-8", "elsewhere"));

        assertNull(response.getEntity());
    }

    @Test
    @DisplayName("an in-memory knowledge base is not tracked: its store is replaced instead")
    void inMemoryDoesNotWarn() {
        var before = qdrant("emb-8", "docs");
        before.setStoreType("in-memory");
        before.setStoreParameters(null);
        var after = qdrant("other-8", "docs");
        after.setStoreType("in-memory");
        after.setStoreParameters(null);
        try {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(before);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        assertNull(restRagStore.updateRag(KB_ID, 1, after).getEntity());
    }
}
