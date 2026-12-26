/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.rag.approvals.NamedValue.Kind;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the prompt snippets and global variables that texts name:
 * {@code {snippets.tone}}, {@code {vars.model ?: 'small'}}, {@code {#if
 * vars.beta}}, {@code ${vars:model}}. What reads them without saying which one,
 * such as all of them at once or by a computed name, is told apart.
 *
 * <p>
 * In doubt a use counts as one that does not say which: a caller then refuses
 * instead of overlooking something.
 */
final class NamedValueReferences {

    private static final String VARS = "vars";
    private static final String SNIPPETS = "snippets";

    /** Names a template resolves on the map itself, not in it. */
    private static final Set<String> OF_THE_MAP = Set.of("keys", "keySet", "values", "entrySet", "size", "empty", "isEmpty", "get", "containsKey",
            "raw", "safe", "this", "or", "orEmpty", "ifTruthy", "class", "getClass");

    /** The data of a template as a whole, the snippets and variables included. */
    private static final String ALL_DATA = "this";

    /** Those of them that give out what the map holds, or the map. */
    private static final Set<String> GIVES_ALL = Set.of("values", "entrySet", "raw", "safe", "orEmpty");
    private static final Set<String> GIVES_ALL_WHEN_CALLED = Set.of("or", "ifTruthy");

    /** Longer than any expression a person writes. */
    private static final int MAX_EXPRESSION = 4_000;
    /** So many longer ones in one text are not read to the end. */
    private static final int MAX_TOO_LONG = 1_000;

    /** What a variable reference looks like to the resolver and to a template. */
    private static final Pattern VARIABLE = Pattern.compile("\\$?\\{vars:(?:([\\w.\\-]+)/)?([\\w.\\-]+)}");

    /** One expression that is a named value and nothing else, or its default. */
    private static final Pattern WHOLE = Pattern.compile("\\{(?:this\\.)?(vars|snippets)(?:\\.([\\w\\-]+)|\\[['\"]([^'\"\\]]+)['\"]])"
            + "(?:\\.raw|\\.safe)?(\\?\\?)?(?:\\s*\\?:\\s*(?:'([^'{}]*)'|\"([^\"{}]*)\"))?\\s*}");

    /** As many as the resolver follows. */
    private static final int MAX_NESTING = 8;
    private static final int MAX_FILLED_LENGTH = 64 * 1024;

    private final Set<NamedValue> names = new TreeSet<>();
    private boolean unnamed;

    private NamedValueReferences() {
    }

    /** What every text of a document names, keys included. */
    static NamedValueReferences in(Object document) {
        NamedValueReferences found = new NamedValueReferences();
        found.addAll(document);
        return found;
    }

    /**
     * What the value of a snippet or a variable names itself. A value is not
     * rendered as a template; only references to variables are still resolved in
     * it.
     */
    static Set<NamedValue> inValue(String value) {
        Set<NamedValue> found = new TreeSet<>();
        if (value.contains("{vars:")) {
            Matcher matcher = VARIABLE.matcher(value);
            while (matcher.find()) {
                found.add(NamedValue.variable(matcher.group(1), matcher.group(2)));
            }
        }
        return found;
    }

    Set<NamedValue> names() {
        return names;
    }

    /** Whether something is read without saying which. */
    boolean unnamed() {
        return unnamed;
    }

    /**
     * A setting with the named values put in. What is computed from a value, or has
     * none, stays as it is written.
     */
    static String filled(String text, NamedValues values) {
        if (!text.contains("{")) {
            return text;
        }
        String current = WHOLE.matcher(text).replaceAll(match -> {
            String key = match.group(2) == null ? match.group(3) : match.group(2);
            String value = values.of(VARS.equals(match.group(1)) ? NamedValue.variable(null, key) : NamedValue.snippet(key));
            if (value == null) {
                value = match.group(5) != null ? match.group(5) : match.group(6) != null ? match.group(6) : match.group(4) != null ? "" : null;
            }
            return Matcher.quoteReplacement(value == null ? match.group() : value);
        });
        for (int pass = 0; pass < MAX_NESTING && GlobalVariableResolver.containsReference(current); pass++) {
            String next = GlobalVariableResolver.VARS_PATTERN.matcher(current).replaceAll(match -> {
                String value = values.of(NamedValue.variable(match.group(1), match.group(2)));
                return Matcher.quoteReplacement(value == null ? match.group() : value);
            });
            if (next.equals(current) || next.length() > MAX_FILLED_LENGTH) {
                break;
            }
            current = next;
        }
        return current;
    }

