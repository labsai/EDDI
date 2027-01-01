/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.search;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.Availability;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.State;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.IndexStage;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Cut;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Mode;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.PageSpan;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Passage;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DocumentScope;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.secrets.SecretAccess;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Searches one document by meaning, in the document index it was indexed in
 * ({@link IndexStage}). Returns the same {@link DocumentSearchResult} as
 * {@link LexicalDocumentSearch}, with {@link Mode#SEMANTIC}: one passage per
 * page, best first, the page a model can read or hand on next.
 * <p>
 * <b>The filter is the server's.</b> The query goes to
 * {@link RagIngestionService#searchPrepared} with one {@link DocumentScope}:
 * the root and its owner key as the index availability found it — the
 * <b>root's</b> owner, never the asking conversation's — so a grantee searching
 * a document it was given queries under the root owner's key. The model
 * supplies the query string and nothing else.
 * <p>
 * <b>Document text is data</b>: snippets are cleaned as lexical ones are, and
 * nothing from the document or the query reaches a log or a metric tag.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class SemanticDocumentSearch {

    /** Chunks fetched per passage asked for: a page may hold several. */
    static final int FETCH_FACTOR = 4;

    /** The most chunks one search fetches. */
    static final int MAX_FETCH = 100;

    /** Characters of a snippet, before the ellipsis. */
    static final int SNIPPET_CHARS = 240;

    private static final Pattern WINDOW = Pattern.compile("w([0-9]+)-([0-9]+)");

    private final RagIngestionService ingestion;
    private final VectorSpaceGuard vectorSpaceGuard;
    private final MeterRegistry meterRegistry;

    @Inject
    public SemanticDocumentSearch(RagIngestionService ingestion, Instance<VectorSpaceGuard> vectorSpaceGuard, MeterRegistry meterRegistry) {
        this(ingestion, vectorSpaceGuard.isResolvable() ? vectorSpaceGuard.get() : null, meterRegistry);
    }

    /** Explicit collaborators (tests); the guard and the registry may be null. */
    public SemanticDocumentSearch(RagIngestionService ingestion, VectorSpaceGuard vectorSpaceGuard, MeterRegistry meterRegistry) {
        this.ingestion = ingestion;
        this.vectorSpaceGuard = vectorSpaceGuard;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Searches a root whose index is ready.
     *
     * @param ready
     *            the root's index availability, {@link State#READY}
     * @param rootRef
     *            the root, resolved through the store with the conversation
     * @param query
     *            what the model asked for
     * @param within
     *            the pages to search, or {@code null} for all
     * @param limit
     *            the most passages to return
     * @param labels
     *            the unit holding a page, or {@code null}
     * @param access
     *            whom the index's secrets are resolved for (the conversation's
     *            agent)
     * @throws IllegalStateException
     *             when the availability is not ready
     * @throws RuntimeException
     *             when the index cannot be searched; the caller searches lexically
     */
    public DocumentSearchResult search(Availability ready, String rootRef, String query, PageSpan within, int limit, IntFunction<String> labels,
                                       SecretAccess access) {
        if (ready == null || ready.state() != State.READY || ready.config() == null) {
            throw new IllegalStateException("The document has no ready semantic index");
        }
        RagConfiguration config = ready.config();
        String ragConfigId = ready.index().id();
        // The store's grant first: the vector-space check may read the store's
        // catalogue, with the store's credential and no grant check of its own.
        ingestion.requireStoreGranted(config, access);
        if (vectorSpaceGuard != null) {
            // Another model's vectors rank by meaningless scores.
            vectorSpaceGuard.requireCompatible(ragConfigId, config);
        }
        String stripped = query.strip();
        int fetch = Math.min(MAX_FETCH, Math.max(1, limit) * FETCH_FACTOR);
        double minScore = config.getMinScore() != null ? config.getMinScore() : 0.0;
        List<EmbeddingMatch<TextSegment>> matches = ingestion.searchPrepared(ragConfigId, config,
                List.of(new DocumentScope(rootRef, ready.ownerKey())), stripped, fetch, minScore, within != null ? within.from() : null,
                within != null ? within.to() : null, access);

        Map<Integer, EmbeddingMatch<TextSegment>> bestPerPage = new LinkedHashMap<>();
        for (EmbeddingMatch<TextSegment> match : matches) {
            TextSegment segment = match.embedded();
            Integer page = segment != null ? segment.metadata().getInteger(IndexStage.META_PAGE) : null;
            if (page == null || page < 1 || (within != null && (page < within.from() || page > within.to()))) {
                continue;
            }
            bestPerPage.putIfAbsent(page, match);
        }
        List<Passage> passages = new ArrayList<>();
        for (Map.Entry<Integer, EmbeddingMatch<TextSegment>> entry : bestPerPage.entrySet()) {
            if (passages.size() >= limit) {
                break;
            }
            int page = entry.getKey();
            EmbeddingMatch<TextSegment> match = entry.getValue();
            passages.add(new Passage(new PageSpan(page, page), labels != null ? labels.apply(page) : null, snippet(match.embedded().text()),
                    match.score() != null ? match.score() : 0.0));
        }
        if (meterRegistry != null) {
            meterRegistry.counter(LexicalDocumentSearch.METER_SEARCH, "mode", Mode.SEMANTIC.tag()).increment();
        }
        return new DocumentSearchResult(Mode.SEMANTIC, List.of(LexicalDocumentSearch.clean(cut(stripped, 200))), passages, bestPerPage.size(),
                indexed(ready.job(), within), 0L, Cut.NONE);
    }

    /**
     * The pages the index holds: every page of the document but the windows its job
     * could not read, within {@code within}.
     */
    static List<PageSpan> indexed(DocumentJob job, PageSpan within) {
        if (job == null || job.progress().pagesTotal() == null || job.progress().pagesTotal() < 1) {
            return List.of();
        }
        int total = job.progress().pagesTotal();
        int from = within != null ? within.from() : 1;
        int to = within != null ? Math.min(within.to(), total) : total;
        if (from > to) {
            return List.of();
        }
        boolean[] missing = new boolean[to - from + 1];
        for (String window : job.progress().failedWindows()) {
            Matcher matcher = WINDOW.matcher(window);
            if (matcher.matches()) {
                int first = Integer.parseInt(matcher.group(1));
                int last = Integer.parseInt(matcher.group(2));
                for (int page = Math.max(first, from); page <= Math.min(last, to); page++) {
                    missing[page - from] = true;
                }
            }
        }
        List<PageSpan> spans = new ArrayList<>();
        int start = -1;
        for (int page = from; page <= to + 1; page++) {
            boolean in = page <= to && !missing[page - from];
            if (in && start < 0) {
                start = page;
            } else if (!in && start >= 0) {
                spans.add(new PageSpan(start, page - 1));
                start = -1;
            }
        }
        return spans;
    }

    private static String snippet(String text) {
        String cleaned = LexicalDocumentSearch.clean(text == null ? "" : text);
        return cut(cleaned, SNIPPET_CHARS);
    }

    private static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, LexicalDocumentSearch.wholeEnd(text, 0, max)) + "…";
    }
}
