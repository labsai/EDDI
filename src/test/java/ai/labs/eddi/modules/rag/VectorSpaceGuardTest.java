/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.VectorSpace;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("VectorSpaceGuard")
class VectorSpaceGuardTest {

    private static final String ID = "kb1";

    private IIngestionStateStore stateStore;
    private GlobalVariableResolver variables;
    private Map<String, String> records;
    private VectorSpaceGuard guard;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        stateStore = mock(IIngestionStateStore.class);
        records = new HashMap<>();
        when(stateStore.storeFingerprint(anyString())).thenAnswer(call -> Optional.ofNullable(records.get(call.<String>getArgument(0))));
        doAnswer(call -> {
            records.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(stateStore).recordStoreFingerprint(anyString(), anyString());
        when(stateStore.recordStoreFingerprintIfAbsent(anyString(), anyString()))
                .thenAnswer(call -> {
                    String held = records.get(call.<String>getArgument(0));
                    if (held != null && !held.isEmpty()) {
                        return false;
                    }
                    records.put(call.getArgument(0), call.getArgument(1));
                    return true;
                });
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(call -> call.getArgument(0));
        guard = new VectorSpaceGuard(stateStore, variables);
        meters = new SimpleMeterRegistry();
        guard.meterRegistry = meters;
    }

    private static RagConfiguration pgvector(String model, Map<String, String> extraStore) {
        RagConfiguration config = new RagConfiguration();
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", model));
        Map<String, String> store = new HashMap<>(Map.of("host", "secret-host.internal", "password", "x"));
        store.putAll(extraStore);
        config.setStoreParameters(store);
        return config;
    }

    private static RagConfiguration qdrant(String model) {
        RagConfiguration config = new RagConfiguration();
        config.setStoreNamespace("id");
        config.setStoreType("qdrant");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", model));
        config.setStoreParameters(Map.of("host", "qdrant.internal", "collectionName", "shared"));
        return config;
    }

    private long modelRecords() {
        return records.keySet().stream().filter(key -> key.startsWith(VectorSpaceGuard.MODEL_PREFIX)).count();
    }

    @Test
    @DisplayName("whether anything was recorded is read fresh: a cached absence is no record, and another node's record counts")
    void holdsRecordReadsFresh() {
        RagConfiguration config = pgvector("emb-8", Map.of());
        guard.status(ID, config);
        assertFalse(guard.holdsRecord(ID, config));
        assertFalse(guard.holdsRecord(ID, config));

        new VectorSpaceGuard(stateStore, variables).requireCompatibleForWrite(ID, config);
        assertTrue(guard.holdsRecord(ID, config));
    }

    @Test
    @DisplayName("a knowledge base with no record adopts the configured space on its first write, and keeps working")
    void adoptsOnFirstUse() {
        RagConfiguration config = pgvector("emb-8", Map.of());

        guard.requireCompatibleForWrite(ID, config);

        assertEquals(1, records.size());
        assertTrue(records.keySet().iterator().next().startsWith(VectorSpaceGuard.MODEL_PREFIX));
        guard.requireCompatible(ID, config);
        assertEquals(1, records.size());
    }

    @Test
    @DisplayName("a writer records the space its model was built in, not what a ${vars:...} resolves to after it changed")
    void aWriterRecordsTheSpaceItsModelWasBuiltIn() {
        // Built while the variable named emb-a; it names emb-b by the time the write
        // is checked. The vectors are emb-a's.
        RagConfiguration config = pgvector("${vars:embedding-model}", Map.of());
        when(variables.resolveAll(any())).thenAnswer(call -> {
            Map<String, String> resolved = new HashMap<>(call.<Map<String, String>>getArgument(0));
            resolved.replaceAll((key, value) -> "${vars:embedding-model}".equals(value) ? "emb-b" : value);
            return resolved;
        });
        VectorSpace builtIn = VectorSpace.of(config, Map.of("model", "emb-a"));

        guard.requireCompatibleForWrite(ID, config, builtIn);

        assertEquals("emb-a", guard.status(ID, config).stored().model());
        // The next write of the new model is refused, not let in over emb-a's vectors.
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatibleForWrite(ID, config));
    }

    @Test
    @DisplayName("a search that found chunks records the space its query model was built in")
    void adoptionAfterRetrievalRecordsTheSearchModel() {
        RagConfiguration config = pgvector("emb-b", Map.of());

        guard.adoptAfterRetrieval(ID, config, VectorSpace.of(config, Map.of("model", "emb-a")));

        assertEquals("emb-a", guard.status(ID, config).stored().model());
    }

