/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration.KnowledgeBaseReference;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.RetrievalFilterCondition;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The same chunks and searches against a real vector store. */
final class KnowledgeBaseFilterScenario {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-10T00:00:00Z"), ZoneOffset.UTC);

    private KnowledgeBaseFilterScenario() {
    }

    static void verify(EmbeddingStore<TextSegment> store) {
        add(store, "old", "wire", "2026-01-01T00:00:00Z", "mine");
        add(store, "new", "wire", "2026-03-09T00:00:00Z", "mine");
        add(store, "blog", "blog", "2026-03-09T00:00:00Z", "mine");
        add(store, "it's", "o'hara", "2026-03-09T00:00:00Z", "mine");
        add(store, "undated", "wire", null, "mine");
        add(store, "foreign", "wire", "2026-03-09T00:00:00Z", "theirs");

        var equals = condition("sourceName");
        equals.setEquals("wire");
        assertEquals(Set.of("old", "new", "undated"), search(store, equals));

        var quoted = condition("sourceName");
        quoted.setEquals("o'hara");
        assertEquals(Set.of("it's"), search(store, quoted));

        var oneOf = condition("title");
        oneOf.setOneOf(List.of("old", "blog"));
        assertEquals(Set.of("old", "blog"), search(store, oneOf));

        var age = condition("ingestedAt");
        age.setMaxAgeDays(7);
        assertEquals(Set.of("new", "blog", "it's"), search(store, age));

        var before = condition("ingestedAt");
        before.setBefore("2026-02-01");
        assertEquals(Set.of("old"), search(store, before));

        var after = condition("ingestedAt");
        after.setAfter("2026-01-01T00:00:00Z");
        assertEquals(Set.of("new"), search(store, after, equals));
    }

    private static RetrievalFilterCondition condition(String key) {
        var condition = new RetrievalFilterCondition();
        condition.setKey(key);
        return condition;
    }

    private static Set<String> search(EmbeddingStore<TextSegment> store, RetrievalFilterCondition... conditions) {
        var reference = new KnowledgeBaseReference();
        reference.setFilters(List.of(conditions));
        var compiled = KnowledgeBaseFilters.compile(reference, null, Map::of, CLOCK);
        var request = EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[]{1f, 0f, 0f}))
                .maxResults(20)
                .minScore(0.0)
                .filter(KnowledgeBaseFilters.and(metadataKey("kbId").isEqualTo("mine"), compiled.filter()))
                .build();
        return store.search(request).matches().stream().map(match -> match.embedded().metadata().getString("title"))
                .collect(Collectors.toSet());
    }

    private static void add(EmbeddingStore<TextSegment> store, String title, String source, String ingestedAt, String kbId) {
        var metadata = Metadata.from("title", title).put("sourceName", source).put("kbId", kbId);
        if (ingestedAt != null) {
            metadata.put("ingestedAtMillis", Instant.parse(ingestedAt).toEpochMilli());
        }
        store.add(Embedding.from(new float[]{1f, 0f, 0f}), TextSegment.from(title, metadata));
    }
}