    private void addAll(Object node) {
        switch (node) {
            case Map<?, ?> map -> map.forEach((key, value) -> {
                addAll(String.valueOf(key));
                addAll(value);
            });
            case Collection<?> list -> list.forEach(this::addAll);
            case String text -> add(text);
            case null, default -> {
                // Holds no text.
            }
        }
    }

    private void add(String text) {
        int lastEnd = text.lastIndexOf('}');
        if (lastEnd < 0) {
            return;
        }
        // Asked once for a text, not for each of its braces.
        boolean holdsAWord = text.contains(VARS) || text.contains(SNIPPETS) || text.contains(ALL_DATA);
        int tooLong = 0;
        for (int open = text.indexOf('{'); open >= 0 && open < lastEnd; open = text.indexOf('{', open + 1)) {
            char next = text.charAt(open + 1);
            // Text to a template: JSON, a script, a blank after the brace, a comment.
            if (!Character.isWhitespace(next) && "\"'{}!|".indexOf(next) < 0) {
                if (addExpression(text, open + 1)) {
                    continue;
                }
                unnamed |= holdsAWord;
                if (++tooLong > MAX_TOO_LONG) {
                    unnamed = true;
                    return;
                }
            }
        }
    }

    /** @return whether it could be followed to its end */
    private boolean addExpression(String text, int start) {
        int limit = Math.min(text.length(), start + MAX_EXPRESSION);
        int at = start;
        while (at < limit) {
            char c = text.charAt(at);
            if (c == '}') {
                return true;
            }
            if (c == '\'' || c == '"') {
                int close = text.indexOf(c, at + 1);
                if (close > 0 && close < limit) {
                    addLiteral(text, start, at, close);
                    at = close + 1;
                    continue;
                }
            }
            if (startsWord(text, start, at)) {
                if (isWord(text, at, VARS)) {
                    at = addUse(text, start, at, Kind.VARIABLE, at + VARS.length(), limit);
                    continue;
                }
                if (isWord(text, at, SNIPPETS)) {
                    at = addUse(text, start, at, Kind.SNIPPET, at + SNIPPETS.length(), limit);
                    continue;
                }
                addAllData(text, start, at);
            }
            at++;
        }
        return limit == text.length();
    }

    /**
     * {@code this}, {@code values} or {@code get(context.name)} at the start of a
     * path: everything the template is given, unless one entry is named.
     */
    private void addAllData(String text, int start, int at) {
        if (at > start && text.charAt(at - 1) == '.') {
            return;
        }
        int end = at;
        if (text.startsWith(ALL_DATA, at) && !isNamePart(charAt(text, at + ALL_DATA.length()))) {
            end = at + ALL_DATA.length();
            char next = charAt(text, end);
            if (next == '[') {
                unnamed |= !isLiteral(text, end + 1);
                return;
            }
            if (next != '.') {
                unnamed = true;
                return;
            }
            end++;
        }
        int name = end;
        while (isNamePart(charAt(text, end))) {
            end++;
        }
        String function = text.substring(name, end);
        char next = charAt(text, end);
        if ("get".equals(function)) {
            unnamed |= next == '(' && !isLiteral(text, end + 1);
        } else {
            unnamed |= GIVES_ALL.contains(function) && next != '=' || GIVES_ALL_WHEN_CALLED.contains(function) && next == '(';
        }
    }

