/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Whether the condition of an {@code @supports} block holds: yes, no, or not
 * known, which is {@code null}.
 * <p>
 * Only a short list of terms is known, those that mail uses, each written out
 * whole. The answer is that of WebKit and Blink, which show nearly all HTML
 * mail; for what only iOS takes it is no. Whatever else a condition holds makes
 * it unknown, so a term belongs on these lists only when its answer is certain.
 */
final class CssSupports {

    private static final int MAX_NESTING = 8;

    private static final int MAX_TERM_LENGTH = 200;

    /** What a condition of known terms can be written with. */
    private static final Pattern PLAIN = Pattern.compile("[-\\w .,%#()/+*:>~]+");

    private static final String LENGTH = "(?:0|\\d{1,4}(?:\\.\\d{1,4})?(?:px|em|rem|%))";

    private static final Pattern TAKEN = Pattern.compile("display:(?:none|block|inline|inline-block|flow-root|list-item|contents"
            + "|table|table-cell|flex|inline-flex|grid|inline-grid|-webkit-(?:inline-)?(?:box|flex))"
            + "|position:(?:static|relative|absolute|fixed|sticky)|object-fit:(?:contain|cover|fill|none|scale-down)"
            + "|(?:color|background-color|-webkit-text-fill-color):(?:transparent|black|white|red|green|blue|#(?:[0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8}))"
            + "|(?:-webkit-)?(?:appearance|transform|filter):none|(?:-webkit-)?background-clip:text|(?:-webkit-)?animation:none"
            + "|-webkit-line-clamp:[1-9]|-webkit-font-smoothing:antialiased|text-wrap:balance|overflow:hidden|visibility:hidden"
            + "|opacity:(?:0|1|0?\\.\\d)|color-scheme:(?:light|dark|light dark)|mix-blend-mode:(?:normal|multiply|screen|overlay|difference)"
            + "|aspect-ratio:[1-9]\\d?(?: ?/ ?[1-9]\\d?)?|content-visibility:auto|backdrop-filter:(?:none|blur\\(\\d{1,2}px\\))"
            + "|(?:gap|grid-gap|row-gap|column-gap|inset|top|left|border-radius|font-size|padding|margin|(?:min-|max-)?(?:width|height)):" + LENGTH
            + "|(?:min-|max-)?(?:width|height):-webkit-fill-available|(?:min-|max-)?width:(?:-webkit-)?(?:fit|min|max)-content"
            + "|(?:min-|max-)?height:\\d{1,3}[dsl]?vh|--[a-z][-a-z0-9]*:[a-z0-9]+");

    private static final Pattern NOT_TAKEN = Pattern.compile("(?:-(?:ms|moz)|mso)-[a-z][-a-z]*:[-a-z0-9%.# ]+"
            + "|display:-(?:ms-(?:inline-)?(?:grid|flexbox)|moz-(?:inline-)?box)"
            + "|(?:min-|max-)?(?:width|height):-moz-(?:available|fit-content|min-content|max-content)"
            + "|-webkit-touch-callout:(?:none|default)|-webkit-overflow-scrolling:(?:touch|auto)");

    private static final String PARTS = "(?:[.#][a-z][-a-z0-9]*+|:(?:first-child|last-child|hover|focus|checked|empty|root))";
    private static final String COMPOUND = "(?:(?:\\*|[a-z][-a-z0-9]*+)" + PARTS + "*+|" + PARTS + "++)";

    /** What stands in {@code selector()}. */
    private static final Pattern PARSED = Pattern.compile(COMPOUND + "(?:(?: ?[>+~] ?| )" + COMPOUND + ")*+"
            + "|(?:\\*|[a-z][-a-z0-9]*+)?:(?:has|not)\\(" + COMPOUND + "\\)"
            + "|(?:\\*|[a-z][-a-z0-9]*+)?::(?:before|after|placeholder|-webkit-scrollbar)");

    private static final Pattern NOT_PARSED = Pattern.compile("(?:\\*|[a-z][-a-z0-9]*+)?::?-(?:ms|moz)-[a-z][-a-z]*");

    private CssSupports() {
    }

    static Boolean holds(String condition) {
        if (condition.indexOf('"') >= 0 || condition.indexOf('\'') >= 0 || condition.indexOf('\\') >= 0) {
            return null;
        }
        // A comment separates, and url() keeps what looks like one.
        String plain = HiddenContentFilter.normalised(HiddenContentFilter.withoutComments(condition));
        return PLAIN.matcher(plain).matches() && !plain.contains("url(") ? evaluate(plain, 0) : null;
    }

    private static Boolean evaluate(String condition, int nesting) {
        List<String> words = HiddenContentFilter.items(condition);
        boolean negated = words.size() == 2 && words.getFirst().equals("not");
        if (negated) {
            words = List.of(words.getLast());
        }
        if (nesting > MAX_NESTING || words.size() % 2 == 0) {
            return null;
        }
        String connector = words.size() > 1 ? words.get(1) : "and";
        boolean either = connector.equals("or");
        Boolean result = !either;
        for (int i = 0; i < words.size(); i++) {
            String word = words.get(i);
            if (i % 2 == 1 ? !word.equals(connector) || !either && !word.equals("and") : !isTerm(word)) {
                // The browser may drop the whole condition, whatever its other terms say.
                return null;
            }
            if (i % 2 == 0) {
                Boolean term = term(word, nesting);
                // One true term decides "or", one false term decides "and".
                boolean decided = result != null && result == either;
                result = decided || term != null && term != either ? result : term;
            }
        }
        return result == null ? null : Boolean.valueOf(result != negated);
    }

    /** Whether the word is something in parentheses, or a {@code selector()}. */
    private static boolean isTerm(String word) {
        int open = word.startsWith("selector(") ? word.indexOf('(') : 0;
        return word.length() > open + 2 && word.charAt(open) == '(' && word.endsWith(")")
                && HiddenStylesheetRules.skipParentheses(word, open) == word.length();
    }

    private static Boolean term(String word, int nesting) {
        String inner = word.substring(word.indexOf('(') + 1, word.length() - 1).strip();
        if (word.startsWith("selector(")) {
            return listed(inner, PARSED, NOT_PARSED);
        }
        if (inner.startsWith("(") || inner.startsWith("not ") || inner.startsWith("selector(")) {
            return evaluate(inner, nesting + 1);
        }
        int colon = inner.indexOf(':');
        return colon < 0 ? null : listed(inner.substring(0, colon).strip() + ":" + inner.substring(colon + 1).strip(), TAKEN, NOT_TAKEN);
    }

    private static Boolean listed(String text, Pattern yes, Pattern no) {
        if (text.length() > MAX_TERM_LENGTH) {
            return null;
        }
        return yes.matcher(text).matches() ? Boolean.TRUE : no.matcher(text).matches() ? Boolean.FALSE : null;
    }
}
