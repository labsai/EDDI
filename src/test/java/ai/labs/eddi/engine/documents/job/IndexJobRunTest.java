/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.Availability;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Mode;
import ai.labs.eddi.engine.documents.search.SemanticDocumentSearch;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.secrets.SecretAccess;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * An index job end to end through the real job service, sweeper and runner,
 * with the real outline, structure and index stages over a real PDF: the job
 * requested by {@link DocumentIndexing} runs to READY, the root then reads as
 * indexed for its owner, and a semantic search returns its pages.
 */
@DisplayName("Index job — request, run, search")
class IndexJobRunTest {

    private static final String CONVERSATION = "65a1b2c3d4e5f6a7b8c9d0e1";
    private static final String ROOT = "65a1b2c3d4e5f6a7b8c9d0f0";
    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final Reference INDEX = new Reference(INDEX_ID, null);

    @TempDir
    Path dir;

    private IAttachmentStore store;
    private InMemoryDocumentJobStore jobs;
    private DocumentJobService service;
    private DocumentJobSweeper sweeper;
    private DocumentIndexing indexing;
    private MutableClock clock;
    private SemanticDocumentSearch search;
    private InMemoryEmbeddingStore<TextSegment> vectors;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-20T10:00:00Z"));
        jobs = new InMemoryDocumentJobStore();
        jobs.written = clock::instant;
        store = spy(new InMemoryAttachmentStore().put(ROOT, "manual.pdf", "application/pdf", PdfFixtures.outlined(3, 4), CONVERSATION));
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(store);
        DocumentJobMetrics metrics = new DocumentJobMetrics(new SimpleMeterRegistry());
        DocumentJobLimits limits = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        service = new DocumentJobService(jobs, instance, mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
        DocumentWorkDir workDir = new DocumentWorkDir(dir.resolve("work"), "node-a", "boot1", 256L * 1024 * 1024);
        DocumentJobRunner runner = new DocumentJobRunner(service, jobs, () -> store, workDir, DocumentJobRunLimits::defaults, () -> 5,
                () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, metrics, Runnable::run,
                2, clock);
        runner.workDirWait = Duration.ZERO;

        vectors = new InMemoryEmbeddingStore<>();
        var models = mock(EmbeddingModelFactory.class);
        var stores = mock(EmbeddingStoreFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(vectors);
        when(stores.getOrCreate(anyString(), any(), any())).thenReturn(vectors);
        RagIngestionService ingestion = new RagIngestionService(models, stores, new CacheFactory());
        RagConfiguration config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);

        PdfStructureExtractor extractor = new PdfStructureExtractor();
        OutlineStage outline = new OutlineStage(extractor);
        StructureStage structure = new StructureStage(extractor, outline);
        IndexStage index = new IndexStage(reference -> config, ingestion, () -> (DocumentSpendGate) null);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> "node-a/boot1", () -> List.of(outline, structure, index),
                runner, clock);
        indexing = new DocumentIndexing(() -> service, () -> store, () -> "structure-v1:window-pages=5", reference -> config, Optional::empty);
        search = new SemanticDocumentSearch(ingestion, (VectorSpaceGuard) null, null);
    }

    @Test
    @DisplayName("a requested index job runs to READY and the document is then searched semantically")
    void requestRunSearch() {
        Availability requested = indexing.request(ROOT, CONVERSATION, "user-1", INDEX);
        assertEquals(DocumentIndexing.State.PENDING, requested.state(), requested.sentence());

        sweeper.sweep();

        DocumentJob job = jobs.read(requested.job().id()).orElseThrow();
        assertEquals(State.READY, job.state(), job.reason());
        assertEquals(12, job.progress().pagesTotal());
        Availability ready = indexing.availability(ROOT, CONVERSATION, INDEX);
        assertEquals(DocumentIndexing.State.READY, ready.state(), ready.sentence());

        DocumentSearchResult result = search.search(ready, ROOT, "chapter text", null, 5, null, SecretAccess.agent("agent-1"));

        assertEquals(Mode.SEMANTIC, result.mode());
        assertFalse(result.passages().isEmpty());
        assertTrue(result.passages().stream().allMatch(p -> p.pages().from() >= 1 && p.pages().to() <= 12));
        assertEquals(1, result.searched().size());
        assertEquals(12, result.searched().get(0).to());
    }

    @ParameterizedTest
    @ValueSource(strings = {"listDerived", "open", "ownerOf", "mid-stream"})
    @DisplayName("an attachment store that cannot be read while the document is indexed: the job waits, and is done once it is back")
    void storeOutageWhileIndexing(String at) throws Exception {
        var down = new IAttachmentStore.AttachmentStoreException("Failed to read an attachment",
                new SQLException("Connection to db refused", "08001"));
        var job = indexing.request(ROOT, CONVERSATION, "user-1", INDEX).job();
        doAnswer(call -> { // the index stage begins with this call: the ones before it still read
            switch (at) {
                case "listDerived" -> throw down;
                case "open" -> doThrow(down).when(store).open(anyString(), anyString());
                case "ownerOf" -> doThrow(down).when(store).ownerOf(anyString(), anyString());
                default -> doReturn(new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new SocketException("Connection reset");
                    }
                }).when(store).open(anyString(), anyString());
            }
            return call.callRealMethod();
        }).when(store).listDerived(anyString(), any(), anyString());
        sweeper.sweep();
        DocumentJob waiting = jobs.read(job.id()).orElseThrow();
        assertEquals(State.QUEUED, waiting.state(), at + ": " + waiting.reason());
        assertEquals(1, waiting.attempts(), at);
        assertEquals(12, waiting.progress().pagesDone(), "it was the index stage that met it");

        reset(store);
        clock.advance(SWEEP);
        sweeper.sweep();
        assertEquals(State.READY, jobs.read(job.id()).orElseThrow().state(), at);
    }

    private static final Duration SWEEP = Duration.ofSeconds(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS);

    @Test
    @DisplayName("an outage that outlasts every attempt: later searches ask again, not before the cool-down, and the document is indexed")
    void indexedAfterALongOutage() throws Exception {
        String id = indexing.request(ROOT, CONVERSATION, "user-1", INDEX).job().id();
        doThrow(new IAttachmentStore.AttachmentStoreException("Failed to read an attachment",
                new SQLException("Connection to db refused", "08001"))).when(store)
                .listDerived(anyString(), any(), anyString());
        sweeper.sweep();
        Availability delayed = indexing.request(ROOT, CONVERSATION, "user-1", INDEX);
        assertEquals(DocumentIndexing.State.PENDING, delayed.state());
        assertTrue(delayed.sentence().contains("delayed") && delayed.sentence().contains("tried again automatically"), delayed.sentence());
        for (int i = 0; i < 2; i++) {
            clock.advance(SWEEP);
            sweeper.sweep();
        }
        assertEquals(State.FAILED, jobs.read(id).orElseThrow().state());

        reset(store); // the outage ends
        clock.advance(DocumentJobService.FIRST_COOL_DOWN.minusSeconds(1));
        Availability early = indexing.request(ROOT, CONVERSATION, "user-1", INDEX);
        assertEquals(DocumentIndexing.State.UNAVAILABLE, early.state(), "no new attempts on every search");
        assertTrue(early.sentence().contains("15 minutes"), early.sentence());
        assertEquals(State.FAILED, jobs.read(id).orElseThrow().state());

        clock.advance(Duration.ofSeconds(1));
        assertEquals(DocumentIndexing.State.PENDING, indexing.request(ROOT, CONVERSATION, "user-1", INDEX).state());
        sweeper.sweep();
        assertEquals(DocumentIndexing.State.READY, indexing.request(ROOT, CONVERSATION, "user-1", INDEX).state());
        assertEquals(id, indexing.availability(ROOT, CONVERSATION, INDEX).job().id(), "the same job");
    }

    @Test
    @DisplayName("an index job that read every page is the document read, unless it cut it into other windows")
    void readingStatusCountsTheIndexJob() {
        indexing.request(ROOT, CONVERSATION, "user-1", INDEX);
        sweeper.sweep();

        var processing = new DocumentProcessing(() -> service, () -> null, () -> 5);
        assertEquals(DocumentProcessing.Phase.READY, processing.status(ROOT).phase());
        var otherWindows = new DocumentProcessing(() -> service, () -> null, () -> 7);
        assertEquals(DocumentProcessing.Phase.NOT_STARTED, otherWindows.status(ROOT).phase());
    }
}