    private static boolean isLiteral(String text, int from) {
        char quote = charAt(text, skipBlanks(text, from));
        return quote == '\'' || quote == '"';
    }

    /** {@code this['vars']} and {@code data.get('vars')}: all of them at once. */
    private void addLiteral(String text, int start, int open, int close) {
        String literal = text.substring(open + 1, close);
        if (!VARS.equals(literal) && !SNIPPETS.equals(literal)) {
            return;
        }
        int before = open - 1;
        while (before >= start && Character.isWhitespace(text.charAt(before))) {
            before--;
        }
        String call = text.substring(start, before + 1);
        unnamed |= call.endsWith("[") || call.endsWith("get(");
    }

    /** Not the end of a longer name, and not a property of something else. */
    private static boolean startsWord(String text, int start, int at) {
        if (at == start) {
            return true;
        }
        char before = text.charAt(at - 1);
        if (before == '.') {
            return text.startsWith("this.", at - 5) && (at - 5 == start || at - 5 > start && !isNamePart(text.charAt(at - 6)));
        }
        return !isNamePart(before);
    }

    private static boolean isWord(String text, int at, String word) {
        return text.startsWith(word, at) && !isNamePart(charAt(text, at + word.length()));
    }

    private static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-';
    }

    private static char charAt(String text, int at) {
        return at < text.length() ? text.charAt(at) : '\0';
    }

    /**
     * One use of the snippets or the variables.
     *
     * @param after
     *            behind the word
     * @return where to go on
     */
    private int addUse(String text, int start, int word, Kind kind, int after, int limit) {
        char c = charAt(text, after);
        if (c == ':' && kind == Kind.VARIABLE && word == start) {
            Matcher reference = VARIABLE.matcher(text).region(start - 1, limit);
            if (reference.lookingAt()) {
                names.add(NamedValue.variable(reference.group(1), reference.group(2)));
                return reference.end() - 1;
            }
        } else if (c == '[') {
            int end = addQuoted(text, kind, after + 1, ']', true, limit);
            if (end > 0) {
                return end;
            }
        } else if (c == '.') {
            int end = after + 1;
            while (end < limit && isAsciiNamePart(text.charAt(end))) {
                end++;
            }
            String name = text.substring(after + 1, end);
            char next = charAt(text, end);
            if (next == '(' && ("get".equals(name) || "containsKey".equals(name))) {
                int behind = addQuoted(text, kind, end + 1, ')', false, limit);
                if (behind > 0) {
                    return behind;
                }
            } else if (!name.isEmpty() && !OF_THE_MAP.contains(name)
                    && (Character.isWhitespace(next) || ".}),[]".indexOf(next) >= 0 || text.startsWith("??", end))) {
                names.add(named(kind, name));
                return end;
            }
        }
        unnamed = true;
        return after;
    }

    /**
     * A name written as a literal, up to {@code closing}.
     *
     * @return where to go on, or 0 when it is anything else
     */
    private int addQuoted(String text, Kind kind, int from, char closing, boolean asProperty, int limit) {
        int open = skipBlanks(text, from);
        char quote = charAt(text, open);
        if (quote != '\'' && quote != '"') {
            return 0;
        }
        int close = text.indexOf(quote, open + 1);
        if (close < 0 || close >= limit) {
            return 0;
        }
        String name = text.substring(open + 1, close);
        int end = skipBlanks(text, close + 1);
        if (name.isEmpty() || charAt(text, end) != closing || asProperty && OF_THE_MAP.contains(name)) {
            return 0;
        }
        names.add(named(kind, name));
        return end + 1;
    }

    private static int skipBlanks(String text, int from) {
        int at = from;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
        return at;
    }

    private static boolean isAsciiNamePart(char c) {
        return c < 128 && isNamePart(c);
    }

    private static NamedValue named(Kind kind, String key) {
        return kind == Kind.VARIABLE ? NamedValue.variable(null, key) : NamedValue.snippet(key);
    }
}
