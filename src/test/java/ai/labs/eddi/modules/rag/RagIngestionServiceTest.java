/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.secrets.SecretAccess;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.caching.SharedKvCache;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.InMemorySharedKv;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.ThrottledEmbeddingModel;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import java.sql.BatchUpdateException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import dev.langchain4j.data.embedding.Embedding;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;

class RagIngestionServiceTest {

    /** The RAG configuration id the tests ingest into unless they say otherwise. */
    private static final String KB = "test-kb";

    @Mock
    private EmbeddingModelFactory embeddingModelFactory;
    @Mock
    private EmbeddingStoreFactory embeddingStoreFactory;
    @Mock
    private EmbeddingModel embeddingModel;
    @Mock
    private EmbeddingStore<TextSegment> embeddingStore;

    private RagIngestionService service;

    @BeforeEach
    void setUp() {
        openMocks(this);
        service = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, new CacheFactory());
    }

    @Test
    void ingest_shouldReturnIngestionId() {
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(embeddingModel);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(embeddingStore);
        when(embeddingModel.embed(any(TextSegment.class)))
                .thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));

        var config = createConfig();

        String ingestionId = service.ingest("test-kb", "Hello world document content.", "test-doc.txt", config);

        assertNotNull(ingestionId);
        assertFalse(ingestionId.isBlank());
    }

    /**
     * Ingestion must ask for a DOCUMENT model.
     * <p>
     * This and its counterpart in {@code RagContextProviderTest} are what make the
     * fix real: the decorator can be perfect and the defect survives if both call
     * sites still ask for the same role. They did — both called a single-argument
     * {@code getOrCreate} with the same configuration, so they shared one cache
     * entry, and Gemini's {@code taskType} (default {@code RETRIEVAL_DOCUMENT}) was
     * applied to queries too.
     */
    @Test
    void ingest_asksForADocumentModel() {
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(embeddingModel);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(embeddingStore);
        when(embeddingModel.embed(any(TextSegment.class)))
                .thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));

        service.ingest("test-kb", "Hello world document content.", "test-doc.txt", createConfig());

        // ingest() hands the work to a virtual thread, so the factory call has not
        // necessarily happened yet when ingest() returns.
        var role = ArgumentCaptor.forClass(EmbeddingInputType.class);
        verify(embeddingModelFactory, timeout(5000).atLeastOnce()).getOrCreate(any(), role.capture(), any());
        assertEquals(EmbeddingInputType.DOCUMENT, role.getValue(),
                "text being stored must be embedded as a DOCUMENT");
    }

    @Test
    void ingest_runsTheVirtualThreadUnderTheOrgOfTheRequestThatStartedIt() throws Exception {
        CompletableFuture<Optional<OrgId>> seenByTheStoreFactory = new CompletableFuture<>();
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(embeddingModel);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenAnswer(invocation -> {
            seenByTheStoreFactory.complete(OrgContext.current());
            return embeddingStore;
        });
        when(embeddingModel.embed(any(TextSegment.class))).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        OrgId org = OrgId.DEFAULT;

        OrgContext.runAs(org, () -> service.ingest("test-kb", "Hello world document content.", "test-doc.txt", createConfig()));

        assertEquals(Optional.of(org), seenByTheStoreFactory.get(5, TimeUnit.SECONDS),
                "the thread the ingestion runs on is not the request's: the org must travel with the work");
    }

    @Test
    void getStatus_shouldReturnPendingInitially() {
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(embeddingModel);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(embeddingStore);

        var config = createConfig();
        String ingestionId = service.ingest("test-kb", "Content", "doc.txt", config);

        // Status should be either pending or processing (virtual thread may have
        // started)
        String status = service.getStatus(KB, ingestionId);
        assertTrue(status.equals("pending") || status.equals("processing") || status.equals("completed") || status.startsWith("failed"),
                "Status should be a valid state, got: " + status);
    }

    @Test
    void getStatus_unknownId_shouldReturnUnknown() {
        String status = service.getStatus(KB, "non-existent-id");
        assertEquals("unknown", status);
    }

    /**
     * With {@code replace}, the second ingestion of a name supersedes the first —
     * against the real in-memory store, so the metadata filter is exercised rather
     * than a mock that accepts anything.
     */
    @Test
    void replace_supersedesThePreviousVersionOfTheSameName() {
        var store = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(store);

        awaitCompleted(service.ingest("test-kb", "Refunds within 30 days.", "policy.txt", createConfig(), false));
        awaitCompleted(service.ingest("test-kb", "Shipping takes 5 days.", "shipping.txt", createConfig(), false));
        awaitCompleted(service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true));

        assertEquals(List.of("Refunds within 47 days.", "Shipping takes 5 days."), storedTexts(store),
                "the old policy.txt is gone, the new one and the unrelated document remain");
    }

    @Test
    void withoutReplace_bothVersionsAreKept() {
        var store = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(store);

        awaitCompleted(service.ingest("test-kb", "Refunds within 30 days.", "policy.txt", createConfig(), false));
        awaitCompleted(service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig()));

        assertEquals(List.of("Refunds within 30 days.", "Refunds within 47 days."), storedTexts(store));
    }

    /**
     * Chunks ingested before chunks carried an ingestion id have no such key. A
     * replacement must still supersede them, or every document ingested before the
     * upgrade could never be replaced.
     */
    @Test
    void replace_alsoSupersedesChunksWrittenWithoutAnIngestionId() {
        var store = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(store);
        var legacy = TextSegment.from("Refunds within 30 days.", Metadata.from("source", "policy.txt").put("kbId", "test-kb"));
        store.add(Embedding.from(new float[]{1f, 0f}), legacy);

        awaitCompleted(service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true));

        assertEquals(List.of("Refunds within 47 days."), storedTexts(store));
    }

    @Test
    void replace_onAStoreThatCannotDeleteByMetadata_completesWithAWarning() {
        wireRealStore(embeddingStore);
        doThrow(new UnsupportedOperationException("not supported")).when(embeddingStore).removeAll(any(Filter.class));

        String id = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true);
        awaitCompleted(id);

        assertNotNull(service.getWarning(KB, id), "the operator is told the old version is still retrievable");
        verify(embeddingStore).addAll(anyList(), anyList());
    }

    @Test
    void replace_whoseCleanupFails_failsAndSaysBothVersionsMayRemain() {
        wireRealStore(embeddingStore);
        doThrow(new RuntimeException("connection reset")).when(embeddingStore).removeAll(any(Filter.class));

        String id = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true);
        long deadline = System.currentTimeMillis() + 5000;
        while (service.getStatus(KB, id).equals("pending") || service.getStatus(KB, id).equals("processing")) {
            assertTrue(System.currentTimeMillis() < deadline, "ingestion did not finish");
            Thread.onSpinWait();
        }

        assertTrue(service.getStatus(KB, id).startsWith("failed"), service.getStatus(KB, id));
        assertNotNull(service.getWarning(KB, id), "the status must say the new version is stored alongside the old");
    }

    /**
     * Rotation between build and failure: the embedding factory builds a client
     * from {@code apiKey}, the reference is rotated, and the in-flight client then
     * fails echoing the secret it holds. The factory captured exactly that secret,
     * and the ingestion hands it to the redactor; the redactor's own resolution now
     * returns the rotated value, which would not match.
     */
    private String[] ingestAfterRotation(String apiKey, String heldSecret, String echoed) throws Exception {
        return ingestAfterRotation("openai", apiKey, heldSecret, echoed);
    }

    private String[] ingestAfterRotation(String provider, String apiKey, String heldSecret, String echoed) throws Exception {
        Map<String, String> vault = new HashMap<>(Map.of("${vault:kb-key}", heldSecret));
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
            resolved.replaceAll((k, v) -> vault.getOrDefault(v, v));
            return resolved;
        });
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> vault.getOrDefault(inv.getArgument(0), inv.getArgument(0)));
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        var credentials = new ResolvedCredentials();
        var factory = new EmbeddingModelFactory(variables, secretResolver);
        factory.useResolvedCredentials(credentials);
        var config = createConfig();
        config.setEmbeddingProvider(provider);
        config.setEmbeddingParameters(Map.of("apiKey", apiKey));
        EmbeddingModel built = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        if ("gemini".equals(provider)) {
            // A document-role ingestion model comes back inside the throttle decorator
            // (outermost), around the role decorator; the credentials are recorded
            // against that outermost object, which the heldBy assertion below checks.
            assertEquals("ThrottledEmbeddingModel", built.getClass().getSimpleName(), "Gemini comes back wrapped");
        }
        assertEquals(Set.of(heldSecret), credentials.heldBy(built), "the factory captures the secret itself, not the whole value");

        vault.put("${vault:kb-key}", "rotated-" + "t".repeat(12));
        // The client in flight: it holds what the factory captured for the built one.
        EmbeddingModel inFlight = mock(EmbeddingModel.class);
        credentials.record(inFlight, credentials.heldBy(built));
        when(inFlight.embedAll(anyList())).thenThrow(new IllegalStateException("401: key " + echoed + " was revoked"));
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(inFlight);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(embeddingStore);
        var redactor = new KnowledgeBaseFailureRedactor(secretResolver, variables);
        redactor.resolvedCredentials = credentials;
        service.failureRedactor = redactor;
        service.resolvedCredentials = credentials;

        List<String> logged = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                // One entry per record, added whole: the waiter below must never see
                // a record's message without its parameters.
                StringBuilder line = new StringBuilder(String.valueOf(record.getMessage()));
                if (record.getParameters() != null) {
                    for (Object parameter : record.getParameters()) {
                        line.append('\n').append(parameter);
                    }
                }
                if (record.getThrown() != null) {
                    line.append('\n').append(record.getThrown());
                }
                logged.add(line.toString());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger julLogger = Logger.getLogger(RagIngestionService.class.getName());
        Level previous = julLogger.getLevel();
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        String status;
        try {
            String id = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", config);
            long deadline = System.currentTimeMillis() + 5000;
            while (service.getStatus(KB, id).equals("pending") || service.getStatus(KB, id).equals("processing")) {
                assertTrue(System.currentTimeMillis() < deadline, "ingestion did not finish");
                Thread.onSpinWait();
            }
            status = service.getStatus(KB, id);
            // The status is stored before the failure is logged, on the ingestion thread.
            while (logged.stream().noneMatch(line -> line.contains("failed for KB"))) {
                assertTrue(System.currentTimeMillis() < deadline + 5000, "the failure was not logged: " + logged);
                Thread.onSpinWait();
            }
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previous);
        }
        return new String[]{status, String.join("\n", logged)};
    }

    @Test
    void rotatedSecretEmbeddedInAValue_isScrubbedFromStatusAndLog() throws Exception {
        String secret = "embedded-" + "s".repeat(12);

        String[] result = ingestAfterRotation("prefix-${vault:kb-key}", secret, secret);

        // The status is a fixed sentence, never the provider's text (RagFailures);
        // only the log carries that text, redacted.
        assertEquals("failed: " + RagFailures.GENERIC, result[0]);
        assertFalse(result[0].contains(secret), result[0]);
        assertFalse(result[0].contains("was revoked"), result[0]);
        assertTrue(result[1].contains("was revoked"), "the redacted provider text is logged: " + result[1]);
        assertFalse(result[1].contains(secret), result[1]);
    }

    @Test
    void rotatedShortSecret_withholdsTheStatusAndLog() throws Exception {
        String shortSecret = "q".repeat(3);

        String[] result = ingestAfterRotation("${vault:kb-key}", shortSecret, shortSecret);

        assertEquals("failed: " + RagFailures.GENERIC, result[0]);
        assertFalse(result[0].contains("was revoked"), result[0]);
        assertFalse(result[1].contains("was revoked"), result[1]);
        assertFalse(result[1].contains("key " + shortSecret), result[1]);
    }

    @Test
    void rotatedShortSecretOfAWrappedModel_withholdsTheStatusAndLog() throws Exception {
        String shortSecret = "g".repeat(3);

        String[] result = ingestAfterRotation("gemini", "${vault:kb-key}", shortSecret, shortSecret);

        assertEquals("failed: " + RagFailures.GENERIC, result[0]);
        assertFalse(result[0].contains("was revoked"), result[0]);
        assertFalse(result[1].contains("was revoked"), result[1]);
        assertFalse(result[1].contains("key " + shortSecret), result[1]);
    }

    /**
     * A failure with no message of its own whose cause quotes a short store
     * password: the stored status is the generic text, whatever the top-level
     * message is.
     */
    @Test
    void failureWithANullMessage_andAShortPasswordInItsCause_storesTheGenericStatus() {
        String shortPassword = "v".repeat(5);
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        service.failureRedactor = new KnowledgeBaseFailureRedactor(secretResolver, variables);
        when(embeddingModelFactory.getOrCreate(any(), any(), any()))
                .thenThrow(new RuntimeException((String) null, new IllegalStateException("password authentication failed: " + shortPassword)));
        var config = createConfig();
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("user", "eddi", "password", shortPassword));

        String id = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", config);
        long deadline = System.currentTimeMillis() + 5000;
        while (service.getStatus(KB, id).equals("pending") || service.getStatus(KB, id).equals("processing")) {
            assertTrue(System.currentTimeMillis() < deadline, "ingestion did not finish");
            Thread.onSpinWait();
        }

        String status = service.getStatus(KB, id);
        assertEquals("failed: " + RagFailures.GENERIC, status);
        assertFalse(status.contains(shortPassword), status);
        assertFalse(status.contains("password authentication failed"), status);
    }

    /**
     * POST /ingest answers 202 on one node, and the poll that follows can land on
     * any other: with the status in a node-local cache, N-1 of N polls in a cluster
     * answered 404 for an ingestion that was running or done.
     */
    @Test
    void statusAndWarning_writtenOnOneNode_areReadOnAnother() {
        ISharedKv bucket = new InMemorySharedKv("RAG_INGESTION", Duration.ofHours(1));
        var nodeA = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, sharedThrough(bucket));
        var nodeB = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, sharedThrough(bucket));
        wireRealStore(embeddingStore);
        doThrow(new UnsupportedOperationException("not supported")).when(embeddingStore).removeAll(any(Filter.class));

        String id = nodeA.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true);
        assertNotEquals(RagIngestionService.STATUS_UNKNOWN, nodeB.getStatus(KB, id), "the poll on the other node finds the ingestion");
        long deadline = System.currentTimeMillis() + 5000;
        while (!"completed".equals(nodeA.getStatus(KB, id)) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }

        // Status and warning share one bucket: neither may overwrite the other.
        assertEquals("completed", nodeB.getStatus(KB, id));
        assertEquals(nodeA.getWarning(KB, id), nodeB.getWarning(KB, id));
        assertNotNull(nodeB.getWarning(KB, id), "the warning travels with the status");
        assertNull(nodeB.getWarning(KB, "another-id"));
        assertEquals(RagIngestionService.STATUS_UNKNOWN, nodeB.getStatus(KB, "warning:" + id), "a warning is never read as a status");
    }

    /**
     * The status endpoint checks access on the knowledge base in its path, while an
     * ingestion id is global: a caller with access to knowledge base B who holds an
     * ingestion id of A must not read A's status (a document name, or a failure
     * message) by polling it through B — on any node of a cluster.
     */
    @Test
    void statusAndWarning_ofOneKnowledgeBase_areUnknownThroughAnother() {
        ISharedKv bucket = new InMemorySharedKv("RAG_INGESTION", Duration.ofHours(1));
        var nodeA = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, sharedThrough(bucket));
        var nodeB = new RagIngestionService(embeddingModelFactory, embeddingStoreFactory, sharedThrough(bucket));
        wireRealStore(embeddingStore);
        doThrow(new UnsupportedOperationException("not supported")).when(embeddingStore).removeAll(any(Filter.class));

        String id = nodeA.ingest(ALPHA_ID, "Refunds within 47 days.", "secret-policy.txt", createConfig(), true);
        long deadline = System.currentTimeMillis() + 5000;
        while (!"completed".equals(nodeA.getStatus(ALPHA_ID, id)) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }

        assertEquals("completed", nodeB.getStatus(ALPHA_ID, id), "the owning knowledge base still reads it, on another node");
        assertNotNull(nodeB.getWarning(ALPHA_ID, id));
        for (RagIngestionService node : List.of(nodeA, nodeB)) {
            assertEquals(RagIngestionService.STATUS_UNKNOWN, node.getStatus(BETA_ID, id), "polled through another knowledge base");
            assertNull(node.getWarning(BETA_ID, id), "a warning is not read through another knowledge base either");
        }
    }

    /**
     * A node's cache factory in cluster mode: its own node-local cache, written
     * through to the bucket every node shares.
     */
    private static ICacheFactory sharedThrough(ISharedKv bucket) {
        var local = new CacheFactory();
        return new ICacheFactory() {
            @Override
            public <K, V> ICache<K, V> getCache(String cacheName) {
                return new SharedKvCache<>(local.getCache(cacheName), bucket, false);
            }

            @Override
            public <K, V> ICache<K, V> getCache(String cacheName, Duration ttl) {
                return new SharedKvCache<>(local.getCache(cacheName, ttl), bucket, false);
            }
        };
    }

    @Test
    void withoutReplace_nothingIsRemovedAndThereIsNoWarning() {
        wireRealStore(embeddingStore);

        String id = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), false);
        awaitCompleted(id);

        verify(embeddingStore, never()).removeAll(any(Filter.class));
        assertNull(service.getWarning(KB, id));
    }

    /**
     * Two replacements of one name each store, then delete every other ingestion's
     * chunks under it. Interleaved — both store before either deletes — each
     * deletion takes the other's new chunks and the document is left with none. The
     * store below holds the first write until a second one arrives (or a second
     * passes), forcing exactly that interleaving when nothing serializes the two.
     */
    @Test
    void concurrentReplacementsOfOneNameLeaveOneVersion() throws Exception {
        var bothWriting = new CountDownLatch(2);
        var store = new InMemoryEmbeddingStore<TextSegment>() {
            @Override
            public void addAll(List<String> ids, List<Embedding> embeddings, List<TextSegment> embedded) {
                bothWriting.countDown();
                try {
                    bothWriting.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.addAll(ids, embeddings, embedded);
            }
        };
        wireRealStore(store);

        String first = service.ingest("test-kb", "Refunds within 30 days.", "policy.txt", createConfig(), true);
        String second = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true);
        awaitCompleted(first);
        awaitCompleted(second);

        List<String> stored = storedTexts(store);
        assertEquals(1, stored.size(), "exactly one version must survive two concurrent replacements: " + stored);
    }

    /**
     * Two knowledge bases in one physical store — two with an explicit shared
     * table, or two 6.5.0-layout ones that were (until now) always merged. A
     * replacement by one of them must not delete a document of the same name that
     * belongs to the other, and every chunk carries the id of the knowledge base
     * that wrote it, which is what retrieval filters on.
     */
    @Test
    void replaceInASharedStoreOnlyTouchesItsOwnKnowledgeBase() {
        var shared = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(shared);
        var alpha = createConfig();
        alpha.setName("same-name");
        alpha.setStoreNamespace("id");
        var beta = createConfig();
        beta.setName("same-name");
        beta.setStoreNamespace("id");

        awaitCompleted(ALPHA_ID, service.ingest(ALPHA_ID, "ALPHA policy text.", "policy.txt", alpha, false));
        awaitCompleted(BETA_ID, service.ingest(BETA_ID, "BETA policy text.", "policy.txt", beta, true));

        assertEquals(List.of("ALPHA policy text.", "BETA policy text."), storedTexts(shared),
                "beta's replace=true must not delete alpha's document of the same name");
        var alphaOnly = shared.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f}))
                .maxResults(10).minScore(0.0).filter(EmbeddingStoreFactory.retrievalFilter(ALPHA_ID, alpha)).build())
                .matches().stream().map(match -> match.embedded().text()).toList();
        assertEquals(List.of("ALPHA policy text."), alphaOnly, "alpha's retrieval filter must see only alpha's chunks");
    }

    @Test
    void ingestionAddressesTheStoreByTheConfigurationId() {
        wireRealStore(new InMemoryEmbeddingStore<>());
        var config = createConfig();
        config.setStoreNamespace("id");

        awaitCompleted(ALPHA_ID, service.ingest(ALPHA_ID, "text", "doc", config, false));

        verify(embeddingStoreFactory).getOrCreateForIngestion(eq(ALPHA_ID), same(config), any());
    }

    // --- delete ---

    /**
     * Against the real in-memory store: the named document goes — every version of
     * it, including chunks written before chunks carried an ingestion id — and
     * nothing else does, not another document, not another knowledge base's
     * document of the same name, and not an ingestion source's chunks.
     */
    @Test
    void delete_removesOnlyTheNamedDocumentOfThisKnowledgeBase() {
        var shared = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(shared);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(shared);
        var alpha = createConfig();
        alpha.setStoreNamespace("id");
        var beta = createConfig();
        beta.setStoreNamespace("id");

        awaitCompleted(ALPHA_ID, service.ingest(ALPHA_ID, "Refunds within 30 days.", "policy.txt", alpha, false));
        awaitCompleted(ALPHA_ID, service.ingest(ALPHA_ID, "Refunds within 47 days.", "policy.txt", alpha, false));
        awaitCompleted(ALPHA_ID, service.ingest(ALPHA_ID, "Shipping takes 5 days.", "shipping.txt", alpha, false));
        awaitCompleted(BETA_ID, service.ingest(BETA_ID, "BETA policy text.", "policy.txt", beta, false));
        shared.add(Embedding.from(new float[]{1f, 0f}),
                TextSegment.from("Legacy policy.", Metadata.from("source", "policy.txt").put("kbId", ALPHA_ID)));
        // What an ingestion source writes: its name as sourceName, never "source".
        shared.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("Crawled policy page.",
                Metadata.from("documentId", "policy.txt").put("sourceName", "policy.txt").put("sourceKey", ALPHA_ID + ":web")
                        .put("kbId", ALPHA_ID)));
        clearInvocations(embeddingStoreFactory);

        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.delete(ALPHA_ID, "policy.txt", alpha));

        assertEquals(List.of("BETA policy text.", "Crawled policy page.", "Shipping takes 5 days."), storedTexts(shared));
        verify(embeddingStoreFactory).getOrCreate(eq(ALPHA_ID), same(alpha), any());
        verify(embeddingStoreFactory, never()).getOrCreateForIngestion(eq(ALPHA_ID), any(), any());
    }

    @Test
    void delete_ofANameNothingWasIngestedUnder_isNotAnError() {
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(new InMemoryEmbeddingStore<>());

        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.delete("test-kb", "nothing.txt", createConfig()));
    }

    @Test
    void delete_withoutAName_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> service.delete("test-kb", " ", createConfig()));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    void delete_onAStoreThatCannotDeleteByMetadata_saysSo() {
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(embeddingStore);
        doThrow(new UnsupportedOperationException("not supported")).when(embeddingStore).removeAll(any(Filter.class));

        assertEquals(RagIngestionService.DeleteOutcome.UNSUPPORTED, service.delete("test-kb", "policy.txt", createConfig()));
    }

    @Test
    void delete_whoseStoreFails_throwsAndReleasesTheLock() {
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(embeddingStore);
        doThrow(new RuntimeException("connection reset")).when(embeddingStore).removeAll(any(Filter.class));
        var config = createConfig();

        assertThrows(RuntimeException.class, () -> service.delete("test-kb", "policy.txt", config));

        var lock = service.documentLock("test-kb", "policy.txt");
        assertFalse(lock.isLocked(), "a failed delete must not keep the document locked");
    }

    /**
     * A delete waits for a replacement of the same name: run between the
     * replacement's store and its cleanup, it would take the new chunks too. The
     * replacement below is held inside its write; the delete must not get through
     * until it finishes, and then removes the replacement's chunks as well.
     */
    @Test
    void delete_waitsForAReplacementOfTheSameName() throws Exception {
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = new InMemoryEmbeddingStore<TextSegment>() {
            @Override
            public void addAll(List<String> ids, List<Embedding> embeddings, List<TextSegment> embedded) {
                writing.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.addAll(ids, embeddings, embedded);
            }
        };
        wireRealStore(store);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(store);
        var config = createConfig();

        String replacing = service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", config, true);
        assertTrue(writing.await(5, TimeUnit.SECONDS), "the replacement did not start writing");

        service.deleteLockTimeout = Duration.ofMillis(100);
        assertEquals(RagIngestionService.DeleteOutcome.BUSY, service.delete("test-kb", "policy.txt", config),
                "a delete must not run while a replacement of the same name holds the document");
        // Another name is not held up.
        assertEquals(RagIngestionService.DeleteOutcome.DELETED, service.delete("test-kb", "other.txt", config));

        service.deleteLockTimeout = Duration.ofSeconds(5);
        var deleted = new CompletableFuture<RagIngestionService.DeleteOutcome>();
        Thread.startVirtualThread(() -> deleted.complete(service.delete("test-kb", "policy.txt", config)));
        release.countDown();

        assertEquals(RagIngestionService.DeleteOutcome.DELETED, deleted.get(5, TimeUnit.SECONDS));
        awaitCompleted(replacing);
        assertEquals(List.of(), storedTexts(store), "the delete ran after the replacement and removed its chunks");
    }

    private static final String ALPHA_ID = "65f0aa11bb22cc33dd44ee55";
    private static final String BETA_ID = "65f0aa11bb22cc33dd44ee66";

    private String awaitFinished(String ingestionId) {
        long deadline = System.currentTimeMillis() + 5000;
        String status = service.getStatus(KB, ingestionId);
        while (("pending".equals(status) || "processing".equals(status)) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
            status = service.getStatus(KB, ingestionId);
        }
        return status;
    }

    @Test
    void aKnowledgeBaseWhoseStoreHoldsAnotherEmbeddingSpace_isNotWritten() {
        wireRealStore(embeddingStore);
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        doThrow(new VectorSpaceMismatchException("holds emb-8, configured other-8")).when(guard).requireCompatibleForWrite(anyString(), any(),
                any());
        service.vectorSpaceGuard = guard;

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        // The reason, in words, reaches whoever polls the status.
        assertEquals("failed: holds emb-8, configured other-8", awaitFinished(id));
        verify(embeddingStore, never()).addAll(anyList(), anyList());
    }

    @Test
    void aReembedThatStartsWhileTheDocumentIsEmbedded_stopsTheWrite() {
        // The first check passes; a re-embed on another node takes its claim while
        // the provider is answering, and the check right before the write sees it.
        wireRealStore(embeddingStore);
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        doNothing().doThrow(new VectorSpaceMismatchException("being re-embedded")).when(guard).requireNoReembedInFlight(anyString(), any());
        service.vectorSpaceGuard = guard;

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        assertEquals("failed: being re-embedded", awaitFinished(id));
        verify(guard, times(2)).requireNoReembedInFlight(eq(KB), any());
        verify(embeddingStore, never()).addAll(anyList(), anyList());
    }

    @Test
    void aReembedWhoseRemovalMissedTheWrite_isMetAfterTheWrite_andTheChunksAreTakenOut() {
        // Both checks before the write pass; the re-embed claims, marks and removes
        // while the write is in flight, so its delete does not see these rows. The
        // check after the write meets it, and the ingestion takes its own chunks out.
        var store = new InMemoryEmbeddingStore<TextSegment>();
        wireRealStore(store);
        awaitCompleted(service.ingest(KB, "Shipping takes 3 days.", "other.txt", createConfig()));
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        doNothing().doNothing().doThrow(new VectorSpaceMismatchException("being re-embedded")).when(guard)
                .requireNoReembedInFlight(anyString(), any());
        service.vectorSpaceGuard = guard;

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        assertEquals("failed: being re-embedded", awaitFinished(id));
        verify(guard, times(3)).requireNoReembedInFlight(eq(KB), any());
        assertEquals(List.of("Shipping takes 3 days."), storedTexts(store),
                "only this ingestion's chunks are taken out again, nothing else");
    }

    @Test
    void anEmbeddingThatFails_recordsNoModel() {
        // A first ingestion whose provider call fails has written nothing: recording
        // its model would refuse the corrected configuration of an empty knowledge
        // base.
        wireRealStore(embeddingStore);
        when(embeddingModel.embedAll(anyList())).thenThrow(new IllegalStateException("model not found"));
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(embeddingModel);
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        service.vectorSpaceGuard = guard;

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        assertTrue(awaitFinished(id).startsWith("failed"));
        verify(guard).requireCompatibleBeforeEmbedding(eq(KB), any());
        verify(guard, never()).requireCompatibleForWrite(anyString(), any());
        verify(guard, never()).requireCompatibleForWrite(anyString(), any(), any());
        verify(embeddingStore, never()).addAll(anyList(), anyList());
    }

    @Test
    void theFirstEmbeddingIsCheckedAgainstTheStoreBeforeAnythingIsWritten() {
        wireRealStore(embeddingStore);
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        doThrow(new VectorSpaceMismatchException("vectors of 2 dimensions, table made for 1536")).when(guard)
                .verifyDimension(anyString(), any(), anyInt(), anyBoolean());
        service.vectorSpaceGuard = guard;

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        assertEquals("failed: vectors of 2 dimensions, table made for 1536", awaitFinished(id));
        // The fake model returns two numbers per segment. Checked without recording
        // anything, before the model is recorded: a refused size leaves no model
        // record that would refuse the corrected configuration.
        verify(guard).verifyDimension(eq(KB), any(), eq(2), eq(false));
        verify(guard, never()).requireCompatibleForWrite(anyString(), any(), any());
        verify(embeddingStore, never()).addAll(anyList(), anyList());
    }

    @Test
    void aDriverFailureIsNotHandedToWhoeverPollsTheStatus() {
        wireRealStore(embeddingStore);
        doThrow(new RuntimeException("insert failed", new BatchUpdateException(
                "Batch entry 0 INSERT INTO eddi_kbid_x (embedding_id, embedding, text, metadata) VALUES (...)", new int[0])))
                .when(embeddingStore).addAll(anyList(), anyList());

        String id = service.ingest(KB, "Refunds within 47 days.", "policy.txt", createConfig());

        String status = awaitFinished(id);
        assertTrue(status.startsWith("failed: "), status);
        assertFalse(status.contains("INSERT") || status.contains("Batch entry"), status);
    }

    /**
     * The factory records a model's binding against the instance it built; the
     * deadline-bound copy the ingestion embeds with has none. The grant check must
     * therefore use the built model's binding, or a real factory model is refused.
     */
    @Test
    void replace_checksTheGrantAgainstTheBindingOfTheBuiltModelNotTheDeadlineCopy() {
        EmbeddingModel delegate = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        EmbeddingModel built = ThrottledEmbeddingModel.of(delegate, "gemini", 0, false, null, d -> {
        }, Instant::now);
        Map<String, String> binding = Map.of("apiKey", "${vault:kb-key}");
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(built);
        when(embeddingModelFactory.bindingOf(any())).thenAnswer(inv -> inv.getArgument(0) == built ? binding : null);
        doAnswer(inv -> {
            if (inv.getArgument(1) == null) {
                throw new SecretResolver.SecretNotGrantedException("no binding recorded");
            }
            return null;
        }).when(embeddingModelFactory).requireGranted(any(), any(), any());
        var store = new InMemoryEmbeddingStore<TextSegment>();
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(store);

        awaitCompleted(service.ingest("test-kb", "Refunds within 47 days.", "policy.txt", createConfig(), true));

        assertEquals(List.of("Refunds within 47 days."), storedTexts(store));
    }

    private void wireRealStore(EmbeddingStore<TextSegment> store) {
        EmbeddingModel fixed = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{1f, 0f})).toList());
            }
        };
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(fixed);
        when(embeddingStoreFactory.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(store);
    }

    private void awaitCompleted(String ingestionId) {
        awaitCompleted(KB, ingestionId);
    }

    private void awaitCompleted(String ragConfigId, String ingestionId) {
        long deadline = System.currentTimeMillis() + 5000;
        String status = service.getStatus(ragConfigId, ingestionId);
        while (("pending".equals(status) || "processing".equals(status)) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
            status = service.getStatus(ragConfigId, ingestionId);
        }
        assertEquals("completed", status);
    }

    private static List<String> storedTexts(InMemoryEmbeddingStore<TextSegment> store) {
        return store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100).minScore(0.0)
                .build()).matches().stream().map(match -> match.embedded().text()).sorted().toList();
    }

    private RagConfiguration createConfig() {
        var config = new RagConfiguration();
        config.setName("test-kb");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("apiKey", "test-key"));
        config.setStoreType("in-memory");
        config.setChunkSize(256);
        config.setChunkOverlap(32);
        return config;
    }
}
