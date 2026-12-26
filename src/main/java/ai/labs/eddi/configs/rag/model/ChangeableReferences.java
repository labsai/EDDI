/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Finds what makes a configuration mean something else later without a new
 * version of it: global variables, prompt snippets, and values filled in from
 * the conversation. Where one person's documents may go must not depend on any
 * of them.
 */
public final class ChangeableReferences {

    /**
     * References that only an administrator or a connection's owner can repoint.
     */
    private static final Pattern CREDENTIAL_REFERENCE = Pattern
            .compile("\\$\\{\\s*(?:vault|eddivault|connection)\\s*:[^}$]*}");

    /**
     * The same as a template sees them, with or without the leading {@code $}, and
     * the caller's own token: all resolved after templating, by their owners' own
     * rules.
     */
    private static final Pattern RESOLVED_REFERENCE = Pattern
            .compile("\\$?\\{\\s*(?:vault|eddivault|connection|caller)\\s*:[^}$]*}");

    /** {@code ${vars:name}}, resolved outside the template engine. */
    private static final Pattern VARIABLE_REFERENCE = Pattern.compile("\\$\\{\\s*vars\\s*:");

    /**
     * An expression opens with a brace and anything but a space, a quote or another
     * brace ({@code {"a": 1}} is JSON to the engine), and is searched up to its
     * end, its string literals skipped.
     */
    private static final String IN_EXPRESSION = "\\{(?=[^\\s\"'{}])(?:'[^']*'|\"[^\"]*\"|[^{}'\"])*?";

    /** The data keys, not a property of the same name on something else. */
    private static final Pattern VARIABLE_OR_SNIPPET = Pattern
            .compile(IN_EXPRESSION + "(?:(?<![\\w.\\-])|(?<![\\w.])this\\s*\\.\\s*)(?:vars|snippets)(?![\\w\\-])");

    /**
     * The same keys asked for by name: {@code this['vars']}, {@code get('vars')}.
     */
    private static final Pattern VARIABLE_OR_SNIPPET_BY_NAME = Pattern
            .compile("\\{(?=[^\\s\"'{}])[^{}]*?(?:\\[|get\\()\\s*['\"](?:vars|snippets)['\"]");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(?=[^\\s\"'{}])");

    private ChangeableReferences() {
    }

    /**
     * The first parameter that holds a reference other than a credential's, as
     * {@code map.key}, or null when there is none.
     */
    public static String variableIn(String map, Map<String, String> parameters) {
        if (parameters == null) {
            return null;
        }
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (parameter.getValue() != null && CREDENTIAL_REFERENCE.matcher(parameter.getValue()).replaceAll("").contains("${")) {
                return map + "." + parameter.getKey();
            }
        }
        return null;
    }

    /** Whether a text reads a global variable or a prompt snippet. */
    public static boolean readsVariableOrSnippet(String text) {
        return text != null && text.indexOf('{') >= 0 && (VARIABLE_REFERENCE.matcher(text).find() || VARIABLE_OR_SNIPPET.matcher(text).find()
                || VARIABLE_OR_SNIPPET_BY_NAME.matcher(text).find());
    }

    /** Whether any text of a JSON tree does; keys count too. */
    public static boolean readsVariableOrSnippet(Object tree) {
        return switch (tree) {
            case null -> false;
            case String text -> readsVariableOrSnippet(text);
            case Map<?, ?> map -> map.entrySet().stream()
                    .anyMatch(entry -> readsVariableOrSnippet(String.valueOf(entry.getKey())) || readsVariableOrSnippet(entry.getValue()));
            case List<?> list -> list.stream().anyMatch(ChangeableReferences::readsVariableOrSnippet);
            default -> false;
        };
    }

    /**
     * Whether a value is filled in while a conversation runs. Credential references
     * are not: what they resolve to is their owner's to change.
     */
    public static boolean isFilledIn(String value) {
        return value != null && PLACEHOLDER.matcher(RESOLVED_REFERENCE.matcher(value).replaceAll("")).find();
    }
}
