/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.search;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentParts.TextPartRef;
import ai.labs.eddi.engine.documents.DocumentParts.WindowOutcomes;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Cut;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Mode;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.PageSpan;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Passage;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.text.Normalizer.Form;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Lexical search of one document: BM25 over its text, one passage per page.
 * <p>
 * <b>Where the text comes from.</b> For a document a background job has read,
 * from the job's {@code TEXT_PART}s, opened one at a time as streams and read a
 * block at a time ({@link #searchStored}); the PDF is never opened. For a small
 * document no job has read, from the text blocks the caller extracted within
 * the existing extraction limits ({@link #searchBlocks}).
 * <p>
 * <b>Nothing is persisted, and no text is held.</b> Only the current page's
 * text is held while it is read; what is kept per page is the count of each
 * query word, the page's length and — for a page that matches — a short
 * snippet. Scores are computed once every page has been seen, because BM25
 * weighs a word by how many pages contain it.
 * <p>
 * <b>Bounded.</b> The stored bytes one search reads are capped
 * ({@code eddi.documents.search.max-scan-bytes}): a part that would pass the
 * cap is not opened, and the result says which pages were searched. A part
 * larger than the whole cap is skipped and named, since no later search could
 * open it either; a later part that also holds its pages is still searched. A
 * query holds at most {@value #MAX_TERMS} distinct words.
 * <p>
 * <b>Only what was read counts.</b> Each part's window outcome is checked
 * against the job's scan parts (metadata, not counted against the cap): an
 * unread window is not opened, and pages of a window with no recorded outcome
 * are searched but reported as not searched in full.
 * <p>
 * <b>Document text is data.</b> Snippets go to the model behind the tool's data
 * header; nothing from the document or the query reaches a log or a metric tag.
 * <p>
 * Stateless: one instance serves every conversation; access is the store's,
 * decided by the conversation id every read passes.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class LexicalDocumentSearch {

    private static final Logger LOGGER = Logger.getLogger(LexicalDocumentSearch.class);

    /** Searches run, by {@code mode} ({@code lexical}, later {@code semantic}). */
    public static final String METER_SEARCH = "eddi.document.search";

    /** The most characters a query may have. */
    public static final int MAX_QUERY_CHARS = 500;

    /** The most passages one search returns. */
    public static final int MAX_RESULTS = 20;

    /** The most distinct words of a query that are searched for. */
    public static final int MAX_TERMS = 32;

    /** The most characters composed as one, and moved past at a snippet's edge. */
    static final int MAX_CLUSTER_CHARS = 32;

    /** The first character whose composed form (NFC) may be another text. */
    private static final char FIRST_NOT_COMPOSED = 0x0300;

    /** Conjoining Hangul vowels and final consonants. */
    private static final int HANGUL_VOWELS_FROM = 0x1160;
    private static final int HANGUL_FINALS_TO = 0x11FF;

    /** Characters of a snippet, before the ellipses. */
    static final int SNIPPET_CHARS = 240;

    /** Characters of context shown before the first matched word. */
    static final int SNIPPET_LEAD = 60;

    /**
     * Pages that match and are kept for ranking; beyond, pages are counted only.
     */
    static final int MAX_CANDIDATES = 50_000;

    /** BM25 term-frequency saturation. */
    static final double K1 = 1.2;

    /** BM25 length normalisation. */
    static final double B = 0.75;

    private final MeterRegistry meterRegistry;

    /**
     * @param meterRegistry
     *            where {@value #METER_SEARCH} is counted; {@code null} counts
     *            nothing
     */
    @Inject
    public LexicalDocumentSearch(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    // ------------------------------------------------------------------ the two
    // sources

    /**
     * Searches the text parts a background job stored for {@code rootRef}, read as
     * {@code conversationId}, in page order. A page covered by two parts (the
     * window size changed between runs) is read from the first that can be read.
     * Parts are opened one at a time; one whose stored size would take the bytes
     * read past {@code maxScanBytes} is not opened, and the search ends there
     * ({@link DocumentSearchResult#resumeFrom} is its first page). One whose stored
     * size alone passes {@code maxScanBytes} is skipped, and the search goes on;
     * its pages are reported in {@link DocumentSearchResult#tooLarge} unless a
     * later part holds them. A part that turns out longer than its stored size
     * after having had the whole budget settles all its pages: the search goes on
     * after it. Pages of an unread window or of a part that could not be read, and
     * pages of a window whose outcome is not recorded, are reported in
     * {@link DocumentSearchResult#incomplete}.
     *
     * @param within
     *            the pages to search; {@code null} for all
     * @param labels
     *            names the unit of a page, or {@code null}
     * @throws AttachmentStoreException
     *             when the conversation may not read the root
     */
    public DocumentSearchResult searchStored(IAttachmentStore store, String rootRef, String conversationId, String query, PageSpan within,
                                             long maxScanBytes, int maxResults, IntFunction<String> labels)
            throws AttachmentStoreException {
        List<String> terms = terms(query);
        int lo = within != null ? within.from() : 1;
        int hi = within != null ? within.to() : Integer.MAX_VALUE;
        Scorer scorer = new Scorer(terms);
        Pages pages = new Pages(scorer);
        List<PageSpan> searched = new ArrayList<>();
        List<PageSpan> tooLarge = new ArrayList<>();
        // Pages nothing was read of (an unread window, a failed part) and pages read
        // from a window whose outcome is not recorded.
        List<PageSpan> gaps = new ArrayList<>();
        List<PageSpan> unconfirmed = new ArrayList<>();
        long scanned = 0;
        Cut cut = Cut.NONE;
        int resumeFrom = 0;
        int next = lo;
        List<TextPartRef> parts = DocumentParts.textParts(store, rootRef, conversationId);
        // Looked up after the parts are listed, so no listed part lacks a lookup.
        Optional<WindowOutcomes> outcomes = DocumentParts.windowOutcomes(store, rootRef, conversationId, lo, hi);
        for (TextPartRef part : parts) {
            if (part.firstPage() > hi) {
                break;
            }
            if (part.lastPage() < next) {
                continue;
            }
            int from = Math.max(next, part.firstPage());
            int to = Math.min(part.lastPage(), hi);
            String window = DocumentParts.windowUnit(part.firstPage(), part.lastPage());
            // Neither an unread window (stored without text) nor a part over the cap
            // moves next on: a later part may hold the same pages.
            if (outcomes.map(o -> o.unread().contains(window)).orElse(false)) {
                gaps.add(new PageSpan(from, to));
                continue;
            }
            if (part.sizeBytes() > maxScanBytes) {
                // Not even a search of its own could open it: stopping here would offer the
                // same pages again, for ever.
                tooLarge.add(new PageSpan(from, to));
                continue;
            }
            if (scanned + part.sizeBytes() > maxScanBytes) {
                cut = Cut.SCAN_LIMIT;
                resumeFrom = from;
                break;
            }
            boolean confirmed = outcomes.map(o -> !o.unconfirmed().contains(window)).orElse(false);
            pages.restrict(from, to);
            boolean wholeBudget = scanned == 0;
            Counting in = null;
            // The last page of this part that was scored, or from - 1.
            int scored = from - 1;
            // This part alone used up the budget, so the rest of it is settled.
            boolean overran = false;
            try {
                in = new Counting(store.open(part.storageRef(), conversationId), maxScanBytes - scanned);
                boolean read = DocumentParts.readText(in, part, pages);
                pages.flush();
                scanned += in.count;
                // Pages scored before a part stopped count, or the passages and statistics
                // would include pages the coverage omits.
                scored = read ? to : Math.max(from - 1, Math.min(pages.lastFlushed, to));
                if (!read && scored < to) {
                    gaps.add(new PageSpan(scored + 1, to));
                }
            } catch (ScanLimitReached e) {
                // The part was larger than it said: what was read completely counts.
                scanned += in != null ? in.count : 0;
                pages.discard();
                scored = Math.max(from - 1, Math.min(pages.lastFlushed, to));
                if (scored < to) {
                    if (wholeBudget) {
                        // It had the whole budget: a search of the rest would stop here again,
                        // so the next one has to start after this part.
                        tooLarge.add(new PageSpan(scored + 1, to));
                        overran = true;
                    } else {
                        cut = Cut.SCAN_LIMIT;
                        resumeFrom = scored + 1;
                    }
                }
            } catch (IOException | AttachmentStoreException | RuntimeException e) {
                // An unreadable part is a gap, not a failed search; its pages are not
                // reported as searched.
                if (in != null) {
                    scanned += in.count;
                }
                pages.discard();
                scored = Math.max(from - 1, Math.min(pages.lastFlushed, to));
                if (scored < to) {
                    gaps.add(new PageSpan(scored + 1, to));
                }
                LOGGER.debugf("A document's text part could not be searched: %s", LogSanitizer.sanitize(e.getClass().getSimpleName()));
            } finally {
                close(in);
            }
            if (scored >= from) {
                searched.add(new PageSpan(from, scored));
                next = scored + 1;
                if (!confirmed) {
                    unconfirmed.add(new PageSpan(from, scored));
                }
            }
            if (overran) {
                next = to + 1;
            }
            if (cut != Cut.NONE || next > hi) {
                break;
            }
        }
        List<PageSpan> read = merged(searched);
        List<PageSpan> incomplete = minus(merged(gaps), read);
        List<PageSpan> unsearchable = minus(minus(merged(tooLarge), read), incomplete);
        if (cut == Cut.SCAN_LIMIT) {
            // From here on nothing is settled: the next search starts at resumeFrom and
            // may open a part that holds these pages.
            incomplete = before(incomplete, resumeFrom);
            unsearchable = before(unsearchable, resumeFrom);
        }
        unconfirmed.addAll(pages.clippedPages);
        return finish(scorer, terms, maxResults, read, incomplete, unsearchable, scanned, cut, resumeFrom, labels)
                .withIncomplete(unconfirmed);
    }

    /** {@code spans} without the pages of {@code remove}; both merged. */
    public static List<PageSpan> minus(List<PageSpan> spans, List<PageSpan> remove) {
        List<PageSpan> out = new ArrayList<>();
        for (PageSpan span : spans) {
            int next = span.from();
            for (PageSpan gone : remove) {
                if (gone.to() < next || gone.from() > span.to()) {
                    continue;
                }
                if (gone.from() > next) {
                    out.add(new PageSpan(next, gone.from() - 1));
                }
                next = gone.to() + 1;
            }
            if (next <= span.to()) {
                out.add(new PageSpan(next, span.to()));
            }
        }
        return out;
    }

    /** The pages of {@code spans} before {@code page}. */
    private static List<PageSpan> before(List<PageSpan> spans, int page) {
        return spans.stream().filter(span -> span.from() < page).map(span -> new PageSpan(span.from(), Math.min(span.to(), page - 1)))
                .toList();
    }

    /**
     * Searches text the caller extracted inline (a document no job has read), one
     * passage per page; notes and other blocks are skipped.
     *
     * @param searched
     *            the pages the blocks cover, as the caller read them
     * @param cut
     *            {@link Cut#EXTRACTION_LIMIT} when the read stopped early
     */
    public DocumentSearchResult searchBlocks(List<Block> blocks, String query, PageSpan searched, Cut cut, int maxResults,
                                             IntFunction<String> labels) {
        List<String> terms = terms(query);
        Scorer scorer = new Scorer(terms);
        Pages pages = new Pages(scorer);
        if (searched != null) {
            pages.restrict(searched.from(), searched.to());
        }
        for (Block block : blocks) {
            if (block instanceof TextBlock text && text.text() != null) {
                pages.append(text.page(), text.text());
            }
        }
        pages.flush();
        return finish(scorer, terms, maxResults, searched != null ? List.of(searched) : List.of(), List.of(), List.of(), 0,
                cut != null ? cut : Cut.NONE, 0, labels);
    }

    private DocumentSearchResult finish(Scorer scorer, List<String> terms, int maxResults, List<PageSpan> searched,
                                        List<PageSpan> incomplete, List<PageSpan> tooLarge, long scanned, Cut cut, int resumeFrom,
                                        IntFunction<String> labels) {
        int limit = Math.clamp(maxResults, 1, MAX_RESULTS);
        List<Passage> passages = new ArrayList<>();
        List<Scored> ranked = scorer.ranked();
        for (Scored hit : ranked.subList(0, Math.min(limit, ranked.size()))) {
            String label = labels != null ? labels.apply(hit.page()) : null;
            passages.add(new Passage(new PageSpan(hit.page(), hit.page()), label, hit.snippet(), hit.score()));
        }
        if (meterRegistry != null) {
            meterRegistry.counter(METER_SEARCH, "mode", Mode.LEXICAL.tag()).increment();
        }
        return new DocumentSearchResult(Mode.LEXICAL, terms, passages, ranked.size(), searched, incomplete, tooLarge, scanned, cut,
                resumeFrom);
    }

    // ------------------------------------------------------------------ words

    /**
     * The distinct words of a query, lower-cased, in the order written, at most
     * {@value #MAX_TERMS}.
     */
    public static List<String> terms(String query) {
        Set<String> terms = new LinkedHashSet<>();
        if (query != null) {
            tokens(query, (start, token) -> {
                if (terms.size() < MAX_TERMS) {
                    terms.add(token);
                }
            });
        }
        return List.copyOf(terms);
    }

    /** Receives one word of a text. */
    @FunctionalInterface
    interface TokenSink {
        void token(int start, String token);
    }

    /**
     * The words of a text: runs of letters and digits, lower-cased. A word of one
     * character counts only when it is a digit or an ideograph, so the letters left
     * of a contraction or an initial do not match everywhere.
     * <p>
     * A text gives the words of its composed form (NFC): some PDFs hold an umlaut
     * as a letter and a combining mark, which is not a letter and would split the
     * word. The positions given are those of {@code text} itself.
     */
    static void tokens(CharSequence text, TokenSink sink) {
        if (Normalizer.isNormalized(text, Form.NFC)) {
            words(text, sink);
            return;
        }
        StringBuilder composed = new StringBuilder(text.length());
        // Where in the text each character of the composed form came from.
        int[] origins = new int[text.length()];
        int start = 0;
        while (start < text.length()) {
            int end = clusterEnd(text, start);
            // Below U+0300 every character is its own composed form; above it also a single
            // one can have another (some ideographs).
            String part = end - start == 1 && text.charAt(start) < FIRST_NOT_COMPOSED
                    ? null
                    : Normalizer.normalize(text.subSequence(start, end), Form.NFC);
            int length = part == null ? 1 : part.length();
            if (origins.length < composed.length() + length) {
                origins = Arrays.copyOf(origins, Math.max(origins.length * 2, composed.length() + length));
            }
            Arrays.fill(origins, composed.length(), composed.length() + length, start);
            if (part == null) {
                composed.append(text.charAt(start));
            } else {
                composed.append(part);
            }
            start = end;
        }
        int[] starts = origins;
        words(composed, (at, token) -> sink.token(starts[at], token));
    }

    /**
     * The end of the character at {@code start} with what combines with it: marks,
     * and the vowels and final consonants of a decomposed Hangul syllable. At most
     * {@value #MAX_CLUSTER_CHARS} characters, so a run of marks stays cheap.
     */
    private static int clusterEnd(CharSequence text, int start) {
        int end = start + Character.charCount(Character.codePointAt(text, start));
        while (end < text.length() && end - start < MAX_CLUSTER_CHARS) {
            int cp = Character.codePointAt(text, end);
            if (!combines(cp)) {
                break;
            }
            end += Character.charCount(cp);
        }
        return end;
    }

    private static boolean combines(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK
                || cp >= HANGUL_VOWELS_FROM && cp <= HANGUL_FINALS_TO;
    }

    private static void words(CharSequence text, TokenSink sink) {
        int length = text.length();
        int i = 0;
        StringBuilder token = new StringBuilder();
        while (i < length) {
            int cp = Character.codePointAt(text, i);
            if (!Character.isLetterOrDigit(cp)) {
                i += Character.charCount(cp);
                continue;
            }
            int start = i;
            token.setLength(0);
            int count = 0;
            boolean single = true;
            while (i < length) {
                cp = Character.codePointAt(text, i);
                if (!Character.isLetterOrDigit(cp)) {
                    break;
                }
                token.appendCodePoint(Character.toLowerCase(cp));
                single = count == 0 && (Character.isDigit(cp) || Character.isIdeographic(cp));
                count++;
                i += Character.charCount(cp);
            }
            if (count > 1 || single) {
                sink.token(start, token.toString().toLowerCase(Locale.ROOT));
            }
        }
    }

    // ------------------------------------------------------------------ scoring

    /** A ranked page. */
    record Scored(int page, double score, String snippet) {
    }

    /** One page that matched: what ranking it needs, and its snippet. */
    private record Candidate(int page, int[] tf, int length, String snippet) {
    }

    /**
     * Collects per-page statistics; ranks once every page is in.
     */
    static final class Scorer {
        private final List<String> terms;
        private final int[] df;
        private final List<Candidate> candidates = new ArrayList<>();
        private long pages;
        private long totalLength;

        Scorer(List<String> terms) {
            this.terms = terms;
            this.df = new int[terms.size()];
        }

        void addPage(int page, CharSequence text) {
            int[] tf = new int[terms.size()];
            int[] length = {0};
            List<int[]> matches = new ArrayList<>();
            tokens(text, (start, token) -> {
                length[0]++;
                int term = terms.indexOf(token);
                if (term >= 0) {
                    tf[term]++;
                    if (matches.size() < 200) {
                        matches.add(new int[]{start, term});
                    }
                }
            });
            if (length[0] == 0) {
                return;
            }
            pages++;
            totalLength += length[0];
            boolean hit = false;
            for (int t = 0; t < tf.length; t++) {
                if (tf[t] > 0) {
                    df[t]++;
                    hit = true;
                }
            }
            if (hit && candidates.size() < MAX_CANDIDATES) {
                candidates.add(new Candidate(page, tf, length[0], snippet(text, matches)));
            }
        }

        /** Every page that matched, best first; ties in page order. */
        List<Scored> ranked() {
            if (candidates.isEmpty()) {
                return List.of();
            }
            double avg = (double) totalLength / pages;
            double[] idf = new double[df.length];
            for (int t = 0; t < df.length; t++) {
                idf[t] = Math.log(1 + (pages - df[t] + 0.5) / (df[t] + 0.5));
            }
            List<Scored> scored = new ArrayList<>(candidates.size());
            for (Candidate c : candidates) {
                double score = 0;
                for (int t = 0; t < c.tf().length; t++) {
                    if (c.tf()[t] > 0) {
                        double tf = c.tf()[t];
                        score += idf[t] * tf * (K1 + 1) / (tf + K1 * (1 - B + B * c.length() / avg));
                    }
                }
                scored.add(new Scored(c.page(), score, c.snippet()));
            }
            scored.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparingInt(Scored::page));
            return scored;
        }
    }

    /**
     * A snippet of {@value #SNIPPET_CHARS} characters around the place where the
     * most different query words are close together; the first such place wins.
     */
    static String snippet(CharSequence text, List<int[]> matches) {
        int best = matches.isEmpty() ? 0 : matches.get(0)[0];
        int bestDistinct = 0;
        for (int i = 0; i < matches.size(); i++) {
            int start = matches.get(i)[0];
            Set<Integer> distinct = new HashSet<>();
            for (int j = i; j < matches.size() && matches.get(j)[0] < start + SNIPPET_CHARS - SNIPPET_LEAD; j++) {
                distinct.add(matches.get(j)[1]);
            }
            if (distinct.size() > bestDistinct) {
                bestDistinct = distinct.size();
                best = start;
            }
        }
        int from = Math.max(0, best - SNIPPET_LEAD);
        int to = Math.min(text.length(), from + SNIPPET_CHARS);
        if (from > 0 && Character.isLowSurrogate(text.charAt(from))) {
            from++;
        }
        // Neither edge separates a letter from its marks.
        for (int i = 0; from > 0 && from < to && i < MAX_CLUSTER_CHARS && combines(Character.codePointAt(text, from)); i++) {
            from += Character.charCount(Character.codePointAt(text, from));
        }
        to = wholeEnd(text, from, to);
        String cleaned = clean(text.subSequence(from, to));
        return (from > 0 ? "…" : "") + cleaned + (to < text.length() ? "…" : "");
    }

    /**
     * {@code to}, or the place before it where a text cut there loses no half of a
     * character and no mark of its last letter.
     */
    static int wholeEnd(CharSequence text, int from, int to) {
        int end = to;
        if (end < text.length() && end > from && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        for (int i = 0; end < text.length() && end > from && i < MAX_CLUSTER_CHARS && combines(Character.codePointAt(text, end)); i++) {
            end -= Character.charCount(Character.codePointBefore(text, end));
        }
        return end;
    }

    /**
     * One line of text: whitespace and control characters become single spaces, and
     * the markers the tools frame document text with are broken up, so a snippet
     * cannot pretend to end the data.
     */
    static String clean(CharSequence raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean space = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                space = !out.isEmpty();
                continue;
            }
            if (space) {
                out.append(' ');
                space = false;
            }
            out.append(c);
        }
        return out.toString().replace("<<<", "< < <").replace(">>>", "> > >").replace("\"", "'");
    }

    // ------------------------------------------------------------------ pages

    /**
     * Gathers the text of the current page and hands each finished page to the
     * scorer; only pages inside the current range are kept.
     */
    static final class Pages implements DocumentParts.TextVisitor {
        private final Scorer scorer;
        private final StringBuilder text = new StringBuilder();
        private int current = -1;
        private int from = 1;
        private int to = Integer.MAX_VALUE;
        /** The last page handed to the scorer, or -1. */
        int lastFlushed = -1;
        /** Pages in range whose stored text is not all of their text. */
        final List<PageSpan> clippedPages = new ArrayList<>();

        Pages(Scorer scorer) {
            this.scorer = scorer;
        }

        void restrict(int from, int to) {
            this.from = from;
            this.to = to;
        }

        @Override
        public void text(int page, String blockText) {
            append(page, blockText);
        }

        @Override
        public void clipped(int page) {
            if (page >= from && page <= to) {
                clippedPages.add(new PageSpan(page, page));
            }
        }

        void append(int page, String blockText) {
            if (page < from || page > to) {
                return;
            }
            if (page != current) {
                flush();
                current = page;
            }
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(blockText);
        }

        void flush() {
            if (current > 0) {
                scorer.addPage(current, text);
                lastFlushed = current;
            }
            discard();
        }

        void discard() {
            text.setLength(0);
            current = -1;
        }
    }

    /** Spans in page order, contiguous ones joined. */
    static List<PageSpan> merged(List<PageSpan> spans) {
        List<PageSpan> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparingInt(PageSpan::from));
        List<PageSpan> out = new ArrayList<>();
        for (PageSpan span : sorted) {
            if (!out.isEmpty() && out.getLast().to() + 1 >= span.from()) {
                PageSpan last = out.removeLast();
                out.add(new PageSpan(last.from(), Math.max(last.to(), span.to())));
            } else {
                out.add(span);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ the byte
    // cap

    /** Thrown by {@link Counting} when a read would pass the scan cap. */
    static final class ScanLimitReached extends IOException {
        ScanLimitReached() {
            super("The scan limit was reached");
        }
    }

    /**
     * Counts the bytes read and refuses to read past a limit: the stored size a
     * part claims decides whether it is opened, this decides how much of it is
     * read.
     */
    static final class Counting extends FilterInputStream {
        private final long limit;
        long count;

        Counting(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && count >= limit) {
                throw new ScanLimitReached();
            }
            if (b >= 0) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            long room = limit - count;
            if (room <= 0) {
                // Past the limit only if there is more to read.
                if (super.read() < 0) {
                    return -1;
                }
                throw new ScanLimitReached();
            }
            int n = super.read(buffer, offset, (int) Math.min(length, room));
            if (n > 0) {
                count += n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(Math.min(n, Math.max(0, limit - count)));
            count += skipped;
            return skipped;
        }
    }

    private static void close(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException e) {
            LOGGER.debugf("A document's text part could not be closed: %s", LogSanitizer.sanitize(e.getClass().getSimpleName()));
        }
    }
}
