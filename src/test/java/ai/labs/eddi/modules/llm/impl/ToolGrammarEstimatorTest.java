/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("ToolGrammarEstimator — names, property names and enum values")
class ToolGrammarEstimatorTest {

    @Test
    @DisplayName("counts the function name, nested property names and enum values")
    void countsLiterals() {
        var address = JsonObjectSchema.builder().addProperty("street", new JsonStringSchema()) // 6
                .addProperty("zip", JsonIntegerSchema.builder().build()) // 3
                .build();
        var parameters = JsonObjectSchema.builder()
                .addProperty("status", JsonEnumSchema.builder().enumValues("open", "closed").build()) // 6 + 4 + 6
                .addProperty("address", address) // 7 + 9
                .addProperty("tags", JsonArraySchema.builder().items(JsonObjectSchema.builder()
                        .addProperty("label", new JsonStringSchema()).build()).build()) // 4 + 5
                .addProperty("either", JsonAnyOfSchema.builder().anyOf(JsonEnumSchema.builder().enumValues("x").build(),
                        new JsonStringSchema()).build()) // 6 + 1
                .required("status")
                .build();
        var spec = ToolSpecification.builder().name("update_ticket").parameters(parameters).build(); // 13

        assertEquals(13 + 16 + 16 + 9 + 7, ToolGrammarEstimator.estimate(spec));
    }

    @Test
    @DisplayName("a definition is counted once per $ref that uses it, typed and raw")
    void referencesCountPerUse() {
        var typed = ToolSpecification.builder().name("t").parameters(JsonObjectSchema.builder()
                .addProperty("from", JsonReferenceSchema.builder().reference("Address").build()) // 4
                .addProperty("to", JsonReferenceSchema.builder().reference("Address").build()) // 2
                .definitions(Map.of("Address", JsonObjectSchema.builder().addProperty("street", new JsonStringSchema()).build())) // 6
                .build()).build();
        assertEquals(1 + 4 + 6 + 2 + 6, ToolGrammarEstimator.estimate(typed));

        var raw = ToolSpecification.builder().name("r").parameters(JsonObjectSchema.builder()
                .addProperty("p", JsonRawSchema.from("{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/$defs/D\"},"
                        + "\"b\":{\"$ref\":\"#/$defs/D\"}},\"$defs\":{\"D\":{\"type\":\"string\",\"enum\":[\"xyz\"]}}}"))
                .build()).build();
        // r 1 + p 1 + a 1 + xyz 3 + b 1 + xyz 3
        assertEquals(10, ToolGrammarEstimator.estimate(raw));
    }

    @Test
    @DisplayName("a property named 'properties' or 'enum' is a name, not a keyword")
    void keywordNamedPropertiesAreNames() {
        var raw = ToolSpecification.builder().name("r").parameters(JsonObjectSchema.builder()
                .addProperty("p", JsonRawSchema.from("{\"type\":\"object\",\"properties\":{\"properties\":{\"type\":\"object\","
                        + "\"properties\":{\"x\":{\"type\":\"string\"}}},\"enum\":{\"type\":\"string\"}}}"))
                .build()).build();
        // r 1 + p 1 + properties 10 + x 1 + enum 4
        assertEquals(17, ToolGrammarEstimator.estimate(raw));
    }

    @Test
    @DisplayName("descriptions and required-ness are not counted")
    void descriptionsDoNotCount() {
        var bare = ToolSpecification.builder().name("t").parameters(JsonObjectSchema.builder()
                .addProperty("a", new JsonStringSchema()).build()).build();
        var described = ToolSpecification.builder().name("t").description("a very long tool description ".repeat(20))
                .parameters(JsonObjectSchema.builder()
                        .addProperty("a", JsonStringSchema.builder().description("a very long parameter description ".repeat(20)).build())
                        .required("a").build())
                .build();

        assertEquals(2, ToolGrammarEstimator.estimate(bare));
        assertEquals(ToolGrammarEstimator.estimate(bare), ToolGrammarEstimator.estimate(described));
    }

    @Test
    @DisplayName("a raw JSON Schema is counted the same way; a whole surface is the sum; null is zero")
    void rawSchemaAndSurface() {
        var raw = ToolSpecification.builder().name("raw").parameters(JsonObjectSchema.builder()
                .addProperty("payload", JsonRawSchema.from("{\"type\":\"object\",\"description\":\"ignored\","
                        + "\"properties\":{\"kind\":{\"type\":\"string\",\"enum\":[\"ab\",\"cde\"]}}}"))
                .build()).build();
        // raw 3 + payload 7 + kind 4 + ab 2 + cde 3
        assertEquals(19, ToolGrammarEstimator.estimate(raw));

        var plain = ToolSpecification.builder().name("plain").build();
        assertEquals(19 + 5, ToolGrammarEstimator.estimate(List.of(raw, plain)));
        assertEquals(0, ToolGrammarEstimator.estimate((List<ToolSpecification>) null));
    }
}
