/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.OwedRemoval;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.RunStore;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.Announced;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore.StoredFile;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A source that changes type while a run of the old type is still going, and
 * the cleanup of that run interleaved with the first run of the new type.
 *
 * <p>
 * The save clears the source's state, which frees its run slot, so the new
 * type's first run can start before the old run has stopped. The old run's
 * cleanup used to forget everything under the shared source key — the new run's
 * chunks and its running row included. Real pipeline, real state store, and a
 * vector store that evaluates delete filters, so the test sees which chunks
 * survive rather than which method was called.
 */
class RagSourceTypeChangeCleanupTest {

    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String SOURCE_ID = "src-1";

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore chunks;
    private HookedStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private IRagStore ragStore;
    private Scripted connector;
    private Scripted driveConnector;
    private IngestionPipeline pipeline;
    private RagSourceIngestionService service;

    @BeforeEach
    void setUp() throws Exception {
        // A spy, so a test can make forgetting the content fail.
        stateStore = spy(new InMemoryIngestionStateStore());
        chunks = new RecordingEmbeddingStore();
        embeddingStore = new HookedStore(chunks);
        storeFactory = mock(EmbeddingStoreFactory.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        // The removals address the store with the parameters they pinned (a binding);
        // unstubbed, that overload returned null, the save's removal failed and was
        // owed,
        // and the owed removal then refused the new type's run.
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), anyMap(), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        var modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(Collections.nCopies(segments.size(), Embedding.from(new float[]{0.1f})));
        });
        connector = new Scripted(IngestionSource.TYPE_UPLOAD);
        driveConnector = new Scripted(IngestionSource.TYPE_GOOGLE_DRIVE);
        pipeline = new IngestionPipeline(SourceConnectors.of(connector, driveConnector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
        ragStore = mock(IRagStore.class);
        service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore,
                new InMemoryIngestedFileStore(), JSON);
        stored(2, knowledgeBase(newTypeSource()));
    }

    /** Makes {@code version} the current version of the knowledge base. */
    private void stored(int version, RagConfiguration knowledgeBase) throws Exception {
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(version));
        when(ragStore.getNewestVersionIncludingDeleted(KB_ID)).thenReturn(version);
        when(ragStore.read(KB_ID, version)).thenReturn(knowledgeBase);
    }

    /** The new type's connector: one document per run, named by the test. */
    private static final class Scripted implements SourceConnector {
        Consumer<DiscoveryContext> discovery = context -> {
        };
        private final String type;

        Scripted(String type) {
            this.type = type;
        }

        @Override
        public String type() {
            return type;
        }

        @Override
        public List<Partition> listPartitions(SourceContext context) {
            return List.of(Partition.IMPLICIT);
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            discovery.accept(context);
            return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) {
            throw new UnsupportedOperationException("documents are prefetched");
        }
    }

    /** Delegates to the recording store, running a hook before every delete. */
    private static final class HookedStore implements EmbeddingStore<TextSegment> {
        private final RecordingEmbeddingStore delegate;
        Runnable beforeRemove = () -> {
        };

        HookedStore(RecordingEmbeddingStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public String add(Embedding embedding) {
            return delegate.add(embedding);
        }

        @Override
        public void add(String id, Embedding embedding) {
            delegate.add(id, embedding);
        }

        @Override
        public String add(Embedding embedding, TextSegment segment) {
            return delegate.add(embedding, segment);
        }

        @Override
        public List<String> addAll(List<Embedding> embeddings) {
            return delegate.addAll(embeddings);
        }

        @Override
        public List<String> addAll(List<Embedding> embeddings, List<TextSegment> segments) {
            return delegate.addAll(embeddings, segments);
        }

        @Override
        public void removeAll(Filter filter) {
            beforeRemove.run();
            delegate.removeAll(filter);
        }

        @Override
        public void removeAll(Collection<String> ids) {
            delegate.removeAll(ids);
        }

        @Override
        public void removeAll() {
            delegate.removeAll();
        }

        @Override
        public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
            return delegate.search(request);
        }
    }

    private static IngestionSource oldTypeSource() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("handbooks");
        source.setWeb(web);
        return source;
    }

    private static IngestionSource newTypeSource() {
        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("handbooks");
        source.setType(IngestionSource.TYPE_UPLOAD);
        return source;
    }

    private static RagConfiguration knowledgeBase(IngestionSource source) {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        config.setSources(List.of(source));
        return config;
    }

    private static String key() {
        return IngestionPipeline.stateKey(KB_ID, oldTypeSource());
    }

    private static SourceDocument document(String id) {
        return new SourceDocument(id, new Content.Text("Text of " + id), null, null, false,
                Map.of(SourceMetadataKeys.TITLE, id, SourceMetadataKeys.CITATION_URL, "doc:" + id));
    }

    /** A chunk as the old run's pipeline would have written it. */
    private void chunkWrittenBy(String runId, String documentId) {
        Metadata metadata = Metadata.from(IngestionPipeline.METADATA_DOCUMENT_ID, documentId)
                .put(IngestionPipeline.METADATA_SOURCE_KEY, key())
                .put(IngestionPipeline.METADATA_RUN_ID, runId);
        chunks.addAll(List.of(Embedding.from(new float[]{0.1f})), List.of(TextSegment.from("old " + documentId, metadata)));
    }

    /** The store of a run that wrote where {@code ranWith} leads now. */
    private RunStore wroteWith(RagConfiguration ranWith) {
        var runStore = new RunStore();
        runStore.opened(pipeline.pinDestination(KB_ID, ranWith));
        runStore.writing();
        return runStore;
    }

    /**
     * The old run up to the save and one document past it: it claimed the source,
     * the save that changed the type removed what it had and freed its slot, and it
     * embedded and recorded one more document before it noticed.
     */
    private String oldRunOutlivesTheSave() {
        String oldRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(oldRun, "https://example.com/before");
        stateStore.recordIngested(key(), "https://example.com/before", "h0", null, null, oldRun);

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), List.of());

        chunkWrittenBy(oldRun, "https://example.com/late");
        stateStore.recordIngested(key(), "https://example.com/late", "h1", null, null, oldRun);
        return oldRun;
    }

    private IngestionReport runNewType(Consumer<DiscoveryContext> discovery) {
        connector.discovery = discovery;
        return pipeline.run(KB_ID, knowledgeBase(newTypeSource()), newTypeSource(), Mode.INGEST);
    }

    @Test
    @DisplayName("cleanup while the new type's run holds the source keeps that run's chunks, state and claim")
    void cleanupDuringTheNewRunKeepsItsChunks() {
        String oldRun = oldRunOutlivesTheSave();
        List<String> newRuns = new ArrayList<>();

        IngestionReport report = runNewType(context -> {
            newRuns.add(stateStore.activeRun(key()).orElseThrow().runId());
            context.accept(WorkItem.prefetched(document("file-1"), context.partition()));
            // The old run stops here, while the new one is between two documents.
            service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));
            context.accept(WorkItem.prefetched(document("file-2"), context.partition()));
        });

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), String.valueOf(report.message()));
        assertEquals(2, report.documentsIngested(), "the new run was not stopped half way");
        assertEquals(1, chunks.segmentsOf("file-1").size(), "the new run's chunk written before the cleanup survives");
        assertEquals(1, chunks.segmentsOf("file-2").size());
        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty(), "what the old run wrote late is gone");
        assertTrue(stateStore.lookup(key(), "file-2").isPresent(), "the new run's state is still there");
        assertEquals(IngestionRun.Status.COMPLETED, stateStore.listRuns(key(), 5).getFirst().status());
        assertEquals(newRuns.getFirst(), stateStore.listRuns(key(), 5).getFirst().runId());
        // The old run's late row can have been taken over by the new run; its content
        // is forgotten so nothing can call it unchanged over the chunks just removed.
        assertTrue(stateStore.lookup(key(), "https://example.com/late").orElseThrow().hasChanged("h1"));
    }

    @Test
    @DisplayName("cleanup after the new type's run has finished still keeps that run's chunks")
    void cleanupAfterTheNewRunKeepsItsChunks() {
        String oldRun = oldRunOutlivesTheSave();
        IngestionReport report = runNewType(
                context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());

        // The slot is free now, so the cleanup's claim succeeds — which alone used to
        // be read as "nobody else has this source".
        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertTrue(stateStore.lookup(key(), "file-1").isPresent());
        assertTrue(stateStore.activeRun(key()).isEmpty(), "the cleanup's claim is released");
        assertEquals(Optional.of(report.runId()), stateStore.listRuns(key(), 5).stream().findFirst().map(IngestionRun::runId),
                "the new run's history is kept");
    }

    @Test
    @DisplayName("when the content cannot be forgotten after the new type's run, the old run's chunks are kept")
    void failedInvalidationAfterTheNewRunKeepsTheOldRunsChunks() {
        String oldRun = oldRunOutlivesTheSave();
        IngestionReport report = runNewType(
                context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        doThrow(new IllegalStateException("state store unavailable")).when(stateStore).invalidateContent(anyString());

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        // Removed under a row that still calls it unchanged, the late document would
        // never be embedded again.
        assertEquals(1, chunks.segmentsOf("https://example.com/late").size(), "kept while its row vouches for it");
        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertTrue(stateStore.activeRun(key()).isEmpty(), "the cleanup's claim is still released");
        assertEquals(List.of("run:" + oldRun), recordIds(), "recorded for a retry");

        doCallRealMethod().when(stateStore).invalidateContent(anyString());
        service.retryAllPendingCleanups();

        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty(), "removed by the retry");
        assertEquals(1, chunks.segmentsOf("file-1").size(), "the new source's own");
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("with no run since, the whole source is forgotten, and a run trying to start meanwhile is refused")
    void noRunSinceForgetsEverything() {
        String oldRun = oldRunOutlivesTheSave();
        List<Optional<String>> attempts = new ArrayList<>();
        embeddingStore.beforeRemove = () -> attempts.add(pipeline.reserveRun(KB_ID, newTypeSource()));

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertTrue(chunks.segments().isEmpty(), "everything under the key was the old run's");
        assertTrue(stateStore.listDocuments(key(), 10).isEmpty());
        assertEquals(List.of(Optional.empty()), attempts, "the cleanup holds the slot while it deletes");
        assertTrue(stateStore.activeRun(key()).isEmpty(), "and gives it back afterwards");
        assertTrue(pipeline.reserveRun(KB_ID, newTypeSource()).isPresent());
    }

    @Test
    @DisplayName("a purge after the new run erased the history, and still the cleanup keeps that run's chunks")
    void anEmptyHistoryIsNotProofOfNoOtherRun() {
        String oldRun = oldRunOutlivesTheSave();
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        // A purge forgets the state and the run rows, and keeps the chunks retrievable
        // until the next run has re-embedded.
        assertTrue(service.purge(KB_ID, newTypeSource()));

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertTrue(stateStore.activeRun(key()).isEmpty());
    }

    @Test
    @DisplayName("with no run listed, the late rows are forgotten before the chunks go, so a failed purge cannot leave them vouching for removed chunks")
    void noRunsForgetsContentBeforeRemovingChunks() {
        String oldRun = oldRunOutlivesTheSave();
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        assertTrue(service.purge(KB_ID, newTypeSource()));
        chunkWrittenBy(oldRun, "https://example.com/later");
        stateStore.recordIngested(key(), "https://example.com/later", "h9", null, null, oldRun);
        doThrow(new IllegalStateException("state store unavailable")).when(stateStore).purgeSource(anyString());

        assertThrows(IllegalStateException.class,
                () -> service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun,
                        wroteWith(knowledgeBase(oldTypeSource()))));

        assertTrue(chunks.segmentsOf("https://example.com/later").isEmpty());
        assertTrue(stateStore.lookup(key(), "https://example.com/later").orElseThrow().hasChanged("h9"),
                "the row no longer calls the removed chunks unchanged");
    }

    @Test
    @DisplayName("when the save could not remove the source, the cleanup removes all of it")
    void aFailedSaveIsRetried() {
        // An earlier completed run's chunk: removing only oldRun's would leave it.
        String earlierRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(earlierRun, "https://example.com/earlier");
        stateStore.recordIngested(key(), "https://example.com/earlier", "he", null, null, earlierRun);
        stateStore.finishRun(new IngestionRun(earlierRun, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));
        // Older than oldRun however coarse the clock: the history is read newest first.
        stateStore.backdateRun(earlierRun, Instant.now().minus(Duration.ofHours(1)));
        String oldRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(oldRun, "https://example.com/before");
        stateStore.recordIngested(key(), "https://example.com/before", "h0", null, null, oldRun);
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };
        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), List.of());
        embeddingStore.beforeRemove = () -> {
        };
        stateStore.finishRun(new IngestionRun(oldRun, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertTrue(chunks.segments().isEmpty(), "what the old run had before the save goes too");
        assertTrue(stateStore.listDocuments(key(), 10).isEmpty());
    }

    @Test
    @DisplayName("a run listed as started almost together with the ending one is not shown to be older: only the ending run's chunks go")
    void aRunWithinClockSkewIsNotProvenOlder() {
        // Another node's clock: its run recorded a start seconds before this one's,
        // though it
        // may have claimed the source after it, so wall-clock order proves nothing.
        String otherRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(otherRun, "https://example.com/other");
        stateStore.recordIngested(key(), "https://example.com/other", "he", null, null, otherRun);
        stateStore.finishRun(new IngestionRun(otherRun, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));
        stateStore.backdateRun(otherRun, Instant.now().minus(Duration.ofSeconds(30)));
        String oldRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(oldRun, "https://example.com/before");
        stateStore.recordIngested(key(), "https://example.com/before", "h0", null, null, oldRun);
        stateStore.finishRun(new IngestionRun(oldRun, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(1, chunks.segmentsOf("https://example.com/other").size(), "the other run's chunk is kept");
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
    }

    @Test
    @DisplayName("a cleanup whose vector delete fails does not leave the source blocked")
    void aFailedDeleteReleasesTheClaim() {
        String oldRun = oldRunOutlivesTheSave();
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertTrue(stateStore.activeRun(key()).isEmpty());
    }

    @Test
    @DisplayName("a run-scoped delete that fails while another run holds the source is owed, and the source's next run does it")
    void aFailedRunScopedDeleteIsOwed() {
        String oldRun = oldRunOutlivesTheSave();
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(1, chunks.segmentsOf("https://example.com/late").size(), "the delete failed");
        assertEquals(List.of(OwedRemoval.run(oldRun)), stateStore.owedRemovals(key()));
        assertTrue(stateStore.activeRun(key()).isEmpty(), "the claim is still released");

        embeddingStore.beforeRemove = () -> {
        };
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));

        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertEquals(List.of(), stateStore.owedRemovals(key()));
    }

    @Test
    @DisplayName("with no run listed, a failed delete still owes only that run's chunks, not the replacement's")
    void aFailedDeleteAfterAPurgeStaysRunScoped() {
        String oldRun = oldRunOutlivesTheSave();
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        assertTrue(service.purge(KB_ID, newTypeSource()));
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(List.of(), recordIds(), "no removal of the whole source key");
        assertEquals(List.of(OwedRemoval.run(oldRun)), stateStore.owedRemovals(key()));
        embeddingStore.beforeRemove = () -> {
        };
        // A run of the replacement, not a retry: only a run does what a run left owed.
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));

        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertEquals(List.of(), stateStore.owedRemovals(key()));
        assertEquals(1, chunks.segmentsOf("file-1").size(), "the replacement's");
    }

    @Test
    @DisplayName("what a run of a removed source left, and could not be deleted, is owed like any removed source's content")
    void aFailedDeleteOfARemovedSourceIsOwed() throws Exception {
        when(ragStore.read(KB_ID, 2)).thenReturn(emptyKnowledgeBase());
        String oldRun = stateStore.startRun(key()).orElseThrow();
        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), List.of());
        chunkWrittenBy(oldRun, "https://example.com/late");
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));
        assertEquals(1, stateStore.pendingCleanups(KB_ID).size());

        embeddingStore.beforeRemove = () -> {
        };
        service.discardRemovedSources(KB_ID, emptyKnowledgeBase(), emptyKnowledgeBase(), List.of());

        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    /**
     * The old run ends, after a run of the new type, while the configuration cannot
     * be read; the read works again afterwards.
     */
    private String oldRunEndsUnread() throws Exception {
        String oldRun = oldRunOutlivesTheSave();
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        doThrow(new IllegalStateException("database down")).when(ragStore).getCurrentResourceId(KB_ID);

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldTypeSource()), oldTypeSource(), oldRun, wroteWith(knowledgeBase(oldTypeSource())));

        assertEquals(1, stateStore.pendingCleanups(KB_ID).size());
        doReturn(resourceId(2)).when(ragStore).getCurrentResourceId(KB_ID);
        return oldRun;
    }

    @Test
    @DisplayName("what a run left while the configuration could not be read is removed later without the replacement's chunks, which may run meanwhile")
    void anUnreadCleanupKeepsTheReplacementsChunks() throws Exception {
        String oldRun = oldRunEndsUnread();
        PendingCleanup owed = stateStore.pendingCleanups(KB_ID).getFirst();
        assertTrue(owed.cleanupKey().endsWith("#run:" + oldRun), owed.cleanupKey());
        service.requireNoConflictAt(KB_ID, newTypeSource(), owed.destination());

        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "still owed");

        embeddingStore.beforeRemove = () -> {
        };
        service.retryAllPendingCleanups();

        assertEquals(1, chunks.segmentsOf("file-1").size(), "the replacement's");
        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        assertTrue(stateStore.activeRun(key()).isEmpty());
        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
        assertEquals(1, chunks.segmentsOf("file-1").size());
    }

    @Test
    @DisplayName("the same record removes everything under the key once the source is gone, and is closed where the store cannot delete one run")
    void anUnreadCleanupEnds() throws Exception {
        oldRunEndsUnread();
        when(ragStore.read(KB_ID, 2)).thenReturn(emptyKnowledgeBase());
        service.retryAllPendingCleanups();
        assertTrue(chunks.segments().isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());

        when(ragStore.read(KB_ID, 2)).thenReturn(knowledgeBase(newTypeSource()));
        oldRunEndsUnread();
        embeddingStore.beforeRemove = () -> {
            throw new UnsupportedFeatureException("no delete by metadata");
        };
        service.retryAllPendingCleanups();
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty(), "another try would only embed the replacement again");
        assertEquals(1, chunks.segmentsOf("file-1").size());
    }

    private IngestionReport runOfFile1() {
        return runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));
    }

    @Test
    @DisplayName("while the removal of what a run left keeps failing, the replacement embeds its documents again once, not after every retry")
    void aFailingRunCleanupForgetsTheContentOnce() throws Exception {
        String oldRun = oldRunEndsUnread();
        clearInvocations(stateStore);
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };
        service.retryAllPendingCleanups();
        embeddingStore.beforeRemove = () -> {
        };
        assertEquals(1, runOfFile1().documentsIngested(), "forgotten, so embedded again");

        for (int retry = 0; retry < 3; retry++) {
            embeddingStore.beforeRemove = () -> {
                throw new IllegalStateException("vector store is unwell");
            };
            service.retryAllPendingCleanups();
            embeddingStore.beforeRemove = () -> {
            };
            assertEquals(0, runOfFile1().documentsIngested(), "unchanged");
        }
        verify(stateStore, times(1)).invalidateContent(key());
        assertEquals(4, stateStore.pendingCleanups(KB_ID).getFirst().attempts());

        service.retryAllPendingCleanups();
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        assertTrue(chunks.segments().stream().noneMatch(segment -> oldRun.equals(segment.metadata().getString(IngestionPipeline.METADATA_RUN_ID))));
        assertEquals(1, chunks.segmentsOf("file-1").size());
        verify(stateStore, times(1)).invalidateContent(key());
    }

    @Test
    @DisplayName("a retry that stops before it noted the forgotten content removes nothing, and only the next one forgets it again")
    void aStopBeforeTheNoteRepeatsTheForgettingOnce() throws Exception {
        oldRunEndsUnread();
        clearInvocations(stateStore);
        int before = chunks.segments().size();
        doThrow(new IllegalStateException("database down")).when(stateStore).markPendingCleanupContentForgotten(any());
        service.retryAllPendingCleanups();
        assertEquals(before, chunks.segments().size());

        doCallRealMethod().when(stateStore).markPendingCleanupContentForgotten(any());
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };
        service.retryAllPendingCleanups();
        service.retryAllPendingCleanups();
        verify(stateStore, times(2)).invalidateContent(key());
    }

    @Test
    @DisplayName("when only the files of the replaced source could not be deleted, the next retry deals with the files alone")
    void aRunCleanupWithFilesLeftRetriesTheFilesAlone() throws Exception {
        List<String> failures = new ArrayList<>(List.of("file store unwell"));
        var files = new InMemoryIngestedFileStore() {
            @Override
            public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
                if (!failures.isEmpty()) {
                    throw new IllegalStateException(failures.removeFirst());
                }
                return super.deleteVersion(sourceKey, listed);
            }
        };
        service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore, files, JSON);
        // An upload source replaced by a crawl, this time.
        stored(2, knowledgeBase(oldTypeSource()));
        files.store(key(), "a.txt", "text/plain", "a".getBytes(StandardCharsets.UTF_8));
        String run = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(run, "a.txt");
        stateStore.finishRun(new IngestionRun(run, key(), IngestionRun.Status.COMPLETED, null, null, 0, 0, 0, 0, 0, 0, 0.0, null));
        doThrow(new IllegalStateException("database down")).when(ragStore).getCurrentResourceId(KB_ID);
        service.cleanUpAfterRun(KB_ID, knowledgeBase(newTypeSource()), newTypeSource(), run, wroteWith(knowledgeBase(newTypeSource())));
        doReturn(resourceId(2)).when(ragStore).getCurrentResourceId(KB_ID);
        clearInvocations(stateStore);

        service.retryAllPendingCleanups();
        assertTrue(chunks.segments().isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).getFirst().vectorsRemoved());

        List<String> deletes = new ArrayList<>();
        embeddingStore.beforeRemove = () -> deletes.add("delete");
        service.retryAllPendingCleanups();
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        assertTrue(files.list(key()).isEmpty());
        assertEquals(List.of(), deletes);
        verify(stateStore, times(1)).invalidateContent(key());
    }

    // === a removal announced before its update is stored ===

    private static RagConfiguration emptyKnowledgeBase() {
        RagConfiguration empty = knowledgeBase(oldTypeSource());
        empty.setSources(List.of());
        return empty;
    }

    /** The update of version 1 to {@code updated}, up to its removals. */
    private List<Announced> announcedAndStored(RagConfiguration updated) throws Exception {
        stored(1, knowledgeBase(oldTypeSource()));
        List<Announced> announced = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), updated);
        assertEquals(1, announced.size());
        stored(2, updated);
        return announced;
    }

    /**
     * What every update, run and startup does with the removals of whole sources.
     */
    private void retry() {
        service.discardRemovedSources(KB_ID, emptyKnowledgeBase(), emptyKnowledgeBase(), List.of());
    }

    /** As if everything on record was recorded an hour ago. */
    private void anHourLater() {
        for (PendingCleanup owed : stateStore.pendingCleanups(KB_ID)) {
            var aged = new PendingCleanup(owed.cleanupKey(), owed.ragConfigId(), owed.knowledgeBase(), owed.source(),
                    owed.recordedAt().minus(Duration.ofHours(1)), owed.destination(), 0, null, owed.vectorsRemoved(),
                    owed.recordId(), owed.stateGeneration());
            stateStore.recordPendingCleanup(aged);
            for (int i = 0; i < owed.attempts(); i++) {
                stateStore.notePendingCleanupAttempt(aged, Instant.now());
            }
        }
    }

    private List<String> recordIds() {
        return stateStore.pendingCleanups(KB_ID).stream().map(PendingCleanup::recordId).toList();
    }

    @Test
    @DisplayName("what was rebuilt after the announcement is embedded again, once the removal has taken its chunks")
    void aStateRebuiltAfterTheAnnouncementStopsVouching() throws Exception {
        Consumer<DiscoveryContext> oneDocument = context -> context
                .accept(WorkItem.prefetched(document("file-1"), context.partition()));
        runNewType(oneDocument);
        String hash = stateStore.lookup(key(), "file-1").orElseThrow().contentHash();
        stored(1, knowledgeBase(oldTypeSource()));
        List<Announced> announced = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()),
                emptyKnowledgeBase());
        // Before the update is stored: purged, and rebuilt by a run of the source that
        // is still configured, under a new generation at the same store.
        assertTrue(service.purge(KB_ID, oldTypeSource()));
        String rebuilt = stateStore.startRun(key()).orElseThrow();
        assertTrue(stateStore.recordStateGeneration(key(),
                new StateGeneration("rebuilt", announced.getFirst().cleanup().destination()), rebuilt));
        chunkWrittenBy(rebuilt, "file-1");
        stateStore.recordIngested(key(), "file-1", hash, null, null, rebuilt);
        stateStore.finishRun(new IngestionRun(rebuilt, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));
        stored(2, emptyKnowledgeBase());

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertTrue(chunks.segmentsOf("file-1").isEmpty(), "the removal took the rebuilt chunks too");
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        assertEquals(IngestionReport.Outcome.COMPLETED, runNewType(oneDocument).outcome());
        assertEquals(1, chunks.segmentsOf("file-1").size(), "not reported unchanged over nothing");
    }

    @Test
    @DisplayName("between the update and the removal, no run of the source that took the place can write")
    void theReplacementWaitsForTheRemoval() throws Exception {
        String oldRun = runInFlight();
        chunkWrittenBy(oldRun, "https://example.com/before");
        List<Announced> announced = announcedAndStored(knowledgeBase(newTypeSource()));

        assertThrows(SourceCleanupPendingException.class, () -> service.requireNoConflictAt(KB_ID, newTypeSource(),
                announced.getFirst().cleanup().destination()));
        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), announced);

        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        assertTrue(stateStore.activeRun(key()).isEmpty(), "the removed source's run is stopped");
        service.requireNoConflictAt(KB_ID, newTypeSource(), announced.getFirst().cleanup().destination());
    }

    /** A run that has reported what started it, as every run does first. */
    private String runInFlight() {
        String run = stateStore.startRun(key()).orElseThrow();
        stateStore.reportProgress(new IngestionRun(run, key(), IngestionRun.Status.RUNNING, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL));
        return run;
    }

    private Optional<String> holder() {
        return stateStore.activeRun(key()).map(IngestionRun::runId);
    }

    @Test
    @DisplayName("a run of the source that took the place, started once a retry elsewhere had settled the removal, goes on")
    void aRunOfTheReplacingSourceIsNotStopped() throws Exception {
        List<Announced> announced = announcedAndStored(knowledgeBase(newTypeSource()));
        service.withdrawAnnounced(announced);
        String newRun = runInFlight();
        chunkWrittenBy(newRun, "file-1");

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), announced);

        assertEquals(Optional.of(newRun), holder());
        assertEquals(1, chunks.segmentsOf("file-1").size());
    }

    @Test
    @DisplayName("a run that started after the update keeps its claim while the removal is on record, and the removal waits")
    void aRunStartedAfterTheUpdateIsNotStopped() throws Exception {
        List<Announced> announced = announcedAndStored(knowledgeBase(newTypeSource()));
        String newRun = runInFlight();

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), announced);

        assertEquals(Optional.of(newRun), holder());
        assertEquals(1, recordIds().size());
    }

    @Test
    @DisplayName("the run of a source that has been added back is not stopped")
    void aRunOfTheReAddedSourceIsNotStopped() throws Exception {
        String run = runInFlight();
        chunkWrittenBy(run, "https://example.com/live");
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        stored(3, knowledgeBase(oldTypeSource()));

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(Optional.of(run), holder());
        assertEquals(1, chunks.segmentsOf("https://example.com/live").size());
    }

    @Test
    @DisplayName("a maintenance claim on the source is not cancelled; the removal waits until it is released")
    void aMaintenanceClaimIsNotCancelled() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        String claim = pipeline.claimForMaintenance(KB_ID, oldTypeSource()).orElseThrow();
        List<Announced> announced = announcedAndStored(knowledgeBase(newTypeSource()));

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), announced);

        assertEquals(Optional.of(claim), holder());
        assertEquals(1, recordIds().size());
        assertEquals(1, chunks.segmentsOf("https://example.com/before").size());

        pipeline.releaseClaim(KB_ID, oldTypeSource(), claim);
        anHourLater();
        retry();
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("a removal on record that fails is not repeated without the claim, so a source added back keeps its content")
    void aFailedSettleIsLeftToTheRetry() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        List<String> deletes = new ArrayList<>();
        embeddingStore.beforeRemove = () -> {
            deletes.add("delete");
            if (deletes.size() == 1) {
                throw new IllegalStateException("vector store is unwell");
            }
            // Between the failed removal and a second one, the source is back and has run.
            chunkWrittenBy("run-2", "https://example.com/new");
        };

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(1, deletes.size());
        assertEquals(1, recordIds().size());
        stored(3, knowledgeBase(oldTypeSource()));
        chunkWrittenBy("run-2", "https://example.com/new");
        anHourLater();
        retry();
        assertEquals(1, chunks.segmentsOf("https://example.com/new").size());
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("an update that failed with an unknown outcome keeps the record, and the stored version decides")
    void anUnknownOutcomeKeepsTheRecord() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        stored(1, knowledgeBase(oldTypeSource()));
        when(ragStore.update(eq(KB_ID), eq(1), any())).thenThrow(new IllegalStateException("connection lost"));

        assertThrows(IllegalStateException.class, () -> rest().updateRag(KB_ID, 1, emptyKnowledgeBase()));
        assertEquals(1, recordIds().size());

        // It had been stored.
        stored(2, emptyKnowledgeBase());
        anHourLater();
        retry();
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("a source added back before its removal got to run keeps what it has written since")
    void aSourceAddedBackKeepsItsContent() throws Exception {
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        stored(3, knowledgeBase(oldTypeSource()));
        String newRun = stateStore.startRun(key()).orElseThrow();
        chunkWrittenBy(newRun, "https://example.com/new");

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(Optional.of(newRun), holder(), "its run goes on");
        assertEquals(1, recordIds().size(), "decided once the run has given the source back");
        stateStore.finishRun(new IngestionRun(newRun, key(), IngestionRun.Status.COMPLETED, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null));
        anHourLater();
        retry();

        assertEquals(1, chunks.segmentsOf("https://example.com/new").size());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty(), "handed over to the source that is back");
    }

    @Test
    @DisplayName("an update that is never stored deletes nothing, however often its announcement is retried")
    void anUpdateThatWasNeverStoredDeletesNothing() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/live");
        stored(1, knowledgeBase(oldTypeSource()));
        List<Announced> announced = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase());
        // The server stops here.
        anHourLater();
        retry();
        assertEquals(announced.stream().map(removal -> removal.cleanup().recordId()).toList(), recordIds(), "the update may still be on its way");

        // Another update is stored instead, which moves the knowledge base but keeps
        // the source.
        stored(2, knowledgeBase(oldTypeSource()));
        retry();

        assertEquals(List.of(), recordIds());
        assertEquals(1, chunks.segmentsOf("https://example.com/live").size());
    }

    @Test
    @DisplayName("a sweep that listed a removal before it was confirmed does not drop it once the update is stored")
    void aStaleListingDoesNotDropAConfirmedRemoval() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        // As the sweep listed it: not confirmed yet.
        doReturn(List.of(announced.getFirst().cleanup())).when(stateStore).listPendingCleanups(anyInt());

        service.retryAllPendingCleanups();

        assertEquals(1, recordIds().size(), "still owed");
        anHourLater();
        retry();
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
    }

    @Test
    @DisplayName("an erasure is not held up by the announcement of an update that was never stored")
    void anErasureDropsAnAnnouncementNeverStored() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        stored(1, knowledgeBase(oldTypeSource()));
        assertEquals(1, service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase()).size());
        // The server stops here.

        service.eraseContent(KB_ID, knowledgeBase(oldTypeSource()));

        assertEquals(List.of(), recordIds());
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
    }

    @Test
    @DisplayName("an announced removal forgets which account the removed source read")
    void anAnnouncedRemovalForgetsTheRecordedAccount() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        stateStore.recordStoreFingerprint(IngestionPipeline.accountKey(key()), "drive-of-alice");
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(List.of(), recordIds());
        assertEquals(Optional.empty(), stateStore.storeFingerprint(IngestionPipeline.accountKey(key())));
    }

    @Test
    @DisplayName("an announcement that came too late, after another update had replaced the source, deletes nothing")
    void aLateAnnouncementDeletesNothing() throws Exception {
        stored(1, knowledgeBase(oldTypeSource()));
        List<Announced> announced = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase());
        // As it is on record before it is confirmed.
        stateStore.recordPendingCleanup(announced.getFirst().cleanup());
        stored(2, knowledgeBase(newTypeSource()));
        chunkWrittenBy("upload-run", "file-1");
        anHourLater();

        retry();

        assertEquals(List.of(), recordIds());
        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertEquals(List.of(), service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase()),
                "nothing is announced for a version that is no longer the newest");
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("an announcement whose version is replaced before it is confirmed is taken back")
    void anAnnouncementOvertakenByAnotherUpdateIsTakenBack() throws Exception {
        stored(1, knowledgeBase(oldTypeSource()));
        when(ragStore.getNewestVersionIncludingDeleted(KB_ID)).thenReturn(1, 2);

        assertEquals(List.of(), service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase()));

        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("a removal stays on record when the run holding the source cannot be read")
    void anUnreadableHolderKeepsTheAnnouncement() throws Exception {
        stored(1, knowledgeBase(oldTypeSource()));
        doThrow(new IllegalStateException("state store is unwell")).when(stateStore).activeRun(key());

        var announced = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()));

        assertEquals(1, announced.size());
        assertEquals(null, announced.getFirst().activeRunId());
        assertEquals(1, recordIds().size());
    }

    @Test
    @DisplayName("a server that stops right after the update leaves a removal that a later retry makes")
    void aStoredUpdateIsStillCleanedUpAfterACrash() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        announcedAndStored(emptyKnowledgeBase());
        retry();
        assertEquals(1, recordIds().size(), "left to the server that stored the update for a moment");

        anHourLater();
        retry();

        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("of two updates of one version, the refused one takes back its own announcement only")
    void overlappingUpdates() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        stored(1, knowledgeBase(oldTypeSource()));
        var refused = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), emptyKnowledgeBase());
        var winning = service.announceRemovals(KB_ID, 1, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()));
        stored(2, knowledgeBase(newTypeSource()));

        service.withdrawAnnounced(refused);

        assertEquals(winning.stream().map(removal -> removal.cleanup().recordId()).toList(), recordIds());
        assertThrows(SourceCleanupPendingException.class,
                () -> service.requireNoConflictAt(KB_ID, newTypeSource(), winning.getFirst().cleanup().destination()));
        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), knowledgeBase(newTypeSource()), winning);
        assertTrue(chunks.segmentsOf("https://example.com/before").isEmpty());
        assertEquals(List.of(), recordIds());
    }

    private RestRagStore rest() {
        return new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class), service, mock(EmbeddingStoreFactory.class));
    }

    @Test
    @DisplayName("a refused update of an old version leaves no record against the source that is live now")
    void aRefusedStaleUpdateLeavesNothing() throws Exception {
        stored(1, knowledgeBase(oldTypeSource()));
        stored(2, knowledgeBase(newTypeSource()));
        chunkWrittenBy("upload-run", "file-1");
        when(ragStore.update(eq(KB_ID), eq(1), any())).thenThrow(new IResourceStore.ResourceModifiedException("stale"));

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> rest().updateRag(KB_ID, 1, emptyKnowledgeBase()));

        assertEquals(List.of(), recordIds());
        anHourLater();
        retry();
        assertEquals(1, chunks.segmentsOf("file-1").size());
    }

    @Test
    @DisplayName("a refused update leaves the removal already owed for the source as it was")
    void aRefusedUpdateKeepsWhatWasOwedBefore() throws Exception {
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        PendingCleanup template = announced.getFirst().cleanup();
        service.withdrawAnnounced(announced);
        // An earlier upload of the same id owes its files only.
        var filesOnly = new PendingCleanup(key() + "@" + template.destination(), KB_ID, template.knowledgeBase(),
                JSON.serialize(RagSourceIngestionService.sourceIdentity(newTypeSource())), Instant.now(), template.destination(), 3,
                Instant.now(), true, "earlier", null);
        stateStore.recordPendingCleanup(filesOnly);
        stored(3, knowledgeBase(oldTypeSource()));
        when(ragStore.update(eq(KB_ID), eq(3), any())).thenThrow(new IResourceStore.ResourceModifiedException("overtaken"));

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> rest().updateRag(KB_ID, 3, emptyKnowledgeBase()));

        assertEquals(List.of(filesOnly), stateStore.pendingCleanups(KB_ID));
    }

    @Test
    @DisplayName("a removal recorded for the source while the announced one is settled stays owed, and is made")
    void aRemovalRecordedMeanwhileIsNotLost() throws Exception {
        chunkWrittenBy("run-1", "https://example.com/before");
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        PendingCleanup template = announced.getFirst().cleanup();
        var other = new PendingCleanup(key() + "@" + template.destination(), KB_ID, template.knowledgeBase(), template.source(),
                Instant.now(), template.destination(), 0, null, false, "other", null);
        embeddingStore.beforeRemove = () -> stateStore.recordPendingCleanup(other);

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(List.of("other"), recordIds());
        embeddingStore.beforeRemove = () -> {
        };
        chunkWrittenBy("run-1", "https://example.com/late");
        retry();
        assertTrue(chunks.segmentsOf("https://example.com/late").isEmpty());
        assertEquals(List.of(), recordIds());
    }

    @Test
    @DisplayName("an announced removal at a store that cannot delete is not owed for ever")
    void anAnnouncedRemovalAtAStoreThatCannotDeleteIsFinal() throws Exception {
        chunks.withoutRemovalSupport();
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    @Test
    @DisplayName("an announced removal that fails stays owed, also when nothing more can be recorded")
    void anAnnouncedRemovalThatFailsStaysOwed() throws Exception {
        chunks.withFailingRemoval();
        List<Announced> announced = announcedAndStored(emptyKnowledgeBase());
        doThrow(new IllegalStateException("state store is unwell")).when(stateStore).recordPendingCleanup(any());

        service.discardRemovedSources(KB_ID, knowledgeBase(oldTypeSource()), emptyKnowledgeBase(), announced);

        assertEquals(List.of(announced.getFirst().cleanup().recordId()), recordIds());
    }

    // === the store variable repointed while a run writes ===

    private final AtomicReference<String> host = new AtomicReference<>("a.internal");
    private final HookedStore storeAtB = new HookedStore(new RecordingEmbeddingStore());

    /** Store A is {@link #embeddingStore}; the variable decides which one opens. */
    private void storesByVariable() {
        when(storeFactory.credentialBinding(any())).thenAnswer(invocation -> Map.of("host", host.get()));
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any()))
                .thenAnswer(invocation -> storeAt(host.get()));
        when(storeFactory.bindingOf(embeddingStore)).thenReturn(Map.of("host", "a.internal"));
        when(storeFactory.bindingOf(storeAtB)).thenReturn(Map.of("host", "b.internal"));
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), anyMap(), any()))
                .thenAnswer(invocation -> storeAt(invocation.<Map<String, String>>getArgument(2).get("host")));
    }

    private HookedStore storeAt(String name) {
        return "a.internal".equals(name) ? embeddingStore : storeAtB;
    }

    private static RagConfiguration atVariable(IngestionSource... sources) {
        RagConfiguration config = knowledgeBase(newTypeSource());
        config.setStoreType("qdrant");
        config.setStoreNamespace("id");
        config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs"));
        config.setSources(List.of(sources));
        return config;
    }

    private static IngestionSource drive(String folder) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection("drive-reader");
        drive.setSharedDriveId("0AbCdEfGhIjKlMnOp");
        drive.setFolderIds(List.of(folder));
        var source = newTypeSource();
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return source;
    }

    /**
     * A run that opened store A, with {@code meanwhile} and the variable repointed
     * to B between its last check and its write. Back when its clean-up is over.
     */
    private void runWritesWhile(IngestionSource source, Runnable meanwhile) throws Exception {
        storesByVariable();
        stored(2, atVariable(source));
        connector.discovery = context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition()));
        driveConnector.discovery = connector.discovery;
        chunks.beforeNextAdd(() -> {
            meanwhile.run();
            host.set("b.internal");
        });
        runToTheEnd(source);
        assertEquals("b.internal", host.get(), "the run did write");
    }

    private void runToTheEnd(IngestionSource source) throws Exception {
        var finished = new CountDownLatch(1);
        assertTrue(service.runAsync(KB_ID, atVariable(source), source, report -> finished.countDown()).isPresent());
        assertTrue(finished.await(30, TimeUnit.SECONDS));
    }

    private void knowledgeBaseIs(RagConfiguration now) {
        try {
            stored(3, now);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void knowledgeBaseCannotBeRead() {
        try {
            doThrow(new IllegalStateException("database down")).when(ragStore).getCurrentResourceId(KB_ID);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private void removalsFail() {
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };
    }

    private void removalsWork() {
        embeddingStore.beforeRemove = () -> {
        };
    }

    /** One record, at store A; held while the variable leads to B. */
    private void owedAtA() {
        PendingCleanup owed = stateStore.pendingCleanups(KB_ID).getFirst();
        assertEquals(1, stateStore.pendingCleanups(KB_ID).size());
        assertEquals(pipeline.destinationOf(KB_ID, atVariable(), Map.of("host", "a.internal")), owed.destination());
        assertFalse(owed.knowledgeBase().contains("a.internal"), "the parameters stay as written");
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "held at B");
        assertEquals(1, chunks.segmentsOf("file-1").size());
    }

    private void settledOnceBackAtA() {
        host.set("a.internal");
        service.retryAllPendingCleanups();
        assertTrue(chunks.segmentsOf("file-1").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    @Test
    @DisplayName("variable repointed during a run whose knowledge base cannot be read at its end: the record names the store it wrote to")
    void anUnreadRunIsOwedWhereItWrote() throws Exception {
        runWritesWhile(newTypeSource(),
                this::knowledgeBaseCannotBeRead);
        assertEquals(1, chunks.segmentsOf("file-1").size());
        doReturn(resourceId(3)).when(ragStore).getCurrentResourceId(KB_ID);
        when(ragStore.read(KB_ID, 3)).thenReturn(atVariable());

        owedAtA();
        settledOnceBackAtA();
    }

    @Test
    @DisplayName("variable repointed during a run whose source is removed: what it wrote is removed where it wrote it")
    void aRemovedSourcesRunIsTakenBackWhereItWrote() throws Exception {
        runWritesWhile(newTypeSource(), () -> {
            service.discardRemovedSources(KB_ID, atVariable(newTypeSource()), atVariable(), List.of());
            knowledgeBaseIs(atVariable());
            // The run's own attempt fails; the clean-up after it is what removes.
            embeddingStore.beforeRemove = () -> {
                removalsWork();
                throw new IllegalStateException("vector store is unwell");
            };
        });

        assertTrue(chunks.segmentsOf("file-1").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    @Test
    @DisplayName("and when that removal fails, it is owed there")
    void aRemovedSourcesRunIsOwedWhereItWrote() throws Exception {
        runWritesWhile(newTypeSource(), () -> {
            service.discardRemovedSources(KB_ID, atVariable(newTypeSource()), atVariable(), List.of());
            knowledgeBaseIs(atVariable());
            removalsFail();
        });
        removalsWork();

        owedAtA();
        settledOnceBackAtA();
    }

    @Test
    @DisplayName("variable repointed during a run whose source changes its scope: what it wrote is removed where it wrote it")
    void aWithdrawnRunIsTakenBackWhereItWrote() throws Exception {
        runWritesWhile(drive("folderOld"), () -> knowledgeBaseIs(atVariable(drive("folderNew"))));

        assertTrue(chunks.segmentsOf("file-1").isEmpty());
        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    @Test
    @DisplayName("and when that removal fails, it is owed there and made although the source is still listed")
    void aWithdrawnRunIsOwedWhereItWrote() throws Exception {
        RagConfiguration updated = atVariable(drive("folderNew"));
        updated.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs", "user", "second"));
        runWritesWhile(drive("folderOld"), () -> {
            knowledgeBaseIs(updated);
            removalsFail();
        });
        removalsWork();

        assertFalse(stateStore.pendingCleanups(KB_ID).getFirst().knowledgeBase().contains("second"),
                "recorded with the parameters the run had, which lead to its store");
        owedAtA();
        assertTrue(stateStore.owedRemovals(IngestionPipeline.stateKey(KB_ID, newTypeSource())).isEmpty(),
                "not left to the next run, which opens the other store");
        settledOnceBackAtA();
    }

    @Test
    @DisplayName("source with another scope: when its content cannot be forgotten, what the run wrote stays and a retry removes it")
    void aWithdrawnRunWaitsUntilTheContentCanBeForgotten() throws Exception {
        runWritesWhile(drive("folderOld"), () -> {
            knowledgeBaseIs(atVariable(drive("folderNew")));
            doThrow(new IllegalStateException("database down")).when(stateStore).invalidateContent(anyString());
        });

        owedAtA();
        doCallRealMethod().when(stateStore).invalidateContent(anyString());
        settledOnceBackAtA();
    }

    @Test
    @DisplayName("a run that wrote nothing leaves no record when the knowledge base cannot be read at its end")
    void aRunThatWroteNothingOwesNothing() throws Exception {
        storesByVariable();
        stored(2, atVariable(newTypeSource()));
        connector.discovery = context -> knowledgeBaseCannotBeRead();

        runToTheEnd(newTypeSource());

        assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
    }

    // === removals of single documents ===

    private static SourceDocument textFile(String id, String text) {
        return new SourceDocument(id, new Content.FileBytes(text.getBytes(StandardCharsets.UTF_8), "text/plain"), null, null, false,
                Map.of(SourceMetadataKeys.TITLE, id, SourceMetadataKeys.CITATION_URL, "doc:" + id));
    }

    @Test
    @DisplayName("the old chunks of a file replaced by an unreadable one are owed a removal when the store fails")
    void aFailedRemovalOfAnUnreadableFileIsQueued() {
        runNewType(context -> context.accept(WorkItem.prefetched(textFile("file-1", "Readable."), context.partition())));
        assertEquals(1, chunks.segmentsOf("file-1").size());
        embeddingStore.beforeRemove = () -> {
            throw new IllegalStateException("vector store is unwell");
        };

        runNewType(context -> context.accept(WorkItem.prefetched(textFile("file-1", " "), context.partition())));

        assertEquals(1, chunks.segmentsOf("file-1").size(), "the delete failed");
        assertTrue(stateStore.lookup(key(), "file-1").orElseThrow().deletionPending());

        embeddingStore.beforeRemove = () -> {
        };
        pipeline.clock = () -> Instant.now().plus(Duration.ofHours(2));
        pipeline.run(KB_ID, knowledgeBase(newTypeSource()), newTypeSource(), Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);
        assertTrue(chunks.segmentsOf("file-1").isEmpty());
    }

    @Test
    @DisplayName("a run that stalls while it stores a new document and lands after its successor takes its chunks back")
    void aLateFirstPublishOfANewDocumentIsTakenBack() {
        List<IngestionReport> successor = new ArrayList<>();
        chunks.beforeNextAdd(() -> {
            String stale = stateStore.activeRun(key()).orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(stale, key(), IngestionRun.Status.CANCELLED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, "reaped"));
            successor.add(runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition()))));
        });

        runNewType(context -> context.accept(WorkItem.prefetched(document("file-1"), context.partition())));

        assertEquals(1, chunks.segmentsOf("file-1").size());
        assertEquals(successor.getFirst().runId(), chunks.segmentsOf("file-1").getFirst().metadata()
                .getString(IngestionPipeline.METADATA_RUN_ID), "the successor's");
    }

    private static IResourceStore.IResourceId resourceId(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return KB_ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }
}
