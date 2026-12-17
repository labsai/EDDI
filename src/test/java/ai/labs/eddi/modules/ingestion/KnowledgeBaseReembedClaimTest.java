/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseStorageGuard;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.KnowledgeBaseReembedService.ReembedIncompleteException;
import ai.labs.eddi.modules.ingestion.KnowledgeBaseReembedService.ReembedRefusedException;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory.RemovalOutcome;
import ai.labs.eddi.modules.rag.OperatorFailureException;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.modules.rag.VectorSpaceMismatchException;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The knowledge base's re-embed claim, against real state: the in-memory
 * ingestion state store (the same contract as the MongoDB and PostgreSQL ones,
 * see {@link IngestionStateStoreContract}) and real vector-space guards on it —
 * one per node, so "another node" is a second guard over the same store.
 */
@DisplayName("Re-embedding — one at a time per knowledge base, on every node")
class KnowledgeBaseReembedClaimTest {

    private static final String ID = "kb1";
    private static final int SIZE = 8;

    private InMemoryIngestionStateStore stateStore;
    private GlobalVariableResolver variables;
    private IngestionPipeline pipeline;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory models;
    private KnowledgeBaseStorageGuard storageGuard;
    private RagSourceIngestionService sources;
    private VectorSpaceGuard thisNode;
    private KnowledgeBaseReembedService service;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(call -> call.getArgument(0));

