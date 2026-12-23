/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.PreparedSegment;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DocumentScope;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One document index over an in-memory vector store, with the real ingestion
 * service and the real {@link DocumentIndexLifecycleListener}: for tests that
 * deliver what an attachment store announced and look at the chunks left.
 */
public final class DocumentIndexChunks {

    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final Embedding ANY = Embedding.from(new float[]{1f, 0f});

    private final InMemoryEmbeddingStore<TextSegment> vectors = new InMemoryEmbeddingStore<>();
    private final RagConfiguration config = new RagConfiguration();
    private final RagIngestionService ingestion;
    private final DocumentIndexLifecycleListener listener;

    public DocumentIndexChunks() {
        config.setName("documents");
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);
        var models = mock(EmbeddingModelFactory.class);
        var stores = mock(EmbeddingStoreFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(segment -> ANY).toList());
            }
        };
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(vectors);
        when(stores.getOrCreate(anyString(), any(), any())).thenReturn(vectors);
        ingestion = new RagIngestionService(models, stores, new CacheFactory());
        var directory = mock(DocumentIndexDirectory.class);
        when(directory.cached()).thenReturn(List.of(new Index(INDEX_ID, config)));
        listener = new DocumentIndexLifecycleListener(directory, ingestion, mock(IDocumentJobStore.class), mock(DocumentIndexing.class),
                Runnable::run, Duration.ZERO);
    }

    /** Indexes one page of a root under an owner key. */
    public void add(String rootRef, String ownerKey) {
        ingestion.ingestPrepared(INDEX_ID, config, List.of(new PreparedSegment("text", Map.of("page", 1))), DocumentIndexJobs.sourceKey(ownerKey),
                rootRef);
    }

    /** How many chunks a search of the root under that owner key returns. */
    public int search(String rootRef, String ownerKey) {
        return ingestion.searchPrepared(INDEX_ID, config, List.of(new DocumentScope(rootRef, ownerKey)), "text", 10, 0.0, null, null,
                RagIngestionService.KNOWLEDGE_BASE_INGESTION).size();
    }

    /** The roots that still have a chunk, whoever owns it. */
    public Set<String> documents() {
        return vectors.search(EmbeddingSearchRequest.builder().queryEmbedding(ANY).maxResults(1000).minScore(0.0).build()).matches().stream()
                .map(match -> match.embedded().metadata().getString(IngestionPipeline.METADATA_DOCUMENT_ID)).collect(Collectors.toSet());
    }

    /** Delivers announced deletions, as CDI would. */
    public void deliverDeletions(List<AttachmentRootDeleted> deletions) {
        deletions.forEach(listener::onRootDeleted);
    }

    /** Delivers announced owner changes, as CDI would. */
    public void deliverOwnerChanges(List<AttachmentOwnerChanged> changes) {
        changes.forEach(listener::onOwnerChanged);
    }
}
