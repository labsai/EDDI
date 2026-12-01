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

import java.util.Iterator;
import java.util.List;
import java.util.Map;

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
 * counted once per {@code $ref} that uses it (the grammar inlines it), bounded
 * by a depth limit for recursive definitions. Stateless.
 */
final class ToolGrammarEstimator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Nesting depth after which a (recursive) schema stops being counted. */
    static final int MAX_DEPTH = 16;

    private ToolGrammarEstimator() {
    }

    /** The estimate for a whole tool surface. */
    static int estimate(List<ToolSpecification> specs) {
        if (specs == null) {
            return 0;
        }
        int total = 0;
        for (ToolSpecification spec : specs) {
            total += estimate(spec);
        }
        return total;
    }

    /** The estimate for one tool: its name and its parameters. */
    static int estimate(ToolSpecification spec) {
        if (spec == null) {
            return 0;
        }
        JsonObjectSchema parameters = spec.parameters();
        Map<String, JsonSchemaElement> definitions = parameters != null ? parameters.definitions() : null;
        return length(spec.name()) + element(parameters, definitions, 0);
    }

    private static int element(JsonSchemaElement element, Map<String, JsonSchemaElement> definitions, int depth) {
        if (element == null || depth > MAX_DEPTH) {
            return 0;
        }
        if (element instanceof JsonObjectSchema object) {
            int total = 0;
            if (object.properties() != null) {
                for (var property : object.properties().entrySet()) {
                    total += length(property.getKey()) + element(property.getValue(), definitions, depth + 1);
                }
            }
            return total;
        }
        if (element instanceof JsonArraySchema array) {
            return element(array.items(), definitions, depth + 1);
        }
        if (element instanceof JsonEnumSchema enumSchema) {
            int total = 0;
            if (enumSchema.enumValues() != null) {
                for (String value : enumSchema.enumValues()) {
                    total += length(value);
                }
            }
            return total;
        }
        if (element instanceof JsonAnyOfSchema anyOf) {
            int total = 0;
            if (anyOf.anyOf() != null) {
                for (JsonSchemaElement option : anyOf.anyOf()) {
                    total += element(option, definitions, depth + 1);
                }
            }
            return total;
        }
        if (element instanceof JsonReferenceSchema reference) {
            // Counted per use: the grammar spells the definition out where it is used.
            return definitions != null ? element(definitions.get(definitionName(reference.reference())), definitions, depth + 1) : 0;
        }
        if (element instanceof JsonRawSchema raw) {
            return raw(raw.schema(), depth);
        }
        return 0;
    }

    /** A raw JSON Schema: the same count, over its JSON. */
    private static int raw(String schema, int depth) {
        if (schema == null || schema.isBlank()) {
            return 0;
        }
        try {
            JsonNode root = MAPPER.readTree(schema);
            return node(root, root, depth);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * One schema node. Walked by keyword, so a property that happens to be named
     * {@code properties} or {@code enum} is a property name, never a keyword.
     */
    private static int node(JsonNode schema, JsonNode root, int depth) {
        if (schema == null || !schema.isObject() || depth > MAX_DEPTH) {
            return 0;
        }
        int total = 0;
        JsonNode properties = schema.get("properties");
        if (properties != null && properties.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                total += field.getKey().length() + node(field.getValue(), root, depth + 1);
            }
        }
        JsonNode values = schema.get("enum");
        if (values != null && values.isArray()) {
            for (JsonNode value : values) {
                total += value.isTextual() ? value.asText().length() : value.toString().length();
            }
        }
        total += node(schema.get("items"), root, depth + 1);
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && additional.isObject()) {
            total += node(additional, root, depth + 1);
        }
        for (String combinator : List.of("anyOf", "oneOf", "allOf")) {
            JsonNode options = schema.get(combinator);
            if (options != null && options.isArray()) {
                for (JsonNode option : options) {
                    total += node(option, root, depth + 1);
                }
            }
        }
        JsonNode ref = schema.get("$ref");
        if (ref != null && ref.isTextual()) {
            total += node(resolve(root, ref.asText()), root, depth + 1);
        }
        return total;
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
