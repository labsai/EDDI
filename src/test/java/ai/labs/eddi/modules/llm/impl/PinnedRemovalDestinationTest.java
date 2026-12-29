/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.InMemoryIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.Announced;
import ai.labs.eddi.modules.ingestion.RecordingEmbeddingStore;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An owed removal against the real pipeline and store factory: the store it
 * deletes in is the one whose destination it verified, even when the global
 * variable its parameters use is repointed between the check and the delete
 * (#1179).
 */
class PinnedRemovalDestinationTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    private final AtomicReference<String> host = new AtomicReference<>("qdrant-a.internal");
    /** The qdrant host every store the factory built was built for, in order. */
    private final List<String> builtFor = new ArrayList<>();
    private final Map<String, RecordingEmbeddingStore> storesByHost = new HashMap<>();
    /** Set to repoint the variable the moment the retry claims the source. */
    private volatile String repointOnClaim;

    private InMemoryIngestionStateStore stateStore;
    private IngestionPipeline pipeline;
    private RagSourceIngestionService service;
    private IRagStore ragStore;

    @BeforeEach
    void setUp() throws Exception {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(invocation -> {
            Map<String, String> expanded = new HashMap<>(invocation.getArgument(0));
            expanded.replaceAll((key, value) -> "${vars:qdrant-host}".equals(value) ? host.get() : value);
            return expanded;
        });
        var factory = new EmbeddingStoreFactory(variables, mock(SecretResolver.class)) {
            @Override
            EmbeddingStore<TextSegment> build(String ragConfigId, RagConfiguration config, Map<String, String> expanded,
                                              SecretAccess access) {
                builtFor.add(expanded.get("host"));
                return storesByHost.computeIfAbsent(expanded.get("host"), h -> new RecordingEmbeddingStore());
            }
        };
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized Optional<String> startRun(String sourceId, Instant staleAfter) {
                if (repointOnClaim != null) {
                    host.set(repointOnClaim);
                }
                return super.startRun(sourceId, staleAfter);
            }
        };
        pipeline = new IngestionPipeline(mock(WebCrawler.class), null, stateStore, new InMemoryIngestedFileStore(),
                mock(DocumentExtractors.class), mock(EmbeddingModelFactory.class), factory, new SimpleMeterRegistry());
        ragStore = mock(IRagStore.class);
        // The knowledge base is gone: nothing owns the source key any more.
        when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore, new InMemoryIngestedFileStore(),
                JSON);
    }

    private static RagConfiguration knowledgeBase() {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setStoreType("qdrant");
        config.setStoreNamespace("id");
        config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs"));
        config.setSources(new ArrayList<>());
        return config;
    }

    private static IngestionSource source() {
        var source = new IngestionSource();
        source.setId("src-web");
        source.setName("docs");
        return source;
    }

    /** A removal owed at whatever the variable resolves to now. */
    private void owedHere() throws Exception {
        String destination = pipeline.destinationOf(KB_ID, knowledgeBase());
        stateStore.recordPendingCleanup(new PendingCleanup(IngestionPipeline.stateKey(KB_ID, source()) + "@" + destination, KB_ID,
                JSON.serialize(knowledgeBase()), JSON.serialize(source()), Instant.now(), destination, 0, null, false, "record-1", null));
    }

    /**
     * Store A holding one chunk of the removed source and one of another source:
     * the removal must take the first and leave the second.
     */
    private RecordingEmbeddingStore seededAtA() {
        var store = storesByHost.computeIfAbsent("qdrant-a.internal", h -> new RecordingEmbeddingStore());
        store.add(null, TextSegment.from("removed source's chunk",
                Metadata.from(IngestionPipeline.METADATA_SOURCE_KEY, IngestionPipeline.stateKey(KB_ID, source()))));
        var other = new IngestionSource();
        other.setId("src-other");
        other.setName("other");
        store.add(null, TextSegment.from("another source's chunk",
                Metadata.from(IngestionPipeline.METADATA_SOURCE_KEY, IngestionPipeline.stateKey(KB_ID, other))));
        return store;
    }

    private static List<String> texts(RecordingEmbeddingStore store) {
        return store.segments().stream().map(TextSegment::text).toList();
    }

    private List<PendingCleanup> owed() {
        return stateStore.pendingCleanups(KB_ID);
    }

    @Test
    @DisplayName("the variable repointed after the destination check: the removal still deletes where it checked")
    void aVariableRepointedAfterTheCheckDoesNotMoveTheRemoval() throws Exception {
        owedHere();
        var atA = seededAtA();
        repointOnClaim = "qdrant-b.internal";

        service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

        assertEquals("qdrant-b.internal", host.get(), "the variable did move before the delete");
        assertEquals(List.of("qdrant-a.internal"), builtFor, "only the verified store was opened");
        assertEquals(List.of("another source's chunk"), texts(atA), "the removed source's chunk went there, and only it");
        assertTrue(owed().isEmpty(), "what was owed at A is gone, so the record is settled");
    }

    @ParameterizedTest(name = "announced: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("an update's removal uses the parameters its caller was judged by, announced or not")
    void anUpdateRemovesWhereItsCallerWasJudged(boolean isAnnounced) throws Exception {
        var before = knowledgeBase();
        before.getSources().add(source());
        when(ragStore.getNewestVersionIncludingDeleted(KB_ID)).thenReturn(1);
        var atA = seededAtA();
        var judged = service.pinStore(KB_ID, before);
        host.set("qdrant-b.internal");

        var announced = isAnnounced ? service.announceRemovals(KB_ID, 1, before, knowledgeBase(), judged) : List.<Announced>of();
        assertEquals(isAnnounced ? 1 : 0, announced.size());
        service.discardRemovedSources(KB_ID, before, knowledgeBase(), announced, judged);

        assertEquals(List.of("another source's chunk"), texts(atA));
        assertEquals(List.of("qdrant-a.internal"), builtFor);
        assertTrue(owed().isEmpty());
    }

    @Test
    @DisplayName("the variable unchanged: the removal deletes at its destination and settles")
    void anUnchangedVariableRemovesAtTheDestination() throws Exception {
        owedHere();
        var atA = seededAtA();

        service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

        assertEquals(List.of("qdrant-a.internal"), builtFor);
        assertEquals(List.of("another source's chunk"), texts(atA));
        assertTrue(owed().isEmpty());
    }

    @Test
    @DisplayName("the variable repointed before the check: nothing is opened, and the removal stays owed")
    void aVariableRepointedBeforeTheCheckHoldsTheRemoval() throws Exception {
        owedHere();
        host.set("qdrant-b.internal");

        service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

        assertTrue(builtFor.isEmpty());
        assertEquals(1, owed().size());
        assertEquals(1, owed().get(0).attempts());
        assertFalse(owed().get(0).vectorsRemoved());
    }
}
