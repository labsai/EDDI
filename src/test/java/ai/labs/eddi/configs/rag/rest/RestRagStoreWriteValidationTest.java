/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import jakarta.ws.rs.BadRequestException;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Finding I3 — a knowledge base the engine cannot honour must be refused where
 * the caller can act on it: the create/update boundary. Retrieval must never be
 * the place a bad {@code chunkStrategy} first shows up.
 * <p>
 * The two historically documented values ({@code paragraph}, {@code sentence})
 * are normalized rather than refused, because ingestion always treated them as
 * recursive and knowledge bases stored with them must remain updatable,
 * importable and duplicable.
 */
class RestRagStoreWriteValidationTest {

    private static final String RAG_ID = "aabbccddee1122334455";

    private IRagStore ragStore;
    private RestRagStore restRagStore;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class),
                mock(RagSourceIngestionService.class), mock(EmbeddingStoreFactory.class));

        when(ragStore.create(any())).thenReturn(resourceId(RAG_ID, 1));
        when(ragStore.update(anyString(), anyInt(), any())).thenReturn(2);
    }

    @Test
    @DisplayName("a cron the scheduler cannot parse is refused at save time")
    void createRejectsInvalidCron() {
        // Stored, it becomes a schedule that never fires while every screen shows the
        // source as scheduled. Six fields is the trap: Quartz takes seconds, the
        // scheduler here does not.
        var config = new RagConfiguration();
        config.setName("kb");
        var source = new IngestionSource();
        source.setName("docs");
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        source.setWeb(web);
        source.setCron("0 0 2 * * *");
        config.setSources(List.of(source));

        var thrown = assertThrows(BadRequestException.class, () -> restRagStore.createRag(config));
        assertTrue(thrown.getMessage().contains("cron"), thrown.getMessage());
    }

    @Test
    @DisplayName("a null entry in sources is a bad request, not a 500")
    void createRejectsNullSourceEntry() {
        // assignSourceIds ran before validation and dereferenced the entry, so a
        // malformed body was answered with a server error.
        var config = new RagConfiguration();
        config.setName("kb");
        var sources = new ArrayList<IngestionSource>();
        sources.add(null);
        config.setSources(sources);

        var thrown = assertThrows(BadRequestException.class, () -> restRagStore.createRag(config));
        assertTrue(thrown.getMessage().contains("null entry"), thrown.getMessage());
    }

    @Test
    @DisplayName("create rejects an unimplemented chunkStrategy instead of storing it")
    void createRejectsUnsupportedChunkStrategy() throws Exception {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setChunkStrategy("semantic");

        var thrown = assertThrows(BadRequestException.class, () -> restRagStore.createRag(config));

        assertTrue(thrown.getMessage().contains("semantic"), "the 400 must name the offending value: " + thrown.getMessage());
        verify(ragStore, never()).create(any());
    }

    @Test
    @DisplayName("update rejects an unimplemented chunkStrategy instead of storing it")
    void updateRejectsUnsupportedChunkStrategy() throws Exception {
        var config = new RagConfiguration();
        config.setChunkStrategy("semantic");

        assertThrows(BadRequestException.class, () -> restRagStore.updateRag(RAG_ID, 1, config));

        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("create stores the legacy 'paragraph' strategy as the recursive splitting it always was")
    void createNormalizesLegacyChunkStrategy() throws Exception {
        var config = new RagConfiguration();
        config.setName("legacy-kb");
        config.setChunkStrategy("paragraph");

        var response = restRagStore.createRag(config);

        assertEquals(201, response.getStatus());
        ArgumentCaptor<RagConfiguration> stored = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore).create(stored.capture());
        assertEquals("recursive", stored.getValue().getChunkStrategy(),
                "a legacy strategy must be persisted as what ingestion actually does");
    }

    @Test
    @DisplayName("update of a knowledge base stored with 'sentence' keeps working")
    void updateNormalizesLegacyChunkStrategy() throws Exception {
        var config = new RagConfiguration();
        config.setChunkStrategy("sentence");
        // The update is judged against the version it replaces, which must be readable.
        when(ragStore.read(RAG_ID, 1)).thenReturn(new RagConfiguration());

        var response = restRagStore.updateRag(RAG_ID, 1, config);

        assertEquals(200, response.getStatus());
        ArgumentCaptor<RagConfiguration> stored = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore).update(anyString(), anyInt(), stored.capture());
        assertEquals("recursive", stored.getValue().getChunkStrategy());
    }

    @Test
    @DisplayName("an update whose previous version cannot be read is refused before anything is written")
    void unreadablePreviousVersionFailsTheUpdate() throws Exception {
        // Judged as "no previous version", a document index could be switched off or
        // moved past both refusals.
        // Unchecked: the failures the quiet read used to swallow.
        when(ragStore.read(RAG_ID, 1)).thenThrow(new IllegalStateException("connection reset"));
        var switchedOff = new RagConfiguration();
        switchedOff.setDocumentIndex(false);

        assertThrows(Exception.class, () -> restRagStore.updateRag(RAG_ID, 1, switchedOff));
        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("version 0 is resolved once: the write is pinned to the version the update was judged against")
    void currentVersionIsResolvedOnceForTheCheckAndTheWrite() throws Exception {
        // Promoted to v2 between the read and the write: resolving 0 again at the write
        // would replace v2 with an update judged against v1.
        when(ragStore.getCurrentResourceId(RAG_ID)).thenReturn(resourceId(RAG_ID, 1), resourceId(RAG_ID, 2));
        when(ragStore.read(RAG_ID, 1)).thenReturn(new RagConfiguration());

        restRagStore.updateRag(RAG_ID, 0, new RagConfiguration());

        verify(ragStore).read(RAG_ID, 1);
        verify(ragStore).update(eq(RAG_ID), eq(1), any());
        verify(ragStore, never()).update(anyString(), eq(2), any());
    }

    @Test
    @DisplayName("a supported chunkStrategy is stored verbatim")
    void supportedChunkStrategyIsStoredUnchanged() throws Exception {
        var config = new RagConfiguration();
        config.setChunkStrategy("recursive");

        restRagStore.createRag(config);

        ArgumentCaptor<RagConfiguration> stored = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore).create(stored.capture());
        assertEquals("recursive", stored.getValue().getChunkStrategy());
    }

    @Test
    @DisplayName("duplicating a knowledge base stored with a legacy strategy normalizes the copy")
    void duplicateNormalizesLegacyChunkStrategy() throws Exception {
        var storedConfig = new RagConfiguration();
        storedConfig.setName("legacy-kb");
        storedConfig.setChunkStrategy("paragraph");
        when(ragStore.read(RAG_ID, 1)).thenReturn(storedConfig);

        var response = restRagStore.duplicateRag(RAG_ID, 1);

        assertEquals(201, response.getStatus());
        ArgumentCaptor<RagConfiguration> copy = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore).create(copy.capture());
        assertEquals("recursive", copy.getValue().getChunkStrategy());
    }

    /**
     * The write boundary must not make already-stored data un-copyable. A knowledge
     * base holding a strategy the engine never implemented can still be read back
     * through {@code readRag}; refusing to duplicate it would be a new failure mode
     * for existing data rather than a guard against creating bad data — which is
     * why every other {@code duplicate*} endpoint in the codebase skips validation
     * too.
     */
    @Test
    @DisplayName("duplicating a knowledge base with an unsupported strategy still succeeds")
    void duplicateDoesNotRejectAnUnsupportedStoredStrategy() throws Exception {
        var storedConfig = new RagConfiguration();
        storedConfig.setName("odd-kb");
        storedConfig.setChunkStrategy("semantic");
        when(ragStore.read(RAG_ID, 1)).thenReturn(storedConfig);

        var response = restRagStore.duplicateRag(RAG_ID, 1);

        assertEquals(201, response.getStatus(), "an existing document the store serves must remain copyable");
        verify(ragStore).create(any());
    }

    @Test
    @DisplayName("create still rejects the same strategy duplicate tolerates")
    void createStillRejectsWhatDuplicateTolerates() {
        var config = new RagConfiguration();
        config.setName("odd-kb");
        config.setChunkStrategy("semantic");

        assertThrows(BadRequestException.class, () -> restRagStore.createRag(config));
    }

    @Test
    @DisplayName("flags a plaintext credential in either parameter map, and never the value")
    void flagsPlaintextSecrets() {
        // Zero-entropy values on purpose: the classification here is by parameter
        // NAME, and a random-looking value would let an entropy-based check pass
        // this test even if the name matching were broken.
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setEmbeddingParameters(Map.of("model", "text-embedding-3-small", "apiKey", "aaaaaaaaaaaa"));
        config.setStoreParameters(Map.of("host", "db", "password", "aaaaaaaaaaaa"));

        var flagged = RestRagStore.plaintextSecretParameters(config);

        assertEquals(List.of("embeddingParameters.apiKey", "storeParameters.password"),
                flagged.stream().sorted().toList());
    }

    @Test
    @DisplayName("a vault or connection reference is not plaintext")
    void referencesAreNotFlagged() {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setEmbeddingParameters(Map.of("apiKey", "${vault:tenant/agent/openai-key}"));
        config.setStoreParameters(Map.of("password", "${connection:pgvector}", "connectionString", "{properties.dsn}"));

        assertEquals(List.of(), RestRagStore.plaintextSecretParameters(config));
    }

    @Test
    @DisplayName("a plaintext credential warns but still stores — rejecting would break vault-less instances")
    void plaintextSecretStillStores() throws Exception {
        // The deliberate trade-off RestLlmStore and RestChannelIntegrationStore
        // already made. A 400 here would make every existing knowledge base on a
        // vault-less instance un-updatable.
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setStoreParameters(Map.of("password", "aaaaaaaaaaaa"));

        var response = restRagStore.createRag(config);

        assertEquals(201, response.getStatus());
        verify(ragStore).create(any());
    }

    @Test
    @DisplayName("a non-credential parameter is never flagged, whatever its value looks like")
    void nonSecretParametersAreNotFlagged() {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setEmbeddingParameters(Map.of("model", "aaaaaaaaaaaa", "baseUrl", "http://localhost:11434"));

        assertEquals(List.of(), RestRagStore.plaintextSecretParameters(config));
    }

    private static IResourceStore.IResourceId resourceId(String id, Integer version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }
}
