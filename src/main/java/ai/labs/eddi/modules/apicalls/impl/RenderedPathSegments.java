/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.security.SecureRandom;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the path segments of a rendered request URL that a substituted value
 * turned into a dot segment ({@code .} or {@code ..}).
 * <p>
 * The author's own dots and the edges of every expression are {@linkplain #mark
 * marked} in the template, so after rendering it is known what came from a
 * value ({@link #marksIn}); {@link #unmark} takes the marks out again.
 * <p>
 * How a server reads {@code %2E%2E} or {@code ..%2F} is up to the server: it
 * may decode before it splits the path. So the path is judged after decoding it
 * once and splitting at {@code /} and {@code \}. A value that is itself
 * percent-encoded text ({@code %2E%2E}, sent as {@code %252E%252E}) reads as
 * that text and is no dot segment.
 */
final class RenderedPathSegments {

    // Private-use characters. In a rendered text only marksIn puts them.
    private static final char DOT = '\uE000';
    private static final char ENCODED_DOT = '\uE001';
    private static final char ENCODED_DOT_LOWER_CASE = '\uE002';
    private static final char EDGE = '\uE003';

    /**
     * Stands before a mark in a template. No value can bring it: it is drawn anew
     * by every process and never leaves it. One for all templates, so that a marked
     * template can be cached.
     */
    private static final String KEY = "m" + Long.toUnsignedString(new SecureRandom().nextLong(), 36)
            + Long.toUnsignedString(new SecureRandom().nextLong(), 36) + "m";

    /** {@code ${vars:…}} and {@code ${vault:…}}, resolved after rendering. */
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{[^}]*}");
    private static final Pattern ESCAPE = Pattern.compile("%(\uE003*)([0-9A-Fa-f])(\uE003*)([0-9A-Fa-f])");
    /**
     * Servers drop a {@code ;} parameter, some what is blank at the end, some read
     * a text only up to a NUL, and one that decodes a path before it passes it on
     * makes a {@code ?} or {@code #} end it.
     */
    private static final Pattern DOT_SEGMENT = Pattern.compile("\uE003*+([.\uE000])\uE003*+([.\uE000])?+[\uE003\\x01-\\x20\\x7F]*+(?:[;?#\\x00].*)?",
            Pattern.DOTALL);
    /** A plain {@code {name}} or {@code {properties.name}}, not a reference. */
    private static final Pattern PLACEHOLDER = Pattern.compile("(?<!\\$)\\{[A-Za-z_][A-Za-z0-9_.-]*}");

    private RenderedPathSegments() {
    }

    /**
     * {@code template} with the author's dots and the edges of expressions marked.
     * Text inside braces is left alone, so a dot an expression writes itself
     * ({@code {a ?: '..'}}) counts as a value's. An unparsed block
     * (<code>{|..|}</code>) is the author's text.
     */
    static String mark(String template) {
        var out = new StringBuilder(template.length() + 16);
        int depth = 0;
        char quote = 0;
        boolean expression = false;
        boolean unparsed = false;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (depth > 0) {
                out.append(c);
                if (quote != 0) {
                    quote = c == quote ? 0 : quote;
                } else if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0 && expression) {
                    out.append(keyed(EDGE));
                }
            } else if (unparsed && template.startsWith("|}", i)) {
                out.append("|}");
                unparsed = false;
                i++;
            } else if (!unparsed && template.startsWith("{|", i) && (i == 0 || template.charAt(i - 1) != '\\')) {
                out.append("{|");
                unparsed = true;
                i++;
            } else if (!unparsed && template.startsWith("{!", i)) {
                int end = template.indexOf("!}", i + 2);
                end = end < 0 ? template.length() : end + 2;
                out.append(template, i, end);
                i = end - 1;
            } else if (c == '{' && !unparsed) {
                char before = i == 0 ? 0 : template.charAt(i - 1);
                char next = i + 1 < template.length() ? template.charAt(i + 1) : 0;
                expression = before != '$' && before != '\\' && "#/!".indexOf(next) < 0;
                if (expression) {
                    out.append(keyed(EDGE));
                }
                out.append(c);
                depth = 1;
            } else if (c == '.') {
                out.append(keyed(DOT));
            } else if (template.startsWith("%2E", i) || template.startsWith("%2e", i)) {
                out.append(keyed(template.charAt(i + 2) == 'E' ? ENCODED_DOT : ENCODED_DOT_LOWER_CASE));
                i += 2;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** A mark as it stands in a template and in what that renders to. */
    private static String keyed(char mark) {
        return KEY + (mark - DOT);
    }

    /**
     * The rendered text of a {@linkplain #mark marked} template with its marks as
     * one character each. The same characters in a value or in the author's own
     * text are encoded, so they mark nothing. Without marks every dot counts as a
     * value's.
     */
    static String marksIn(String rendered) {
        String text = rendered;
        for (char mark = DOT; mark <= EDGE; mark++) {
            text = text.replace(String.valueOf(mark), ApiCallExecutor.encodePathSegment(String.valueOf(mark)));
        }
        for (char mark = DOT; mark <= EDGE; mark++) {
            text = text.replace(keyed(mark), String.valueOf(mark));
        }
        return text;
    }

    /** What {@link #marksIn} gave, without the marks. */
    static String unmark(String rendered) {
        return rendered.replace(String.valueOf(DOT), ".").replace(String.valueOf(ENCODED_DOT), "%2E")
                .replace(String.valueOf(ENCODED_DOT_LOWER_CASE), "%2e").replace(String.valueOf(EDGE), "");
    }

    /**
     * The first dot segment in the path that a value made or is a part of.
     *
     * @param rendered
     *            what {@link #marksIn} gave
     * @return {@code "."} or {@code ".."}, or {@code null} when there is none
     */
    static String substitutedDotSegment(String rendered) {
        // A reference may resolve to text that ends the segment.
        String path = REFERENCE.matcher(pathOf(rendered)).replaceAll("/").replace(ENCODED_DOT, DOT).replace(ENCODED_DOT_LOWER_CASE, DOT);
        String decoded = ESCAPE.matcher(path).replaceAll(
                m -> Matcher.quoteReplacement(m.group(1) + m.group(3) + (char) Integer.parseInt(m.group(2) + m.group(4), 16)));
        for (String segment : decoded.split("[/\\\\]")) {
            Matcher dots = DOT_SEGMENT.matcher(segment);
            if (dots.matches()) {
                int parameter = segment.indexOf(';');
                String name = parameter < 0 ? segment : segment.substring(0, parameter);
                if (name.indexOf('.') >= 0 || name.indexOf(EDGE) >= 0) {
                    return dots.group(2) == null ? "." : "..";
                }
            }
        }
        return null;
    }

    /** The plain placeholders in the path of the URL template, as written. */
    static Set<String> placeholders(String template) {
        Set<String> names = new LinkedHashSet<>();
        // '?' and '#' inside braces belong to the template: {#if a}, {a ?: 'b'}
        int start = Math.max(0, ApiCallExecutor.authorityEnd(template));
        int end = start;
        for (int depth = 0; end < template.length(); end++) {
            char c = template.charAt(end);
            if (c == '{') {
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else if (depth == 0 && (c == '?' || c == '#')) {
                break;
            }
        }
        Matcher matcher = PLACEHOLDER.matcher(template.substring(start, end));
        while (matcher.find()) {
            names.add(matcher.group());
        }
        return names;
    }

    private static String pathOf(String url) {
        int start = Math.max(0, ApiCallExecutor.authorityEnd(url));
        int end = start;
        while (end < url.length() && url.charAt(end) != '?' && url.charAt(end) != '#') {
            end++;
        }
        return url.substring(start, end);
    }
}
