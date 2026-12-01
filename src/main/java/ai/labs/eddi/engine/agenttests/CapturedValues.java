/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Values a turn takes from its tool results ({@code capture}) and a later turn
 * names in an {@code argsSubset} as {@code ${name}} — so a suite can assert
 * that an agent used the id an approved call returned.
 * <p>
 * Deliberately small: the path is JSONPath-lite — {@code $}, then {@code .name}
 * and {@code [index]} steps, nothing else (no wildcards, filters or scripts).
 * Nothing here evaluates the suite's text as code.
 *
 * @since 6.8.0
 */
public final class CapturedValues {

    /** Longest path a capture may give. */
    public static final int MAX_PATH_LENGTH = 200;
    /** Captures one turn may declare. */
    public static final int MAX_CAPTURES_PER_TURN = 20;
    /** Characters of a captured value the run record keeps. */
    static final int MAX_RECORDED_CHARS = 500;

    /** A capture's name: an identifier. */
    public static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    /** A path as a whole. */
    public static final Pattern PATH = Pattern.compile("\\$(?:\\.[A-Za-z_][A-Za-z0-9_-]*|\\[\\d{1,6}])*");
    private static final Pattern STEP = Pattern.compile("\\.([A-Za-z_][A-Za-z0-9_-]*)|\\[(\\d{1,6})]");
    /** A reference to a captured value inside a string. */
    public static final Pattern REFERENCE = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]{0,63})}");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CapturedValues() {
    }

    /**
     * The value at {@code path} in a tool result's text, read as JSON. Empty when
     * the text is not JSON or the path does not resolve to a non-null value.
     */
    public static Optional<Object> read(String resultText, String path) {
        if (resultText == null || path == null || !PATH.matcher(path).matches()) {
            return Optional.empty();
        }
        Object node;
        try {
            node = MAPPER.readValue(resultText, Object.class);
        } catch (Exception e) {
            return Optional.empty();
        }
        Matcher step = STEP.matcher(path);
        int at = 1; // after "$"
        while (at < path.length() && step.find(at) && step.start() == at) {
            if (step.group(1) != null) {
                if (!(node instanceof Map<?, ?> map) || !map.containsKey(step.group(1))) {
                    return Optional.empty();
                }
                node = map.get(step.group(1));
            } else {
                int index;
                try {
                    index = Integer.parseInt(step.group(2));
                } catch (NumberFormatException e) {
                    return Optional.empty();
                }
                if (!(node instanceof List<?> list) || index >= list.size()) {
                    return Optional.empty();
                }
                node = list.get(index);
            }
            at = step.end();
        }
        return Optional.ofNullable(node);
    }

    /**
     * The names a value — a string, or a map or list holding strings — refers to.
     */
    public static Set<String> referencesIn(Object value) {
        var names = new LinkedHashSet<String>();
        collect(value, names);
        return names;
    }

    private static void collect(Object value, Set<String> names) {
        if (value instanceof String text) {
            Matcher m = REFERENCE.matcher(text);
            while (m.find()) {
                names.add(m.group(1));
            }
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> collect(v, names));
        } else if (value instanceof List<?> list) {
            list.forEach(v -> collect(v, names));
        }
    }

    /**
     * {@code subset} with every reference replaced: a string that is exactly
     * {@code ${name}} becomes the captured value itself (a number stays a number),
     * a reference inside longer text is replaced by the value's text. Names that
     * were never captured are added to {@code unresolved}.
     */
    public static Map<String, Object> resolve(Map<String, Object> subset, Map<String, Object> captured, List<String> unresolved) {
        var resolved = new LinkedHashMap<String, Object>();
        subset.forEach((key, value) -> resolved.put(key, resolveValue(value, captured, unresolved)));
        return resolved;
    }

    private static Object resolveValue(Object value, Map<String, Object> captured, List<String> unresolved) {
        if (value instanceof String text) {
            Matcher whole = REFERENCE.matcher(text);
            if (whole.matches()) {
                if (!captured.containsKey(whole.group(1))) {
                    unresolved.add(whole.group(1));
                    return text;
                }
                return captured.get(whole.group(1));
            }
            Matcher m = REFERENCE.matcher(text);
            var out = new StringBuilder();
            while (m.find()) {
                Object v = captured.get(m.group(1));
                if (v == null) {
                    unresolved.add(m.group(1));
                    m.appendReplacement(out, Matcher.quoteReplacement(m.group()));
                } else {
                    m.appendReplacement(out, Matcher.quoteReplacement(asText(v)));
                }
            }
            m.appendTail(out);
            return out.toString();
        }
        if (value instanceof Map<?, ?> map) {
            var resolved = new LinkedHashMap<String, Object>();
            map.forEach((k, v) -> resolved.put(String.valueOf(k), resolveValue(v, captured, unresolved)));
            return resolved;
        }
        if (value instanceof List<?> list) {
            var resolved = new ArrayList<>();
            list.forEach(v -> resolved.add(resolveValue(v, captured, unresolved)));
            return resolved;
        }
        return value;
    }

    /** A captured value as text: a string as-is, anything else as JSON. */
    static String asText(Object value) {
        if (value instanceof String text) {
            return text;
        }
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /**
     * A captured value as the run record shows it: text, with every resolved secret
     * removed from the whole of it first and only then bounded, so a secret that
     * crosses the limit cannot leave a fragment behind that no longer matches it.
     */
    static String forRecord(Object value, UnaryOperator<String> scrub) {
        String text = scrub.apply(asText(value));
        return text.length() > MAX_RECORDED_CHARS ? text.substring(0, MAX_RECORDED_CHARS) + "…" : text;
    }
}
