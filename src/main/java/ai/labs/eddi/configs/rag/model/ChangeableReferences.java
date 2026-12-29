/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Finds what makes a configuration mean something else later without a new
 * version of it: global variables, and values filled in from the conversation.
 * Where one person's documents may go must not depend on either.
 */
public final class ChangeableReferences {

    /**
     * References that only an administrator or a connection's owner can repoint, as
     * their resolvers read them ({@code SecretReference},
     * {@code ConnectionReference}) in a value that is no template.
     */
    private static final Pattern CREDENTIAL_REFERENCE = Pattern.compile("\\$\\{(?:vault|eddivault|connection):[^}$]+}");

    /**
     * The same in a template, with or without the leading {@code $}, and the
     * caller's own identity: all resolved after templating, by their owners' own
     * rules. Only a plain name: with a blank or an operator the template engine
     * reads an expression, whose value the conversation can decide.
     */
    private static final Pattern RESOLVED_REFERENCE = Pattern
            .compile("\\$?\\{(?:(?:vault|eddivault|connection):[\\p{L}\\p{N}_./@-]+|caller:(?:token|userId))}");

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

    /**
     * Whether a value is filled in while a conversation runs. Credential references
     * are not: what they resolve to is their owner's to change.
     */
    public static boolean isFilledIn(String value) {
        return value != null && PLACEHOLDER.matcher(RESOLVED_REFERENCE.matcher(value).replaceAll("x")).find();
    }
}
