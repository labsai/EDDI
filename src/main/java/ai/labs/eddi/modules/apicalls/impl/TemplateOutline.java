/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What can be said about the text a template renders to without rendering it:
 * the author's own text and references as they are, each expression as one
 * {@link #VALUE}, comments and section tags left out.
 * <p>
 * For checks that look at a configuration before its call runs. A reference in
 * {@link #text} outside a section is certain to be rendered; one the template
 * writes inside an expression ({@code {a ?: '${vault:k}'}}) is not in the text
 * at all.
 *
 * @param text
 *            the outline; the contents of every branch of a section are in it
 * @param sections
 *            whether the template has {@code {#…}} sections, so that part of
 *            {@code text} may not be rendered, or be rendered several times
 * @param mayAddQuery
 *            whether an expression holds a literal {@code ?} that is not its
 *            {@code ?:} operator, so that it may start a URL's query
 */
public record TemplateOutline(String text, boolean sections, boolean mayAddQuery) {

    /** Stands for the value of an expression. */
    public static final char VALUE = '\uFFFC';

    private static final Pattern REFERENCE = Pattern.compile("\\{(?:vault|eddivault|connection|vars|caller|context):[^{}\\s]*}");

    /** Whether nothing in the text comes from an expression or a section. */
    public boolean isAuthorsText() {
        return !sections && text.indexOf(VALUE) < 0;
    }

    /** Most pieces of a template {@link #branches} looks at. */
    private static final int MAX_PIECES = 200;

    /** Tags that begin another branch of the section they stand in. */
    private static final Set<String> BRANCHES = Set.of("else", "case", "is");

    /** A piece of the text between two section tags, and the branches it is in. */
    private record Piece(List<Integer> path, String text) {
        boolean isRenderedWith(Piece other) {
            return path.size() <= other.path.size() && path.equals(other.path.subList(0, path.size()));
        }
    }

    public static TemplateOutline of(String template) {
        return scan(template, new ArrayList<>());
    }

    /**
     * The texts a template with sections can render to, as outlines: for every
     * piece of it, that piece with everything around it that is rendered whenever
     * it is. Sections that stand side by side are not combined.
     */
    static List<String> branches(String template) {
        List<Piece> pieces = new ArrayList<>();
        scan(template, pieces);
        if (pieces.size() > MAX_PIECES) {
            pieces = pieces.subList(0, MAX_PIECES);
        }
        Set<String> texts = new LinkedHashSet<>();
        for (Piece piece : pieces) {
            var text = new StringBuilder();
            for (Piece other : pieces) {
                if (other.isRenderedWith(piece)) {
                    text.append(other.text);
                }
            }
            texts.add(text.toString());
        }
        return List.copyOf(texts);
    }

    /** The branches the text after the section tag {@code tag} is in. */
    private static List<Integer> pathAfter(String tag, List<Integer> path, int id) {
        List<Integer> next = new ArrayList<>(path);
        boolean closes = tag.startsWith("/");
        boolean continues = !closes && BRANCHES.contains(tag.substring(1).strip().split("\\s", 2)[0]);
        if (!closes && tag.endsWith("/")) {
            return next; // {#include x /} has no content
        }
        if ((closes || continues) && !next.isEmpty()) {
            next.removeLast();
        }
        if (!closes) {
            next.add(id);
        }
        return next;
    }

    private static TemplateOutline scan(String template, List<Piece> pieces) {
        if (template == null) {
            return new TemplateOutline("", false, false);
        }
        List<Integer> path = List.of();
        int from = 0;
        var text = new StringBuilder(template.length());
        boolean sections = false;
        boolean mayAddQuery = false;
        Matcher reference = REFERENCE.matcher(template);
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '\\' && template.startsWith("{", i + 1)) {
                text.append('{');
                i += 2;
            } else if (template.startsWith("{!", i)) {
                i = after(template, "!}", i + 2);
            } else if (template.startsWith("{|", i)) {
                int end = after(template, "|}", i + 2);
                text.append(template, i + 2, Math.max(i + 2, end - 2));
                i = end;
            } else if (c != '{' || !startsTag(template, i + 1)) {
                text.append(c);
                i++;
            } else if (i > 0 && template.charAt(i - 1) == '$' && reference.region(i, template.length()).lookingAt()) {
                text.append(reference.group());
                i = reference.end();
            } else {
                int end = tagEnd(template, i);
                if (end < 0) {
                    text.append(template, i, template.length());
                    break;
                }
                char kind = template.charAt(i + 1);
                if (kind == '#' || kind == '/') {
                    sections = true;
                    pieces.add(new Piece(path, text.substring(from)));
                    from = text.length();
                    path = pathAfter(template.substring(i + 1, end - 1).strip(), path, pieces.size());
                } else if (kind != '@') {
                    text.append(VALUE);
                    mayAddQuery |= template.substring(i, end).replace("?:", "").indexOf('?') >= 0;
                }
                i = end;
            }
        }
        pieces.add(new Piece(path, text.substring(from)));
        return new TemplateOutline(text.toString(), sections, mayAddQuery);
    }

    /** As Qute decides it: {@code {"a":1}} and {@code { }} are text. */
    private static boolean startsTag(String template, int index) {
        if (index >= template.length()) {
            return false;
        }
        char c = template.charAt(index);
        return Character.isLetterOrDigit(c) || c == '_' || c == '#' || c == '/' || c == '@';
    }

    /** Index past the brace that closes the tag at {@code start}, or -1. */
    private static int tagEnd(String template, int start) {
        int depth = 0;
        char quote = 0;
        for (int i = start; i < template.length(); i++) {
            char c = template.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i + 1;
            }
        }
        return -1;
    }

    private static int after(String template, String closer, int from) {
        int end = template.indexOf(closer, from);
        return end < 0 ? template.length() : end + closer.length();
    }
}
