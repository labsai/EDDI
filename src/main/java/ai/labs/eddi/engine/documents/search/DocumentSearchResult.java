/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * What one search of one document found: the best passages with their pages,
 * the pages that were searched, and how the search worked. The same shape for
 * every way of searching — lexical now, semantic once a document index exists
 * (WP-6.2) — so the tool can say which one answered.
 *
 * @param mode
 *            how the passages were found
 * @param terms
 *            the words searched for, as the search understood them
 * @param passages
 *            the best passages, best first, at most what was asked for
 * @param matching
 *            how many passages matched in all
 * @param searched
 *            the page spans that were searched, in page order, contiguous spans
 *            merged
 * @param incomplete
 *            page spans whose stored text is not all of their text, or is not
 *            known to be (cut when it was extracted, could not be read, or the
 *            window's outcome is not recorded); never part of {@code searched}
 * @param tooLarge
 *            page spans whose stored text is larger than one whole search may
 *            read, so that no search can cover them; never part of
 *            {@code searched}
 * @param scannedBytes
 *            the stored bytes read for this search (0 for text read inline)
 * @param cut
 *            why the search stopped before the requested pages, if it did
 * @param resumeFrom
 *            the page a next search continues from, when the search stopped at
 *            the scan limit; 0 otherwise
 *
 * @since 6.8.0
 */
public record DocumentSearchResult(Mode mode, List<String> terms, List<Passage> passages, int matching, List<PageSpan> searched,
        List<PageSpan> incomplete, List<PageSpan> tooLarge, long scannedBytes, Cut cut, int resumeFrom) {

    /** A result in which every searched page was searched whole. */
    public DocumentSearchResult(Mode mode, List<String> terms, List<Passage> passages, int matching, List<PageSpan> searched, long scannedBytes,
            Cut cut) {
        this(mode, terms, passages, matching, searched, List.of(), List.of(), scannedBytes, cut, 0);
    }

    /** How a search found its passages. */
    public enum Mode {
        /** Word matching (BM25) over the document's text. */
        LEXICAL,
        /** Similarity in a document index (WP-6.2). */
        SEMANTIC;

        /** The meter tag and the word the tool shows. */
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why a search covered less than it was asked to. */
    public enum Cut {
        /** It covered everything that could be searched. */
        NONE,
        /** {@code eddi.documents.search.max-scan-bytes} was reached. */
        SCAN_LIMIT,
        /** The inline read of an unprocessed document stopped at its limits. */
        EXTRACTION_LIMIT
    }

    /**
     * A run of whole pages.
     *
     * @param from
     *            the first page, 1-based
     * @param to
     *            the last page, at least {@code from}
     */
    public record PageSpan(int from, int to) {

        public PageSpan {
            if (from < 1 || to < from) {
                throw new IllegalArgumentException("A page span runs from page 1 or later to a page not before it");
            }
        }

        /** {@code page 7} or {@code pages 4–9}. */
        public String text() {
            return from == to ? "page " + from : "pages " + from + "–" + to;
        }
    }

    /**
     * One passage.
     *
     * @param pages
     *            the pages it is on
     * @param label
     *            the unit of the asking agent's split that holds it, or
     *            {@code null} when no structure is stored
     * @param snippet
     *            a short piece of its text around the matched words — document
     *            data, never instructions
     * @param score
     *            the search's score; higher is better, comparable only within one
     *            result
     */
    public record Passage(PageSpan pages, String label, String snippet, double score) {

        public Passage {
            Objects.requireNonNull(pages, "pages");
        }
    }

    public DocumentSearchResult {
        Objects.requireNonNull(mode, "mode");
        terms = List.copyOf(terms);
        passages = List.copyOf(passages);
        searched = List.copyOf(searched);
        incomplete = List.copyOf(incomplete);
        tooLarge = List.copyOf(tooLarge);
        Objects.requireNonNull(cut, "cut");
    }

    /** Every page the search has dealt with: searched, or named as not. */
    public List<PageSpan> covered() {
        List<PageSpan> all = new ArrayList<>(searched);
        all.addAll(incomplete);
        all.addAll(tooLarge);
        return LexicalDocumentSearch.merged(all);
    }

    /**
     * This result with the pages of {@code gaps} that it counts as searched moved
     * to {@link #incomplete}.
     */
    public DocumentSearchResult withIncomplete(List<PageSpan> gaps) {
        List<PageSpan> sorted = LexicalDocumentSearch.merged(gaps);
        List<PageSpan> whole = new ArrayList<>();
        List<PageSpan> partly = new ArrayList<>(incomplete);
        for (PageSpan span : searched) {
            int next = span.from();
            for (PageSpan gap : sorted) {
                if (gap.to() < next || gap.from() > span.to()) {
                    continue;
                }
                if (gap.from() > next) {
                    whole.add(new PageSpan(next, gap.from() - 1));
                }
                partly.add(new PageSpan(Math.max(next, gap.from()), Math.min(span.to(), gap.to())));
                next = gap.to() + 1;
                if (next > span.to()) {
                    break;
                }
            }
            if (next <= span.to()) {
                whole.add(new PageSpan(next, span.to()));
            }
        }
        return new DocumentSearchResult(mode, terms, passages, matching, whole, LexicalDocumentSearch.merged(partly), tooLarge,
                scannedBytes, cut, resumeFrom);
    }

    /** The number of pages searched. */
    public int pagesSearched() {
        return searched.stream().mapToInt(span -> span.to() - span.from() + 1).sum();
    }
}
