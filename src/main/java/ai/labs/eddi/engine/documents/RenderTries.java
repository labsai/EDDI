/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The drawings that were cut short on this node lately, page by page. A page
 * that is too slow for the time a read has is left alone for a while; the
 * others go on without it. Kept in memory only: what a turn had no time for
 * says nothing final about a page. A page that had the operator's whole limit
 * to itself is not remembered here but in the document's manifest.
 * <p>
 * Pages, not renderings: drawing a figure of a page runs the page's whole
 * program, as drawing the page does.
 *
 * @since 6.8.0
 */
final class RenderTries {

    /** How long a page, or a document, is left alone after its last try. */
    static final Duration PAUSE = Duration.ofMinutes(30);

    /** The place of a try that ended before the document was open. */
    static final int OPENING = 0;

    /**
     * How many pages in a row may use up a read each, with nothing drawn in
     * between, before the whole document is left alone.
     */
    static final int MAX_CUT_IN_A_ROW = 4;

    static final String PAGE_PAUSED = "drawing this page took longer than a read could give it, more than once; it is tried again later";

    static final String DOCUMENT_PAUSED = "drawing one page after the other of this document took longer than a read could give; ask for a "
            + "single page, or again later";

    /** How many pages of one document are remembered; the oldest is forgotten. */
    private static final int MAX_PAGES = 200;

    private static final int MIN_TRIES = 2;

    /**
     * One page's tries.
     *
     * @param count
     *            how many
     * @param longest
     *            the most time one of them had
     * @param alone
     *            the most time a read gave to one of them that no other page
     *            shared, what opening the document took included: another read pays
     *            that again; zero: none was alone
     * @param spent
     *            what all of them cost their reads
     * @param failed
     *            whether the last one was not cut, but failed for a reason of the
     *            page's own
     */
    record PageTries(int count, Duration longest, Duration alone, Duration spent, boolean failed, Instant last) {

        private static final PageTries NONE = new PageTries(0, Duration.ZERO, Duration.ZERO, Duration.ZERO, false, Instant.MIN);

        PageTries and(Duration had, Duration given, boolean hadItsReadAlone, boolean itFailed, Instant now) {
            return new PageTries(count + 1, longer(longest, had), hadItsReadAlone ? longer(alone, given) : alone,
                    spent.plus(hadItsReadAlone ? given : had), itFailed, now);
        }

        /**
         * Whether a read with {@code given} is not worth it: the page did not fit into
         * a read of its own, and this one has hardly more time; or its tries have cost
         * three whole limits. A read with the whole {@code limit} is worth it until
         * then, because it decides.
         */
        boolean pointless(Duration given, Duration limit) {
            return spent.compareTo(limit.multipliedBy(3)) >= 0 || count >= MIN_TRIES && !alone.isZero() && given.compareTo(limit) < 0
                    && hardlyMore(given, alone);
        }
    }

    /**
     * @param pages
     *            by page
     * @param inARow
     *            the pages cut since the last drawing was kept, in reads that kept
     *            none
     */
    private record Tries(Map<Integer, PageTries> pages, Map<Integer, Futile> inARow) {
        private static final Tries NONE = new Tries(Map.of(), Map.of());
    }

    /**
     * A read that kept nothing.
     *
     * @param given
     *            the time it had
     * @param at
     *            when; a later one that is cut in the same page does not renew it,
     *            so a document is never left alone for longer than {@link #PAUSE}
     *            at a time
     */
    private record Futile(Duration given, Instant at) {
        boolean over(Instant now) {
            return !at.plus(PAUSE).isAfter(now);
        }
    }

    private final InstantSource clock;
    private final Cache<String, Tries> byRoot;

    RenderTries(InstantSource clock, long maxDocuments) {
        this.clock = clock;
        this.byRoot = Caffeine.newBuilder().expireAfterWrite(PAUSE).maximumSize(maxDocuments).ticker(() -> {
            Instant now = clock.instant();
            return now.getEpochSecond() * 1_000_000_000L + now.getNano();
        }).build();
    }

