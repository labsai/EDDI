/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.media.MediaMetadataKeys;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("retrieval merges a media segment's two entries into one hit")
class RetrievalMergerTest {

    private static final Embedding VECTOR = Embedding.from(new float[]{1f});

    private static EmbeddingMatch<TextSegment> text(String id, double score) {
        return new EmbeddingMatch<>(score, id, VECTOR, TextSegment.from(id, new Metadata()));
    }

    private static EmbeddingMatch<TextSegment> media(String id, String segment, String modality, double score) {
        Metadata metadata = new Metadata().put(MediaMetadataKeys.MODALITY, modality)
                .put(MediaMetadataKeys.MEDIA_SEGMENT_ID, segment);
        return new EmbeddingMatch<>(score, id, VECTOR, TextSegment.from("[Image: " + segment + "]", metadata));
    }

    private static List<String> ids(List<EmbeddingMatch<TextSegment>> matches) {
        return matches.stream().map(EmbeddingMatch::embeddingId).toList();
    }

    @Test
    @DisplayName("both entries of one segment matched: one hit, the higher score")
    void oneHitPerSegment() {
        var merged = RetrievalMerger.merge(List.of(media("native", "img#whole", "image", 0.8),
                media("caption", "img#whole", "caption", 0.7), text("t", 0.75)), 5, 0.5, 0.5, null);
        assertEquals(List.of("native", "t"), ids(merged));
    }

    @Test
    @DisplayName("a tie goes to the text entry")
    void tieGoesToText() {
        var merged = RetrievalMerger.merge(List.of(media("native", "img#whole", "image", 0.7),
                media("caption", "img#whole", "caption", 0.7)), 5, 0.5, 0.5, null);
        assertEquals(List.of("caption"), ids(merged));
    }

    @Test
    @DisplayName("each entry is judged by its own threshold: mediaMinScore for native, minScore for text")
    void ownThresholds() {
        var matches = List.of(media("native", "a#whole", "image", 0.4), media("caption", "b#whole", "caption", 0.4),
                text("t", 0.55));
        // The native hit clears its threshold by 0.1 of 0.7 (0.14), the text hit by
        // 0.05 of 0.5 (0.10).
        assertEquals(List.of("native", "t"), ids(RetrievalMerger.merge(matches, 5, 0.5, 0.3, null)));
        assertEquals(List.of("t"), ids(RetrievalMerger.merge(matches, 5, 0.5, 0.45, null)));
    }

    @Test
    @DisplayName("maxResults is applied after the dedupe, so pairs do not crowd out other segments")
    void cutAfterDedupe() {
        var merged = RetrievalMerger.merge(List.of(media("a1", "a#whole", "image", 0.9),
                media("a2", "a#whole", "caption", 0.89), media("b1", "b#whole", "image", 0.8),
                media("b2", "b#whole", "caption", 0.79)), 2, 0.5, 0.5, null);
        assertEquals(List.of("a1", "b1"), ids(merged));
    }

    @Test
    @DisplayName("with no media the result is exactly the store's, in its order — the golden case")
    void goldenWithoutMedia() {
        var matches = List.of(text("x", 0.9), text("y", 0.8), text("z", 0.8), text("w", 0.7));
        List<Integer> sizes = new ArrayList<>();
        var merged = RetrievalMerger.retrieve((size, min) -> {
            sizes.add(size);
            return matches.subList(0, Math.min(size, matches.size()));
        }, 3, 0.6, 0.6, 3, null);
        assertEquals(List.of("x", "y", "z"), ids(merged));
        assertEquals(List.of(3), sizes, "one store call of the requested size");
    }

    @Test
    @DisplayName("hits the dedupe drops are made up by fetching further, as in the plan's worked example")
    void continuesFetching() {
        // maxResults=2, minScore=0.9, mediaMinScore=0.2: four text hits at 0.8 would
        // crowd out a native hit at 0.7 with a fixed over-fetch.
        var matches = List.of(text("t1", 0.8), text("t2", 0.8), text("t3", 0.8), text("t4", 0.8),
                media("n", "img#whole", "image", 0.7), text("t5", 0.95));
        var sorted = new ArrayList<>(matches);
        sorted.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<Integer> sizes = new ArrayList<>();
        var merged = RetrievalMerger.retrieve((size, min) -> {
            sizes.add(size);
            return sorted.subList(0, Math.min(size, sorted.size()));
        }, 2, 0.9, 0.2, 4, null);
        // Ranked by margin over its own threshold: n clears 0.2 by 0.5 of 0.8, t5
        // clears 0.9 by 0.05 of 0.1.
        assertEquals(List.of("n", "t5"), ids(merged));
        assertEquals(List.of(4, 8), sizes);
    }

