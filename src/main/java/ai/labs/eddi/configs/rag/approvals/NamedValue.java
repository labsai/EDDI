/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.variables.model.GlobalVariable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A prompt snippet or a global variable that a configuration names in plain
 * text.
 *
 * @param tenant
 *            for a variable, the tenant it is read from; null for a snippet
 */
public record NamedValue(Kind kind, String tenant, String key) implements Comparable<NamedValue> {

    private static final Comparator<NamedValue> ORDER = Comparator.comparing(NamedValue::kind)
            .thenComparing(NamedValue::tenant, Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(NamedValue::key);
    /** A key that a template can name after a dot. */
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_-]+");

    private static final int MAX_SHOWN = 120;

    public enum Kind {
        SNIPPET, VARIABLE
    }

    public static NamedValue snippet(String key) {
        return new NamedValue(Kind.SNIPPET, null, key);
    }

    public static NamedValue variable(String tenant, String key) {
        return new NamedValue(Kind.VARIABLE, tenant == null ? GlobalVariable.DEFAULT_TENANT : tenant, key);
    }

    /**
     * For a person, as a configuration names it and never the same for two values:
     * {@code snippets.tone}, {@code vars['a.b']}, and {@code vars:team/tone} for a
     * variable of another workspace. To compare values, compare the values.
     */
    public String label() {
        if (kind == Kind.VARIABLE && !GlobalVariable.DEFAULT_TENANT.equals(tenant)) {
            return "vars:" + visible(tenant) + "/" + visible(key);
        }
        String all = kind == Kind.SNIPPET ? "snippets" : "vars";
        return PLAIN.matcher(key).matches() ? all + "." + key : all + "['" + visible(key).replace("'", "\\'") + "']";
    }

    /** What tells it apart from any other, for a digest. */
    List<Object> identity() {
        return Arrays.asList(kind.name(), tenant, key);
    }

    /** Long texts are cut. */
    static String shown(String text) {
        return visible(text.length() > MAX_SHOWN ? text.substring(0, MAX_SHOWN) + "\u2026" : text);
    }

    /** With every character written out that a page would not show. */
    static String visible(String text) {
        StringBuilder shown = new StringBuilder();
        text.codePoints().forEach(c -> {
            if (c == '\\') {
                shown.append("\\\\");
            } else if (c == ' ' ? shown.isEmpty() || shown.charAt(shown.length() - 1) == ' ' : !isVisible(c)) {
                shown.append("\\u{").append(Integer.toHexString(c)).append('}');
            } else {
                shown.appendCodePoint(c);
            }
        });
        return shown.toString();
    }

    private static boolean isVisible(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED, Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR ->
                false;
            default -> true;
        };
    }

    @Override
    public int compareTo(NamedValue other) {
        return ORDER.compare(this, other);
    }
}
