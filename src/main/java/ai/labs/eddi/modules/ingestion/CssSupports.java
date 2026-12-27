/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Whether the condition of an {@code @supports} block holds.
 * <p>
 * Every term gets one answer, so of a block and its opposite exactly one
 * applies, and a block cannot hide text from readers but not from here. The
 * answer is that of WebKit and Blink, which show nearly all HTML mail; where
 * those two differ, it is Blink's. {@code -moz-} and {@code -ms-} are therefore
 * supported by nothing. As in CSS, what is well-formed but unknown is not
 * supported, and its {@code not} holds; a condition that is not well-formed
 * drops the block.
 */
final class CssSupports {

    private static final Set<String> FONT_FORMATS = Set.of("collection", "opentype", "truetype", "woff", "woff2");

    private static final Set<String> FONT_TECHS = Set.of("features-opentype", "features-aat", "variations", "palettes", "color-colrv0",
            "color-colrv1",
            "color-sbix", "color-cbdt");

    private CssSupports() {
    }

    /** {@code condition} is without comments. */
    static boolean holds(String condition) {
        // One nested deeper than anybody writes counts as met: it could hide text.
        return isTooDeep(condition) || Boolean.TRUE.equals(evaluate(condition));
    }

    private static boolean isTooDeep(String condition) {
        int depth = 0;
        for (int i = 0; i < condition.length(); i++) {
            char c = condition.charAt(i);
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            if (depth > CssSelector.MAX_NESTING) {
                return true;
            }
        }
        return false;
    }

    /** Null when {@code condition} is not a well-formed one. */
    private static Boolean evaluate(String condition) {
        List<String> words = words(condition);
        if (words.size() == 2 && words.getFirst().equals("not")) {
            Boolean negated = term(words.getLast());
            return negated == null ? null : Boolean.valueOf(!negated);
        }
        String connector = words.size() > 1 ? words.get(1) : "and";
        boolean either = connector.equals("or");
        if (words.size() % 2 == 0 || !either && !connector.equals("and")) {
            return null;
        }
        boolean result = !either;
        for (int i = 0; i < words.size(); i++) {
            if (i % 2 == 1) {
                if (!words.get(i).equals(connector)) {
                    return null;
                }
                continue;
            }
            Boolean term = term(words.get(i));
            if (term == null) {
                return null;
            }
            result = either ? result || term : result && term;
        }
        return result;
    }

    /** What stands in parentheses, or a function; null for anything else. */
    private static Boolean term(String word) {
        int open = word.indexOf('(');
        if (open < 0 || !word.endsWith(")")) {
            return null;
        }
        String inner = word.substring(open + 1, word.length() - 1).strip();
        if (open > 0) {
            return switch (word.substring(0, open)) {
                case "selector" -> CssSelector.isSupported(inner);
                case "font-format" -> FONT_FORMATS.contains(HiddenContentFilter.normalised(inner));
                case "font-tech" -> FONT_TECHS.contains(HiddenContentFilter.normalised(inner));
                default -> false;
            };
        }
        Boolean nested = evaluate(inner);
        if (nested != null) {
            return nested;
        }
        int[] end = new int[1];
        String property = HiddenStylesheetRules.readName(inner, 0, end);
        String rest = inner.substring(end[0]).strip();
        return rest.startsWith(":")
                && CssProperties.isSupported(property, HiddenContentFilter.normalised(HiddenContentFilter.unescaped(rest.substring(1))));
    }

    /**
     * The words of a condition: names, functions and parentheses with all they
     * hold, and any other character by itself.
     */
    private static List<String> words(String condition) {
        List<String> words = new ArrayList<>();
        int[] end = new int[1];
        int i = 0;
        while (i < condition.length()) {
            if (Character.isWhitespace(condition.charAt(i))) {
                i++;
                continue;
            }
            String name = HiddenStylesheetRules.readName(condition, i, end);
            int next = Math.max(i, end[0]);
            if (next < condition.length() && condition.charAt(next) == '(') {
                int close = HiddenStylesheetRules.skipParentheses(condition, next);
                words.add(name + condition.substring(next, close));
                i = close;
            } else {
                words.add(next == i ? condition.substring(i, i + 1) : name);
                i = Math.max(next, i + 1);
            }
        }
        return words;
    }
}
