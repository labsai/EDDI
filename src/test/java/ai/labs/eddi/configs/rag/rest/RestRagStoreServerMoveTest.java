/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A knowledge base in the per-id layout that is pointed at another server,
 * database or tenant.
 *
 * <p>
 * Its table or collection name is derived from its id, so the name does not
 * change with the server. The key that says "the vectors moved" held only the
 * store type, the layout and that name: the move went unnoticed, the ingestion
 * state stayed, and every later run reported each document unchanged against a
 * store that was empty.
 */
class RestRagStoreServerMoveTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private IRagStore ragStore;
    private RagSourceIngestionService sourceIngestionService;
    private RestRagStore restRagStore;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        sourceIngestionService = mock(RagSourceIngestionService.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class), sourceIngestionService, mock(EmbeddingStoreFactory.class));
        when(ragStore.update(eq(KB_ID), anyInt(), any(RagConfiguration.class))).thenReturn(2);
    }

    @ParameterizedTest(name = "{0}: {1} {2} -> {3}")
    @CsvSource({
            "pgvector, database, db_a, db_b",
            "pgvector, host, pg-1.internal, pg-2.internal",
            "pgvector, port, 5432, 5433",
            "qdrant, host, qdrant-1, qdrant-2",
            "elasticsearch, serverUrl, http://es-1:9200, http://es-2:9200",
            "chroma, tenantName, team_a, team_b",
            "mongodb-atlas, databaseName, kb_a, kb_b"})
    @DisplayName("another server, database or tenant clears the ingestion state of every source")
    void serverMoveClearsIngestionState(String storeType, String parameter, String before, String after) throws Exception {
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(storeType, Map.of(parameter, before)));

        restRagStore.updateRag(KB_ID, 1, knowledgeBase(storeType, Map.of(parameter, after)));

        verify(sourceIngestionService).forgetStateAfterRename(eq(KB_ID), any(IngestionSource.class));
    }

    @Test
    @DisplayName("spelling out a default, or changing a parameter that is not the server, keeps the state")
    void sameServerKeepsIngestionState() throws Exception {
        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase("pgvector", Map.of("user", "eddi")));

        // localhost:5432/eddi is what the factory uses when they are omitted.
        restRagStore.updateRag(KB_ID, 1, knowledgeBase("pgvector",
                Map.of("host", "localhost", "port", "5432", "database", "eddi", "user", "other", "password", "${vault:pg}")));

        verify(sourceIngestionService, never()).forgetStateAfterRename(any(), any());
    }

    @Test
    @DisplayName("a rotated password inside a connection string is not a move")
    void rotatedCredentialKeepsIngestionState() throws Exception {
        when(ragStore.read(eq(KB_ID), anyInt()))
                .thenReturn(knowledgeBase("mongodb-atlas", Map.of("connectionString", "mongodb+srv://app:old@cluster0.example.net/?w=majority")));

        restRagStore.updateRag(KB_ID, 1,
                knowledgeBase("mongodb-atlas", Map.of("connectionString", "mongodb+srv://app:new@cluster0.example.net/?w=majority")));

        verify(sourceIngestionService, never()).forgetStateAfterRename(any(), any());
    }

    @Test
    @DisplayName("another cluster in the connection string is a move")
    void anotherClusterClearsIngestionState() throws Exception {
        when(ragStore.read(eq(KB_ID), anyInt()))
                .thenReturn(knowledgeBase("mongodb-atlas", Map.of("connectionString", "mongodb+srv://app:pw@cluster0.example.net/")));

        restRagStore.updateRag(KB_ID, 1, knowledgeBase("mongodb-atlas", Map.of("connectionString", "mongodb+srv://app:pw@cluster1.example.net/")));

        verify(sourceIngestionService).forgetStateAfterRename(eq(KB_ID), any(IngestionSource.class));
    }

    @Test
    @DisplayName("the location key tells servers apart, and exists for a store without one")
    void locationKeyNamesTheServer() {
        assertNotEquals(KnowledgeBaseStorage.locationKey(KB_ID, knowledgeBase("pgvector", Map.of("database", "db_a"))),
                KnowledgeBaseStorage.locationKey(KB_ID, knowledgeBase("pgvector", Map.of("database", "db_b"))));
        assertFalse(KnowledgeBaseStorage.locationKey(KB_ID, knowledgeBase("in-memory", Map.of())).isEmpty());
    }

    private static RagConfiguration knowledgeBase(String storeType, Map<String, String> storeParameters) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("docs");
        source.setWeb(web);

        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setStoreType(storeType);
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setStoreParameters(new HashMap<>(storeParameters));
        config.setSources(List.of(source));
        return config;
    }
}
