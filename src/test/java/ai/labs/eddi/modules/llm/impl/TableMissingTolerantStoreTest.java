/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * A write into a pgvector table another node dropped evicts the cached store,
 * whichever overload it went through, and still fails.
 */
@DisplayName("TableMissingTolerantStore — every write overload evicts on a missing table")
class TableMissingTolerantStoreTest {

    private static final RuntimeException TABLE_GONE = new IllegalStateException("insert failed",
            new SQLException("relation does not exist", "42P01"));

    @SuppressWarnings("unchecked")
    private static void assertEvictsAndRethrows(Function<EmbeddingStore<TextSegment>, Executable> write) {
        EmbeddingStore<TextSegment> delegate = mock(EmbeddingStore.class, invocation -> {
            throw TABLE_GONE;
        });
        AtomicInteger evicted = new AtomicInteger();
        var store = new EmbeddingStoreFactory.TableMissingTolerantStore(delegate, evicted::incrementAndGet);

        RuntimeException thrown = assertThrows(RuntimeException.class, write.apply(store));

        assertSame(TABLE_GONE, thrown, "the write failure stays visible, not retried");
        assertEquals(1, evicted.get(), "the cached store over the dropped table is evicted");
    }

    @Test
    @DisplayName("addAll(embeddings, segments) — the overload ingestion uses")
    void twoListAddAll() {
        assertEvictsAndRethrows(store -> () -> store.addAll(List.of(Embedding.from(new float[]{1f})), List.of(TextSegment.from("t"))));
    }

    @Test
    @DisplayName("addAll(ids, embeddings, segments)")
    void threeListAddAll() {
        assertEvictsAndRethrows(store -> () -> store.addAll(List.of("i"), List.of(Embedding.from(new float[]{1f})),
                List.of(TextSegment.from("t"))));
    }

    @Test
    @DisplayName("addAll(embeddings) and the single-item adds")
    void otherOverloads() {
        Embedding embedding = Embedding.from(new float[]{1f});
        assertEvictsAndRethrows(store -> () -> store.addAll(List.of(embedding)));
        assertEvictsAndRethrows(store -> () -> store.add(embedding));
        assertEvictsAndRethrows(store -> () -> store.add("i", embedding));
        assertEvictsAndRethrows(store -> () -> store.add(embedding, TextSegment.from("t")));
    }

    @Test
    @DisplayName("a delete that fails on a missing relation is a no-op only when the table itself is gone")
    @SuppressWarnings("unchecked")
    void deleteFailureIsSwallowedOnlyWhenTheTableIsGone() {
        EmbeddingStore<TextSegment> delegate = mock(EmbeddingStore.class);
        doThrow(TABLE_GONE).when(delegate).removeAll(any(Filter.class));
        Filter filter = metadataKey("kbId").isEqualTo("kb");

        var gone = new EmbeddingStoreFactory.TableMissingTolerantStore(delegate, () -> {
        }, () -> false);
        assertDoesNotThrow(() -> gone.removeAll(filter));

        // A trigger's missing table, say: the knowledge base's own table is there and
        // its rows were not deleted.
        var stillThere = new EmbeddingStoreFactory.TableMissingTolerantStore(delegate, () -> {
        }, () -> true);
        assertSame(TABLE_GONE, assertThrows(RuntimeException.class, () -> stillThere.removeAll(filter)));

        var unknown = new EmbeddingStoreFactory.TableMissingTolerantStore(delegate, () -> {
        }, () -> {
            throw new IllegalStateException("catalogue down");
        });
        assertSame(TABLE_GONE, assertThrows(RuntimeException.class, () -> unknown.removeAll(filter)));
    }

    @Test
    @DisplayName("another failure is rethrown without evicting")
    @SuppressWarnings("unchecked")
    void otherFailureDoesNotEvict() {
        EmbeddingStore<TextSegment> delegate = mock(EmbeddingStore.class);
        RuntimeException other = new IllegalStateException("disk full", new SQLException("no space", "53100"));
        doThrow(other).when(delegate).addAll(anyList(), anyList());
        AtomicInteger evicted = new AtomicInteger();
        var store = new EmbeddingStoreFactory.TableMissingTolerantStore(delegate, evicted::incrementAndGet);

        assertSame(other, assertThrows(RuntimeException.class,
                () -> store.addAll(List.of(Embedding.from(new float[]{1f})), List.of(TextSegment.from("t")))));
        assertEquals(0, evicted.get());
    }
}
