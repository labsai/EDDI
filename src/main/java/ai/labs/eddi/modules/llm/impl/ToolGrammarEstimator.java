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
 * The estimate is the sum of those characters. Stateless.
 */
final class ToolGrammarEstimator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        return length(spec.name()) + element(spec.parameters());
    }

    private static int element(JsonSchemaElement element) {
        if (element instanceof JsonObjectSchema object) {
            int total = 0;
            total += properties(object.properties());
            total += definitions(object.definitions());
            return total;
        }
        if (element instanceof JsonArraySchema array) {
            return element(array.items());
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
                    total += element(option);
                }
            }
            return total;
        }
        if (element instanceof JsonRawSchema raw) {
            return raw(raw.schema());
        }
        return 0;
    }

    private static int properties(Map<String, JsonSchemaElement> properties) {
        if (properties == null) {
            return 0;
        }
        int total = 0;
        for (var property : properties.entrySet()) {
            total += length(property.getKey()) + element(property.getValue());
        }
        return total;
    }

    /** Definitions are reached through references: their contents count once. */
    private static int definitions(Map<String, JsonSchemaElement> definitions) {
        if (definitions == null) {
            return 0;
        }
        int total = 0;
        for (JsonSchemaElement definition : definitions.values()) {
            total += element(definition);
        }
        return total;
    }

    /** A raw JSON Schema: the same count, over its JSON. */
    private static int raw(String schema) {
        if (schema == null || schema.isBlank()) {
            return 0;
        }
        try {
            return node(MAPPER.readTree(schema));
        } catch (Exception e) {
            return 0;
        }
    }

    private static int node(JsonNode node) {
        if (node == null) {
            return 0;
        }
        int total = 0;
        if (node.isObject()) {
            JsonNode properties = node.get("properties");
            if (properties != null && properties.isObject()) {
                Iterator<String> names = properties.fieldNames();
                while (names.hasNext()) {
                    total += names.next().length();
                }
            }
            JsonNode values = node.get("enum");
            if (values != null && values.isArray()) {
                for (JsonNode value : values) {
                    total += value.isTextual() ? value.asText().length() : value.toString().length();
                }
            }
            for (JsonNode child : node) {
                total += node(child);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                total += node(child);
            }
        }
        return total;
    }

    private static int length(String text) {
        return text != null ? text.length() : 0;
    }
}
