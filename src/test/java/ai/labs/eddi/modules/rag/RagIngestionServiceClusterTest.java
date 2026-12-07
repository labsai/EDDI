/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.modules.rag.RagIngestionService.METADATA_KB_ID;
import static ai.labs.eddi.modules.rag.RagIngestionService.METADATA_SOURCE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #1312: two instances sharing one vector store. Each "instance" is its
 * own {@link RagIngestionService} — its own document locks — and the two share
 * a lease manager that excludes across them the way the NATS one does across
 * nodes, the vector store, and (in cluster mode, the shared bucket) the status
 * caches. The same scenarios against real NATS are in
 * {@code RagDocumentLeaseIT}.
 */
@DisplayName("RagIngestionService across instances")
class RagIngestionServiceClusterTest {

    private static final String RAG_ID = "65f0aa11bb22cc33dd44ee55";
    private static final String DOC = "policy.txt";

    private final EmbeddingModelFactory models = mock(EmbeddingModelFactory.class);
    private final EmbeddingStoreFactory stores = mock(EmbeddingStoreFactory.class);
    private final InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
    private final FakeClusterLeases cluster = new FakeClusterLeases();
    /** Stands in for the shared buckets: both instances read the same caches. */
    private final CacheFactory sharedCaches = new CacheFactory();

    /** Holds embedding while closed, so a test can act mid-replacement. */
    private volatile CountDownLatch embeddingGate = new CountDownLatch(0);
    private final CountDownLatch embedding = new CountDownLatch(1);

    private RagIngestionService instanceA;
    private RagIngestionService instanceB;
    private RagConfiguration config;
    private String kbId;

    @BeforeEach
    void setUp() {
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                embedding.countDown();
                try {
                    embeddingGate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(store);
        when(stores.getOrCreate(anyString(), any(), any())).thenReturn(store);
        instanceA = new RagIngestionService(models, stores, sharedCaches, cluster);
        instanceB = new RagIngestionService(models, stores, sharedCaches, cluster);
        config = new RagConfiguration();
        config.setName("kb");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("apiKey", "test-key"));
        config.setStoreType("in-memory");
        config.setChunkSize(256);
        config.setChunkOverlap(32);
        kbId = KnowledgeBaseStorage.chunkKbId(RAG_ID, config);
    }

    @Test
    @DisplayName("a delete on B waits for A's replacement and then removes its chunks too")
    void deleteOnAnotherInstanceWaitsForTheReplacement() throws Exception {
        embeddingGate = new CountDownLatch(1);
        String replacing = instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
        assertTrue(embedding.await(5, TimeUnit.SECONDS), "A never started embedding");

        CompletableFuture<DeleteOutcome> delete = CompletableFuture.supplyAsync(() -> instanceB.delete(RAG_ID, DOC, config));
        cluster.awaitAttempts(2); // A's replacement, then B's delete: B is at the contested key
        Thread.sleep(200);
        assertFalse(delete.isDone(), "the delete answered while the replacement was still embedding");

        embeddingGate.countDown();
        assertEquals(DeleteOutcome.DELETED, delete.get(10, TimeUnit.SECONDS));
        awaitStatus(instanceA, replacing, "completed");

        assertEquals(List.of(), storedTexts(), "the replacement's chunks came back after the delete");
    }

    @Test
    @DisplayName("a delete that cannot wait out the replacement on another instance answers BUSY and removes nothing")
    void deleteGivesUpWhileTheReplacementHoldsTheDocument() throws Exception {
        embeddingGate = new CountDownLatch(1);
        instanceB.deleteLockTimeout = Duration.ofMillis(200);
        try {
            instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
            assertTrue(embedding.await(5, TimeUnit.SECONDS));

            assertEquals(DeleteOutcome.BUSY, instanceB.delete(RAG_ID, DOC, config));
            verify(stores, never()).getOrCreate(anyString(), any(), any());
        } finally {
            embeddingGate.countDown();
        }
    }

