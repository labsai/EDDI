/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails.impl;

import java.lang.Character.UnicodeScript;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * How {@code near-copy} reads text: Unicode NFKC, then words. A word is a run
 * of letters, digits and combining marks; everything else separates words, and
 * invisible format characters (soft hyphen, zero-width joiners) are dropped
 * without separating. Words are case-folded (so {@code ß} equals {@code ss}).
 * <p>
 * Scripts written without spaces (Chinese, Japanese kana, Thai, Lao, Khmer,
 * Burmese, Tibetan) have no word boundaries to find without a dictionary, so
 * each of their characters counts as one word.
 * <p>
 * Stateless.
 */
final class NearCopyText {

    private static final Set<UnicodeScript> UNSPACED = Set.of(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA,
            UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER, UnicodeScript.MYANMAR, UnicodeScript.TIBETAN);

    private NearCopyText() {
    }

    /**
     * The words of a text, with where each begins in {@code normalized}.
     */
    record Words(String normalized, String[] words, int[] starts) {
        int size() {
            return words.length;
        }

        /** The index of the first word starting at or after {@code offset}. */
        int firstFrom(int offset) {
            int found = Arrays.binarySearch(starts, offset);
            return found >= 0 ? found : -found - 1;
        }
    }

    static Words read(String text) {
        String normalized = Normalizer.normalize(text != null ? text : "", Normalizer.Form.NFKC);
        List<String> words = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int start = 0;
        boolean unspaced = false;
        for (int i = 0; i < normalized.length();) {
            int cp = normalized.codePointAt(i);
            int width = Character.charCount(cp);
            int type = Character.getType(cp);
            boolean mark = type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
            if (type == Character.FORMAT) {
                i += width;
                continue;
            }
            if (Character.isLetterOrDigit(cp) || mark) {
                boolean own = !mark && UNSPACED.contains(UnicodeScript.of(cp));
                if (!mark && (own || unspaced)) {
                    finish(current, start, words, starts);
                }
                if (current.isEmpty()) {
                    start = i;
                }
                current.appendCodePoint(cp);
                if (!mark) {
                    unspaced = own;
                }
            } else {
                finish(current, start, words, starts);
                unspaced = false;
            }
            i += width;
        }
        finish(current, start, words, starts);
        return new Words(normalized, words.toArray(String[]::new), starts.stream().mapToInt(Integer::intValue).toArray());
    }

    private static void finish(StringBuilder current, int start, List<String> words, List<Integer> starts) {
        if (!current.isEmpty()) {
            words.add(current.toString().toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT));
            starts.add(start);
            current.setLength(0);
        }
    }

    /**
     * Marks the words that stand inside quotation marks, for passages of at most
     * {@code maxWords} words. Recognised pairs: straight {@code "…"}, English
     * {@code “…”}, German {@code „…“} and {@code ‚…‘}, and guillemets {@code «…»},
     * {@code »…«}, {@code ‹…›}, {@code ›…‹}. A passage longer than {@code maxWords}
     * is not exempted, and neither is an opening mark that is never closed. Linear
     * in the text apart from a binary search per mark.
     */
    static boolean[] quoted(Words words, int maxWords) {
        boolean[] result = new boolean[words.size()];
        String text = words.normalized();
        Closers straight = new Closers(text, i -> text.charAt(i) == '"' && i > 0 && !Character.isWhitespace(text.charAt(i - 1)));
        Closers english = new Closers(text, i -> text.charAt(i) == '\u201D' || text.charAt(i) == '"');
        Closers german = new Closers(text, i -> text.charAt(i) == '\u201C' || text.charAt(i) == '\u201D' || text.charAt(i) == '"');
        Closers germanSingle = new Closers(text, i -> text.charAt(i) == '\u2018');
        Closers right = new Closers(text, i -> text.charAt(i) == '\u00BB');
        Closers left = new Closers(text, i -> text.charAt(i) == '\u00AB');
        Closers singleRight = new Closers(text, i -> text.charAt(i) == '\u203A');
        Closers singleLeft = new Closers(text, i -> text.charAt(i) == '\u2039');
        for (int i = 0; i < text.length(); i++) {
            Closers closers = switch (text.charAt(i)) {
                // A straight mark opens only at the start of a word: 5" and similar do not.
                case '"' -> (i == 0 || !Character.isLetterOrDigit(text.charAt(i - 1))) && i + 1 < text.length()
                        && !Character.isWhitespace(text.charAt(i + 1)) ? straight : null;
                case '\u201C' -> english;
                case '\u201E' -> german;
                case '\u201A' -> germanSingle;
                case '\u00AB' -> right;
                case '\u00BB' -> left;
                case '\u2039' -> singleRight;
                case '\u203A' -> singleLeft;
                default -> null;
            };
            if (closers == null) {
                continue;
            }
            int close = closers.after(i);
            if (close < 0) {
                continue;
            }
            int from = words.firstFrom(i + 1);
            int to = words.firstFrom(close);
            if (to - from <= maxWords) {
                Arrays.fill(result, from, to, true);
            }
            // Past the closing mark even when the passage was too long, so that it is not
            // read as an opening mark of the text that follows.
            i = close;
        }
        return result;
    }

    /** The positions that can close one kind of quotation. */
    private static final class Closers {
        private final int[] positions;

        Closers(String text, IntPredicate closes) {
            int[] found = new int[16];
            int count = 0;
            for (int i = 0; i < text.length(); i++) {
                if (closes.test(i)) {
                    if (count == found.length) {
                        found = Arrays.copyOf(found, count * 2);
                    }
                    found[count++] = i;
                }
            }
            this.positions = Arrays.copyOf(found, count);
        }

        int after(int index) {
            int at = Arrays.binarySearch(positions, index + 1);
            int next = at >= 0 ? at : -at - 1;
            return next < positions.length ? positions[next] : -1;
        }
    }
}
