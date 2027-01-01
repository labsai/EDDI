/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory.PgVectorTableInfo;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import com.github.benmanes.caffeine.cache.Ticker;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Re-embedding removes a knowledge base's vectors, and a read never creates
 * anything in the vector database.
 */
@DisplayName("EmbeddingStoreFactory — removing a knowledge base's vectors")
class EmbeddingStoreFactoryRemovalTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private final GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
    private final SecretResolver secrets = mock(SecretResolver.class);

    @BeforeEach
    void setUp() {
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static RagConfiguration inMemory() {
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("in-memory");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "m"));
        return config;
    }

    @Test
    @DisplayName("a changed global variable forgets a remembered column size, even of a store no client was built for")
    void variableChangeForgetsColumnSizes() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("host", "${vars:dbHost}"));
        doReturn(new PgVectorTableInfo(true, true, 8, false)).doReturn(new PgVectorTableInfo(true, true, 16, false)).when(factory)
                .inspectPgVectorColumn(eq(KB_ID), eq(config), anyMap());

        assertEquals(8, factory.pgVectorColumnDimension(KB_ID, config));
        assertEquals(8, factory.pgVectorColumnDimension(KB_ID, config), "remembered");
        factory.invalidateStores();

        assertEquals(16, factory.pgVectorColumnDimension(KB_ID, config), "read again from the table the variable points at now");
    }

    @Test
    @DisplayName("an in-memory knowledge base's store is dropped, and the next write starts a fresh one")
    void inMemoryStoreIsDropped() {
        EmbeddingStoreFactory factory = EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker());
        RagConfiguration config = inMemory();
        EmbeddingStore<TextSegment> before = factory.getOrCreateForIngestion(KB_ID, config, SecretAccess.outsideAgentGrants("test"));
        before.add(Embedding.from(new float[]{0.1f, 0.2f}), TextSegment.from("old"));

        factory.removeKnowledgeBaseVectors(KB_ID, config);

        EmbeddingStore<TextSegment> after = factory.getOrCreateForIngestion(KB_ID, config, SecretAccess.outsideAgentGrants("test"));
        assertEquals(0, after.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{0.1f, 0.2f}))
                .maxResults(10).minScore(0.0).build()).matches().size());
    }

    @Test
    @DisplayName("an external store loses the chunks tagged with the knowledge base's id — and only those")
    @SuppressWarnings("unchecked")
    void externalStoreIsEmptiedByTag() {
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        EmbeddingStoreFactory factory = new EmbeddingStoreFactory(variables, secrets) {
            @Override
            EmbeddingStore<TextSegment> build(String ragConfigId, RagConfiguration config, Map<String, String> expanded, SecretAccess access) {
                return store;
            }
        };
        var config = inMemory();
        config.setStoreType("qdrant");

        factory.removeKnowledgeBaseVectors(KB_ID, config);

        ArgumentCaptor<Filter> filter = ArgumentCaptor.forClass(Filter.class);
        verify(store).removeAll(filter.capture());
        assertEquals(metadataKey(KnowledgeBaseStorage.METADATA_KB_ID)
                .isEqualTo(KB_ID).toString(), filter.getValue().toString());
    }

    @Test
    @DisplayName("a store that cannot delete by metadata says so, in words that name what to empty")
    @SuppressWarnings("unchecked")
    void unsupportedStoreIsExplained() {
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        doThrow(new UnsupportedFeatureException("no")).when(store).removeAll(any(Filter.class));
        EmbeddingStoreFactory factory = new EmbeddingStoreFactory(variables, secrets) {
            @Override
            EmbeddingStore<TextSegment> build(String ragConfigId, RagConfiguration config, Map<String, String> expanded, SecretAccess access) {
                return store;
            }
        };
        var config = inMemory();
        config.setStoreType("qdrant");

        var e = assertThrows(UnsupportedOperationException.class, () -> factory.removeKnowledgeBaseVectors(KB_ID, config));

        assertTrue(e.getMessage().contains("collectionName"), e.getMessage());
    }

    private static RagConfiguration pgVector() {
        var config = inMemory();
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("host", "db.example", "password", "${vault:store-key}"));
        return config;
    }

    @Test
    @DisplayName("a removal the vault grant refuses is refused before the pgvector catalogue is read: nothing connects")
    void refusedGrantOpensNothing() {
        doThrow(new SecretResolver.SecretNotGrantedException("store-key is granted to one agent")).when(secrets).requireGranted(anyMap(),
                eq(EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE), any());
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        RagConfiguration config = pgVector();

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> factory.removeKnowledgeBaseVectors(KB_ID, config));

        verify(factory, never()).inspectPgVectorColumn(any(), any());
        verify(factory, never()).inspectPgVectorColumn(any(), any(), anyMap());
        verify(secrets, never()).resolveSecrets(any(), any());
        assertEquals(0, factory.pgVectorPoolCount(), "no connection pool was opened");
    }

    @Test
    @DisplayName("with the grant in place the catalogue is read, after the grant was asked")
    void grantedRemovalReadsTheCatalogue() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        RagConfiguration config = pgVector();
        doReturn(new PgVectorTableInfo(true, false, null, false)).when(factory).inspectPgVectorColumn(eq(KB_ID), eq(config), anyMap());

        // Stops at "not an EDDI table": far enough to see the order.
        assertThrows(RuntimeException.class, () -> factory.removeKnowledgeBaseVectors(KB_ID, config));

        var order = inOrder(secrets, factory);
        order.verify(secrets).requireGranted(anyMap(), eq(EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE), any());
        order.verify(factory).inspectPgVectorColumn(eq(KB_ID), eq(config), anyMap());
    }

    @Test
    @DisplayName("the stand-in for a table that does not exist yet reads as empty and refuses writes")
    void absentTableReadsAsEmpty() {
        EmbeddingStore<TextSegment> absent = EmbeddingStoreFactory.ABSENT_TABLE;

        assertEquals(List.of(), absent.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f}))
                .maxResults(5).build()).matches());
        absent.removeAll(mock(Filter.class));
        assertThrows(IllegalStateException.class, () -> absent.add(Embedding.from(new float[]{1f})));
        assertThrows(IllegalStateException.class, () -> absent.addAll(List.of(Embedding.from(new float[]{1f}))));
    }

    @Test
    @DisplayName("pgvector: a document index's write gets the store that creates its table, not the empty stand-in a read gets")
    void documentIndexWriteUsesTheWriteLookup() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "m"));
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        // What each lookup returns where the table does not exist yet.
        doReturn(EmbeddingStoreFactory.ABSENT_TABLE).when(factory).getOrCreate(eq(KB_ID), eq(config), any(), eq(false));
        doReturn(store).when(factory).getOrCreate(eq(KB_ID), eq(config), any(), eq(true));

        assertSame(store, factory.getOrCreateKeepingDocuments(KB_ID, config, SecretAccess.outsideAgentGrants("test")));
    }

    @Test
    @DisplayName("pgvector: a table found replaced after the chunks were deleted is a failure after removal, not \"nothing removed\"")
    void layoutChangeAfterTheDeleteIsNotNothingRemoved() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "m"));
        config.setStoreParameters(Map.of("password", "x"));
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        doReturn(new EmbeddingStoreFactory.PgVectorTableInfo(true, true, 8, false)).when(factory).inspectPgVectorColumn(eq(KB_ID), eq(config),
                anyMap());
        doReturn(store).when(factory).getOrCreate(eq(KB_ID), eq(config), anyMap(), any(SecretAccess.class));
        doThrow(new IllegalArgumentException("not an EDDI table")).when(factory).dropPgVectorTableIfEmpty(eq(KB_ID), eq(config), anyMap());

        RuntimeException failure = assertThrows(RuntimeException.class, () -> factory.removeKnowledgeBaseVectors(KB_ID, config));

        verify(store).removeAll(any(Filter.class));
        // IllegalArgumentException is what a re-embed reads as "nothing was removed".
        assertInstanceOf(IllegalStateException.class, failure);
    }

    @Test
    @DisplayName("pgvector: a grant refused for the drop after the chunks were deleted is a failure after removal, not \"nothing removed\" (#1179)")
    void grantRefusalAfterTheDeleteIsNotNothingRemoved() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "m"));
        config.setStoreParameters(Map.of("password", "${vault:store-key}"));
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        doReturn(new EmbeddingStoreFactory.PgVectorTableInfo(true, true, 8, false)).when(factory).inspectPgVectorColumn(eq(KB_ID), eq(config),
                anyMap());
        doReturn(store).when(factory).getOrCreate(eq(KB_ID), eq(config), anyMap(), any(SecretAccess.class));
        doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent")).when(factory)
                .dropPgVectorTableIfEmpty(eq(KB_ID), eq(config), anyMap());

        RuntimeException failure = assertThrows(RuntimeException.class, () -> factory.removeKnowledgeBaseVectors(KB_ID, config));

        verify(store).removeAll(any(Filter.class));
        // A grant refusal is what a re-embed reads as "nothing was removed" while its
        // removal step has not returned.
        assertFalse(failure instanceof SecretResolver.SecretNotGrantedException, failure.toString());
        assertInstanceOf(IllegalStateException.class, failure);
        assertTrue(failure.getMessage().contains("is not resolved for"), failure.getMessage());
    }

    @Test
    @DisplayName("pgvector: a removal uses one expansion of the store parameters for the check, the lookup, the deletion and the table")
    void removalUsesOneBinding() {
        EmbeddingStoreFactory factory = spy(EmbeddingStoreFactoryInMemoryTest.offlineFactory(variables, secrets, 100, Ticker.systemTicker()));
        var config = pgVector();
        config.setStoreParameters(Map.of("host", "${vars:dbHost}"));
        // The variable is repointed after every expansion.
        var expansions = new AtomicInteger();
        when(variables.resolveAll(anyMap())).thenAnswer(inv -> Map.of("host", "db" + expansions.incrementAndGet() + ".example"));
        Map<String, String> pinned = Map.of("host", "db-pinned.example");
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        doReturn(new PgVectorTableInfo(true, true, 8, false)).when(factory).inspectPgVectorColumn(eq(KB_ID), eq(config), anyMap());
        doReturn(store).when(factory).getOrCreate(eq(KB_ID), eq(config), anyMap(), any(SecretAccess.class));
        doReturn(EmbeddingStoreFactory.RemovalOutcome.TABLE_DROPPED).when(factory).dropPgVectorTableIfEmpty(eq(KB_ID), eq(config), anyMap());

        factory.removeKnowledgeBaseVectors(KB_ID, config, pinned);

        verify(secrets).requireGranted(eq(pinned), eq(EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE), any());
        verify(factory).inspectPgVectorColumn(KB_ID, config, pinned);
        verify(factory).getOrCreate(KB_ID, config, pinned, EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE);
        verify(factory).dropPgVectorTableIfEmpty(KB_ID, config, pinned);
        assertEquals(0, expansions.get(), "nothing is expanded again");
    }
}
