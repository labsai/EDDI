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
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    @DisplayName("memoised per definition: shared references give the same count as walking each use")
    void memoMatchesNaiveCount() {
        // D0 {a,b,c -> D1}, D1 {a,b,c -> D2}, D2 enum "xy": s2 = 2, s1 = 3 * (1 + 2),
        // s0 = 3 * (1 + 9)
        var ref1 = JsonReferenceSchema.builder().reference("D1").build();
        var ref2 = JsonReferenceSchema.builder().reference("D2").build();
        var parameters = JsonObjectSchema.builder()
                .addProperty("r", JsonReferenceSchema.builder().reference("D0").build())
                .definitions(Map.of(
                        "D0", JsonObjectSchema.builder().addProperty("a", ref1).addProperty("b", ref1).addProperty("c", ref1).build(),
                        "D1", JsonObjectSchema.builder().addProperty("a", ref2).addProperty("b", ref2).addProperty("c", ref2).build(),
                        "D2", JsonEnumSchema.builder().enumValues("xy").build()))
                .build();
        var spec = ToolSpecification.builder().name("t").parameters(parameters).build();

        assertEquals(1 + 1 + 30, ToolGrammarEstimator.estimate(spec));
    }

    @Test
    @DisplayName("a definition that refers to itself counts once and ends")
    void cycleCountsOnce() {
        var parameters = JsonObjectSchema.builder()
                .addProperty("d", JsonReferenceSchema.builder().reference("Node").build())
                .definitions(Map.of("Node", JsonObjectSchema.builder()
                        .addProperty("next", JsonReferenceSchema.builder().reference("Node").build()).build()))
                .build();
        var spec = ToolSpecification.builder().name("c").parameters(parameters).build();

        assertEquals(1 + 1 + 4, ToolGrammarEstimator.estimate(spec));
    }

    @Test
    @DisplayName("an exponential reference fan-out finishes at once and saturates instead of overflowing")
    void exponentialFanOutIsBounded() {
        // Eight definitions of twenty properties, each referring to the next:
        // walked per use that is about 20^8 visits.
        var definitions = new HashMap<String, JsonSchemaElement>();
        for (int level = 0; level < 8; level++) {
            var object = JsonObjectSchema.builder();
            for (int p = 0; p < 20; p++) {
                object.addProperty("p" + p, level == 7
                        ? JsonEnumSchema.builder().enumValues("x").build()
                        : JsonReferenceSchema.builder().reference("D" + (level + 1)).build());
            }
            definitions.put("D" + level, object.build());
        }
        var spec = ToolSpecification.builder().name("big").parameters(JsonObjectSchema.builder()
                .addProperty("root", JsonReferenceSchema.builder().reference("D0").build())
                .definitions(definitions).build()).build();

        int estimate = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> ToolGrammarEstimator.estimate(spec));
        assertEquals(Integer.MAX_VALUE, estimate);
        assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> ToolGrammarEstimator.estimate(List.of(spec), 5000) > 5000));
    }

    @Test
    @DisplayName("with a limit the walk over a surface stops once the total is over it")
    void limitStopsTheSurfaceWalk() {
        var ten = ToolSpecification.builder().name("0123456789").build();
        assertEquals(20, ToolGrammarEstimator.estimate(List.of(ten, ten, ten, ten, ten), 15));
        assertEquals(50, ToolGrammarEstimator.estimate(List.of(ten, ten, ten, ten, ten), 50));
    }

    @Test
    @DisplayName("a long chain of distinct definitions ends without exhausting the stack and counts as over budget")
    void longReferenceChainIsOverBudget() {
        var definitions = new HashMap<String, JsonSchemaElement>();
        for (int i = 0; i < 10_000; i++) {
            definitions.put("D" + i, i == 9_999
                    ? JsonEnumSchema.builder().enumValues("end").build()
                    : JsonObjectSchema.builder().addProperty("n", JsonReferenceSchema.builder().reference("D" + (i + 1)).build()).build());
        }
        var spec = ToolSpecification.builder().name("chain").parameters(JsonObjectSchema.builder()
                .addProperty("root", JsonReferenceSchema.builder().reference("D0").build()).definitions(definitions).build()).build();

        int estimate = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> ToolGrammarEstimator.estimate(List.of(spec), 5000));
        assertTrue(estimate > 5000, "over budget: " + estimate);
    }

    @Test
    @DisplayName("the same chain in a raw JSON Schema")
    void longRawReferenceChainIsOverBudget() {
        var defs = new StringBuilder();
        for (int i = 0; i < 10_000; i++) {
            if (i > 0) {
                defs.append(',');
            }
            defs.append("\"D").append(i).append("\":");
            defs.append(i == 9_999
                    ? "{\"type\":\"string\",\"enum\":[\"end\"]}"
                    : "{\"type\":\"object\",\"properties\":{\"n\":{\"$ref\":\"#/$defs/D" + (i + 1) + "\"}}}");
        }
        String schema = "{\"type\":\"object\",\"properties\":{\"root\":{\"$ref\":\"#/$defs/D0\"}},\"$defs\":{" + defs + "}}";
        var spec = ToolSpecification.builder().name("rawchain")
                .parameters(JsonObjectSchema.builder().addProperty("p", JsonRawSchema.from(schema)).build()).build();

        int estimate = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> ToolGrammarEstimator.estimate(List.of(spec), 5000));
        assertTrue(estimate > 5000, "over budget: " + estimate);
    }

    @Test
    @DisplayName("hitting the depth limit is over budget for every limit, Integer.MAX_VALUE included")
    void depthLimitIsOverEvenTheLargestBudget() {
        var definitions = new HashMap<String, JsonSchemaElement>();
        for (int i = 0; i < 200; i++) {
            definitions.put("D" + i, i == 199
                    ? JsonEnumSchema.builder().enumValues("end").build()
                    : JsonObjectSchema.builder().addProperty("n", JsonReferenceSchema.builder().reference("D" + (i + 1)).build()).build());
        }
        var deep = ToolSpecification.builder().name("deep").parameters(JsonObjectSchema.builder()
                .addProperty("root", JsonReferenceSchema.builder().reference("D0").build()).definitions(definitions).build()).build();

        assertTrue(ToolGrammarEstimator.overBudget(List.of(deep), Integer.MAX_VALUE));
        assertTrue(ToolGrammarEstimator.overBudget(List.of(deep), 5000));
        assertFalse(ToolGrammarEstimator.overBudget(List.of(ToolSpecification.builder().name("small").build()), Integer.MAX_VALUE));
    }
}
