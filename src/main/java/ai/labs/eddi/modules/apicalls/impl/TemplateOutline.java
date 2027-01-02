/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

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

    public static TemplateOutline of(String template) {
        if (template == null) {
            return new TemplateOutline("", false, false);
        }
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
                } else if (kind != '@') {
                    text.append(VALUE);
                    mayAddQuery |= template.substring(i, end).replace("?:", "").indexOf('?') >= 0;
                }
                i = end;
            }
        }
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
