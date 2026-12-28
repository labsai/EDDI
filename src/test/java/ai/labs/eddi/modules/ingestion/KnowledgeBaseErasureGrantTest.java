/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.OwedAt;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.StillByHand;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.WaitsFor;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.RunStore;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An erasure whose vector store the vault grant withholds from knowledge-base
 * work opens nothing, still finishes, and leaves the removal on record — for
 * the knowledge base as a whole, so that what was ingested directly is covered
 * too — until the grant allows it.
 */
@DisplayName("erasing a knowledge base whose store secret the grant withholds")
class KnowledgeBaseErasureGrantTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    private final EmbeddingStoreFactory stores = mock(EmbeddingStoreFactory.class);
    private final InMemoryIngestionStateStore stateStore = new InMemoryIngestionStateStore();
    private final IIngestedFileStore files = mock(IIngestedFileStore.class);
    private RagSourceIngestionService service;
    private final IRagStore ragStore = mock(IRagStore.class);
    private IngestionPipeline pipeline;

    @BeforeEach
    void setUp() {
        pipeline = new IngestionPipeline(SourceConnectors.of(), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), mock(EmbeddingModelFactory.class), stores,
                new SimpleMeterRegistry());
        service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore, files, JSON);
    }

    private void grantRefuses() {
        var refusal = new SecretResolver.SecretNotGrantedException("store-key is granted to one agent only");
        doThrow(refusal).when(stores).requireGranted(any(RagConfiguration.class), any());
        doThrow(refusal).when(stores).requireGranted(any(RagConfiguration.class), any(), any());
        doThrow(refusal).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
    }

    private void grantAllows() {
        doNothing().when(stores).requireGranted(any(RagConfiguration.class), any());
        doNothing().when(stores).requireGranted(any(RagConfiguration.class), any(), any());
        doReturn(EmbeddingStoreFactory.RemovalOutcome.CHUNKS_DELETED).when(stores).removeKnowledgeBaseVectors(anyString(),
                any(), any());
    }

    private static RagConfiguration personal(IngestionSource... sources) {
        var config = new RagConfiguration();
        config.setName("mine");
        config.setAudience(KnowledgeBaseAudience.OWNER);
        config.setOwner("alice");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("host", "db.example", "password", "${vault:store-key}"));
        config.setSources(new ArrayList<>(List.of(sources)));
        return config;
    }

    private static IngestionSource crawl() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("site");
        source.setWeb(web);
        return source;
    }

    @Test
    @DisplayName("nothing is opened, the erasure finishes, and one record covers the whole knowledge base without naming a person")
    void refusedErasureFinishesAndIsOnRecord() {
        grantRefuses();

        Set<OwedAt> owedAt = service.eraseContent(KB, personal());

        assertEquals(Set.of(OwedAt.ITS_STORE), owedAt);
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any());
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any(), any());
        List<PendingCleanup> owed = stateStore.pendingCleanups(KB);
        assertEquals(1, owed.size());
        PendingCleanup whole = owed.get(0);
        assertTrue(RagSourceIngestionService.isWholeKnowledgeBase(whole), whole.cleanupKey());
        assertNull(whole.source());
        assertFalse(whole.knowledgeBase().contains("alice"), "the record outlives the knowledge base and names nobody");
        assertFalse(whole.knowledgeBase().contains("mine"), "nor does it keep the name the owner gave the knowledge base");
        assertEquals(List.of(KB), service.knowledgeBasesOwedARemoval());
    }

    @Test
    @DisplayName("a grant that could not be checked: the removal is on record all the same, and waits for the retry, not for the grant")
    void uncheckedGrantIsOwedARetry() throws Exception {
        tokens();
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        var unread = new SecretResolver.SecretChangingException("the grant of store-key could not be read");
        doThrow(unread).when(stores).requireGranted(any(RagConfiguration.class), any(), any());
        doThrow(unread).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());

        assertEquals(Set.of(OwedAt.UNKNOWN), service.eraseContent(KB, personal(crawl())));

        assertEquals(2, stateStore.pendingCleanups(KB).size());
        assertEquals(Map.of(KB, Set.of(WaitsFor.RETRY)), service.knowledgeBasesOwedTo("alice"));
        assertEquals(Set.of(WaitsFor.RETRY), service.owedRemovalsWaitFor(KB));
        assertEquals(Set.of(OwedAt.UNKNOWN), service.removeSchedules(KB, personal(crawl())));

        // What is owed by hand at the same store is settled by that retry.
        oweByHand(personal());
        assertEquals(List.of(), service.settleOwedByHand(KB, target -> true));

        grantRefuses();
        assertEquals(Set.of(WaitsFor.GRANT), service.owedRemovalsWaitFor(KB));
        assertEquals(Set.of(OwedAt.ITS_STORE), service.eraseContent(KB, personal(crawl())));

        grantAllows();
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenReturn(mock(EmbeddingStore.class));
        service.retryAllPendingCleanups();
        assertTrue(stateStore.pendingCleanups(KB).stream().allMatch(PendingCleanup::isByHand));
    }

    /** Stores told apart by their host, as the real factory does. */
    private static RagConfiguration at(String host) {
        RagConfiguration config = personal();
        config.setStoreParameters(Map.of("host", host, "password", "${vault:store-key}"));
        return config;
    }

    private void bindingsAreTheParameters() {
        doAnswer(inv -> inv.<RagConfiguration>getArgument(0).getStoreParameters()).when(stores).credentialBinding(any());
    }

    @Test
    @DisplayName("a removal owed by hand that fails does not keep the one at another store from being made; only the failed one stays")
    void oneFailureDoesNotStopTheOthersOwedByHand() {
        tokens();
        int round = 0;
        for (String cause : List.of("store down", "grant unchecked", "store not determined")) {
            for (String failing : List.of("a.example", "b.example")) {
                String id = KB.substring(1) + round++;
                bindingsAreTheParameters();
                grantAllows();
                for (String host : List.of("a.example", "b.example")) {
                    service.oweRemovalByHand(id, at(host), service.pinStore(id, at(host)));
                }
                assertEquals(2, stateStore.pendingCleanups(id).size());
                Map<String, String> binding = at(failing).getStoreParameters();
                switch (cause) {
                    case "store down" -> doThrow(new IllegalStateException("down")).when(stores).removeKnowledgeBaseVectors(anyString(), any(),
                            eq(binding));
                    case "grant unchecked" -> doThrow(new SecretResolver.SecretChangingException("unread")).when(stores)
                            .requireGranted(any(RagConfiguration.class), eq(binding), any());
                    default -> doAnswer(inv -> {
                        Map<String, String> parameters = inv.<RagConfiguration>getArgument(0).getStoreParameters();
                        if (parameters.equals(binding)) {
                            throw new IllegalStateException("variable missing");
                        }
                        return parameters;
                    }).when(stores).credentialBinding(any());
                }

                assertThrows(IllegalStateException.class, () -> service.settleOwedByHand(id, target -> true));

                List<PendingCleanup> kept = stateStore.pendingCleanups(id);
                assertEquals(1, kept.size(), cause + " at " + failing);
                assertTrue(kept.get(0).knowledgeBase().contains(failing), cause + " at " + failing);
            }
        }
    }

    @Test
    @DisplayName("each reason the removals of one knowledge base wait for is told, as it is now")
    void everyReasonIsTold() {
        bindingsAreTheParameters();
        grantRefuses();
        service.eraseContent(KB, at("a.example"));
        doThrow(new SecretResolver.SecretChangingException("unread")).when(stores).requireGranted(any(RagConfiguration.class),
                eq(at("b.example").getStoreParameters()), any());
        service.eraseContent(KB, at("b.example"));
        assertEquals(Set.of(WaitsFor.GRANT, WaitsFor.RETRY), service.owedRemovalsWaitFor(KB));

        grantAllows();
        doThrow(new IllegalStateException("down")).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
        service.retryAllPendingCleanups();
        assertEquals(Set.of(WaitsFor.RETRY), service.owedRemovalsWaitFor(KB), "the grant is open, the store is not reachable");

        grantAllows();
        service.retryAllPendingCleanups();
        assertEquals(Set.of(), service.owedRemovalsWaitFor(KB));
    }

    @Test
    @DisplayName("a permanent delete repeated while the grant cannot be checked says that a retry is still to come, and not to open the grant")
    void repeatedDeleteWithAnUncheckedGrantNamesTheRetry() throws Exception {
        tokens();
        oweByHand(personal());
        var unread = new SecretResolver.SecretChangingException("unread");
        doThrow(unread).when(stores).requireGranted(any(RagConfiguration.class), any(), any());
        doThrow(unread).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
        service.eraseContent(KB, personal());
        when(ragStore.read(eq(KB), anyInt())).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        var rest = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class), service, stores);

        var response = rest.deleteRag(KB, 1, true, true);

        assertEquals(200, response.getStatus());
        String said = String.valueOf(response.getEntity());
        assertTrue(said.contains("still on record") && said.contains("retries it by itself"), said);
        assertFalse(said.contains("allowedAgents"), said);
        assertEquals(2, stateStore.pendingCleanups(KB).size(), "nothing is dropped");
    }

    @Test
    @DisplayName("a permitted caller's removal that nothing retries fails while the grant cannot be checked, and stays on record")
    void owedByHandWithAnUncheckedGrantFails() {
        tokens();
        oweByHand(personal());
        doThrow(new SecretResolver.SecretChangingException("unread")).when(stores).requireGranted(any(RagConfiguration.class), any(), any());

        assertThrows(IllegalStateException.class, () -> service.settleOwedByHand(KB, target -> true));

        assertEquals(List.of(KB), service.knowledgeBasesOwedByHand());
    }

    @Test
    @DisplayName("a source's content is on record too, and the whole still counts as waiting for the grant only")
    void sourcesAreOwedAsWell() {
        grantRefuses();

        assertEquals(Set.of(OwedAt.ITS_STORE), service.eraseContent(KB, personal(crawl())));

        assertEquals(2, stateStore.pendingCleanups(KB).size());
        assertEquals(1, stateStore.pendingCleanups(KB).stream().filter(RagSourceIngestionService::isWholeKnowledgeBase).count());
    }

    @Test
    @DisplayName("once the grant allows it, the next retry removes the vectors and the record is gone")
    void retryRemovesOnceGranted() {
        grantRefuses();
        RagConfiguration knowledgeBase = personal();
        service.eraseContent(KB, knowledgeBase);
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB).size(), "still refused: still owed");

        grantAllows();
        service.retryAllPendingCleanups();

        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
        // Refused once by the erasure itself; made once by the retry.
        verify(stores, times(2)).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertEquals(List.of(), service.knowledgeBasesOwedARemoval());
    }

    @Test
    @DisplayName("nothing is ingested into the knowledge base while its erased content is still owed a removal")
    void nothingIsIngestedWhileTheRemovalIsOwed() {
        var guard = new VectorSpaceGuard(stateStore, mock(GlobalVariableResolver.class));
        RagConfiguration reused = personal();
        guard.requireNoRemovalOwed(KB);

        grantRefuses();
        service.eraseContent(KB, personal());

        // For a writer accepted before the erasure: a new one is refused earlier,
        // because the knowledge base has no owner any more.
        var refused = assertThrows(VectorSpaceGuard.RemovalOwedException.class, () -> guard.requireCompatibleBeforeEmbedding(KB, reused));
        assertTrue(refused.getMessage().contains("Create a new knowledge base"), refused.getMessage());
        assertThrows(VectorSpaceGuard.RemovalOwedException.class, () -> guard.requireNoRemovalOwed(KB));
        guard.requireNoRemovalOwed("0000000000000000000000ff");
        // Asked again before a write: the removal may have become owed meanwhile.
        assertThrows(VectorSpaceGuard.RemovalOwedException.class, () -> guard.requireCompatibleForWrite(KB, reused));

    }

    @Test
    @DisplayName("what is owed is linked to the person by a token until it is removed, and a record without the link still works")
    void owedRemovalIsLinkedToThePerson() {
        var pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.stableTokenFor(anyString())).thenAnswer(inv -> "token-of-" + inv.getArgument(0).hashCode());
        grantRefuses();
        service.eraseContent(KB, personal()); // As a version without the link recorded it.
        service.usePseudonymizer(pseudonymizer);
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"), "recorded without a link");
        assertEquals(List.of(KB), service.knowledgeBasesOwedARemoval());

        service.linkOwedRemovalsTo(KB, "alice");
        service.retryAllPendingCleanups();
        assertEquals(Map.of(KB, Set.of(WaitsFor.GRANT)), service.knowledgeBasesOwedTo("alice"));
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("bob"));
        verify(pseudonymizer, atLeastOnce()).stableTokenFor("alice");
        assertEquals(List.of(), stateStore.knowledgeBasesOwedToErasure("alice"), "the record does not hold the user id");

        grantAllows();
        service.retryAllPendingCleanups();
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"));
    }

    @Test
    @DisplayName("without the token nothing is linked and nothing is said to be owed to nobody: both fail")
    void linkingNeedsTheToken() {
        assertThrows(IllegalStateException.class, () -> service.linkOwedRemovalsTo(KB, "alice"));
        assertThrows(IllegalStateException.class, () -> service.knowledgeBasesOwedTo("alice"));
    }

    @Test
    @DisplayName("a store that fails for another reason still fails the erasure")
    void anotherFailureStillThrows() {
        doThrow(new IllegalStateException("connection refused")).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());

        assertThrows(IllegalStateException.class, () -> service.eraseContent(KB, personal()));

        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    @Test
    @DisplayName("an erasure that may not open the store removes schedules, state and files, and never asks the store or records a retry")
    void erasureWithoutTheStore() {
        service.eraseContentWithoutStore(KB, personal(crawl()));

        verifyNoInteractions(stores);
        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    @Test
    @DisplayName("the attempt and the record of its refusal are about one store, even when a variable is repointed in between")
    void recordNamesTheStoreThatRefused() {
        var expansions = new AtomicInteger();
        when(stores.credentialBinding(any())).thenAnswer(inv -> Map.of("host", "db" + expansions.incrementAndGet() + ".example"));
        grantRefuses();

        // The store it points at now is another one, so the erasure is not reported
        // done.
        assertThrows(IllegalStateException.class, () -> service.eraseContent(KB, personal()));

        ArgumentCaptor<Map<String, String>> attempted = ArgumentCaptor.captor();
        verify(stores).removeKnowledgeBaseVectors(anyString(), any(), attempted.capture());
        String recorded = stateStore.pendingCleanups(KB).get(0).destination();
        assertEquals(pipeline.destinationOf(KB, personal(), attempted.getValue()), recorded);
    }

    @Test
    @DisplayName("a retry that listed the record before another one settled it removes nothing: the knowledge base may hold new content")
    void lateRetryRemovesNothing() {
        grantRefuses();
        service.eraseContent(KB, personal());
        PendingCleanup listed = stateStore.pendingCleanups(KB).get(0);
        // Settled by another node between this one's grant check and its removal.
        doNothing().when(stores).requireGranted(any(RagConfiguration.class), any());
        doAnswer(inv -> {
            stateStore.clearPendingCleanup(listed.cleanupKey(), listed.recordId());
            return null;
        }).when(stores).requireGranted(any(RagConfiguration.class), any(), any());
        clearInvocations(stores);

        service.retryAllPendingCleanups();

        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    @Test
    @DisplayName("while one retry removes a whole knowledge base's vectors, no second one starts")
    void oneRemovalAtATime() {
        grantRefuses();
        service.eraseContent(KB, personal());
        grantAllows();
        var nested = new AtomicInteger();
        doAnswer(inv -> {
            if (nested.getAndIncrement() == 0) {
                service.retryAllPendingCleanups();
            }
            return EmbeddingStoreFactory.RemovalOutcome.CHUNKS_DELETED;
        }).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());

        service.retryAllPendingCleanups();

        assertEquals(1, nested.get());
        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    private void tokens() {
        var pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.stableTokenFor(anyString())).thenAnswer(inv -> "token-of-" + inv.getArgument(0).hashCode());
        service.usePseudonymizer(pseudonymizer);
    }

    private void oweByHand(RagConfiguration knowledgeBase) {
        service.oweRemovalByHand(KB, knowledgeBase, service.pinStore(KB, knowledgeBase));
    }

    /** The store of a run that wrote where {@code ranWith} leads now. */
    private RunStore wroteWith(RagConfiguration ranWith) {
        var runStore = new RunStore();
        runStore.opened(pipeline.pinDestination(KB, ranWith));
        runStore.writing();
        return runStore;
    }

    private void storeFails() {
        var down = new IllegalStateException("connection refused");
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenThrow(down);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenThrow(down);
    }

    @Test
    @DisplayName("what a run could not take back after its knowledge base was erased is owed to the person all the same")
    void lateWriteIsOwedToThePerson() throws Exception {
        tokens();
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertEquals(Set.of(), service.eraseContent(KB, personal()));
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"));

        // The run held the configuration from before the erasure, and wrote after it.
        storeFails();
        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));

        assertEquals(1, stateStore.pendingCleanups(KB).size());
        assertEquals(Map.of(KB, Set.of(WaitsFor.RETRY)), service.knowledgeBasesOwedTo("alice"));
    }

    @Test
    @DisplayName("the store a late removal failed at is the one on record, also when a variable is changed meanwhile")
    void recordedWhereTheRemovalWasTried() throws Exception {
        tokens();
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        storeFails();
        Map<String, String> tried = Map.of("host", "db.example");
        doReturn(tried, Map.of("host", "elsewhere.example")).when(stores).credentialBinding(any());

        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));

        verify(stores).getOrCreate(anyString(), any(RagConfiguration.class), eq(tried), any());
        assertEquals(pipeline.destinationOf(KB, personal(crawl()), tried), stateStore.pendingCleanups(KB).get(0).destination());
    }

    @Test
    @DisplayName("a run that ends while its owner is being erased takes back what it wrote, though the source is still listed")
    void runEndingDuringTheErasureKeepsNothing() throws Exception {
        tokens();
        RagConfiguration held = personal(crawl());
        held.setOwner(KnowledgeBaseAudience.beingErased("alice"));
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(current);
        when(ragStore.read(KB, 1)).thenReturn(held);
        storeFails();

        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));

        assertEquals(Map.of(KB, Set.of(WaitsFor.RETRY)), service.knowledgeBasesOwedTo("alice"));
    }

    @Test
    @DisplayName("what a single document's ingestion could not take back after the erasure is owed to the person, and the retry removes only that")
    void lateDocumentIsOwedToThePerson() throws Exception {
        tokens();
        RagConfiguration heldByTheIngestion = personal();
        heldByTheIngestion.setStoreType("in-memory");
        var owner = new AtomicReference<>("alice");
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(current);
        when(ragStore.read(KB, 1)).thenAnswer(inv -> {
            RagConfiguration now = personal();
            now.setStoreType("in-memory");
            now.setOwner(owner.get());
            return now;
        });
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embedAll(any())).thenAnswer(inv -> {
            // Erased while the provider answers, and the answer to it is "complete".
            assertEquals(Set.of(), service.eraseContent(KB, heldByTheIngestion));
            owner.set(null);
            return Response.from(List.of(Embedding.from(new float[]{0.1f})));
        });
        var models = mock(EmbeddingModelFactory.class);
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        EmbeddingStore<TextSegment> vectors = mock(EmbeddingStore.class);
        when(stores.getOrCreateForIngestion(anyString(), any(), any())).thenReturn(vectors);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenReturn(vectors);
        doThrow(new IllegalStateException("connection refused")).when(vectors).removeAll(any(Filter.class));
        var ingestion = new RagIngestionService(models, stores, new CacheFactory());
        inject(ingestion, "ragStore", ragStore);
        inject(ingestion, "owedRemovals", service);

        String ingestionId = ingestion.ingest(KB, "Some text.", "notes.txt", heldByTheIngestion);
        for (int i = 0; i < 400 && !ingestion.getStatus(KB, ingestionId).startsWith("failed"); i++) {
            Thread.sleep(25);
        }

        verify(vectors).addAll(anyList(), anyList());
        assertEquals(Map.of(KB, Set.of(WaitsFor.RETRY)), service.knowledgeBasesOwedTo("alice"));
        PendingCleanup owed = stateStore.pendingCleanups(KB).get(0);
        assertEquals(ingestionId, owed.ingestionId());
        assertFalse((owed.knowledgeBase() + owed.erasureToken()).contains("alice"), "the record names nobody");
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB).size(), "still failing: still owed");

        doNothing().when(vectors).removeAll(any(Filter.class));
        clearInvocations(stores, vectors);
        service.retryAllPendingCleanups();

        verify(vectors).removeAll(RagIngestionService.chunksOf(KB, ingestionId));
        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"));
    }

    /** Sets an injected {@code Instance} field of a service in another package. */
    private static void inject(RagIngestionService target, String field, Object bean) throws Exception {
        Instance<Object> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(bean);
        Field injected = RagIngestionService.class.getDeclaredField(field);
        injected.setAccessible(true);
        injected.set(target, instance);
    }

    @Test
    @DisplayName("what one ingestion owes does not close the knowledge base, and leaves what is owed by hand alone")
    void oneIngestionsRecordIsItsOwn() {
        tokens();
        grantAllows();
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenReturn(mock(EmbeddingStore.class));
        assertTrue(service.oweIngestionRemoval(KB, personal(), Map.of("host", "db.example"), "ingestion-1"));
        var guard = new VectorSpaceGuard(stateStore, mock(GlobalVariableResolver.class));
        guard.requireNoRemovalOwed(KB);
        assertEquals(List.of(), service.knowledgeBasesOwedARemoval());

        when(stores.credentialBinding(any())).thenReturn(Map.of("host", "elsewhere.example"));
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB).size(), "held while the parameters lead to another store");

        when(stores.credentialBinding(any())).thenReturn(Map.of("host", "db.example"));
        oweByHand(personal());
        service.retryAllPendingCleanups();
        assertEquals(1, stateStore.pendingCleanups(KB).size());
        assertEquals(List.of(KB), service.knowledgeBasesOwedByHand());
    }

    /** Backed by a metadata store that can be switched off, like the database. */
    @SuppressWarnings("unchecked")
    private AtomicBoolean realTokens() {
        var up = new AtomicBoolean(true);
        var persistence = mock(ISecretPersistence.class);
        when(persistence.setMetaValueIfAbsent(anyString(), anyString())).thenAnswer(inv -> {
            if (!up.get()) {
                throw new IllegalStateException("database down");
            }
            return "c2FsdC1mb3ItdGVzdHMtb25seQ==";
        });
        Instance<ISecretPersistence> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(persistence);
        service.usePseudonymizer(new GdprPseudonymizer(null, instance));
        return up;
    }

    @Test
    @DisplayName("a run of a personal knowledge base does not start while its owner's token cannot be derived")
    void noRunWithoutTheOwnersToken() {
        realTokens().set(false);

        var refused = assertThrows(SourceCleanupPendingException.class, () -> service.runAsync(KB, personal(crawl()), crawl()));

        assertTrue(refused.getMessage().contains("cannot run yet") && !refused.getMessage().contains("alice"), refused.getMessage());
        assertTrue(stateStore.listRuns(KB + ":src-1", 10).isEmpty(), "nothing was claimed");
    }

    @Test
    @DisplayName("a run that started links what it owes at its end, though the token's salt cannot be read any more")
    void startedRunLinksWhatItOwes() throws Exception {
        AtomicBoolean up = realTokens();
        // The clean-up's first step, before it records anything: the database is gone
        // from here on.
        when(ragStore.getCurrentResourceId(KB)).thenAnswer(inv -> {
            up.set(false);
            throw new IResourceStore.ResourceNotFoundException("gone");
        });
        storeFails();
        IngestionSource source = crawl();
        source.getWeb().setStartUrl("http://127.0.0.1:1/");

        var finished = new CountDownLatch(1);

        service.runAsync(KB, personal(source), source, report -> finished.countDown());
        assertTrue(finished.await(30, TimeUnit.SECONDS));

        assertFalse(up.get(), "the clean-up ran without the database");
        assertEquals(Set.of(KB), service.knowledgeBasesOwedTo("alice").keySet());
    }

    @Test
    @DisplayName("a removal recorded while the owner's token cannot be derived says so, and is up for review once nobody is named")
    void missingLinkIsListed() throws Exception {
        realTokens().set(false);
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        storeFails();
        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));
        assertNull(stateStore.pendingCleanups(KB).get(0).erasureToken());

        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(personal(crawl()));
        assertEquals(List.of(), service.knowledgeBasesOwedUnlinked(), "its owner's erasure still finds it");
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(null);
        assertEquals(List.of(KB), service.knowledgeBasesOwedUnlinked());
    }

    @Test
    @DisplayName("a removal owed for a shared knowledge base is nobody's, not one with a missing link")
    void sharedKnowledgeBaseIsNotListed() throws Exception {
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        storeFails();
        RagConfiguration shared = personal(crawl());
        shared.setAudience(null);
        shared.setOwner(null);

        service.cleanUpAfterRun(KB, shared, crawl(), "run-1", wroteWith(shared));

        assertEquals(1, stateStore.pendingCleanups(KB).size());
        assertEquals(List.of(), service.knowledgeBasesOwedUnlinked());
    }

    @Test
    @DisplayName("what a late run wrote is owed when its source state cannot be invalidated, and the retry invalidates before it removes")
    void failedInvalidationIsOwed() throws Exception {
        IIngestionStateStore flaky = spy(stateStore);
        pipeline = new IngestionPipeline(SourceConnectors.of(), new HtmlToMarkdownConverter(), flaky,
                new DocumentExtractors(List.of(new PlainTextExtractor())), mock(EmbeddingModelFactory.class), stores,
                new SimpleMeterRegistry());
        service = new RagSourceIngestionService(pipeline, flaky, mock(IScheduleStore.class), ragStore, files, JSON);
        tokens();
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        doThrow(new IllegalStateException("database down")).when(flaky).invalidateContent(anyString());

        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));

        assertEquals(Set.of(KB), service.knowledgeBasesOwedTo("alice").keySet());
        service.retryAllPendingCleanups();
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any(), any());
        assertEquals(1, flaky.pendingCleanups(KB).size(), "still owed: nothing is removed before the state is invalidated");

        doCallRealMethod().when(flaky).invalidateContent(anyString());
        var embeddings = mock(EmbeddingStore.class);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddings);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any(), any())).thenReturn(embeddings);
        clearInvocations(flaky);
        service.retryAllPendingCleanups();

        var order = inOrder(flaky, embeddings);
        order.verify(flaky).invalidateContent(anyString());
        order.verify(embeddings).removeAll(any(Filter.class));
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"));
    }

    @Test
    @DisplayName("a run that ends while the configuration cannot be read leaves its removal on record; a source still there drops it")
    void unreadableConfigurationIsDecidedLater() throws Exception {
        tokens();
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IllegalStateException("database down"));

        service.cleanUpAfterRun(KB, personal(crawl()), crawl(), "run-1", wroteWith(personal(crawl())));

        assertEquals(Set.of(KB), service.knowledgeBasesOwedTo("alice").keySet());

        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        doReturn(current).when(ragStore).getCurrentResourceId(KB);
        when(ragStore.read(KB, 1)).thenReturn(personal(crawl()));
        service.retryAllPendingCleanups();

        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any(), any());
    }

    @Test
    @DisplayName("vectors left for a permitted caller are owed to the person, no retry opens the store, and that caller clears them")
    void owedByHandUntilAPermittedCaller() {
        tokens();
        oweByHand(personal(crawl()));

        PendingCleanup owed = stateStore.pendingCleanups(KB).get(0);
        assertFalse((owed.knowledgeBase() + owed.erasureToken()).contains("alice"), "the record names nobody");
        service.retryAllPendingCleanups();
        assertEquals(1, service.settleOwedByHand(KB, target -> false).size());
        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any());
        assertEquals(Map.of(KB, Set.of(WaitsFor.PERMITTED_CALLER)), service.knowledgeBasesOwedTo("alice"));
        assertEquals(List.of(KB), service.knowledgeBasesOwedByHand());
        var guard = new VectorSpaceGuard(stateStore, mock(GlobalVariableResolver.class));
        assertThrows(VectorSpaceGuard.RemovalOwedException.class, () -> guard.requireNoRemovalOwed(KB));

        assertEquals(List.of(), service.settleOwedByHand(KB, target -> true));

        verify(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertEquals(Map.of(), service.knowledgeBasesOwedTo("alice"));
        assertEquals(List.of(), service.knowledgeBasesOwedByHand());
    }

    @Test
    @DisplayName("held while the id is an ordinary knowledge base or its newest version cannot be read; made once it is personal or gone")
    void wholeRemovalIsHeldForAnOrdinaryKnowledgeBase() throws Exception {
        tokens();
        grantRefuses();
        service.eraseContent(KB, personal());
        clearInvocations(stores);
        grantAllows();
        var ordinary = personal();
        ordinary.setAudience(null);
        ordinary.setOwner(null);
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(ordinary);
        service.retryAllPendingCleanups();
        doThrow(new IResourceStore.ResourceStoreException("database down")).when(ragStore).readNewestIncludingDeleted(KB);
        service.retryAllPendingCleanups();

        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertEquals(List.of(KB), service.knowledgeBasesOwedARemoval());
        assertEquals(Set.of(KB), service.knowledgeBasesOwedTo("alice").keySet());

        doReturn(personal()).when(ragStore).readNewestIncludingDeleted(KB);
        service.retryAllPendingCleanups();
        verify(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertEquals(List.of(), service.knowledgeBasesOwedARemoval());
    }

    @Test
    @DisplayName("a pinned destination prints no store parameter")
    void pinnedDestinationPrintsNoParameter() {
        String printed = new IngestionPipeline.PinnedDestination("digest", Map.of("password", "expanded")).toString();
        assertTrue(printed.contains("digest") && !printed.contains("expanded"), printed);
    }

    @Test
    @DisplayName("the caller is judged by the very store parameters the removal would use, and nothing opens when those are not theirs")
    void owedByHandIsJudgedByTheBindingUsed() {
        tokens();
        doReturn(Map.of("host", "db.example", "password", "${vault:own}")).when(stores).credentialBinding(any());
        oweByHand(personal());
        doReturn(Map.of("host", "db.example", "password", "${vault:t.finance/key}")).when(stores).credentialBinding(any());
        // As a guard that judged the parameters before the variable was changed.
        Predicate<RagConfiguration> notFinance = target -> !target.getStoreParameters().containsValue("${vault:t.finance/key}");

        assertEquals(1, service.settleOwedByHand(KB, notFinance).size());
        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());

        doReturn(Map.of("host", "db.example", "password", "${vault:own}"), Map.of("host", "db.example", "password", "${vault:t.finance/key}"))
                .when(stores).credentialBinding(any());
        assertEquals(List.of(), service.settleOwedByHand(KB, notFinance));
        verify(stores).removeKnowledgeBaseVectors(anyString(), any(), eq(Map.of("host", "db.example", "password", "${vault:own}")));
    }

    @Test
    @DisplayName("a permitted caller's removal that is refused or fails stays on record")
    void owedByHandStaysUntilRemoved() {
        tokens();
        oweByHand(personal());
        grantRefuses();
        assertEquals(List.of(true), service.settleOwedByHand(KB, target -> true).stream().map(StillByHand::notGranted).toList());

        grantAllows();
        doThrow(new IllegalStateException("connection refused")).when(stores).removeKnowledgeBaseVectors(anyString(), any(), any());
        assertThrows(IllegalStateException.class, () -> service.settleOwedByHand(KB, target -> true));

        assertEquals(List.of(KB), service.knowledgeBasesOwedByHand());
    }

    @Test
    @DisplayName("what is owed by hand where everything is owed a retry too is told apart from what only a caller settles")
    void owedByHandBesideARetry() {
        tokens();
        oweByHand(personal());
        grantRefuses();
        assertEquals(List.of(false), service.settleOwedByHand(KB, target -> true).stream().map(StillByHand::retried).toList());

        service.eraseContent(KB, personal());

        assertEquals(List.of(true), service.settleOwedByHand(KB, target -> true).stream().map(StillByHand::retried).toList());
    }

    @Test
    @DisplayName("emptying the same store another way settles what was owed by hand")
    void anotherRemovalSettlesWhatIsOwedByHand() {
        tokens();
        oweByHand(personal());

        assertEquals(Set.of(), service.eraseContent(KB, personal()));

        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    @Test
    @DisplayName("without the owner's token nothing is recorded by hand, so the delete does not go on")
    void owedByHandNeedsTheToken() {
        assertThrows(IllegalStateException.class, () -> oweByHand(personal()));
        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
    }

    private static IngestionSource upload() {
        var source = new IngestionSource();
        source.setId("src-2");
        source.setName("files");
        source.setType(IngestionSource.TYPE_UPLOAD);
        source.setUpload(new IngestionSource.UploadSource());
        return source;
    }

    @Test
    @DisplayName("uploaded files that cannot be deleted without the store are put on record and deleted later, and the store is still never asked")
    void filesAreRetriedWithoutTheStore() throws Exception {
        // Permanently deleted: the retry finds no knowledge base that has the source
        // again.
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
        when(files.list(anyString())).thenThrow(new IllegalStateException("file store down"));

        assertThrows(IllegalStateException.class, () -> service.eraseContentWithoutStore(KB, personal(upload())));

        PendingCleanup owed = stateStore.pendingCleanups(KB).get(0);
        assertTrue(owed.vectorsRemoved(), "files only");
        assertFalse(owed.isWholeKnowledgeBase());

        doReturn(List.of()).when(files).list(anyString());
        service.retryAllPendingCleanups();

        assertTrue(stateStore.pendingCleanups(KB).isEmpty());
        verify(stores, never()).removeKnowledgeBaseVectors(anyString(), any(), any());
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any());
        verify(stores, never()).getOrCreate(anyString(), any(RagConfiguration.class), any(), any());
    }

    @Test
    @DisplayName("every knowledge base owed a whole removal is named, however many records of sources are owed too")
    void owedKnowledgeBasesAreNotCutOff() {
        grantRefuses();
        for (int i = 0; i < 600; i++) {
            stateStore.recordPendingCleanup(new PendingCleanup("other:src-" + i + "@d", "other", "{}", "{}", Instant.EPOCH));
        }
        service.eraseContent(KB, personal());

        assertEquals(List.of(KB), service.knowledgeBasesOwedARemoval());
    }
}