    @Test
    @DisplayName("a delete whose cluster lease cannot be had answers BUSY and leaves the document alone")
    void deleteWithoutALeaseIsBusy() {
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));
        cluster.unavailable.set(LeaseUnavailableException.Reason.DEGRADED);

        assertEquals(DeleteOutcome.BUSY, instanceA.delete(RAG_ID, DOC, config));

        assertEquals(List.of("Refunds within 30 days."), storedTexts());
    }

    @Test
    @DisplayName("a delete whose lease was lost before the removal answers BUSY and leaves the document alone")
    void deleteOnALostLeaseIsBusy() {
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));
        cluster.loseEveryLease.set(true);

        assertEquals(DeleteOutcome.BUSY, instanceA.delete(RAG_ID, DOC, config));

        assertEquals(List.of("Refunds within 30 days."), storedTexts());
        assertEquals(1, cluster.released.get(), "the lost lease is still released");
    }

    @Test
    @DisplayName("a delete removes the document under the lease and releases it")
    void deleteRemovesTheDocumentUnderTheLease() {
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));

        assertEquals(DeleteOutcome.DELETED, instanceA.delete(RAG_ID, DOC, config));

        assertEquals(List.of(), storedTexts());
        assertEquals(1, cluster.acquired.size());
        assertEquals(1, cluster.released.get());
    }

    @Test
    @DisplayName("two replacements on two instances leave exactly one version")
    void concurrentReplacementsOnTwoInstancesLeaveOneVersion() throws Exception {
        embeddingGate = new CountDownLatch(1);
        String first = instanceA.ingest(RAG_ID, "Refunds within 30 days.", DOC, config, true);
        assertTrue(embedding.await(5, TimeUnit.SECONDS));
        String second = instanceB.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
        cluster.awaitAttempts(2); // B is at the key A holds
        Thread.sleep(100);
        embeddingGate.countDown();

        awaitStatus(instanceA, first, "completed");
        awaitStatus(instanceB, second, "completed");
        assertEquals(List.of("Refunds within 47 days."), storedTexts());
    }

    @Test
    @DisplayName("a replacement that lost its lease before storing writes nothing")
    void replacementThatLostItsLeaseStoresNothing() {
        cluster.loseEveryLease.set(true);

        String id = instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
        String status = awaitFinished(instanceA, id);

        assertTrue(status.startsWith("failed") && status.contains("lost the lease"), status);
        assertEquals(List.of(), storedTexts(), "an expired holder finished its write");
        assertEquals(1, cluster.released.get(), "the lost lease is still released");
    }

    @Test
    @DisplayName("a lease lost between store and cleanup skips the cleanup and says both versions may remain")
    void leaseLostBeforeTheCleanupSkipsIt() {
        var spied = spy(store);
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(spied);
        doAnswer(call -> {
            call.callRealMethod();
            cluster.loseEveryLease.set(true);
            return null;
        }).when(spied).addAll(anyList(), anyList());
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));

        String id = instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
        String status = awaitFinished(instanceA, id);

        assertTrue(status.startsWith("failed"), status);
        assertNotNull(instanceA.getWarning(RAG_ID, id));
        assertEquals(List.of("Refunds within 30 days.", "Refunds within 47 days."), storedTexts(),
                "the cleanup ran without the lease");
    }

    @Test
    @DisplayName("a grant narrowed while the replacement waited for its lease stops it before embedding or touching the store")
    void grantNarrowedDuringTheLeaseWaitStopsTheReplacement() {
        doThrow(new SecretResolver.SecretNotGrantedException("narrowed")).when(models).requireGranted(any(), any(), any());

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true));

        assertTrue(status.startsWith("failed") && status.contains("narrowed"), status);
        assertEquals(1, embedding.getCount(), "nothing was sent to the provider");
        verify(stores, never()).getOrCreateForIngestion(anyString(), any(), any());
        assertEquals(1, cluster.released.get());
    }

    @Test
    @DisplayName("a store grant narrowed while the document was embedded stops the write and keeps the previous version")
    void storeGrantNarrowedDuringEmbeddingStopsTheWrite() {
        Map<String, String> builtWith = Map.of("password", "${vault:store-key}");
        when(stores.bindingOf(any())).thenReturn(builtWith);
        doThrow(new SecretResolver.SecretNotGrantedException("store narrowed")).when(stores).requireGranted(any(), eq(builtWith), any());
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true));

        assertTrue(status.startsWith("failed") && status.contains("store narrowed"), status);
        assertEquals(0, embedding.getCount(), "the document was embedded before the check");
        assertEquals(List.of("Refunds within 30 days."), storedTexts(), "nothing written, nothing removed");
        assertEquals(1, cluster.released.get());
    }

    @Test
    @DisplayName("a store grant refused after embedding records no model or vector size for the knowledge base (#1179)")
    void refusedStoreGrantRecordsNoVectorSpace() {
        var guard = mock(VectorSpaceGuard.class);
        instanceA.vectorSpaceGuard = guard;
        Map<String, String> builtWith = Map.of("password", "${vault:store-key}");
        when(stores.bindingOf(any())).thenReturn(builtWith);
        doThrow(new SecretResolver.SecretNotGrantedException("store narrowed")).when(stores).requireGranted(any(), eq(builtWith), any());

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true));

        assertTrue(status.startsWith("failed") && status.contains("store narrowed"), status);
        assertEquals(0, embedding.getCount(), "refused after the provider answered");
        // Both of these can record the knowledge base's model or size: an empty one
        // would stay bound to this run's model and refuse a corrected configuration.
        verify(guard, never()).requireCompatibleForWrite(anyString(), any(), any());
        verify(guard, never()).verifyDimension(anyString(), any(), anyInt(), anyBoolean());
        assertTrue(storedTexts().isEmpty(), "nothing written");
    }

    @Test
    @DisplayName("a store grant narrowed while the new version was written stops the removal and says both versions remain")
    void storeGrantNarrowedDuringTheWriteStopsTheRemoval() {
        Map<String, String> builtWith = Map.of("password", "${vault:store-key}");
        when(stores.bindingOf(any())).thenReturn(builtWith);
        // Checked after embedding and again right before the write; the third check,
        // before the removal, is the one that refuses.
        doNothing().doNothing().doThrow(new SecretResolver.SecretNotGrantedException("store narrowed")).when(stores).requireGranted(any(),
                eq(builtWith), any());
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));

        String id = instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);
        String status = awaitFinished(instanceA, id);

        assertTrue(status.startsWith("failed") && status.contains("store narrowed"), status);
        assertNotNull(instanceA.getWarning(RAG_ID, id));
        assertEquals(List.of("Refunds within 30 days.", "Refunds within 47 days."), storedTexts(), "written, then not removed");
        assertEquals(1, cluster.released.get());
    }

    @Test
    @DisplayName("the lease is released when the replacement fails")
    void leaseIsReleasedWhenTheReplacementFails() {
        var failing = spy(store);
        doThrow(new RuntimeException("connection reset")).when(failing).removeAll(any(Filter.class));
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(failing);

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true));

        // The store's own text stays in the log; the status carries the fixed sentence.
        assertEquals("failed: " + RagFailures.GENERIC, status);
        verify(failing).removeAll(any(Filter.class));
        assertEquals(1, cluster.acquired.size());
        assertEquals(1, cluster.released.get());
        assertTrue(cluster.free(cluster.acquired.get(0)), "the document stays held after a failed replacement");
    }

    @Test
    @DisplayName("a replacement whose lease cannot be had at all fails and touches nothing")
    void replacementWithoutALeaseFails() {
        cluster.unavailable.set(LeaseUnavailableException.Reason.DEGRADED);

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true));

        assertTrue(status.startsWith("failed") && status.contains("NATS"), status);
        assertEquals(List.of(), storedTexts());
        verify(stores, never()).getOrCreateForIngestion(anyString(), any(), any());
    }

    @Test
    @DisplayName("a document name with line breaks never reaches a status or a log record as one")
    void lineBreaksInTheNameAreNeutralisedInTheFailureStatus() {
        cluster.unavailable.set(LeaseUnavailableException.Reason.TIMEOUT);

        String status = awaitFinished(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", "a\nb\rc.txt", config, true));

        assertTrue(status.startsWith("failed"), status);
        assertFalse(status.contains("\n") || status.contains("\r"), status);
    }

    @Test
    @DisplayName("a lease granted long after the delete's wait is refused: BUSY, nothing removed, the lease released")
    void aLateGrantIsNotUsed() throws Exception {
        store.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Refunds within 30 days.",
                Metadata.from(METADATA_SOURCE, DOC).put(METADATA_KB_ID, kbId)));
        instanceA.deleteLockTimeout = Duration.ofMillis(50);
        cluster.grantDelayMillis.set(2_000);

        assertEquals(DeleteOutcome.BUSY, instanceA.delete(RAG_ID, DOC, config));

        assertEquals(List.of("Refunds within 30 days."), storedTexts());
        // The grant lands after the caller gave up; it is released the moment it does.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (cluster.released.get() < 1 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertEquals(1, cluster.released.get(), "the late grant must not stay held");
    }

    @Test
    @DisplayName("an ingestion without replace takes no lease")
    void appendingTakesNoLease() {
        awaitStatus(instanceA, instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, false), "completed");

        assertEquals(List.of(), cluster.acquired);
    }

    @Test
    @DisplayName("the lease key is per document and never carries the name in clear")
    void leaseKeyIsAHashOfTheDocument() {
        String key = RagIngestionService.documentLeaseKey(kbId, "Customer contract ACME.pdf");

        assertTrue(key.startsWith(IConversationLeaseManager.RAG_DOCUMENT + "h_"), key);
        assertFalse(key.contains("ACME"), key);
        assertTrue(key.matches("[A-Za-z0-9_.=/-]+"), "not a valid NATS KV key: " + key);
        assertNotEquals(key, RagIngestionService.documentLeaseKey(kbId, "other.pdf"));
        assertNotEquals(key, RagIngestionService.documentLeaseKey("another-kb", "Customer contract ACME.pdf"));
        // The scope a cleanup deletes by is the tag and the name — so that is the key.
        // Two configurations whose names collide share both, and so share the lease.
        RagConfiguration sameName = new RagConfiguration();
        sameName.setName("kb");
        assertEquals(key, RagIngestionService.documentLeaseKey(KnowledgeBaseStorage.chunkKbId("65f0aa11bb22cc33dd44ee66", sameName),
                "Customer contract ACME.pdf"));
    }

    @Test
    @DisplayName("the status and warning of an ingestion on A can be read on B")
    void statusIsReadableOnTheOtherInstance() {
        var unsupported = spy(store);
        doThrow(new UnsupportedOperationException("no")).when(unsupported).removeAll(any(Filter.class));
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(unsupported);

        String id = instanceA.ingest(RAG_ID, "Refunds within 47 days.", DOC, config, true);

        awaitStatus(instanceB, id, "completed");
        assertNotNull(instanceB.getWarning(RAG_ID, id), "B must see the warning A wrote");
    }

    private List<String> storedTexts() {
        return store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100)
                .minScore(0.0).build()).matches().stream().map(match -> match.embedded().text()).sorted().toList();
    }

    private static String awaitFinished(RagIngestionService service, String id) {
        long deadline = System.currentTimeMillis() + 10_000;
        String status = service.getStatus(RAG_ID, id);
        while (("pending".equals(status) || "processing".equals(status)) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
            status = service.getStatus(RAG_ID, id);
        }
        return status;
    }

    private static void awaitStatus(RagIngestionService service, String id, String expected) {
        assertEquals(expected, awaitFinished(service, id));
    }

    /**
     * Leases shared by every instance built on it: one permit per key, so a key
     * held through one instance is refused to the other until released.
     */
    static final class FakeClusterLeases implements IConversationLeaseManager {
        final Map<String, Semaphore> permits = new ConcurrentHashMap<>();
        final List<String> acquired = new CopyOnWriteArrayList<>();
        final AtomicInteger released = new AtomicInteger();
        /** Acquisitions started: one is counted just before it blocks on the key. */
        final AtomicInteger attempts = new AtomicInteger();
        /** Delays every grant by this long, whatever the caller's wait. */
        final AtomicLong grantDelayMillis = new AtomicLong();
        final AtomicBoolean loseEveryLease = new AtomicBoolean();
        final AtomicReference<LeaseUnavailableException.Reason> unavailable = new AtomicReference<>();

        /**
         * Waits until {@code n} acquisitions have started — B has reached the contested
         * key.
         */
        void awaitAttempts(int n) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (attempts.get() < n) {
                assertTrue(System.nanoTime() < deadline, "only " + attempts.get() + " of " + n + " acquisitions started");
                Thread.sleep(5);
            }
        }

        boolean free(String key) {
            return permits.get(key).availablePermits() == 1;
        }

        @Override
        public CompletionStage<LeaseHandle> acquireKey(String key, Duration maxWait) {
            return CompletableFuture.supplyAsync(() -> {
                attempts.incrementAndGet();
                if (unavailable.get() != null) {
                    throw new LeaseUnavailableException(unavailable.get(), null, "unavailable");
                }
                try {
                    if (!permits.computeIfAbsent(key, k -> new Semaphore(1)).tryAcquire(maxWait.toNanos(), TimeUnit.NANOSECONDS)) {
                        throw new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, "other-node", "held");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                if (grantDelayMillis.get() > 0) {
                    try {
                        Thread.sleep(grantDelayMillis.get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                acquired.add(key);
                return new FakeHandle(key);
            });
        }

        @Override
        public Optional<LeaseHandle> tryAcquireKey(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void release(LeaseHandle handle) {
            if (((FakeHandle) handle).released.compareAndSet(false, true)) {
                released.incrementAndGet();
                permits.get(handle.key()).release();
            }
        }

        @Override
        public Optional<LeaseInfo> peekKey(String key) {
            return Optional.empty();
        }

        @Override
        public int heldCount() {
            return (int) permits.values().stream().filter(p -> p.availablePermits() == 0).count();
        }

        final class FakeHandle implements LeaseHandle {
            final String key;
            final AtomicBoolean released = new AtomicBoolean();

            FakeHandle(String key) {
                this.key = key;
            }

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
                return loseEveryLease.get();
            }

            @Override
            public void onLost(Runnable callback) {
            }
        }
    }
}
