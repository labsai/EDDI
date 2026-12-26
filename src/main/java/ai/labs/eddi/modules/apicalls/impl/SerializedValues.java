/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * What {@code {json:serialize(x)}} prints in a form, XML or multipart tool body
 * when only the render knows what {@code x} is — a loop variable, a
 * {@code let}, a property inside a {@code with}. The template holds the
 * arguments already encoded, so the JSON is built from the values they were
 * encoded from, and then encoded as a whole. Any other value is serialised as
 * it is.
 */
final class SerializedValues extends AbstractMap<String, String> {

    /**
     * Bound in the template data under a name no caller can know: inside a
     * {@code with} a name is looked up in the object first, and that object can be
     * an argument.
     */
    static final String KEY = "eddiJsonOf_" + UUID.randomUUID().toString().replace("-", "");
    /** The same, for a header line of a multipart part. */
    static final String HEADER_KEY = KEY + "h";

    private final Map<String, String> rawByEncoded;
    private final Function<String, String> encode;

    SerializedValues(Map<String, String> rawByEncoded, Function<String, String> encode) {
        this.rawByEncoded = rawByEncoded;
        this.encode = encode;
    }

    @Override
    public String get(Object value) {
        boolean[] argument = {false};
        String json = ToolArgumentBodyEscaper.canonicalText(raw(value, argument));
        return argument[0] ? encode.apply(json) : json;
    }

    private Object raw(Object value, boolean[] argument) {
        if (value instanceof String text) {
            String raw = rawByEncoded.get(text);
            argument[0] |= raw != null;
            return raw != null ? raw : text;
        }
        if (value instanceof Map.Entry<?, ?> entry) {
            return raw(Collections.singletonMap(entry.getKey(), entry.getValue()), argument);
        }
        if (value instanceof Map<?, ?> map) {
            argument[0] |= value instanceof ToolArgumentBodyEscaper.TextMap;
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(raw(k, argument), raw(v, argument)));
            return copy;
        }
        if (value instanceof Iterable<?> items) {
            argument[0] |= value instanceof ToolArgumentBodyEscaper.TextList;
            List<Object> copy = new ArrayList<>();
            items.forEach(item -> copy.add(raw(item, argument)));
            return copy;
        }
        return value;
    }

    @Override
    public Set<Entry<String, String>> entrySet() {
        return Set.of();
    }
}