        pipeline = mock(IngestionPipeline.class);
        when(pipeline.claimForMaintenance(eq(ID), any())).thenAnswer(
                call -> stateStore.startRun(IngestionPipeline.stateKey(ID, call.getArgument(1)), null));
        doAnswer(call -> {
            stateStore.finishRun(new IngestionRun(call.getArgument(2), IngestionPipeline.stateKey(ID, call.getArgument(1)),
                    IngestionRun.Status.MAINTENANCE, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
            return null;
        }).when(pipeline).releaseClaim(eq(ID), any(), anyString());

        storeFactory = mock(EmbeddingStoreFactory.class);
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        when(storeFactory.getOrCreate(anyString(), any(), any())).thenReturn(store);
        when(storeFactory.removeKnowledgeBaseVectors(anyString(), any())).thenReturn(RemovalOutcome.CHUNKS_DELETED);

        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[SIZE])));
        models = mock(EmbeddingModelFactory.class);
        when(models.getOrCreate(any(RagConfiguration.class), eq(EmbeddingInputType.DOCUMENT), any())).thenReturn(model);

        storageGuard = mock(KnowledgeBaseStorageGuard.class);
        when(storageGuard.sharersOf(anyString(), any(), any())).thenReturn(List.of());

        sources = mock(RagSourceIngestionService.class);
        when(sources.runAsync(eq(ID), any(), any(), any(), any())).thenReturn(Optional.of("run-1"));

        thisNode = new VectorSpaceGuard(stateStore, variables);
        service = serviceOn(thisNode);
    }

    private KnowledgeBaseReembedService serviceOn(VectorSpaceGuard guard) {
        return new KnowledgeBaseReembedService(pipeline, sources, stateStore, storeFactory, guard, storageGuard, models);
    }

    /** A knowledge base that holds only what was sent through /ingest. */
    private static RagConfiguration withoutSources() {
        RagConfiguration config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("qdrant");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "new-8"));
        config.setStoreParameters(Map.of("host", "store.internal", "collectionName", "docs"));
        config.setSources(List.of());
        return config;
    }

    private Optional<IngestionRun> claim() {
        return stateStore.activeRun(VectorSpaceGuard.reembedClaimKey(ID));
    }

    @Test
    @DisplayName("a second re-embed of a knowledge base without sources, on another node, is refused while the first removes vectors")
    void concurrentReembedIsRefused() {
        RagConfiguration knowledgeBase = withoutSources();
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        KnowledgeBaseReembedService onOtherNode = serviceOn(otherNode);
        AtomicReference<RuntimeException> second = new AtomicReference<>();
        when(storeFactory.removeKnowledgeBaseVectors(ID, knowledgeBase)).thenAnswer(call -> {
            second.set(assertThrows(RuntimeException.class, () -> onOtherNode.reembed(ID, knowledgeBase)));
            // And a direct ingest on the other node is refused meanwhile, before the
            // record is read.
            assertThrows(VectorSpaceMismatchException.class, () -> otherNode.requireNoReembedInFlight(ID, knowledgeBase));
            return RemovalOutcome.CHUNKS_DELETED;
        });

        service.reembed(ID, knowledgeBase);

        ReembedRefusedException refusal = (ReembedRefusedException) second.get();
        assertEquals(KnowledgeBaseReembedService.CODE_REEMBED_IN_PROGRESS, refusal.code());
        assertEquals(List.of(), refusal.knowledgeBases());
        // The refused one changed nothing: the first one's reset is what is recorded.
        assertFalse(thisNode.status(ID, knowledgeBase).rebuilding());
        assertTrue(claim().isEmpty(), "the first re-embed released its claim");
    }

    @Test
    @DisplayName("the claim is released after a re-embed that succeeded, so the next one runs")
    void releasedAfterSuccess() {
        RagConfiguration knowledgeBase = withoutSources();

        service.reembed(ID, knowledgeBase);

        assertTrue(claim().isEmpty());
        assertDoesNotThrow(() -> service.reembed(ID, knowledgeBase));
        assertDoesNotThrow(() -> thisNode.requireNoReembedInFlight(ID, knowledgeBase));
    }

    @Test
    @DisplayName("the claim is released after a re-embed that failed part-way")
    void releasedAfterFailure() {
        RagConfiguration knowledgeBase = withoutSources();
        when(storeFactory.removeKnowledgeBaseVectors(ID, knowledgeBase)).thenThrow(new IllegalStateException("connection reset"));

        assertThrows(ReembedIncompleteException.class, () -> service.reembed(ID, knowledgeBase));

        assertTrue(claim().isEmpty(), "a failed re-embed must not block the retry that recovers it");
        doReturn(RemovalOutcome.CHUNKS_DELETED).when(storeFactory).removeKnowledgeBaseVectors(ID, knowledgeBase);
        assertDoesNotThrow(() -> service.reembed(ID, knowledgeBase));
    }

    @Test
    @DisplayName("the claim is released after a refusal before anything was removed, and after a busy source")
    void releasedAfterRefusalAndBusySource() {
        RagConfiguration knowledgeBase = withoutSources();
        when(models.getOrCreate(any(RagConfiguration.class), eq(EmbeddingInputType.DOCUMENT), any()))
                .thenThrow(new IllegalStateException("401 from the provider"));

        assertThrows(ReembedRefusedException.class, () -> service.reembed(ID, knowledgeBase));
        assertTrue(claim().isEmpty(), "after the probe refused");

        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[SIZE])));
        doReturn(model).when(models).getOrCreate(any(RagConfiguration.class), eq(EmbeddingInputType.DOCUMENT), any());
        IngestionSource busy = new IngestionSource();
        busy.setId("busy");
        busy.setName("Busy");
        knowledgeBase.setSources(List.of(busy));
        stateStore.startRun(IngestionPipeline.stateKey(ID, busy), null).orElseThrow();

        assertEquals("busy", service.reembed(ID, knowledgeBase).busySourceId());
        assertTrue(claim().isEmpty(), "after a source run refused it");
    }

    @Test
    @DisplayName("a claim whose lease has passed is taken over; one within its lease is not")
    void expiredClaimIsTakenOver() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        // A node that died holding the claim, within its lease.
        String live = stateStore.startRun(key, Instant.now().plus(VectorSpaceGuard.REEMBED_CLAIM_LEASE)).orElseThrow();

        ReembedRefusedException refusal = assertThrows(ReembedRefusedException.class, () -> service.reembed(ID, knowledgeBase));
        assertEquals(KnowledgeBaseReembedService.CODE_REEMBED_IN_PROGRESS, refusal.code());
        assertEquals(live, claim().orElseThrow().runId());

        // The same claim once its lease has passed.
        stateStore.finishRun(new IngestionRun(live, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
        stateStore.startRun(key, Instant.now().minusSeconds(1)).orElseThrow();

        assertDoesNotThrow(() -> service.reembed(ID, knowledgeBase));
        assertTrue(claim().isEmpty());
    }

    @Test
    @DisplayName("a re-embed whose claim was taken over does not reset the record, nor release the new holder's claim")
    void takenOverHolderLeavesTheNewHolderAlone() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        AtomicReference<String> newHolder = new AtomicReference<>();
        when(storeFactory.removeKnowledgeBaseVectors(ID, knowledgeBase)).thenAnswer(call -> {
            // This re-embed stalls past its lease: the reaper fails its claim, and a
            // re-embed on another node takes the knowledge base and marks it.
            String mine = claim().orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(mine, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                    "reaped"));
            newHolder.set(otherNode.claimReembed(ID).orElseThrow());
            otherNode.markRebuilding(ID, knowledgeBase);
            return RemovalOutcome.CHUNKS_DELETED;
        });

        assertThrows(ReembedIncompleteException.class, () -> service.reembed(ID, knowledgeBase));

        assertEquals(newHolder.get(), claim().orElseThrow().runId(), "the new holder's claim is still held");
        assertTrue(new VectorSpaceGuard(stateStore, variables).status(ID, knowledgeBase).rebuilding(),
                "the new holder's rebuild mark is still there");
    }

    @Test
    @DisplayName("a re-embed refused after its claim was taken over does not put back the record over the new holder's mark")
    void takenOverHolderDoesNotRestoreTheRecord() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        AtomicReference<String> newHolder = new AtomicReference<>();
        when(storeFactory.removeKnowledgeBaseVectors(ID, knowledgeBase)).thenAnswer(call -> {
            String mine = claim().orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(mine, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                    "reaped"));
            newHolder.set(otherNode.claimReembed(ID).orElseThrow());
            otherNode.markRebuilding(ID, knowledgeBase);
            // Refused before a vector was removed: the path that puts the record back.
            throw new UnsupportedOperationException("this store cannot delete by metadata");
        });

        assertThrows(UnsupportedOperationException.class, () -> service.reembed(ID, knowledgeBase));

        assertEquals(newHolder.get(), claim().orElseThrow().runId());
        assertTrue(new VectorSpaceGuard(stateStore, variables).status(ID, knowledgeBase).rebuilding(),
                "the new holder's rebuild mark is still there");
    }

    /** Lets the claim be taken over by another node right after {@code step}. */
    private VectorSpaceGuard nodeLosingItsClaimAfter(String step, AtomicReference<String> newHolder) {
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        Runnable takeOver = () -> {
            String mine = claim().orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(mine, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                    "reaped"));
            newHolder.set(otherNode.claimReembed(ID).orElseThrow());
        };
        return new VectorSpaceGuard(stateStore, variables) {
            @Override
            public String markRebuildingUnderClaim(String ragConfigId, RagConfiguration config, String claim) {
                String before = super.markRebuildingUnderClaim(ragConfigId, config, claim);
                if ("mark".equals(step) && newHolder.get() == null) {
                    takeOver.run();
                }
                return before;
            }

            @Override
            public void reset(String ragConfigId, RagConfiguration config, boolean clearSize) {
                super.reset(ragConfigId, config, clearSize);
                if ("reset".equals(step)) {
                    takeOver.run();
                }
            }
        };
    }

    private static RagConfiguration withOneSource() {
        RagConfiguration config = withoutSources();
        IngestionSource source = new IngestionSource();
        source.setId("src-1");
        source.setName("docs");
        source.setType(IngestionSource.TYPE_UPLOAD);
        config.setSources(List.of(source));
        return config;
    }

    @Test
    @DisplayName("a re-embed whose claim is taken over between its last check and the mark commit leaves no mark behind")
    void aMarkCommittedAfterTheTakeOverIsRefusedByTheStore() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        AtomicReference<String> newHolder = new AtomicReference<>();
        KnowledgeBaseReembedService stalled = serviceOn(new VectorSpaceGuard(stateStore, variables) {
            @Override
            public String markRebuildingUnderClaim(String ragConfigId, RagConfiguration config, String claim) {
                // The claim passed its check, then stalled: it is reaped and taken over
                // before the mark is committed.
                stateStore.finishRun(new IngestionRun(claim, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0,
                        0.0, "reaped"));
                newHolder.set(otherNode.claimReembed(ID).orElseThrow());
                return super.markRebuildingUnderClaim(ragConfigId, config, claim);
            }
        });

        assertThrows(IllegalStateException.class, () -> stalled.reembed(ID, knowledgeBase));

        assertFalse(new VectorSpaceGuard(stateStore, variables).status(ID, knowledgeBase).rebuilding(),
                "the stale mark was refused in the store, so a completed knowledge base is not left marked");
        verify(storeFactory, never()).removeKnowledgeBaseVectors(anyString(), any());
        assertEquals(newHolder.get(), claim().orElseThrow().runId());
    }

    @Test
    @DisplayName("a re-embed whose claim is taken over before the removal removes nothing")
    void claimLostBeforeTheRemovalRemovesNothing() {
        RagConfiguration knowledgeBase = withoutSources();
        AtomicReference<String> newHolder = new AtomicReference<>();
        KnowledgeBaseReembedService stalled = serviceOn(nodeLosingItsClaimAfter("mark", newHolder));

        assertThrows(IllegalStateException.class, () -> stalled.reembed(ID, knowledgeBase));

        verify(storeFactory, never()).removeKnowledgeBaseVectors(anyString(), any());
        assertEquals(newHolder.get(), claim().orElseThrow().runId(), "the new holder's claim is still held");
    }

    @Test
    @DisplayName("a re-embed that loses its claim while removing, after the successor rebuilt, leaves the knowledge base refused")
    void claimLostDuringTheRemovalRemarksTheKnowledgeBase() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        VectorSpaceGuard otherNode = new VectorSpaceGuard(stateStore, variables);
        when(storeFactory.removeKnowledgeBaseVectors(ID, knowledgeBase)).thenAnswer(call -> {
            // Stalled past the lease: the successor takes over, rebuilds and finishes,
            // and this removal lands afterwards — over the successor's new vectors.
            String mine = claim().orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(mine, key, IngestionRun.Status.FAILED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                    "reaped"));
            String successor = otherNode.claimReembed(ID).orElseThrow();
            otherNode.markRebuilding(ID, knowledgeBase);
            otherNode.reset(ID, knowledgeBase, true);
            otherNode.releaseReembed(ID, successor);
            return RemovalOutcome.CHUNKS_DELETED;
        });

        assertThrows(ReembedIncompleteException.class, () -> service.reembed(ID, knowledgeBase));

        assertTrue(new VectorSpaceGuard(stateStore, variables).status(ID, knowledgeBase).rebuilding(),
                "refused until re-embedded again, not answered from what the late removal left");
    }

    @Test
    @DisplayName("a re-embed that loses its claim after the reset neither purges nor runs the sources")
    void claimLostAfterTheResetLeavesTheSourcesAlone() {
        RagConfiguration knowledgeBase = withOneSource();
        AtomicReference<String> newHolder = new AtomicReference<>();
        KnowledgeBaseReembedService stalled = serviceOn(nodeLosingItsClaimAfter("reset", newHolder));

        var result = stalled.reembed(ID, knowledgeBase);

        verify(sources, never()).runAsync(anyString(), any(), any(), any(), any());
        assertEquals(1, result.sources().size());
        assertTrue(result.sources().get(0).note().contains("took the knowledge base over"), result.sources().get(0).note());
    }

    @Test
    @DisplayName("the maintenance flag stays up until the last of two overlapping re-embeds on a node has finished")
    void maintenanceFlagSurvivesAnOverlappingFinish() {
        RagConfiguration knowledgeBase = withoutSources();
        thisNode.requireCompatible(ID, knowledgeBase);

        thisNode.beginMaintenance(ID);
        thisNode.beginMaintenance(ID);
        thisNode.endMaintenance(ID);

        assertThrows(VectorSpaceMismatchException.class, () -> thisNode.requireCompatible(ID, knowledgeBase));
        assertThrows(VectorSpaceMismatchException.class, () -> thisNode.requireNoReembedInFlight(ID, knowledgeBase));

        thisNode.endMaintenance(ID);

        assertDoesNotThrow(() -> thisNode.requireCompatible(ID, knowledgeBase));
        assertDoesNotThrow(() -> thisNode.requireNoReembedInFlight(ID, knowledgeBase));
    }

    @Test
    @DisplayName("a direct ingest is refused by a live claim, not by one older than its lease, and when the claim cannot be read")
    void directIngestAndTheClaim() {
        RagConfiguration knowledgeBase = withoutSources();
        String key = VectorSpaceGuard.reembedClaimKey(ID);
        IIngestionStateStore store = mock(IIngestionStateStore.class);
        VectorSpaceGuard guard = new VectorSpaceGuard(store, variables);

        when(store.activeRun(key)).thenReturn(Optional.of(claimStartedAt(key, Instant.now().minusSeconds(60))));
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireNoReembedInFlight(ID, knowledgeBase));

        // Its node died: the rebuild mark it may have left refuses the write anyway.
        when(store.activeRun(key)).thenReturn(Optional.of(
                claimStartedAt(key, Instant.now().minus(VectorSpaceGuard.REEMBED_CLAIM_LEASE).minusSeconds(1))));
        assertDoesNotThrow(() -> guard.requireNoReembedInFlight(ID, knowledgeBase));

        when(store.activeRun(key)).thenThrow(new IngestionStateStoreException("down", new RuntimeException()));
        assertThrows(OperatorFailureException.class, () -> guard.requireNoReembedInFlight(ID, knowledgeBase));
    }

    private static IngestionRun claimStartedAt(String key, Instant startedAt) {
        return new IngestionRun("claim", key, IngestionRun.Status.RUNNING, startedAt, null, 0, 0, 0, 0, 0, 0, 0.0, null);
    }
}
