/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import ai.labs.eddi.modules.rag.RagIngestionService.DocumentScope;
import ai.labs.eddi.secrets.SecretAccess;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The parts of the document-index entry point that a windowed index job and a
 * semantic search use: append-then-finalise, discard, the owner sweep, and a
 * search whose filter only this class builds.
 */
@DisplayName("RagIngestionService — document index append, search and owner sweep")
class RagIngestionServiceDocumentIndexTest {

    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final String ROOT = "65f0aa11bb22cc33dd44ee01";
    private static final String OTHER_ROOT = "65f0aa11bb22cc33dd44ee02";
    private static final SecretAccess ACCESS = RagIngestionService.KNOWLEDGE_BASE_INGESTION;

    private final InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
    private EmbeddingStoreFactory embeddingStoreFactory;
    private RagIngestionService service;

    @BeforeEach
    void setUp() {
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        embeddingStoreFactory = mock(EmbeddingStoreFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(model);
        when(embeddingStoreFactory.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(store);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(store);
        service = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, new CacheFactory());
    }

    private static RagConfiguration index() {
        var config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);
        return config;
    }

    private List<TextSegment> all() {
        return store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100).minScore(0.0)
                .build()).matches().stream().map(EmbeddingMatch::embedded).toList();
    }

    private Set<String> texts() {
        return all().stream().map(TextSegment::text).collect(Collectors.toSet());
    }

    private void append(String text, String ownerKey, String root, String ingestionId) {
        service.appendPrepared(INDEX_ID, index(), List.of(new PreparedSegment(text, Map.of("page", 1))), "doclib|" + ownerKey, root, ingestionId);
    }

    @Test
    @DisplayName("two windows appended under one ingestion both remain, and finalising removes only the older chunks")
    void appendKeepsEveryWindowAndFinaliseReplaces() {
        append("old index", "conv-1", ROOT, "run-0");
        append("other document", "conv-1", OTHER_ROOT, "run-x");

        append("window one", "conv-1", ROOT, "run-1");
        append("window two", "conv-1", ROOT, "run-1");
        assertEquals(Set.of("old index", "other document", "window one", "window two"), texts(), "nothing is removed before finalise");

        assertEquals(DeleteOutcome.DELETED, service.finalizePrepared(INDEX_ID, index(), ROOT, "run-1"));
        assertEquals(Set.of("other document", "window one", "window two"), texts());
    }

    @Test
    @DisplayName("discarding removes this ingestion's chunks and keeps the complete previous index")
    void discardRemovesOnlyThePartialRun() {
        append("complete index", "conv-1", ROOT, "run-0");
        append("partial window", "conv-1", ROOT, "run-1");

        service.discardPrepared(INDEX_ID, index(), ROOT, "run-1");

        assertEquals(Set.of("complete index"), texts());
    }

    @Test
    @DisplayName("append checks eligibility before anything is embedded")
    void appendRefusesAnIneligibleIndex() {
        var ordinary = index();
        ordinary.setDocumentIndex(false);
        assertThrows(IllegalStateException.class, () -> service.appendPrepared(INDEX_ID, ordinary,
                List.of(new PreparedSegment("text", null)), "doclib|conv-1", ROOT, "run-1"));
        assertTrue(all().isEmpty());
    }

    @Test
    @DisplayName("owner A's query never returns owner B's chunk of the same document")
    void ownerFilterSeparatesOwnersOfTheSameDocument() {
        append("text of owner A", "tenant-a", ROOT, "run-a");
        append("text of owner B", "tenant-b", ROOT, "run-b");

        List<EmbeddingMatch<TextSegment>> found = service.searchPrepared(INDEX_ID, index(), List.of(new DocumentScope(ROOT, "tenant-a")),
                "anything", 10, 0.0, null, null, ACCESS);

        assertEquals(List.of("text of owner A"), found.stream().map(match -> match.embedded().text()).toList());
    }

    @Test
    @DisplayName("a search returns chunks of the named documents only, never another document or an ordinary chunk")
    void searchStaysInsideItsDocuments() {
        append("named document", "tenant-a", ROOT, "run-a");
        append("other document", "tenant-a", OTHER_ROOT, "run-b");
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("ordinary knowledge",
                Metadata.from(KnowledgeBaseStorage.METADATA_KB_ID, INDEX_ID)
                        .put(IngestionPipeline.METADATA_DOCUMENT_ID, ROOT).put(IngestionPipeline.METADATA_SOURCE_KEY, "doclib|tenant-a")));

        List<EmbeddingMatch<TextSegment>> found = service.searchPrepared(INDEX_ID, index(), List.of(new DocumentScope(ROOT, "tenant-a")),
                "anything", 10, 0.0, null, null, ACCESS);

        assertEquals(List.of("named document"), found.stream().map(match -> match.embedded().text()).toList());
    }

    @Test
    @DisplayName("the filter the store receives carries the doclib tag, the document and the owner's sourceKey")
    void theStoreReceivesTheServersFilter() {
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> spy = mock(EmbeddingStore.class);
        when(spy.search(any())).thenReturn(new EmbeddingSearchResult<>(List.of()));
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(spy);

        service.searchPrepared(INDEX_ID, index(), List.of(new DocumentScope(ROOT, "tenant-a")), "anything", 5, 0.0, null, null, ACCESS);

        ArgumentCaptor<EmbeddingSearchRequest> request = ArgumentCaptor.forClass(EmbeddingSearchRequest.class);
        verify(spy).search(request.capture());
        assertEquals(RagIngestionService.documentQueryFilter("doclib:" + INDEX_ID, List.of(new DocumentScope(ROOT, "tenant-a"))),
                request.getValue().filter());
        String filter = String.valueOf(request.getValue().filter());
        assertTrue(filter.contains("doclib:" + INDEX_ID), filter);
        assertTrue(filter.contains(ROOT), filter);
        assertTrue(filter.contains("doclib|tenant-a"), filter);
    }

    @Test
    @DisplayName("the asked pages bound the query itself, so a range far into the document is not crowded out")
    void pageRangeBoundsTheQuery() {
        for (int page = 1; page <= 30; page++) {
            service.appendPrepared(INDEX_ID, index(), List.of(new PreparedSegment("early page " + page, Map.of("page", page))),
                    "doclib|tenant-a", ROOT, "run-a");
        }
        service.appendPrepared(INDEX_ID, index(), List.of(new PreparedSegment("late page", Map.of("page", 900))), "doclib|tenant-a", ROOT,
                "run-a");

        List<EmbeddingMatch<TextSegment>> found = service.searchPrepared(INDEX_ID, index(), List.of(new DocumentScope(ROOT, "tenant-a")),
                "anything", 5, 0.0, 641, 1200, ACCESS);

        assertEquals(List.of("late page"), found.stream().map(match -> match.embedded().text()).toList());
    }

    @Test
    @DisplayName("a search of an index that is no longer eligible is refused")
    void searchRefusesAnIneligibleIndex() {
        var ordinary = index();
        ordinary.setDocumentIndex(false);
        assertThrows(IllegalStateException.class, () -> service.searchPrepared(INDEX_ID, ordinary,
                List.of(new DocumentScope(ROOT, "tenant-a")), "anything", 5, 0.0, null, null, ACCESS));
    }

    @Test
    @DisplayName("the owner sweep removes every chunk of that owner in the index and nothing else")
    void deleteByOwnerSweepsOneOwner() {
        append("personal one", "tenant-a", ROOT, "run-a");
        append("personal two", "tenant-a", OTHER_ROOT, "run-b");
        append("someone else", "tenant-b", ROOT, "run-c");

        assertEquals(DeleteOutcome.DELETED, service.deleteByOwner(INDEX_ID, index(), "tenant-a"));

        assertEquals(Set.of("someone else"), texts());
    }
}
