/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Estimates how large a constrained-decoding grammar a tool surface produces
 * when a provider forces a function call over it.
 * <p>
 * Measured against Gemini's function-calling mode {@code ANY}: the size limit
 * behind its "too many states" 400 follows the literal text the grammar has to
 * spell out — the function names, the property names at every depth and the
 * enum values. Descriptions, types and which properties are required made no
 * difference. Against a real deployment a surface passed up to about 6,350 such
 * characters and failed from about 7,240.
 * <p>
 * The estimate is the sum of those characters — a heuristic, not Gemini's own
 * computation. Where it could undercount it errs the other way: a definition is
 * counted once per {@code $ref} that uses it (the grammar inlines it). Each
 * definition's own size is computed once per tool and reused for every use, so
 * the work is linear in the size of the schema however many references fan out;
 * a definition that refers back to itself counts the cycle once. Sizes saturate
 * rather than overflow, and {@link #estimate(List, int)} stops as soon as the
 * running total is over a limit. Stateless.
 */
final class ToolGrammarEstimator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Nesting depth, references included, past which a surface is taken to be over
     * any budget: the walk stops there instead of recursing further (a chain of
     * thousands of definitions would otherwise exhaust the stack).
     */
    static final int MAX_DEPTH = 64;

    /** Saturation point for one tool's size, well above any budget. */
    private static final long SATURATED = 1L << 40;

    private ToolGrammarEstimator() {
    }

    /** The estimate for a whole tool surface. */
    static int estimate(List<ToolSpecification> specs) {
        return estimate(specs, Integer.MAX_VALUE);
    }

    /**
     * The estimate for a whole tool surface, stopping once the running total is
     * over {@code limit}: the result is then some value above it, not the exact
     * size. Clamped to an int, so it cannot tell a surface that hit the depth limit
     * from one that is merely as large as {@link Integer#MAX_VALUE}; use
     * {@link #overBudget} to decide.
     */
    static int estimate(List<ToolSpecification> specs, int limit) {
        return (int) Math.min(total(specs, limit), Integer.MAX_VALUE);
    }

    /**
     * Whether the surface is over {@code limit}. A surface that hit the depth limit
     * is over every int limit, {@link Integer#MAX_VALUE} included, because its size
     * is carried as a long above any int.
     */
    static boolean overBudget(List<ToolSpecification> specs, int limit) {
        return total(specs, limit) > limit;
    }

    private static long total(List<ToolSpecification> specs, int limit) {
        if (specs == null) {
            return 0;
        }
        long total = 0;
        for (ToolSpecification spec : specs) {
            total += size(spec);
            if (total > limit) {
                break;
            }
        }
        return total;
    }

    /** The estimate for one tool: its name and its parameters. */
    static int estimate(ToolSpecification spec) {
        return (int) Math.min(size(spec), Integer.MAX_VALUE);
    }

    private static long size(ToolSpecification spec) {
        if (spec == null) {
            return 0;
        }
        JsonObjectSchema parameters = spec.parameters();
        Map<String, JsonSchemaElement> definitions = parameters != null ? parameters.definitions() : null;
        return add(length(spec.name()), element(parameters, new Context(definitions), 0));
    }

    /** Per-tool state: the definitions, and each one's size once computed. */
    private static final class Context {
        final Map<String, JsonSchemaElement> definitions;
        final Map<String, Long> sizes = new HashMap<>();
        final Set<String> inProgress = new HashSet<>();

        Context(Map<String, JsonSchemaElement> definitions) {
            this.definitions = definitions;
        }
    }

    private static long add(long a, long b) {
        return Math.min(SATURATED, a + b);
    }

    private static long element(JsonSchemaElement element, Context context, int depth) {
        if (element == null) {
            return 0;
        }
        if (depth > MAX_DEPTH) {
            return SATURATED;
        }
        if (element instanceof JsonObjectSchema object) {
            long total = 0;
            if (object.properties() != null) {
                for (var property : object.properties().entrySet()) {
                    total = add(total, add(length(property.getKey()), element(property.getValue(), context, depth + 1)));
                }
            }
            return total;
        }
        if (element instanceof JsonArraySchema array) {
            return element(array.items(), context, depth + 1);
        }
        if (element instanceof JsonEnumSchema enumSchema) {
            long total = 0;
            if (enumSchema.enumValues() != null) {
                for (String value : enumSchema.enumValues()) {
                    total = add(total, length(value));
                }
            }
            return total;
        }
        if (element instanceof JsonAnyOfSchema anyOf) {
            long total = 0;
            if (anyOf.anyOf() != null) {
                for (JsonSchemaElement option : anyOf.anyOf()) {
                    total = add(total, element(option, context, depth + 1));
                }
            }
            return total;
        }
        if (element instanceof JsonReferenceSchema reference) {
            // Counted per use, but computed once per definition.
            return context.definitions != null ? definition(definitionName(reference.reference()), context, depth + 1) : 0;
        }
        if (element instanceof JsonRawSchema raw) {
            return raw(raw.schema());
        }
        return 0;
    }

    private static long definition(String name, Context context, int depth) {
        Long known = context.sizes.get(name);
        if (known != null) {
            return known;
        }
        if (!context.inProgress.add(name)) {
            return 0; // a cycle: the definition is already being counted
        }
        long size = element(context.definitions.get(name), context, depth);
        context.inProgress.remove(name);
        context.sizes.put(name, size);
        return size;
    }

    /** A raw JSON Schema: the same count, over its JSON. */
    private static long raw(String schema) {
        if (schema == null || schema.isBlank()) {
            return 0;
        }
        try {
            JsonNode root = MAPPER.readTree(schema);
            return node(root, new RawContext(root), 0);
        } catch (Exception e) {
            return 0;
        }
    }

    private static final class RawContext {
        final JsonNode root;
        final Map<String, Long> sizes = new HashMap<>();
        final Set<String> inProgress = new HashSet<>();

        RawContext(JsonNode root) {
            this.root = root;
        }
    }

    /**
     * One schema node. Walked by keyword, so a property that happens to be named
     * {@code properties} or {@code enum} is a property name, never a keyword.
     */
    private static long node(JsonNode schema, RawContext context, int depth) {
        if (schema == null || !schema.isObject()) {
            return 0;
        }
        if (depth > MAX_DEPTH) {
            return SATURATED;
        }
        long total = 0;
        JsonNode properties = schema.get("properties");
        if (properties != null && properties.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                total = add(total, add(field.getKey().length(), node(field.getValue(), context, depth + 1)));
            }
        }
        JsonNode values = schema.get("enum");
        if (values != null && values.isArray()) {
            for (JsonNode value : values) {
                total = add(total, value.isTextual() ? value.asText().length() : value.toString().length());
            }
        }
        total = add(total, node(schema.get("items"), context, depth + 1));
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && additional.isObject()) {
            total = add(total, node(additional, context, depth + 1));
        }
        for (String combinator : List.of("anyOf", "oneOf", "allOf")) {
            JsonNode options = schema.get(combinator);
            if (options != null && options.isArray()) {
                for (JsonNode option : options) {
                    total = add(total, node(option, context, depth + 1));
                }
            }
        }
        JsonNode ref = schema.get("$ref");
        if (ref != null && ref.isTextual()) {
            total = add(total, rawDefinition(ref.asText(), context, depth + 1));
        }
        return total;
    }

    private static long rawDefinition(String ref, RawContext context, int depth) {
        Long known = context.sizes.get(ref);
        if (known != null) {
            return known;
        }
        if (!context.inProgress.add(ref)) {
            return 0;
        }
        long size = node(resolve(context.root, ref), context, depth);
        context.inProgress.remove(ref);
        context.sizes.put(ref, size);
        return size;
    }

    /**
     * A local {@code #/$defs/X} or {@code #/definitions/X} reference, else null.
     */
    private static JsonNode resolve(JsonNode root, String ref) {
        String name = definitionName(ref);
        for (String container : List.of("$defs", "definitions")) {
            JsonNode definitions = root.get(container);
            if (definitions != null && definitions.has(name)) {
                return definitions.get(name);
            }
        }
        return null;
    }

    private static String definitionName(String reference) {
        if (reference == null) {
            return "";
        }
        int slash = reference.lastIndexOf('/');
        return slash >= 0 ? reference.substring(slash + 1) : reference;
    }

    private static int length(String text) {
        return text != null ? text.length() : 0;
    }
}
