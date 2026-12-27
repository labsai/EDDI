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
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import jakarta.enterprise.inject.Instance;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

    private RagSourceIngestionService owed() {
        var owed = mock(RagSourceIngestionService.class);
        service.owedRemovals = mock(Instance.class);
        when(service.owedRemovals.isResolvable()).thenReturn(true);
        when(service.owedRemovals.get()).thenReturn(owed);
        return owed;
    }

    /** What the service logs as an ERROR while {@code work} runs. */
    private static List<String> errorsDuring(Callable<String> work) throws Exception {
        List<String> errors = new CopyOnWriteArrayList<>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    errors.add(record instanceof ExtLogRecord ext ? ext.getFormattedMessage() : record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(RagIngestionService.class.getName());
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            assertTrue(work.call().startsWith("failed"));
            return errors;
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    @DisplayName("what cannot be taken out is put on record with the configuration the ingestion ran with, also when the write or the check failed")
    void failedRemovalIsOnRecord() throws Exception {
        var owed = owed();
        when(owed.oweIngestionRemoval(anyString(), any(), any(), anyString())).thenReturn(true);
        doThrow(new IllegalStateException("connection refused")).when(vectors).removeAll(any(Filter.class));
        when(ragStore.read(KB, 1)).thenReturn(new RagConfiguration());

        assertTrue(ingest().startsWith("failed"));
        verify(owed, times(1)).oweIngestionRemoval(eq(KB), argThat(ran -> "alice".equals(ran.getOwner())), any(), anyString());

        // The configuration cannot be read at all.
        var current = ragStore.getCurrentResourceId(KB);
        doThrow(new IllegalStateException("database down")).when(ragStore).getCurrentResourceId(KB);
        assertTrue(ingest().startsWith("failed"));
        verify(owed, times(2)).oweIngestionRemoval(eq(KB), any(), any(), anyString());

        // Refused by the check that runs right after the write, and by nothing else:
        // the knowledge base is there and still the owner's.
        doReturn(current).when(ragStore).getCurrentResourceId(KB);
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        service.vectorSpaceGuard = mock(VectorSpaceGuard.class);
        doNothing().doThrow(new IllegalStateException("removal owed")).when(service.vectorSpaceGuard).requireCompatibleForWrite(any(), any(), any());
        assertTrue(ingest().startsWith("failed"));
        verify(service.vectorSpaceGuard, times(2)).requireCompatibleForWrite(any(), any(), any());
        verify(owed, times(3)).oweIngestionRemoval(eq(KB), any(), any(), anyString());
        service.vectorSpaceGuard = null;

        // The write failed part way, for a knowledge base erased meanwhile.
        when(ragStore.read(KB, 1)).thenReturn(new RagConfiguration());
        doThrow(new IllegalStateException("connection lost")).when(vectors).addAll(anyList(), anyList());
        assertTrue(ingest().startsWith("failed"));
        verify(owed, times(4)).oweIngestionRemoval(eq(KB), any(), any(), anyString());
    }

    @Test
    @DisplayName("and when it cannot be recorded either, the log names the knowledge base")
    void unrecordedRemovalIsLogged() throws Exception {
        owed();
        doThrow(new IllegalStateException("connection refused")).when(vectors).removeAll(any(Filter.class));
        when(ragStore.read(KB, 1)).thenReturn(new RagConfiguration());

        List<String> errors = errorsDuring(this::ingest);

        assertTrue(errors.stream().anyMatch(line -> line.contains(KB) && line.contains("Nor could the removal be recorded")), errors.toString());
    }

    @Test
    @DisplayName("nothing is embedded or written while the owner's token cannot be derived")
    void noWriteWithoutTheOwnersToken() throws Exception {
        var owed = owed();
        doThrow(new IllegalStateException("no salt")).when(owed).requireOwnerLink(any());
        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));

        String status = ingest();

        assertTrue(status.startsWith("failed") && status.contains("Nothing was ingested") && !status.contains("alice"), status);
        verify(model, never()).embedAll(any());
        verify(vectors, never()).addAll(anyList(), anyList());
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
