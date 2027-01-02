/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The document-index entry point: prepared text with metadata in, chunks tagged
 * {@code doclib:<id>} with the owner and the document out — tags no caller
 * chooses — and deletion by document id only.
 */
@DisplayName("RagIngestionService — prepared document chunks")
class RagIngestionServicePreparedTest {

    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final String ROOT = "65f0aa11bb22cc33dd44ee01";
    private static final String OTHER_ROOT = "65f0aa11bb22cc33dd44ee02";
    private static final String OWNER_A = "doclib|tenant-a";
    private static final String OWNER_B = "doclib|tenant-b";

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
        when(embeddingModelFactory.getOrCreate(any(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION))).thenReturn(model);
        when(embeddingStoreFactory.getOrCreateKeepingDocuments(anyString(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION)))
                .thenReturn(store);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION))).thenReturn(store);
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
                .build()).matches().stream().map(match -> match.embedded()).toList();
    }

    private void addOrdinaryChunk(String text, String kbTag, String documentId) {
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from(text, Metadata.from(KnowledgeBaseStorage.METADATA_KB_ID, kbTag)
                .put(IngestionPipeline.METADATA_DOCUMENT_ID, documentId)));
    }

    @Test
    @DisplayName("every chunk carries the doclib tag, the owner and the document, whatever the segment says")
    void chunksAreTaggedByTheService() {
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("Chapter one text.", Map.of("unit", "u1", "pageFrom", 3))),
                OWNER_A, ROOT);

        List<TextSegment> chunks = all();
        assertEquals(1, chunks.size());
        Metadata metadata = chunks.get(0).metadata();
        assertEquals("doclib:" + INDEX_ID, metadata.getString(KnowledgeBaseStorage.METADATA_KB_ID));
        assertEquals(OWNER_A, metadata.getString(IngestionPipeline.METADATA_SOURCE_KEY));
        assertEquals(ROOT, metadata.getString(IngestionPipeline.METADATA_DOCUMENT_ID));
        assertEquals("u1", metadata.getString("unit"));
        assertEquals(3, metadata.getInteger("pageFrom"));
        // The form a date filter reads.
        assertNotNull(metadata.getLong(IngestionPipeline.METADATA_INGESTED_AT_MILLIS));
    }

    @Test
    @DisplayName("a store grant narrowed while the chunks were embedded stops the write (#1179)")
    void grantRefusedAfterEmbeddingStoresNothing() {
        doThrow(new SecretResolver.SecretNotGrantedException("not granted")).when(embeddingStoreFactory).requireGranted(any(RagConfiguration.class),
                ArgumentMatchers.<Map<String, String>>any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION));

        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("text", null)), OWNER_A, ROOT));
        assertTrue(all().isEmpty());
    }

    @Test
    @DisplayName("re-indexing a document replaces its chunks — those of a previous owner too — and nothing else")
    void reindexReplacesTheDocumentOnly() {
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("old text", null)), OWNER_A, ROOT);
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("other document", null)), OWNER_A, OTHER_ROOT);
        addOrdinaryChunk("knowledge base text", INDEX_ID, ROOT);

        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("new text", null)), OWNER_B, ROOT);

        List<String> texts = all().stream().map(TextSegment::text).toList();
        assertTrue(texts.contains("new text"), texts.toString());
        assertTrue(!texts.contains("old text"), "no chunk survives under the previous owner: " + texts);
        assertTrue(texts.contains("other document"), texts.toString());
        assertTrue(texts.contains("knowledge base text"), "a chunk of the knowledge base's own is not a document chunk: " + texts);
    }

    @Test
    @DisplayName("a write under another embedding configuration is refused; the index keeps its other documents")
    void embeddingChangeDoesNotDiscardTheIndex() {
        var variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var realStores = new EmbeddingStoreFactory(variables, mock(SecretResolver.class), 1000);
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(embeddingModelFactory.getOrCreate(any(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION))).thenReturn(model);
        var withRealStores = new RagIngestionService(embeddingModelFactory, realStores, new CacheFactory());
        var small = index();
        small.setEmbeddingProvider("openai");
        small.setEmbeddingParameters(Map.of("model", "text-embedding-3-small"));
        var large = index();
        large.setEmbeddingProvider("openai");
        large.setEmbeddingParameters(Map.of("model", "text-embedding-3-large"));
        withRealStores.ingestPrepared(INDEX_ID, small, List.of(new PreparedSegment("document A", null)), OWNER_A, ROOT);
        withRealStores.ingestPrepared(INDEX_ID, small, List.of(new PreparedSegment("document B", null)), OWNER_A, OTHER_ROOT);

        assertThrows(IllegalStateException.class,
                () -> withRealStores.ingestPrepared(INDEX_ID, large, List.of(new PreparedSegment("document A again", null)), OWNER_A, ROOT));

        var kept = realStores.getOrCreate(INDEX_ID, small, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
        List<String> texts = kept.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100)
                .minScore(0.0).build()).matches().stream().map(match -> match.embedded().text()).toList();
        assertTrue(texts.contains("document A") && texts.contains("document B"), texts.toString());
        assertTrue(!texts.contains("document A again"), texts.toString());
    }

    @Test
    @DisplayName("an ineligible configuration is refused before anything is embedded or stored")
    void ineligibleConfigurationIsRefused() {
        var ordinary = index();
        ordinary.setDocumentIndex(null);
        assertThrows(IllegalStateException.class,
                () -> service.ingestPrepared(INDEX_ID, ordinary, List.of(new PreparedSegment("text", null)), OWNER_A, ROOT));

        var nameLayout = index();
        nameLayout.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_NAME);
        assertThrows(IllegalStateException.class,
                () -> service.ingestPrepared(INDEX_ID, nameLayout, List.of(new PreparedSegment("text", null)), OWNER_A, ROOT));

        verify(embeddingStoreFactory, never()).getOrCreateKeepingDocuments(anyString(), any(), any());
        assertTrue(all().isEmpty());
    }

    @Test
    @DisplayName("the owner key must be doclib|<ownerKey>, and a document id and text are required")
    void argumentsAreChecked() {
        List<PreparedSegment> segments = List.of(new PreparedSegment("text", null));
        assertThrows(IllegalArgumentException.class, () -> service.ingestPrepared(INDEX_ID, index(), segments, INDEX_ID + ":crawler", ROOT));
        assertThrows(IllegalArgumentException.class, () -> service.ingestPrepared(INDEX_ID, index(), segments, "doclib|", ROOT));
        assertThrows(IllegalArgumentException.class, () -> service.ingestPrepared(INDEX_ID, index(), segments, null, ROOT));
        assertThrows(IllegalArgumentException.class, () -> service.ingestPrepared(INDEX_ID, index(), segments, OWNER_A, " "));
        assertThrows(IllegalArgumentException.class, () -> service.ingestPrepared(INDEX_ID, index(), List.of(), OWNER_A, ROOT));
        assertTrue(all().isEmpty());
    }

    @Test
    @DisplayName("a prepared segment cannot set the keys that decide whose a chunk is")
    void reservedMetadataIsRefused() {
        for (String reserved : PreparedSegment.RESERVED_KEYS) {
            assertThrows(IllegalArgumentException.class, () -> new PreparedSegment("text", Map.of(reserved, "x")), reserved);
        }
        assertThrows(IllegalArgumentException.class, () -> new PreparedSegment("text", Map.of("pages", List.of(1, 2))));
        assertThrows(IllegalArgumentException.class, () -> new PreparedSegment(" ", null));
    }

    @Test
    @DisplayName("deleting by document id removes that document's chunks under every owner, and nothing else")
    void deleteByDocumentIdRemovesOnlyThatDocument() {
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A", null)), OWNER_A, ROOT);
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc B", null)), OWNER_A, OTHER_ROOT);
        // Written before an owner change, so under another owner: still this document.
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("doc A, previous owner",
                Metadata.from(KnowledgeBaseStorage.METADATA_KB_ID, "doclib:" + INDEX_ID).put(IngestionPipeline.METADATA_SOURCE_KEY, OWNER_B)
                        .put(IngestionPipeline.METADATA_DOCUMENT_ID, ROOT)));
        addOrdinaryChunk("knowledge base text with the same document id", INDEX_ID, ROOT);
        addOrdinaryChunk("another index's chunk", "doclib:65f0aa11bb22cc33dd44ee99", ROOT);

        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.deleteByDocumentId(INDEX_ID, index(), ROOT));

        List<String> texts = all().stream().map(TextSegment::text).toList();
        assertEquals(List.of("another index's chunk", "doc B", "knowledge base text with the same document id"), texts.stream().sorted().toList());
    }

    @Test
    @DisplayName("deletion is never refused for eligibility, but needs a document id")
    void deleteNeedsOnlyADocumentId() {
        var ordinary = index();
        ordinary.setDocumentIndex(null);
        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.deleteByDocumentId(INDEX_ID, ordinary, ROOT));
        assertThrows(IllegalArgumentException.class, () -> service.deleteByDocumentId(INDEX_ID, index(), ""));
    }

    @Test
    @DisplayName("both writes take the document's lock under the doclib tag: a held document is not indexed or deleted")
    void heldDocumentIsNotWritten() throws Exception {
        service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A", null)), OWNER_A, ROOT);
        service.deleteLockTimeout = Duration.ofMillis(50);
        service.replaceLeaseWait = Duration.ofMillis(50);
        ReentrantLock lock = service.documentLock("doclib:" + INDEX_ID, ROOT);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            lock.lock();
            try {
                held.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
            assertEquals(RagIngestionService.DeleteOutcome.BUSY, service.deleteByDocumentId(INDEX_ID, index(), ROOT));
            assertThrows(LeaseUnavailableException.class,
                    () -> service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A v2", null)), OWNER_A, ROOT));
            assertEquals(List.of("doc A"), all().stream().map(TextSegment::text).toList());
        } finally {
            release.countDown();
            holder.join();
        }
        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.deleteByDocumentId(INDEX_ID, index(), ROOT));
    }

    @Test
    @DisplayName("an ingestion refused the document's lease never looks up the store, so an in-memory index is not replaced")
    void refusedIngestionDoesNotTouchTheStore() throws Exception {
        service.replaceLeaseWait = Duration.ofMillis(50);
        ReentrantLock lock = service.documentLock("doclib:" + INDEX_ID, ROOT);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            lock.lock();
            try {
                held.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
            assertThrows(LeaseUnavailableException.class,
                    () -> service.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A", null)), OWNER_A, ROOT));
            // No store is looked up, or created, before the lease is held.
            verify(embeddingStoreFactory, never()).getOrCreateKeepingDocuments(anyString(), any(), any());
        } finally {
            release.countDown();
            holder.join();
        }
    }

    @Test
    @DisplayName("a lease lost while the chunks were embedded stops the write: a delete meanwhile is not undone")
    void leaseLostDuringEmbeddingStoresNothing() {
        var lost = new AtomicBoolean();
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        when(embeddingModelFactory.getOrCreate(any(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION))).thenReturn(new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                // The lease expires during a slow embedding.
                lost.set(true);
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        });
        var losing = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, new CacheFactory(), new LosingLeases(lost));

        var refused = assertThrows(IllegalStateException.class,
                () -> losing.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A", null)), OWNER_A, ROOT));

        assertTrue(refused.getMessage().contains("lost the lease"), refused.getMessage());
        assertTrue(all().isEmpty(), "chunks were written after the lease was lost: " + all());
    }

    @Test
    @DisplayName("a lease lost while the store grant is looked up before the delete stops it: a successor's chunks are not removed")
    void leaseLostDuringTheGrantLookupBeforeTheDeleteRemovesNothing() {
        var lost = new AtomicBoolean();
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        when(embeddingModelFactory.getOrCreate(any(), any(), eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION)))
                .thenReturn(new EmbeddingModel() {
                    @Override
                    public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                        return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
                    }
                });
        // The successor's chunks of the same document: not tagged with this ingestion's
        // id.
        store.add(Embedding.from(new float[]{1f, 0f}),
                TextSegment.from("successor", Metadata.from(KnowledgeBaseStorage.METADATA_KB_ID, "doclib:" + INDEX_ID)
                        .put(IngestionPipeline.METADATA_DOCUMENT_ID, ROOT).put(IngestionPipeline.METADATA_SOURCE_KEY, OWNER_A)
                        .put(RagIngestionService.METADATA_INGESTION_ID, "successor")));
        // The store grant is read before the write and again before the delete; the
        // lease is
        // lost while the second lookup waits.
        var lookups = new AtomicInteger();
        doAnswer(invocation -> {
            if (lookups.incrementAndGet() == 2) {
                lost.set(true);
            }
            return null;
        }).when(embeddingStoreFactory).requireGranted(any(RagConfiguration.class), ArgumentMatchers.<Map<String, String>>any(),
                eq(RagIngestionService.KNOWLEDGE_BASE_INGESTION));
        var losing = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, new CacheFactory(), new LosingLeases(lost));

        var refused = assertThrows(IllegalStateException.class,
                () -> losing.ingestPrepared(INDEX_ID, index(), List.of(new PreparedSegment("doc A", null)), OWNER_A, ROOT));

        assertTrue(refused.getMessage().contains("lost the lease"), refused.getMessage());
        assertTrue(all().stream().anyMatch(segment -> "successor".equals(segment.text())), "the successor's chunks were deleted: " + all());
    }

    /** Grants every lease at once; each reports lost once {@code lost} is set. */
    private record LosingLeases(AtomicBoolean lost) implements IConversationLeaseManager {

        @Override
        public CompletionStage<LeaseHandle> acquireKey(String key, Duration maxWait) {
            return CompletableFuture.completedFuture(new LeaseHandle() {
                @Override
                public String key() {
                    return key;
                }

                @Override
                public String conversationId() {
                    return key;
                }

                @Override
                public Long fence() {
                    return 1L;
                }

                @Override
                public boolean isLost() {
                    return lost.get();
                }

                @Override
                public void onLost(Runnable callback) {
                }
            });
        }

        @Override
        public Optional<LeaseHandle> tryAcquireKey(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void release(LeaseHandle handle) {
        }

        @Override
        public Optional<LeaseInfo> peekKey(String key) {
            return Optional.empty();
        }

        @Override
        public int heldCount() {
            return 0;
        }
    }
}
