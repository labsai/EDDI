/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException.Reason;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.engine.cluster.lease.LocalLeaseManager;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Refused;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate.Admission;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.PreparedSegment;
import ai.labs.eddi.modules.rag.RagFailures;
import ai.labs.eddi.modules.rag.RagIngestionService;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("IndexStage")
class IndexStageTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final String USER = "user-1";

    private final InMemoryEmbeddingStore<TextSegment> vectors = new InMemoryEmbeddingStore<>();
    private InMemoryAttachmentStore store;
    private EmbeddingModelFactory models;
    private EmbeddingStoreFactory stores;
    private RagIngestionService ingestion;
    private RagConfiguration config;
    private DocumentSpendGate spendGate;
    private IndexStage stage;
    /** Thrown by every embedding call, when set. */
    private RuntimeException modelFailure;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", 1, CONV);
        models = mock(EmbeddingModelFactory.class);
        stores = mock(EmbeddingStoreFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                if (modelFailure != null) {
                    throw modelFailure;
                }
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(vectors);
        when(stores.getOrCreate(anyString(), any(), any())).thenReturn(vectors);
        ingestion = new RagIngestionService(models, stores, new CacheFactory());
        config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);
        spendGate = mock(DocumentSpendGate.class);
        when(spendGate.admit(any(), anyDouble())).thenReturn(new Admission(true, null, Double.NaN, Double.NaN, 0.0, null));
        stage = new IndexStage(reference -> INDEX_ID.equals(reference.id()) ? config : null, ingestion, () -> spendGate);
        window(1, "First page about pumps.", "Second page about valves.");
        window(3, "Third page about seals.");
    }

    private void window(int first, String... texts) throws Exception {
        int last = first + texts.length - 1;
        List<Block> blocks = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            blocks.add(new TextBlock(first + i, 10f, 0, texts[i], false));
        }
        var part = new WindowPart(first, last, new int[texts.length], List.of(), false, List.of(), blocks, false);
        store.storeDerived(DocumentParts.encodeText(part), DocumentParts.MIME, DocumentParts.textFileName(first, last),
                Derivation.of(BOOK, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(first, last)), CONV);
    }

    private static DocumentJob job(String ownerKey) {
        String hash = DocumentIndexJobs.configHash("structure-v1:window-pages=2", new Reference(INDEX_ID, null), ownerKey);
        return DocumentJob.queued(OwnerScope.CONVERSATION, ownerKey, BOOK, DocumentIndexJobs.STAGES, hash, new ActingAs(USER, List.of(), null),
                USER, Instant.now()).withId("job-1");
    }

    private List<TextSegment> chunks() {
        return vectors.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100).minScore(0.0)
                .build()).matches().stream().map(EmbeddingMatch::embedded).toList();
    }

    private Set<String> texts() {
        return chunks().stream().map(TextSegment::text).collect(Collectors.toSet());
    }

    private void previousIndex() {
        ingestion.ingestPrepared(INDEX_ID, config, List.of(new PreparedSegment("previous index", Map.of("page", 1))), "doclib|" + CONV, BOOK);
    }

    @Test
    @DisplayName("indexes every page of every window under the root's owner, with its page, and replaces the previous index")
    void indexesEveryWindow() throws Exception {
        previousIndex();

        stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE));

        assertEquals(Set.of("First page about pumps.", "Second page about valves.", "Third page about seals."), texts());
        for (TextSegment chunk : chunks()) {
            assertEquals("doclib|" + CONV, chunk.metadata().getString(IngestionPipeline.METADATA_SOURCE_KEY));
            assertEquals(BOOK, chunk.metadata().getString(IngestionPipeline.METADATA_DOCUMENT_ID));
            assertEquals("doclib:" + INDEX_ID, chunk.metadata().getString(KnowledgeBaseStorage.METADATA_KB_ID));
        }
        assertEquals(3, chunks().stream().filter(c -> "Third page about seals.".equals(c.text())).findFirst().orElseThrow().metadata()
                .getInteger(IndexStage.META_PAGE));
    }

    @Test
    @DisplayName("a root whose owner is no longer the job's is not indexed")
    void ownerChangedRefuses() {
        store.owner(BOOK, new OwnerRef(OwnerScope.USER, "tenant-x", USER));

        assertThrows(Refused.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
        assertTrue(chunks().isEmpty());
    }

    @Test
    @DisplayName("a job moved to the root's new owner, but requested for the old one, embeds nothing")
    void movedJobRefuses() {
        store.owner(BOOK, new OwnerRef(OwnerScope.TEAM, "t.engineering", USER));
        // What rekeyOwner leaves: the new owner's key, the old owner's hash.
        DocumentJob moved = DocumentJob.queued(OwnerScope.TEAM, "t.engineering", BOOK, DocumentIndexJobs.STAGES, job(CONV).configHash(),
                new ActingAs(USER, List.of(), null), USER, Instant.now()).withId("job-1");
        var context = new FakeContext(moved, store, Integer.MAX_VALUE);
        context.reader = CONV;

        assertThrows(Refused.class, () -> stage.run(context));
        assertTrue(chunks().isEmpty());
    }

    @Test
    @DisplayName("an index that is no longer eligible fails the stage before anything is written")
    void ineligibleIndexRefuses() {
        config.setDocumentIndex(false);

        assertThrows(Refused.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
        assertTrue(chunks().isEmpty());
    }

    @Test
    @DisplayName("a job stopped between windows writes nothing more and discards its partial chunks, keeping the previous index")
    void stoppedMidwayDiscards() throws Exception {
        previousIndex();

        // heartbeats: before window 1, after window 1, then before window 2 fails
        stage.run(new FakeContext(job(CONV), store, 2));

        assertEquals(Set.of("previous index"), texts());
    }

    @ParameterizedTest(name = "allowed to publish {0} times")
    @ValueSource(ints = {0, 1, 2})
    @DisplayName("a run that may no longer publish neither appends nor replaces, and keeps the previous index")
    void lostClaimPublishesNothingMore(int allowed) throws Exception {
        previousIndex();
        RagIngestionService watched = spy(ingestion);
        var watchedStage = new IndexStage(reference -> config, watched, () -> spendGate);
        var context = new FakeContext(job(CONV), store, Integer.MAX_VALUE);
        context.publishes = allowed;

        watchedStage.run(context);

        // two windows, then the replacement: each asks first
        verify(watched, times(allowed)).appendPrepared(any(), any(), any(), any(), any(), any());
        verify(watched, never()).finalizePrepared(any(), any(), any(), any());
        assertEquals(Set.of("previous index"), texts());
    }

    @Test
    @DisplayName("a run whose claim is taken over while it waits for the lease removes only its own chunks")
    void supersededWhileWaitingForTheLease() throws Exception {
        previousIndex();
        var context = new FakeContext(job(CONV), store, Integer.MAX_VALUE);
        var leases = new LocalLeaseManager() {
            private int asked;

            @Override
            public CompletionStage<LeaseHandle> acquireKey(String key, Duration maxWait) {
                // The third lease of the run is the one for removing the other chunks: before
                // it is granted, another run has taken the job over and indexed the document.
                if (++asked == 3) {
                    ingestion.ingestPrepared(INDEX_ID, config, List.of(new PreparedSegment("replacement", Map.of("page", 1))),
                            "doclib|" + CONV, BOOK);
                    context.publishes = 0;
                }
                return super.acquireKey(key, maxWait);
            }
        };
        var superseded = new IndexStage(reference -> config, new RagIngestionService(models, stores, new CacheFactory(), leases),
                () -> spendGate);

        superseded.run(context);

        assertEquals(3, leases.asked);
        assertEquals(Set.of("replacement"), texts());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"connect", "add", "replace"})
    @DisplayName("a vector store that cannot be reached sends the job back to the queue as an attempt, with a reason without the driver's text")
    void unreachableStoreIsNamed(String at) throws Exception {
        var down = new IllegalStateException(new SQLException("Connection to db.internal:5432 refused, user eddi", "08001"));
        EmbeddingStore<TextSegment> broken = spy(vectors);
        switch (at) {
            case "connect" -> when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenThrow(down);
            case "add" -> {
                doThrow(down).when(broken).addAll(any(), any());
                when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(broken);
            }
            default -> {
                doThrow(down).when(broken).removeAll(any(Filter.class));
                when(stores.getOrCreate(anyString(), any(), any())).thenReturn(broken);
            }
        }

        var postponed = assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));

        assertTrue(postponed.countsAsAttempt(), "an outage that never ends does not postpone forever");
        assertEquals("the vector store of the document index could not be reached", postponed.lastReason());
        assertEquals(postponed.lastReason(), postponed.getMessage());
    }

    /**
     * Leases that are refused from the {@code from}-th on, or are lost while held.
     */
    private static final class Leases extends LocalLeaseManager {
        private final int from;
        private final Reason refusal;
        private int asked;

        Leases(int from, Reason refusal) {
            this.from = from;
            this.refusal = refusal;
        }

        @Override
        public CompletionStage<LeaseHandle> acquireKey(String key, Duration maxWait) {
            if (++asked < from) {
                return super.acquireKey(key, maxWait);
            }
            if (refusal != null) {
                return CompletableFuture.failedFuture(new LeaseUnavailableException(refusal, null, "at nats.internal"));
            }
            LeaseHandle lost = mock(LeaseHandle.class);
            when(lost.isLost()).thenReturn(true);
            return CompletableFuture.completedFuture(lost);
        }

        @Override
        public boolean refusesNewLeases() {
            return refusal == Reason.DRAINING;
        }
    }

    static Stream<Arguments> leases() {
        return Stream.of(Arguments.of(Reason.DRAINING, false, Outage.NONE), Arguments.of(Reason.SHUTTING_DOWN, false, Outage.NONE),
                Arguments.of(Reason.TIMEOUT, true, Outage.NONE), Arguments.of(Reason.DEGRADED, true, Outage.DOCUMENT_INDEX),
                Arguments.of(null, true, Outage.NONE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("leases")
    @DisplayName("a lease that is refused or lost sends the job back to the queue; a drained or stopping node uses up no attempt")
    void withoutTheLease(Reason refusal, boolean counts, Outage outage) {
        previousIndex();
        // the first window, the second one, and the removal of the previous index
        for (int from = 1; from <= 3; from++) {
            var leases = new Leases(from, refusal);
            var service = new RagIngestionService(models, stores, new CacheFactory(), leases);
            stage = new IndexStage(reference -> config, service, () -> spendGate);
            assertEquals(refusal == Reason.DRAINING, stage.paused());

            var postponed = assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));

            assertEquals(counts, postponed.countsAsAttempt());
            assertEquals(outage, postponed.outage());
            assertFalse(postponed.waitsFor().contains("internal"), postponed.waitsFor());
            assertEquals(from, leases.asked);
            assertEquals(Set.of("previous index"), texts(), "nothing partial stays");
        }
    }

    @Test
    @DisplayName("during an outage the partial chunks cannot be removed either: the job still waits")
    void outageAlsoFailsTheDiscard() {
        var down = new IllegalStateException(new ConnectException("Connection refused: db.internal"));
        EmbeddingStore<TextSegment> broken = spy(vectors);
        doThrow(down).when(broken).addAll(any(), any());
        doThrow(down).when(broken).removeAll(any(Filter.class));
        when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(broken);
        when(stores.getOrCreate(anyString(), any(), any())).thenReturn(broken);

        assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
    }

    @Test
    @DisplayName("an index configuration that cannot be read is an outage of the index only when the connection failed")
    void unreadableConfiguration() {
        for (var cause : List.of(new SQLException("Connection refused", "08001"), new SQLException("permission denied", "42501"))) {
            var broken = new IndexStage(reference -> {
                throw new IllegalStateException("Could not read RAG configuration", cause);
            }, ingestion, () -> spendGate);

            var postponed = assertThrows(Postponed.class, () -> broken.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));

            assertTrue(postponed.countsAsAttempt());
            assertEquals("08001".equals(cause.getSQLState()) ? Outage.DOCUMENT_INDEX : Outage.NONE, postponed.outage(), cause.getMessage());
        }
    }

    @Test
    @DisplayName("an embedding provider that cannot be reached sends the job back too; one that refuses the key does not")
    void unreachableProvider() {
        modelFailure = new IllegalStateException(new ConnectException("Connection refused: embed.internal"));
        var postponed = assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
        assertTrue(postponed.countsAsAttempt());
        assertEquals("the embedding provider of the document index could not be reached", postponed.lastReason());

        var refusal = new IllegalStateException(new IOException("HTTP 401 invalid api key"));
        modelFailure = refusal;
        assertEquals(refusal,
                assertThrows(IllegalStateException.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE))));
    }

    @Test
    @DisplayName("what the stage throws for refused credentials still says so")
    void refusedCredentials() {
        modelFailure = new AuthenticationException("401 sk-live-abc");
        var thrown = assertThrows(RuntimeException.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
        assertEquals("the embedding provider refused the configured credentials", RagFailures.credentialsRefused(thrown).orElseThrow());
    }

    @Test
    @DisplayName("a vector store that answers with an error is not reported as unreachable")
    void refusingStoreIsNotUnreachable() {
        when(stores.getOrCreateKeepingDocuments(anyString(), any(), any()))
                .thenThrow(new IllegalStateException(new SQLException("permission denied", "42501")));

        assertThrows(IllegalStateException.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
    }

    @Test
    @DisplayName("a daily spend ceiling postpones the job with nothing written")
    void dailyCeilingPostpones() {
        when(spendGate.admit(any(), anyDouble())).thenReturn(new Admission(false, DocumentSpendGate.Refusal.USER_DAILY_CEILING, 5.0, 5.0, 0.1,
                "The user's daily document spend of $5.00 is reached."));

        assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
        assertTrue(chunks().isEmpty());
    }

    @Test
    @DisplayName("a ceiling reached after a window was embedded postpones as an attempt and discards the partial run")
    void midRunCeilingCountsAsAnAttempt() throws Exception {
        previousIndex();
        Admission granted = new Admission(true, null, Double.NaN, Double.NaN, 0.0, null);
        Admission refused = new Admission(false, DocumentSpendGate.Refusal.USER_DAILY_CEILING, 5.0, 5.0, 0.1, "ceiling");
        // the whole document, window one, then window two
        when(spendGate.admit(any(), anyDouble())).thenReturn(granted, granted, refused);

        Postponed postponed = assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));

        assertTrue(postponed.countsAsAttempt(), "the next run starts again from the first window");
        assertEquals(Set.of("previous index"), texts());
    }

    @Test
    @DisplayName("the whole document is admitted once before the first window, then each window")
    void wholeDocumentAdmittedFirst() throws Exception {
        stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE));

        // the document, then its two windows
        verify(spendGate, times(3)).admit(any(), anyDouble());
    }

    @Test
    @DisplayName("a ceiling reached before anything was embedded postpones without using an attempt")
    void upFrontCeilingIsNotAnAttempt() {
        when(spendGate.admit(any(), anyDouble())).thenReturn(new Admission(false, DocumentSpendGate.Refusal.USER_DAILY_CEILING, 5.0, 5.0, 9.0,
                "ceiling"));

        Postponed postponed = assertThrows(Postponed.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));

        assertTrue(!postponed.countsAsAttempt());
        verify(spendGate, times(1)).admit(any(), anyDouble());
    }

    @Test
    @DisplayName("a tenant budget refusal fails the job")
    void tenantBudgetRefuses() {
        when(spendGate.admit(any(), anyDouble())).thenReturn(new Admission(false, DocumentSpendGate.Refusal.TENANT_BUDGET, Double.NaN,
                Double.NaN, 0.1, "The tenant's budget is spent."));

        assertThrows(Refused.class, () -> stage.run(new FakeContext(job(CONV), store, Integer.MAX_VALUE)));
    }

    @Test
    @DisplayName("a job without an index in its hash is refused")
    void noIndexRefuses() {
        DocumentJob plain = DocumentJob.queued(OwnerScope.CONVERSATION, CONV, BOOK, DocumentIndexJobs.STAGES, "structure-v1:window-pages=2",
                ActingAs.NOBODY, null, Instant.now()).withId("job-2");
        assertThrows(Refused.class, () -> stage.run(new FakeContext(plain, store, Integer.MAX_VALUE)));
    }

    @Test
    @DisplayName("the usage priced for an embedding call names provider/model")
    void usageNamesTheModel() {
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "text-embedding-3-small"));
        Map<String, Object> usage = IndexStage.usage(config, 42);
        assertEquals(42L, usage.get("inputTokens"));
        assertEquals("openai/text-embedding-3-small", usage.get("pricingModel"));
    }

    /**
     * A running job's context; heartbeats succeed {@code beats} times and
     * {@link #mayPublish()} {@code publishes} times.
     */
    static final class FakeContext implements DocumentJobStage.Context {
        private final DocumentJob job;
        private final IAttachmentStore store;
        private int beats;
        private int publishes = Integer.MAX_VALUE;
        private boolean stopped;
        /** Who reads the root; {@code null}: the job's owner. */
        private String reader;
        private Progress progress = new Progress(2, List.of(), 3, 3, 0.0);

        FakeContext(DocumentJob job, IAttachmentStore store, int beats) {
            this.job = job;
            this.store = store;
            this.beats = beats;
        }

        @Override
        public DocumentJob job() {
            return job;
        }

        @Override
        public Progress progress() {
            return progress;
        }

        @Override
        public boolean heartbeat(Progress update) {
            if (stopped || beats-- <= 0) {
                stopped = true;
                return false;
            }
            if (update != null) {
                progress = update;
            }
            return true;
        }

        @Override
        public boolean stopped() {
            return stopped;
        }

        @Override
        public boolean mayPublish() {
            if (stopped || publishes-- <= 0) {
                stopped = true;
                return false;
            }
            return true;
        }

        @Override
        public DocumentJobRunLimits runLimits() {
            return DocumentJobRunLimits.defaults();
        }

        @Override
        public IAttachmentStore attachments() {
            return store;
        }

        @Override
        public String readingConversation() {
            return reader != null ? reader : job.ownerKey();
        }

        @Override
        public Path pdf() {
            throw new IllegalStateException("the index stage never opens the PDF");
        }

        @Override
        public PdfWindowReader.Options reading() {
            throw new IllegalStateException("the index stage never reads the PDF");
        }

        @Override
        public int windowPages() {
            return 2;
        }

        @Override
        public void checkTime() {
        }

        @Override
        public boolean chargePages(int pages) {
            return true;
        }

        @Override
        public long maxPartBytes() {
            return Long.MAX_VALUE;
        }
    }
}
