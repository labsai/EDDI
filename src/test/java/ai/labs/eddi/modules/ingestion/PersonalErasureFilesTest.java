/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.util.Map;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.reset;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.argThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An erasure is not complete while uploaded files are still there. */
class PersonalErasureFilesTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    @Test
    @DisplayName("files that could not be listed make the erasure fail, although the vectors are gone")
    void owedFilesFailTheErasure() {
        var stores = mock(EmbeddingStoreFactory.class);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(new RecordingEmbeddingStore());
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenReturn(new RecordingEmbeddingStore());
        var stateStore = new InMemoryIngestionStateStore();
        var files = mock(IIngestedFileStore.class);
        when(files.list(anyString())).thenThrow(new IllegalStateException("file store down"));
        var pipeline = new IngestionPipeline(SourceConnectors.of(), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), mock(EmbeddingModelFactory.class), stores,
                new SimpleMeterRegistry());
        var service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), mock(IRagStore.class), files, JSON);

        RagConfiguration knowledgeBase = PersonalKnowledgeBases.withImages(PersonalKnowledgeBases.ownedBy("alice"));

        assertThrows(IllegalStateException.class, () -> service.eraseContent(KB, knowledgeBase));
    }

    @Test
    @DisplayName("what a move left behind keeps the erasure incomplete until it is removed")
    void owedRemovalAtTheOldPlace() throws Exception {
        var stores = mock(EmbeddingStoreFactory.class);
        var stateStore = new InMemoryIngestionStateStore();
        var ragStore = mock(IRagStore.class);
        var pipeline = new IngestionPipeline(SourceConnectors.of(), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), mock(EmbeddingModelFactory.class), stores,
                new SimpleMeterRegistry());
        var service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore,
                mock(IIngestedFileStore.class), JSON);

        RagConfiguration previous = in("db-a");
        RagConfiguration current = in("db-b");
        IResourceStore.IResourceId currentId = mock(IResourceStore.IResourceId.class);
        when(currentId.getVersion()).thenReturn(2);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(currentId);
        when(ragStore.read(KB, 2)).thenReturn(current);
        doThrow(new IllegalStateException("down")).when(stores)
                .removeKnowledgeBaseVectors(eq(KB), argThat(config -> "db-a".equals(config.getStoreParameters().get("host"))));
        service.oweKnowledgeBaseRemoval(KB, previous);

        assertThrows(IllegalStateException.class, () -> service.eraseContent(KB, current));
        assertEquals(1, stateStore.pendingCleanups(KB).size());

        reset(stores);
        service.eraseContent(KB, current);
        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
        verify(stores).removeKnowledgeBaseVectors(eq(KB), argThat(config -> "db-a".equals(config.getStoreParameters().get("host"))));
    }

    private static RagConfiguration in(String host) {
        RagConfiguration config = PersonalKnowledgeBases.ownedBy("alice");
        config.setSources(List.of());
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("host", host));
        return config;
    }
}
