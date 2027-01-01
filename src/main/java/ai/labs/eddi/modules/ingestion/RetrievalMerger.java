/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.media.MediaMetadataKeys;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Turns a vector search into what retrieval returns: one hit per media segment,
 * each entry judged by its own threshold, the folder scope applied, and only
 * then cut to {@code maxResults}.
 *
 * <p>
 * Under {@code BOTH} a media segment is stored as two entries — its native
 * vector and its companion text — with the same text and
 * {@code mediaSegmentId}. A query that matches both must not hand the agent the
 * same passage twice, so hits are grouped by segment and the higher-scoring one
 * is kept (a tie goes to the text entry). A hit without a segment id is its own
 * group, so on a knowledge base without media this changes nothing.
 *
 * <p>
 * Native entries are judged by {@code mediaMinScore}, everything else by
 * {@code minScore}: cross-modal similarity is not documented to share the
 * text-to-text range. The store is searched at the lower of the two, and
 * searched again for more — up to {@link #MAX_FETCH} — when grouping and the
 * scope filter left fewer than {@code maxResults}: a fixed over-fetch can fill
 * with hits the next step drops.
 *
 * <p>
 * <b>Ranking.</b> A native entry's score and a text entry's are not on one
 * scale, so they are not sorted together raw. Each hit is ranked by how far it
 * clears its own threshold, as a share of the room above it:
 * {@code (score - threshold) / (1 - threshold)}. With one threshold for both
 * (no {@code mediaMinScore}) that order is the raw order, so a knowledge base
 * without media ranks exactly as before. The same rank picks a segment's
 * surviving entry.
 *
 * <p>
 * Shared by agent retrieval ({@code RagContextProvider}) and the operator's
 * {@code /search} and {@code /evaluate}, so all three return the same thing.
 * {@code /evaluate} passes its own {@code minScore} for text entries and the
 * knowledge base's {@code mediaMinScore} (or that same {@code minScore}) for
 * native ones.
 */
public final class RetrievalMerger {

    /** The most matches one retrieval asks a store for. */
    static final int MAX_FETCH = 400;

    /**
     * One store search: the best {@code maxResults} matches at or above
     * {@code minScore}.
     */
    @FunctionalInterface
    public interface Search {
        List<EmbeddingMatch<TextSegment>> search(int maxResults, double minScore);
    }

    private RetrievalMerger() {
    }

    /**
     * @param initialFetch
     *            the first search's size: {@code maxResults}, or more when a filter
     *            is known to drop hits
     * @param admits
     *            the folder scope; null admits every hit
     */
    public static List<EmbeddingMatch<TextSegment>> retrieve(Search search, int maxResults, double minScore,
                                                             double mediaMinScore, int initialFetch,
                                                             Predicate<Metadata> admits) {
        return retrieve(search, maxResults, minScore, mediaMinScore, initialFetch, admits, MAX_FETCH);
    }

    /**
     * As above, with the most matches one retrieval asks for
     * ({@code eddi.rag.retrieval.max-fetch}, default {@value #MAX_FETCH}).
     */
    public static List<EmbeddingMatch<TextSegment>> retrieve(Search search, int maxResults, double minScore,
                                                             double mediaMinScore, int initialFetch,
                                                             Predicate<Metadata> admits, int maxFetch) {
        if (maxResults <= 0) {
            return List.of();
        }
        double threshold = Math.min(minScore, mediaMinScore);
        // Never fewer than maxResults, however large: the cap bounds the over-fetch,
        // not what the caller asked for.
        int ceiling = Math.max(maxFetch > 0 ? maxFetch : MAX_FETCH, maxResults);
        int fetch = Math.min(Math.max(initialFetch, maxResults), ceiling);
        while (true) {
            List<EmbeddingMatch<TextSegment>> matches = search.search(fetch, threshold);
            List<EmbeddingMatch<TextSegment>> merged = merge(matches, maxResults, minScore, mediaMinScore, admits);
            boolean exhausted = matches == null || matches.size() < fetch;
            if ((merged.size() >= maxResults && unseenCannotOutrank(matches, merged, minScore, mediaMinScore))
                    || exhausted || fetch >= ceiling) {
                return merged;
            }
            fetch = Math.min(fetch * 2, ceiling);
        }
    }

    /**
     * Whether a hit the store has not returned yet can rank above the worst
     * retained one. The store returns by raw score, so every unseen hit scores at
     * most the lowest score seen; with one threshold for both kinds that already
     * settles the order. With two, a native hit just above its lower threshold can
     * outrank a text hit that scored higher raw, so the fetch has to go on until
     * the bound proves otherwise.
     */
    private static boolean unseenCannotOutrank(List<EmbeddingMatch<TextSegment>> matches,
                                               List<EmbeddingMatch<TextSegment>> merged, double minScore,
                                               double mediaMinScore) {
        if (minScore == mediaMinScore || matches == null || merged.isEmpty()) {
            return true;
        }
        double floor = Double.MAX_VALUE;
        for (EmbeddingMatch<TextSegment> match : matches) {
            if (match.score() != null) {
                floor = Math.min(floor, match.score());
            }
        }
        EmbeddingMatch<TextSegment> last = merged.get(merged.size() - 1);
        Metadata metadata = last.embedded() == null ? null : last.embedded().metadata();
        double lastRank = rank(last.score(), MediaMetadataKeys.isNativeMediaEntry(metadata) ? mediaMinScore : minScore);
        double unseen = Math.max(rank(floor, minScore), rank(floor, mediaMinScore));
        return lastRank >= unseen;
    }

    /**
     * Thresholds, scope, one hit per segment, best first, at most
     * {@code maxResults}. Package-visible for tests.
     */
    static List<EmbeddingMatch<TextSegment>> merge(List<EmbeddingMatch<TextSegment>> matches, int maxResults,
                                                   double minScore, double mediaMinScore,
                                                   Predicate<Metadata> admits) {
        if (matches == null || matches.isEmpty()) {
            return List.of();
        }
        Map<Object, Ranked> groups = new LinkedHashMap<>();
        int position = 0;
        for (EmbeddingMatch<TextSegment> match : matches) {
            position++;
            Metadata metadata = match.embedded() == null ? null : match.embedded().metadata();
            boolean nativeEntry = MediaMetadataKeys.isNativeMediaEntry(metadata);
            double own = nativeEntry ? mediaMinScore : minScore;
            if (match.score() == null || match.score() < own) {
                continue;
            }
            if (admits != null && metadata != null && !admits.test(metadata)) {
                continue;
            }
            Ranked ranked = new Ranked(match, rank(match.score(), own), nativeEntry);
            String segmentId = MediaMetadataKeys.segmentIdOf(metadata);
            // Scoped to the source: two sources of one knowledge base can hold a file of
            // the
            // same name, and their hits are two results, not one segment's two entries.
            Object key = segmentId == null
                    ? Integer.valueOf(position)
                    : segmentId + "|" + metadata.getString(IngestionPipeline.METADATA_SOURCE_KEY);
            Ranked kept = groups.get(key);
            if (kept == null || ranked.beats(kept)) {
                groups.put(key, ranked);
            }
        }
        List<Ranked> merged = new ArrayList<>(groups.values());
        // Stable: hits of equal rank keep the store's order.
        merged.sort(Comparator.comparingDouble(Ranked::rank).reversed());
        return merged.stream().limit(maxResults).map(Ranked::match).toList();
    }

    /** How far a score clears its threshold, as a share of the room above it. */
    static double rank(double score, double threshold) {
        double room = 1.0 - threshold;
        return room <= 0 ? score : (score - threshold) / room;
    }

    private record Ranked(EmbeddingMatch<TextSegment> match, double rank, boolean nativeEntry) {

        /** Ranks higher, or ranks the same and is text. */
        boolean beats(Ranked kept) {
            int compared = Double.compare(rank, kept.rank);
            return compared != 0 ? compared > 0 : kept.nativeEntry && !nativeEntry;
        }
    }

    /** The threshold native media entries are judged by. */
    public static double mediaMinScore(RagConfiguration knowledgeBase, double minScore) {
        return knowledgeBase == null || knowledgeBase.getMultimodal() == null
                ? minScore
                : knowledgeBase.getMultimodal().mediaMinScoreOr(minScore);
    }

    /**
     * The first search's size: room for pairs when the knowledge base indexes
     * media, on top of what the scope filter wants.
     */
    public static int initialFetch(RagConfiguration knowledgeBase, int scopedFetch, int maxResults) {
        if (knowledgeBase != null && knowledgeBase.multimodalEnabled()) {
            return Math.max(scopedFetch, maxResults * 2);
        }
        return scopedFetch;
    }
}