    @Test
    @DisplayName("a changed model is refused, naming the stored and the configured space and the way out")
    void refusesAChangedModel() {
        guard.requireCompatibleForWrite(ID, pgvector("emb-8", Map.of()));

        VectorSpaceMismatchException refused = assertThrows(VectorSpaceMismatchException.class,
                () -> guard.requireCompatible(ID, pgvector("other-8", Map.of())));

        assertTrue(refused.getMessage().contains("emb-8"), refused.getMessage());
        assertTrue(refused.getMessage().contains("other-8"), refused.getMessage());
        assertTrue(refused.getMessage().contains("/ragstore/rags/kb1/reembed"), refused.getMessage());
        assertFalse(refused.getMessage().contains("secret-host"), "no connection detail in the message");
    }

    @Test
    @DisplayName("two knowledge bases on one table hold different models without refusing each other")
    void differentModelsOnOneTableDoNotRefuseEachOther() {
        RagConfiguration a = pgvector("emb-8", Map.of("table", "shared"));
        RagConfiguration b = pgvector("other-8", Map.of("table", "shared"));

        guard.requireCompatibleForWrite("kbA", a);
        guard.requireCompatibleForWrite("kbB", b);

        // Each has its own record, and each is still accepted.
        assertEquals(2, modelRecords());
        assertDoesNotThrow(() -> guard.requireCompatible("kbA", a));
        assertDoesNotThrow(() -> guard.requireCompatible("kbB", b));
    }

    @Test
    @DisplayName("one knowledge base's adoption never makes another one be told to re-embed")
    void adoptionIsPerKnowledgeBase() {
        guard.requireCompatibleForWrite("kbA", qdrant("emb-8"));
        guard.requireCompatibleForWrite("kbB", qdrant("other-8"));

        assertTrue(guard.status("kbA", qdrant("emb-8")).matches());
        assertTrue(guard.status("kbB", qdrant("other-8")).matches());
    }

    @Test
    @DisplayName("re-embedding one knowledge base leaves the other's record alone")
    void resetIsPerKnowledgeBase() {
        guard.requireCompatibleForWrite("kbA", qdrant("emb-8"));
        guard.requireCompatibleForWrite("kbB", qdrant("other-8"));

        guard.reset("kbA", qdrant("third-8"), false);

        assertTrue(guard.status("kbA", qdrant("third-8")).matches());
        assertTrue(guard.status("kbB", qdrant("other-8")).matches());
        assertEquals("other-8", guard.status("kbB", qdrant("other-8")).stored().model(), "B's record is untouched");
    }

    @Test
    @DisplayName("the vector size belongs to the location: another model of another size is refused on a shared collection")
    void sizeIsSharedByTheLocation() {
        guard.requireCompatible("kbA", qdrant("emb-8"));
        guard.verifyDimension("kbA", qdrant("emb-8"), 8, true);
        guard.requireCompatible("kbB", qdrant("other-8"));

        assertDoesNotThrow(() -> guard.verifyDimension("kbB", qdrant("other-8"), 8, true));
        var refused = assertThrows(VectorSpaceMismatchException.class, () -> guard.verifyDimension("kbB", qdrant("other-8"), 16, true));
        assertTrue(refused.getMessage().contains("vectors of 8"), refused.getMessage());
        assertTrue(refused.getMessage().contains("/reembed"), refused.getMessage());
    }

    @Test
    @DisplayName("an in-memory knowledge base is not tracked")
    void inMemoryIsNotTracked() {
        RagConfiguration config = new RagConfiguration();
        config.setStoreType("in-memory");

        guard.requireCompatible(ID, config);

        assertTrue(records.isEmpty());
        assertFalse(VectorSpaceGuard.applies(ID, config));
        assertFalse(guard.status(ID, config).applicable());
    }

    @Test
    @DisplayName("the first embedding's size is recorded; a query is checked but never writes it")
    void dimensionIsRecordedByIngestionOnly() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatibleForWrite(ID, config);

        guard.verifyDimension(ID, config, 8, false);
        assertNull(guard.status(ID, config).stored().dimension());