    @Test
    @DisplayName("mediaMinScore below minScore: text hits between the two are dropped, native hits there kept")
    void textBetweenTheThresholdsIsDropped() {
        var matches = List.of(text("t-high", 0.8), text("t-between", 0.5), media("n-between", "a#whole", "image",
                0.45), text("t-low", 0.25));
        assertEquals(List.of("t-high", "n-between"), ids(RetrievalMerger.merge(matches, 5, 0.7, 0.3, null)));
    }

    @Test
    @DisplayName("native and text scores are not sorted together raw: each is ranked against its own threshold")
    void fairRanking() {
        // Raw, the text hit's 0.75 beats the native 0.5; but the native hit clears its
        // 0.3 threshold by far more of its room than the text hit clears 0.7.
        var matches = List.of(text("t", 0.75), media("n", "a#whole", "image", 0.5));
        assertEquals(List.of("n", "t"), ids(RetrievalMerger.merge(matches, 5, 0.7, 0.3, null)));
        // One threshold for both: the raw order.
        assertEquals(List.of("t", "n"), ids(RetrievalMerger.merge(matches, 5, 0.3, 0.3, null)));
    }

    @Test
    @DisplayName("the fetch cap is configurable")
    void configurableCap() {
        List<Integer> sizes = new ArrayList<>();
        var matches = new ArrayList<EmbeddingMatch<TextSegment>>();
        for (int i = 0; i < 50; i++) {
            matches.add(media("m" + i, "same#whole", "image", 0.9 - i * 0.001));
        }
        RetrievalMerger.retrieve((size, min) -> {
            sizes.add(size);
            return matches.subList(0, Math.min(size, matches.size()));
        }, 5, 0.5, 0.5, 5, null, 20);
        assertEquals(List.of(5, 10, 20), sizes);
    }

    @Test
    @DisplayName("a maxResults above the fetch cap is still asked for in full")
    void neverFetchesFewerThanAsked() {
        List<Integer> sizes = new ArrayList<>();
        RetrievalMerger.retrieve((size, min) -> {
            sizes.add(size);
            return List.of();
        }, 500, 0.5, 0.5, 500, null);
        assertEquals(List.of(500), sizes);
    }

    @Test
    @DisplayName("a full first page is not final while an unseen native hit could still outrank its worst text hit")
    void keepsFetchingWhileAnUnseenNativeHitCouldWin() {
        // maxResults=1, minScore=0.9, mediaMinScore=0.2: the first page holds only text
        // at 0.95 and 0.94, the native hit at 0.8 is on the next page and ranks 0.75
        // against the retained text hit's 0.5.
        var sorted = List.of(text("t1", 0.95), text("t2", 0.94), media("n", "img#whole", "image", 0.8));
        List<Integer> sizes = new ArrayList<>();
        var merged = RetrievalMerger.retrieve((size, min) -> {
            sizes.add(size);
            return sorted.subList(0, Math.min(size, sorted.size()));
        }, 1, 0.9, 0.2, 2, null);
        assertEquals(List.of("n"), ids(merged));
        assertEquals(List.of(2, 4), sizes);
    }
    @Test
    @DisplayName("same-named images of two sources are two hits, not one segment's two entries")
    void sameSegmentIdInTwoSourcesStaysTwoHits() {
        var a = media("a-native", "diagram.png#whole", "image", 0.9);
        a.embedded().metadata().put(IngestionPipeline.METADATA_SOURCE_KEY, "src-a");
        var b = media("b-native", "diagram.png#whole", "image", 0.8);
        b.embedded().metadata().put(IngestionPipeline.METADATA_SOURCE_KEY, "src-b");
        var merged = RetrievalMerger.merge(List.of(a, b), 5, 0.5, 0.5, null);
        assertEquals(List.of("a-native", "b-native"), ids(merged));
    }
    @Test
    @DisplayName("the folder scope applies to media entries like any other chunk")
    void scopeApplies() {
        var outside = media("native", "img#whole", "image", 0.9);
        outside.embedded().metadata().put("folderIds", "/outside/");
        var inside = text("t", 0.6);
        var merged = RetrievalMerger.merge(List.of(outside, inside), 5, 0.5, 0.5,
                metadata -> !"/outside/".equals(metadata.getString("folderIds")));
        assertEquals(List.of("t"), ids(merged));
    }
}
