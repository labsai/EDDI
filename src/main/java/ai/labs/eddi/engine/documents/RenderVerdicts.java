/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What a manifest's warnings say of drawings that took too long, with the
 * operator's limit each was judged under
 * ({@code eddi.documents.render.deadline-seconds}). The warnings are the stored
 * form, so every node reads the same, and a reader of the manifest too.
 *
 * @param pages
 *            the pages that are not drawn any more, with the seconds each had;
 *            {@link #UNKNOWN} in a manifest written before they were recorded
 * @param disabledUnder
 *            the seconds after which the whole document is not drawn any more;
 *            {@link #NONE}: it is
 * @since 6.8.0
 */
record RenderVerdicts(Map<Integer, Long> pages, long disabledUnder) {

    /** Judged under a limit nobody recorded: holds under every limit. */
    static final long UNKNOWN = Long.MAX_VALUE;
    static final long NONE = 0;

    /** How many pages are named; one more ends the drawing of the document. */
    static final int MAX_SLOW_PAGES = 20;

    private static final String TOOK = " took (?:too long|longer than (\\d+) seconds?), so ";
    private static final Pattern SLOW_PAGES = Pattern
            .compile("Drawing these pages of this PDF" + TOOK + "they are no longer rendered as images: ([\\d, ]+)\\.");
    private static final Pattern DISABLED = Pattern
            .compile("Rendering a page of this PDF" + TOOK + "its pages are no longer rendered as images\\.");
    private static final Pattern PAGE_NUMBER = Pattern.compile("\\d+");

    /**
     * Pages judged under no longer a limit than the document was say nothing more;
     * more than {@value #MAX_SLOW_PAGES} pages end the drawing of the document,
     * under the longest limit that so many of them had.
     */
    RenderVerdicts {
        if (pages.size() > MAX_SLOW_PAGES) {
            long together = pages.values().stream().sorted(Comparator.reverseOrder()).skip(MAX_SLOW_PAGES).findFirst().orElseThrow();
            disabledUnder = Math.max(disabledUnder, together);
        }
        Map<Integer, Long> named = new TreeMap<>(pages);
        long all = disabledUnder;
        named.values().removeIf(seconds -> seconds <= all);
        pages = named;
    }

    /** The warning that names {@code page}, judged under {@code limit}. */
    static String slowPage(int page, Duration limit) {
        return slowPages(Set.of(page), seconds(limit));
    }

    /** The warning that ends the drawing of the document. */
    static String disabled(Duration limit) {
        return disabled(seconds(limit));
    }

    /** Whether {@code warning} is one of these. */
    static boolean isOne(String warning) {
        return SLOW_PAGES.matcher(warning).matches() || DISABLED.matcher(warning).matches();
    }

    /** What {@code warnings} say together; the longest limit of a page counts. */
    static RenderVerdicts of(Collection<String> warnings) {
        Map<Integer, Long> pages = new TreeMap<>();
        long disabled = NONE;
        for (String warning : warnings) {
            Matcher slow = SLOW_PAGES.matcher(warning);
            Matcher ended = DISABLED.matcher(warning);
            if (slow.matches()) {
                Matcher number = PAGE_NUMBER.matcher(slow.group(2));
                while (number.find()) {
                    int page = number(number.group());
                    if (page > 0) {
                        pages.merge(page, under(slow.group(1)), Math::max);
                    }
                }
            } else if (ended.matches()) {
                disabled = Math.max(disabled, under(ended.group(1)));
            }
        }
        return new RenderVerdicts(pages, disabled);
    }

    /**
     * What still holds when the operator gives a drawing {@code limit}: nothing
     * that was judged under a clearly shorter one (the new one is more than a
     * quarter longer).
     */
    RenderVerdicts under(Duration limit) {
        long now = seconds(limit);
        Map<Integer, Long> valid = new TreeMap<>(pages);
        valid.values().removeIf(seconds -> !holds(seconds, now));
        return new RenderVerdicts(valid, holds(disabledUnder, now) ? disabledUnder : NONE);
    }

    private static boolean holds(long seconds, long now) {
        return seconds == UNKNOWN || now * 4 <= seconds * 5;
    }

    /** One warning per limit; empty when nothing was judged. */
    List<String> warnings() {
        List<String> warnings = new ArrayList<>();
        if (disabledUnder != NONE) {
            warnings.add(disabled(disabledUnder));
        }
        Map<Long, Set<Integer>> byLimit = new TreeMap<>();
        pages.forEach((page, seconds) -> byLimit.computeIfAbsent(seconds, limit -> new TreeSet<>()).add(page));
        byLimit.forEach((seconds, of) -> warnings.add(slowPages(of, seconds)));
        return warnings;
    }

    private static String slowPages(Set<Integer> pages, long seconds) {
        return "Drawing these pages of this PDF" + took(seconds) + "they are no longer rendered as images: "
                + pages.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ".";
    }

    private static String disabled(long seconds) {
        return "Rendering a page of this PDF" + took(seconds) + "its pages are no longer rendered as images.";
    }

    private static String took(long seconds) {
        return seconds == UNKNOWN ? " took too long, so " : " took longer than " + seconds + (seconds == 1 ? " second, so " : " seconds, so ");
    }

    private static long under(String recorded) {
        int seconds = recorded == null ? 0 : number(recorded);
        return seconds > 0 ? seconds : UNKNOWN;
    }

    /** 0 for one that no page and no limit can have: a warning is stored text. */
    private static int number(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long seconds(Duration limit) {
        return Math.max(1, limit.toSeconds());
    }
}