        guard.verifyDimension(ID, config, 8, true);
        assertEquals(8, guard.status(ID, config).stored().dimension());
    }

    @Test
    @DisplayName("a pgvector table made for another size than configured is refused with the parameter to change, not a driver error")
    void pgvectorDeclaredSize() {
        RagConfiguration config = pgvector("emb-16", Map.of("dimension", "8"));

        VectorSpaceMismatchException refused = assertThrows(VectorSpaceMismatchException.class,
                () -> guard.verifyDimension(ID, config, 16, true));

        assertTrue(refused.getMessage().contains("storeParameters.dimension"), refused.getMessage());
        assertTrue(refused.getMessage().contains("16") && refused.getMessage().contains("8"), refused.getMessage());
    }

    @Test
    @DisplayName("the table's real column size wins over the configured one")
    void pgvectorRealColumnSize() {
        EmbeddingStoreFactory factory = mock(EmbeddingStoreFactory.class);
        when(factory.pgVectorColumnDimension(anyString(), any())).thenReturn(1536);
        guard.storeFactory = factory;
        // Configured 3072; the legacy table was made for 1536.
        RagConfiguration config = pgvector("big", Map.of("dimension", "3072"));

        var refused = assertThrows(VectorSpaceMismatchException.class, () -> guard.verifyDimension(ID, config, 3072, true));
        assertTrue(refused.getMessage().contains("was made for 1536"), refused.getMessage());
        // A model that fits the real column passes, even though the setting says
        // otherwise.
        assertDoesNotThrow(() -> guard.verifyDimension(ID, config, 1536, true));
    }

    @Test
    @DisplayName("status compares the configured size with a pgvector table's real column, with or without a size record")
    void statusReadsThePgVectorColumn() {
        EmbeddingStoreFactory factory = mock(EmbeddingStoreFactory.class);
        when(factory.pgVectorColumnDimension(anyString(), any())).thenReturn(8);
        guard.storeFactory = factory;
        RagConfiguration sixteen = pgvector("emb-16", Map.of());
        sixteen.setEmbeddingParameters(Map.of("model", "emb-16", "dimensions", "16"));
        RagConfiguration eight = pgvector("emb-16", Map.of());
        eight.setEmbeddingParameters(Map.of("model", "emb-16", "dimensions", "8"));

        assertFalse(guard.status(ID, sixteen).matches(), "no record at all: the 8-dimension table still refuses 16");
        assertTrue(guard.status(ID, eight).matches());

        guard.requireCompatibleForWrite(ID, sixteen);
        assertFalse(guard.status(ID, sixteen).matches(), "a model record without a size record: the column decides");
        assertTrue(guard.status(ID, pgvector("emb-16", Map.of())).matches(), "an unknown configured size is no conflict");
    }

    @Test
    @DisplayName("pgvector's default table size, 1536, is checked when none is configured and no table could be read")
    void pgvectorDefaultSize() {
        RagConfiguration config = pgvector("small", Map.of());

        assertThrows(VectorSpaceMismatchException.class, () -> guard.verifyDimension(ID, config, 768, true));
        guard.verifyDimension(ID, config, 1536, true);
    }

    @Test
    @DisplayName("reset records the configured space with its size unknown, so a new model can be written")
    void resetAcceptsTheNewSpace() {
        guard.requireCompatibleForWrite(ID, pgvector("emb-8", Map.of()));
        RagConfiguration after = pgvector("other-16", Map.of());
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatible(ID, after));

        guard.reset(ID, after, true);

        guard.requireCompatible(ID, after);
        VectorSpace stored = guard.status(ID, after).stored();
        assertEquals("other-16", stored.model());
        assertNull(stored.dimension());
    }

    @Test
    @DisplayName("an unresolvable global variable refuses the call and records nothing — retryable")
    void unresolvedVariablesAreNeverAdoptedOrReset() {
        RagConfiguration config = qdrant("${vars:model}");
        // doThrow/doAnswer: re-stubbing with when() would call the previous stub.
        doThrow(new IllegalStateException("variable store down")).when(variables).resolveAll(any());

        assertThrows(OperatorFailureException.class, () -> guard.requireCompatible(ID, config));
        assertThrows(OperatorFailureException.class, () -> guard.reset(ID, config, true));
        assertTrue(records.isEmpty());

        // A reference that comes back unresolved is the same.
        doAnswer(call -> call.getArgument(0)).when(variables).resolveAll(any());
        assertThrows(OperatorFailureException.class, () -> guard.requireCompatible(ID, config));
        assertTrue(records.isEmpty());

        // Resolved, it works.
        doAnswer(call -> Map.of("model", "emb-8")).when(variables).resolveAll(any());
        assertDoesNotThrow(() -> guard.requireCompatibleForWrite(ID, config));
        assertEquals(1, records.size());
    }

    @Test
    @DisplayName("while a knowledge base is being re-embedded, search and ingest wait")
    void maintenanceRefuses() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);

        guard.beginMaintenance(ID);
        var refused = assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatible(ID, config));
        assertTrue(refused.getMessage().contains("being re-embedded"), refused.getMessage());

        guard.endMaintenance(ID);
        assertDoesNotThrow(() -> guard.requireCompatible(ID, config));
    }

    @Test
    @DisplayName("every refusal is counted by reason, with no knowledge base in the tags")
    void refusalsAreCounted() {
        guard.requireCompatibleForWrite(ID, qdrant("emb-8"));
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatible(ID, qdrant("other-8")));
        guard.verifyDimension(ID, qdrant("emb-8"), 8, true);
        assertThrows(VectorSpaceMismatchException.class, () -> guard.verifyDimension(ID, qdrant("emb-8"), 9, true));

        assertEquals(1.0, meters.counter(VectorSpaceGuard.REFUSED_METRIC, "reason", "space").count());
        assertEquals(1.0, meters.counter(VectorSpaceGuard.REFUSED_METRIC, "reason", "dimension").count());
        assertTrue(meters.getMeters().stream().allMatch(meter -> meter.getId().getTags().stream().noneMatch(tag -> tag.getValue().contains(ID))));
    }

    @Test
    @DisplayName("a knowledge base with no size record costs one state-store read, not one per turn")
    void anAbsentSizeRecordIsRemembered() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);

        for (int i = 0; i < 5; i++) {
            guard.verifyDimension(ID, config, 8, false);
        }

        String sizeKey = records.keySet().stream().filter(key -> key.startsWith(VectorSpaceGuard.SIZE_PREFIX)).findFirst().orElse(null);
        assertNull(sizeKey, "a query never writes the size");
        verify(stateStore, times(1)).storeFingerprint(startsWith(VectorSpaceGuard.SIZE_PREFIX));
    }

    @Test
    @DisplayName("the hot path asks the factory for the column size only, never for the probe that scans the table")
    void theHotPathNeverProbesForOtherRows() {
        EmbeddingStoreFactory factory = mock(EmbeddingStoreFactory.class);
        when(factory.pgVectorColumnDimension(anyString(), any())).thenReturn(1536);
        guard.useStoreFactory(factory);

        guard.verifyDimension(ID, pgvector("m", Map.of()), 1536, true);

        verify(factory).pgVectorColumnDimension(anyString(), any());
        verify(factory, never()).inspectPgVectorTable(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("a store parameter that names a variable and the value it stands for are one location, so they share one size record")
    void locationsAreComparedAsResolved() {
        RagConfiguration viaVariable = qdrant("emb-8");
        viaVariable.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "shared"));
        RagConfiguration literal = qdrant("emb-8");
        literal.setStoreParameters(Map.of("host", "qdrant.internal", "collectionName", "shared"));
        doAnswer(call -> {
            Map<String, String> resolved = new HashMap<>(call.<Map<String, String>>getArgument(0));
            resolved.replaceAll((key, value) -> "${vars:qdrant-host}".equals(value) ? "qdrant.internal" : value);
            return resolved;
        }).when(variables).resolveAll(any());

        assertEquals(guard.locationOf("a", viaVariable), guard.locationOf("b", literal));
        guard.requireCompatible("a", viaVariable);
        guard.verifyDimension("a", viaVariable, 8, true);

        assertEquals(8, guard.recordedSize("b", literal));
    }

    @Test
    @DisplayName("an unresolvable variable in a store parameter refuses with the retryable sentence")
    void unresolvedStoreParameterRefuses() {
        RagConfiguration config = qdrant("emb-8");
        config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "shared"));
        doThrow(new IllegalStateException("variable store down")).when(variables).resolveAll(any());

        assertThrows(OperatorFailureException.class, () -> guard.locationOf(ID, config));
        assertThrows(OperatorFailureException.class, () -> guard.requireCompatible(ID, config));
        assertTrue(records.isEmpty());
    }

    @Test
    @DisplayName("an unreadable record lets the call through instead of taking retrieval down")
    void failsOpenWhenTheRecordCannotBeRead() {
        when(stateStore.storeFingerprint(anyString())).thenThrow(new IllegalStateException("db down"));

        guard.requireCompatible(ID, pgvector("emb-8", Map.of()));

        verify(stateStore, never()).recordStoreFingerprint(anyString(), anyString());
    }

    @Test
    @DisplayName("a writer is refused while the record cannot be read; a search is not")
    void aWriterIsRefusedWhenTheRecordCannotBeRead() {
        when(stateStore.storeFingerprint(anyString())).thenThrow(new IllegalStateException("db down"));
        RagConfiguration config = pgvector("emb-8", Map.of());

        assertThrows(OperatorFailureException.class, () -> guard.requireCompatibleForWrite(ID, config));
        assertDoesNotThrow(() -> guard.requireCompatible(ID, config));
    }

    @Test
    @DisplayName("a writer is refused when the model record reads but the size record does not; a known model conflict is refused either way")
    void aSizeThatCannotBeReadDoesNotHideAModelConflict() {
        guard.requireCompatibleForWrite(ID, qdrant("emb-8"));
        when(stateStore.storeFingerprint(startsWith(VectorSpaceGuard.SIZE_PREFIX))).thenThrow(new IllegalStateException("size down"));

        assertThrows(OperatorFailureException.class, () -> guard.requireCompatibleForWrite(ID, qdrant("emb-8")));
        assertDoesNotThrow(() -> guard.requireCompatible(ID, qdrant("emb-8")));
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatible(ID, qdrant("other-8")));
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatibleForWrite(ID, qdrant("other-8")));
    }

    @Test
    @DisplayName("a write whose adoption lost the race refuses when the winning record cannot be read")
    void unreadableWinnerRefusesTheWrite() {
        RagConfiguration config = qdrant("emb-8");
        // Absent on the first reads; the conditional write loses; the reread fails.
        when(stateStore.recordStoreFingerprintIfAbsent(anyString(), anyString())).thenReturn(false);
        var reads = new AtomicInteger();
        when(stateStore.storeFingerprint(startsWith(VectorSpaceGuard.MODEL_PREFIX))).thenAnswer(call -> {
            if (reads.incrementAndGet() > 2) {
                throw new IllegalStateException("db down");
            }
            return Optional.empty();
        });

        assertThrows(OperatorFailureException.class, () -> guard.requireCompatibleForWrite(ID, config));
    }

    @Test
    @DisplayName("an adoption does not overwrite a rebuild mark that was written after the absence was seen")
    void adoptionLeavesAMarkWrittenMeanwhile() {
        RagConfiguration config = qdrant("emb-8");
        // This node reads the record as absent, and caches that...
        assertNull(guard.status(ID, config).stored());
        // ...then another node writes the rebuild mark.
        String modelKey = VectorSpaceGuard.MODEL_PREFIX + VectorSpaceGuard.digest(
                KnowledgeBaseStorage.vectorSpaceLocation(ID, config) + "\n"
                        + KnowledgeBaseStorage.chunkKbId(ID, config));
        records.put(modelKey, "rebuilding|v1|openai|emb-8|||");

        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatibleForWrite(ID, config));
        assertEquals("rebuilding|v1|openai|emb-8|||", records.get(modelKey), "the mark is still there");
    }

    @Test
    @DisplayName("a write whose cached size is absent reads the size again, and compares with what another node recorded")
    void aWriteReadsTheSizeFresh() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);
        guard.verifyDimension(ID, config, 8, false); // caches the absence
        String sizeKey = VectorSpaceGuard.SIZE_PREFIX + VectorSpaceGuard.digest(
                KnowledgeBaseStorage.vectorSpaceLocation(ID, config));
        records.put(sizeKey, "16"); // another node recorded 16

        assertThrows(VectorSpaceMismatchException.class, () -> guard.verifyDimension(ID, config, 8, true));
        assertEquals("16", records.get(sizeKey), "the other node's size is not overwritten");
    }

    @Test
    @DisplayName("reset clears the size before it publishes the model, so a failure leaves the rebuild mark in place")
    void resetClearsTheSizeFirst() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);
        guard.verifyDimension(ID, config, 8, true);
        guard.markRebuilding(ID, config);
        doThrow(new IllegalStateException("size write failed")).when(stateStore).recordStoreFingerprint(startsWith(VectorSpaceGuard.SIZE_PREFIX),
                anyString());

        assertThrows(IllegalStateException.class, () -> guard.reset(ID, config, true));

        assertTrue(guard.status(ID, config).rebuilding(), "the mark survived the failed reset");
    }

    @Test
    @DisplayName("marking a knowledge base whose earlier re-embed did not finish returns the mark too, so a refused retry puts it back")
    void markRebuildingKeepsAnInterruptedMark() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);
        String first = guard.markRebuilding(ID, config);
        assertFalse(first.startsWith(VectorSpaceGuard.REBUILDING_PREFIX));

        String second = guard.markRebuilding(ID, config);
        assertTrue(second.startsWith(VectorSpaceGuard.REBUILDING_PREFIX), second);
        guard.unmarkRebuilding(ID, config, second);

        assertTrue(guard.status(ID, config).rebuilding(), "the interrupted re-embed is still marked");
    }

    @Test
    @DisplayName("taking a mark back restores the record that was marked, even when a store variable names another location by then")
    void unmarkRestoresTheMarkedLocation() {
        RagConfiguration config = qdrant("emb-8");
        config.setStoreParameters(Map.of("host", "${vars:store-host}", "collectionName", "shared"));
        var host = new AtomicReference<>("host-a");
        when(variables.resolveAll(any())).thenAnswer(call -> {
            Map<String, String> params = new HashMap<>(call.<Map<String, String>>getArgument(0));
            params.replaceAll((key, value) -> value.replace("${vars:store-host}", host.get()));
            return params;
        });
        guard.requireCompatible(ID, config);
        String locationA = modelKeyAt("host-a");
        String locationB = modelKeyAt("host-b");
        String before = guard.markRebuilding(ID, config);
        assertTrue(records.get(locationA).startsWith(VectorSpaceGuard.REBUILDING_PREFIX), "A is marked");

        host.set("host-b"); // the variable moves while the re-embed runs
        guard.unmarkRebuilding(ID, config, before);

        assertEquals(before, records.get(locationA), "the marked record is put back");
        assertFalse(records.containsKey(locationB), "the other location is not written");
    }

    private void variableHost(AtomicReference<String> host) {
        when(variables.resolveAll(any())).thenAnswer(call -> {
            Map<String, String> params = new HashMap<>(call.<Map<String, String>>getArgument(0));
            params.replaceAll((key, value) -> value.replace("${vars:store-host}", host.get()));
            return params;
        });
    }

    @Test
    @DisplayName("reset clears the mark at the location that was marked, even when a store variable names another one by then")
    void resetFollowsTheMarkedLocation() {
        RagConfiguration config = qdrant("emb-8");
        config.setStoreParameters(Map.of("host", "${vars:store-host}", "collectionName", "shared"));
        var host = new AtomicReference<>("host-a");
        variableHost(host);
        guard.requireCompatible(ID, config);
        String locationA = modelKeyAt("host-a");
        String locationB = modelKeyAt("host-b");
        guard.markRebuilding(ID, config);
        assertTrue(records.get(locationA).startsWith(VectorSpaceGuard.REBUILDING_PREFIX), "A is marked");

        host.set("host-b");
        guard.reset(ID, config, false);

        assertFalse(records.get(locationA).startsWith(VectorSpaceGuard.REBUILDING_PREFIX), "the marked location was cleared");
        assertFalse(records.containsKey(locationB), "the other location is not written");
    }

    @Test
    @DisplayName("a mark is taken back under the claim: a lost claim writes nothing and keeps the tracked location")
    void unmarkUnderTheClaimIsFenced() {
        RagConfiguration config = qdrant("emb-8");
        guard.requireCompatible(ID, config);
        String before = guard.markRebuilding(ID, config);
        String key = modelKeyAt("qdrant.internal");
        String marked = records.get(key);
        when(stateStore.recordStoreFingerprintUnderClaim(anyString(), anyString(), anyString(), anyString())).thenReturn(false);

        assertFalse(guard.unmarkRebuildingUnderClaim(ID, config, before, "claim"));
        assertEquals(marked, records.get(key), "nothing was written without the claim");

        when(stateStore.recordStoreFingerprintUnderClaim(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        assertTrue(guard.unmarkRebuildingUnderClaim(ID, config, before, "claim"));
        verify(stateStore, times(2)).recordStoreFingerprintUnderClaim(key, before, VectorSpaceGuard.reembedClaimKey(ID), "claim");
    }

    /**
     * The record key the guard keeps a knowledge base under at {@code host}: the
     * location and the chunk tag.
     */
    private static String modelKeyAt(String host) {
        RagConfiguration at = qdrantAt(host);
        return VectorSpaceGuard.MODEL_PREFIX
                + VectorSpaceGuard.digest(KnowledgeBaseStorage.vectorSpaceLocation(ID, at) + "\n" + KnowledgeBaseStorage.chunkKbId(ID, at));
    }

    private static RagConfiguration qdrantAt(String host) {
        RagConfiguration config = qdrant("emb-8");
        config.setStoreParameters(Map.of("host", host, "collectionName", "shared"));
        return config;
    }

    @Test
    @DisplayName("the status reports both spaces and whether they match")
    void status() {
        guard.requireCompatibleForWrite(ID, pgvector("emb-8", Map.of()));

        VectorSpaceGuard.Status same = guard.status(ID, pgvector("emb-8", Map.of()));
        assertTrue(same.applicable() && same.matches());

        VectorSpaceGuard.Status changed = guard.status(ID, pgvector("other-8", Map.of()));
        assertFalse(changed.matches());
        assertEquals("emb-8", changed.stored().model());
        assertEquals("other-8", changed.configured().model());
    }

    @Test
    @DisplayName("the records' keys are digests: no connection detail appears in them")
    void keysAreDigests() {
        RagConfiguration config = pgvector("emb-8", Map.of("password", "hunter2"));
        guard.requireCompatibleForWrite(ID, config);
        guard.verifyDimension(ID, config, 1536, true);

        for (String key : records.keySet()) {
            assertFalse(key.contains("hunter2") || key.contains("secret-host"), key);
            assertTrue(key.matches("vector-space:(model|size):[0-9a-f]{40}"), key);
        }
        assertEquals(2, records.size());
    }

    @Test
    @DisplayName("a refusal is logged without raising, however often it repeats")
    void logRefusalIsSafeToRepeat() {
        for (int i = 0; i < 3; i++) {
            assertDoesNotThrow(() -> guard.logRefusal(ID, "docs", new VectorSpaceMismatchException("refused")));
        }
    }

    private static RagConfiguration qdrantSized(String model, String dimensions) {
        RagConfiguration config = qdrant(model);
        config.setEmbeddingParameters(Map.of("model", model, "dimensions", dimensions));
        return config;
    }

    @Test
    @DisplayName("status: a configured size that differs from the shared location's is reported before the knowledge base has a record")
    void statusReportsALocationSizeConflictWithoutAModelRecord() {
        guard.requireCompatibleForWrite("kbA", qdrant("emb-8"));
        guard.verifyDimension("kbA", qdrant("emb-8"), 8, true);

        assertFalse(guard.status("kbNew", qdrantSized("emb-16", "16")).matches(), "16 configured where the collection holds 8");
        assertNull(guard.status("kbNew", qdrantSized("emb-16", "16")).stored());
        assertTrue(guard.status("kbNew", qdrantSized("emb-8b", "8")).matches());
        assertTrue(guard.status("kbNew", qdrant("emb-any")).matches(), "an unknown configured size is no conflict");
    }

    @Test
    @DisplayName("the check before the first embedding records no model, so a corrected model is accepted after a failed first ingestion")
    void aWriterRecordsTheModelOnlyOnceItHasAnEmbedding() {
        guard.requireCompatibleBeforeEmbedding(ID, pgvector("typo-8", Map.of()));
        // The embedding failed: nothing is recorded, and the corrected model passes.
        assertEquals(0, modelRecords());
        assertDoesNotThrow(() -> guard.requireCompatibleBeforeEmbedding(ID, pgvector("emb-8", Map.of())));

        guard.requireCompatibleForWrite(ID, pgvector("emb-8", Map.of()));
        assertEquals(1, modelRecords());
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatibleBeforeEmbedding(ID, pgvector("typo-8", Map.of())));
    }

    @Test
    @DisplayName("a search records no model for a knowledge base without one; a writer does, and so does a search that found chunks")
    void onlyWritersAndSuccessfulSearchesRecordTheModel() {
        RagConfiguration config = pgvector("emb-8", Map.of());

        guard.requireCompatible(ID, config);
        assertEquals(0, modelRecords(), "a search of a possibly empty knowledge base pins no model");
        // So correcting the model before anything was written is not refused.
        assertDoesNotThrow(() -> guard.requireCompatible(ID, pgvector("fixed-8", Map.of())));

        guard.adoptAfterRetrieval(ID, pgvector("fixed-8", Map.of()));
        assertEquals(1, modelRecords(), "chunks came back: the store holds vectors, the model is recorded");
        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatible(ID, config));

        guard.requireCompatibleForWrite("kb2", config);
        assertEquals(2, modelRecords(), "a writer records it");
    }

    @Test
    @DisplayName("a model changed before the first use: the previous space is recorded, so the first use is refused, not adopted")
    void previousSpaceIsAdoptedOnAModelChange() {
        guard.adoptPreviousIfAbsent(ID, qdrant("model-a"));

        assertThrows(VectorSpaceMismatchException.class, () -> guard.requireCompatibleForWrite(ID, qdrant("model-b")));
        assertDoesNotThrow(() -> guard.requireCompatibleForWrite(ID, qdrant("model-a")));
    }

    @Test
    @DisplayName("a record that appears between the read and the write of the previous space is not replaced")
    void previousSpaceWriteIsConditional() {
        when(stateStore.recordStoreFingerprintIfAbsent(anyString(), anyString())).thenAnswer(call -> {
            // Another writer got there first: the record exists by the time of the write.
            records.put(call.getArgument(0), "rival-record");
            return false;
        });

        assertDoesNotThrow(() -> guard.adoptPreviousIfAbsent(ID, qdrant("model-a")));

        verify(stateStore, never()).recordStoreFingerprint(startsWith(VectorSpaceGuard.MODEL_PREFIX), anyString());
        assertTrue(records.containsValue("rival-record"));
    }

    @Test
    @DisplayName("a rebuild mark that exists when the previous space is adopted refuses the change instead of passing it")
    void previousSpaceAdoptionRefusesARebuildMark() {
        RagConfiguration config = qdrant("model-a");
        String modelKey = VectorSpaceGuard.MODEL_PREFIX + VectorSpaceGuard.digest(
                KnowledgeBaseStorage.vectorSpaceLocation(ID, config) + "\n" + KnowledgeBaseStorage.chunkKbId(ID, config));
        records.put(modelKey, "rebuilding|v1|openai|model-a|||");

        assertThrows(VectorSpaceMismatchException.class, () -> guard.adoptPreviousIfAbsent(ID, config));
        assertEquals("rebuilding|v1|openai|model-a|||", records.get(modelKey), "the mark is still there");
    }

    @Test
    @DisplayName("a rebuild mark that appears between the read and the conditional write refuses the change")
    void previousSpaceWriteRefusesAMarkWrittenMeanwhile() {
        RagConfiguration config = qdrant("model-a");
        String modelKey = VectorSpaceGuard.MODEL_PREFIX + VectorSpaceGuard.digest(
                KnowledgeBaseStorage.vectorSpaceLocation(ID, config) + "\n" + KnowledgeBaseStorage.chunkKbId(ID, config));
        when(stateStore.recordStoreFingerprintIfAbsent(anyString(), anyString())).thenAnswer(call -> {
            // A re-embed claimed the knowledge base between the read and the write.
            records.put(modelKey, "rebuilding|v1|openai|model-a|||");
            return false;
        });

        assertThrows(VectorSpaceMismatchException.class, () -> guard.adoptPreviousIfAbsent(ID, config));
    }

    @Test
    @DisplayName("a previous space that cannot be recorded fails the call, so the update that needs it is not stored")
    void previousSpaceFailureIsNotDiscarded() {
        when(stateStore.recordStoreFingerprintIfAbsent(anyString(), anyString())).thenThrow(new IllegalStateException("db down"));

        assertThrows(OperatorFailureException.class, () -> guard.adoptPreviousIfAbsent(ID, qdrant("model-a")));
        assertEquals(0, modelRecords());
    }

    @Test
    @DisplayName("an existing record is not replaced by the previous configuration's space")
    void existingRecordStands() {
        guard.requireCompatibleForWrite(ID, qdrant("model-a"));

        guard.adoptPreviousIfAbsent(ID, qdrant("model-z"));

        assertDoesNotThrow(() -> guard.requireCompatibleForWrite(ID, qdrant("model-a")));
    }

    @Test
    @DisplayName("a pgvector dimension given as a global variable is resolved before it is parsed, as the store factory does")
    void declaredDimensionResolvesVariables() {
        when(variables.resolveValue("${vars:embedding-dim}")).thenReturn("3072");

        assertEquals(3072, guard.declaredPgVectorDimension(pgvector("m", Map.of("dimension", "${vars:embedding-dim}"))));
        assertEquals(VectorSpaceGuard.PGVECTOR_DEFAULT_DIMENSION, guard.declaredPgVectorDimension(pgvector("m", Map.of())));
        assertEquals(-1, guard.declaredPgVectorDimension(pgvector("m", Map.of("dimension", "wide"))));
    }

    @Test
    @DisplayName("a dimension variable that cannot be resolved now is the retryable 'unresolved' failure, not 'not a number'")
    void unresolvableDimensionVariableIsRetryable() {
        when(variables.resolveValue(anyString())).thenThrow(new IllegalStateException("variable store down"));

        assertThrows(OperatorFailureException.class,
                () -> guard.declaredPgVectorDimension(pgvector("m", Map.of("dimension", "${vars:embedding-dim}"))));
    }
}
