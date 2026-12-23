/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A document posted into one person's knowledge base that is deleted or erased
 * while the embedding provider answers.
 */
@SuppressWarnings("unchecked")
class PersonalIngestionInFlightTest {

    private static final String KB = "aabbccddee1122334455";

    private final EmbeddingStore<TextSegment> vectors = mock(EmbeddingStore.class);
    private final IRagStore ragStore = mock(IRagStore.class);
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private RagIngestionService service;

    @BeforeEach
    void setUp() throws Exception {
        var models = mock(EmbeddingModelFactory.class);
        var stores = mock(EmbeddingStoreFactory.class);
        when(model.embedAll(any())).thenReturn(Response.from(List.of(Embedding.from(new float[]{0.1f}))));
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(vectors);
        service = new RagIngestionService(models, stores, new CacheFactory());
        service.ragStore = mock(Instance.class);
        when(service.ragStore.isResolvable()).thenReturn(true);
        when(service.ragStore.get()).thenReturn(ragStore);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(current);
    }

    private String ingest() throws InterruptedException {
        String id = service.ingest(KB, "Some text.", "notes.txt", PersonalKnowledgeBases.ownedBy("alice"));
        for (int i = 0; i < 200; i++) {
            String status = service.getStatus(KB, id);
            if (!status.equals("pending") && !status.equals("processing")) {
                return status;
            }
            Thread.sleep(25);
        }
        return "timeout";
    }

    /** What happens to the stored configuration while the provider answers. */
    private void whileEmbedding(Change change) {
        when(model.embedAll(any())).thenAnswer(invocation -> {
            change.apply();
            return Response.from(List.of(Embedding.from(new float[]{0.1f})));
        });
    }

    private interface Change {
        void apply() throws Exception;
    }

    /** Written first, then taken out: not merely refused beforehand. */
    private void takenOutAfterTheWrite() {
        InOrder order = inOrder(vectors);
        order.verify(vectors).addAll(anyList(), anyList());
        order.verify(vectors).removeAll(any(Filter.class));
    }

    @Test
    @DisplayName("stays when the knowledge base is still the owner's")
    void stays() throws Exception {
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        assertEquals("completed", ingest());
        verify(vectors, never()).removeAll(any(Filter.class));
    }

    @Test
    @DisplayName("is taken out again when it was erased")
    void erased() throws Exception {
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        whileEmbedding(() -> when(ragStore.read(KB, 1)).thenReturn(new RagConfiguration()));
        assertTrue(ingest().startsWith("failed"));
        takenOutAfterTheWrite();
    }

    @Test
    @DisplayName("and when it was moved to another store")
    void moved() throws Exception {
        RagConfiguration elsewhere = PersonalKnowledgeBases.ownedBy("alice");
        elsewhere.setStoreType("qdrant");
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        whileEmbedding(() -> when(ragStore.read(KB, 1)).thenReturn(elsewhere));
        assertTrue(ingest().startsWith("failed"));
        takenOutAfterTheWrite();
    }

    @Test
    @DisplayName("and when it was deleted")
    void deleted() throws Exception {
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        whileEmbedding(() -> when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone")));
        assertTrue(ingest().startsWith("failed"));
        takenOutAfterTheWrite();
    }
}