    /**
     * A page's drawing was stopped by the deadline after {@code had}.
     *
     * @param given
     *            what the read had for all its drawings
     */
    void cut(String root, int page, Duration had, Duration given, boolean alone, boolean nothingKept) {
        tried(root, page, had, given, alone, nothingKept, false);
    }

    private void tried(String root, int page, Duration had, Duration given, boolean alone, boolean nothingKept, boolean failed) {
        Instant now = clock.instant();
        byRoot.asMap().compute(root, (key, known) -> {
            Tries before = known != null ? known : Tries.NONE;
            Map<Integer, PageTries> pages = new HashMap<>(before.pages);
            pages.values().removeIf(tries -> over(tries, now));
            pages.put(page, pages.getOrDefault(page, PageTries.NONE).and(had, given, alone, failed, now));
            if (pages.size() > MAX_PAGES) {
                pages.remove(Collections.min(pages.entrySet(), Map.Entry.comparingByValue(Comparator.comparing(PageTries::last))).getKey());
            }
            Map<Integer, Futile> inARow = new HashMap<>(before.inARow);
            inARow.values().removeIf(read -> read.over(now));
            if (nothingKept && (inARow.size() < MAX_CUT_IN_A_ROW || inARow.containsKey(page))) {
                inARow.merge(page, new Futile(given, now), (first, again) -> new Futile(longer(first.given, again.given), first.at));
            }
            return new Tries(Map.copyOf(pages), Map.copyOf(inARow));
        });
    }

    /**
     * A page took {@code took} and could not be drawn, for a reason of its own: it
     * comes after the others from now on, also after those that were cut, which
     * only need more time.
     */
    void failed(String root, int page, Duration took) {
        tried(root, page, longer(took, Duration.ofMillis(1)), Duration.ZERO, false, false, true);
    }

    /** Whether the page's last try failed for a reason of its own. */
    boolean failedLast(String root, int page) {
        return tries(root, page).failed();
    }

    /** Forgets a document. */
    void forget(String root) {
        byRoot.invalidate(root);
    }

    /** A drawing of the page was kept, so the document could be opened too. */
    void drawn(String root, int page) {
        byRoot.asMap().computeIfPresent(root, (key, before) -> {
            Map<Integer, PageTries> pages = new HashMap<>(before.pages);
            pages.remove(page);
            pages.remove(OPENING);
            return pages.isEmpty() ? null : new Tries(Map.copyOf(pages), Map.of());
        });
    }

    /**
     * The most time a try of the page had, zero when it had none: a read draws the
     * pages with the least first, those that {@linkplain #failedLast failed} last.
     * So a slow page takes only what the pages never tried leave over, and has the
     * read to itself once there are none.
     */
    Duration longest(String root, int page) {
        return tries(root, page).longest();
    }

    /** Why the page is left alone by a read with {@code given}, or null. */
    String paused(String root, int page, Duration given, Duration limit) {
        return tries(root, OPENING).pointless(given, limit) || tries(root, page).pointless(given, limit) ? PAGE_PAUSED : null;
    }

    /**
     * Whether a read with {@code given} leaves the whole document alone: of a
     * document of fewer than {@value #MAX_CUT_IN_A_ROW} pages, once each was cut.
     */
    boolean documentPaused(String root, int pageCount, Duration given) {
        Tries tries = byRoot.getIfPresent(root);
        Instant now = clock.instant();
        List<Duration> futile = tries == null
                ? List.of()
                : tries.inARow.values().stream().filter(read -> !read.over(now)).map(Futile::given).toList();
        return futile.size() >= Math.clamp(pageCount, 1, MAX_CUT_IN_A_ROW) && hardlyMore(given, Collections.max(futile));
    }

    private PageTries tries(String root, int page) {
        Tries tries = byRoot.getIfPresent(root);
        PageTries of = tries != null ? tries.pages.get(page) : null;
        return of == null || over(of, clock.instant()) ? PageTries.NONE : of;
    }

    private static boolean over(PageTries tries, Instant now) {
        return !tries.last.plus(PAUSE).isAfter(now);
    }

    private static boolean hardlyMore(Duration given, Duration than) {
        return given.compareTo(than.plus(than.dividedBy(4))) <= 0;
    }

    private static Duration longer(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
