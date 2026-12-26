/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.variables.model.GlobalVariable;

/**
 * A prompt snippet or a global variable that a configuration names in plain
 * text.
 *
 * @param tenant
 *            for a variable, the tenant it is read from; null for a snippet
 */
public record NamedValue(Kind kind, String tenant, String key) implements Comparable<NamedValue> {

    public enum Kind {
        SNIPPET, VARIABLE
    }

    public static NamedValue snippet(String key) {
        return new NamedValue(Kind.SNIPPET, null, key);
    }

    public static NamedValue variable(String tenant, String key) {
        return new NamedValue(Kind.VARIABLE, tenant == null ? GlobalVariable.DEFAULT_TENANT : tenant, key);
    }

    /** As a template names it, for a person: {@code snippets.tone}. */
    public String label() {
        if (kind == Kind.SNIPPET) {
            return "snippets." + key;
        }
        return "vars." + (GlobalVariable.DEFAULT_TENANT.equals(tenant) ? "" : tenant + "/") + key;
    }

    @Override
    public int compareTo(NamedValue other) {
        return label().compareTo(other.label());
    }
}
