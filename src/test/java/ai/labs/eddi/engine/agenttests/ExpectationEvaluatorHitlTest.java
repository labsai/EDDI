/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolCallExpectation;
import ai.labs.eddi.engine.agenttests.TurnObservation.ObservedToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ExpectationEvaluator — comparisons, captures, approvals")
class ExpectationEvaluatorHitlTest {

    private static TurnObservation calling(String tool, String args) {
        return new TurnObservation(List.of(), Map.of(), "", List.of(new ObservedToolCall(tool, args)), 0, "READY", Set.of());
    }

    private static Expectation toolCalled(Map<String, Object> subset) {
        return new Expectation(null, null, null, null, null, List.of(new ToolCallExpectation("search", subset)), null, null, null, null);
    }

    @Test
    @DisplayName("numeric comparisons: gt, gte, lt, lte, and a range")
    void comparisons() {
        var observed = calling("search", "{\"limit\":21,\"offset\":\"5\"}");
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", Map.of("gte", 21))), observed).isEmpty());
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", Map.of("gt", 20, "lte", 21))), observed).isEmpty());
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("offset", Map.of("lt", 6))), observed).isEmpty(), "a numeric string");
        assertFalse(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", Map.of("gt", 21))), observed).isEmpty());
        assertFalse(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", Map.of("lt", 21))), observed).isEmpty());
    }

    @Test
    @DisplayName("an object argument keeps subset semantics: {gte: 5} against an object means what it meant before")
    void objectArgumentKeepsSubsetSemantics() {
        var observed = calling("search", "{\"filter\":{\"gte\":5,\"field\":\"age\"}}");
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("filter", Map.of("gte", 5))), observed).isEmpty());
        assertFalse(ExpectationEvaluator.evaluate(toolCalled(Map.of("filter", Map.of("gte", 6))), observed).isEmpty());
    }

    @Test
    @DisplayName("exact equality stays the default")
    void exactEqualityIsDefault() {
        var observed = calling("search", "{\"limit\":21}");
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", 21)), observed).isEmpty());
        assertFalse(ExpectationEvaluator.evaluate(toolCalled(Map.of("limit", 22)), observed).isEmpty());
    }

    @Test
    @DisplayName("a captured value is substituted; an uncaptured one fails instead of matching the literal text")
    void capturedValues() {
        var observed = calling("search", "{\"courseId\":\"c-42\",\"path\":\"/courses/c-42/sessions\",\"literal\":\"${x}\"}");
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("courseId", "${id}")), observed, Map.of("id", "c-42")).isEmpty());
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("path", "/courses/${id}/sessions")), observed, Map.of("id", "c-42"))
                .isEmpty());
        assertFalse(ExpectationEvaluator.evaluate(toolCalled(Map.of("courseId", "${id}")), observed, Map.of("id", "c-1")).isEmpty());
        var failures = ExpectationEvaluator.evaluate(toolCalled(Map.of("literal", "${x}")), observed, Map.of());
        assertEquals(1, failures.size());
        assertTrue(String.valueOf(failures.getFirst().actual()).contains("not captured"), String.valueOf(failures.getFirst().actual()));
    }

    @Test
    @DisplayName("a captured number stays a number")
    void capturedNumber() {
        var observed = calling("search", "{\"courseId\":42}");
        assertTrue(ExpectationEvaluator.evaluate(toolCalled(Map.of("courseId", "${id}")), observed, Map.of("id", 42)).isEmpty());
    }

    @Test
    @DisplayName("approvalRequested reads the gated calls, not the executed ones")
    void approvalRequestedReadsGatedCalls() {
        var observed = new TurnObservation(List.of(), Map.of(), "", List.of(), 0, "READY", Set.of())
                .withApprovals(List.of(new ObservedToolCall("post_courses", "{\"title\":\"Onboarding\"}")), 1);
        var wanted = new Expectation(null, null, null, null, null, null, null, null, null, null,
                List.of(new ToolCallExpectation("post_courses", Map.of("title", "Onboarding"))), null);
        assertTrue(ExpectationEvaluator.evaluate(wanted, observed).isEmpty());
        var executed = new Expectation(null, null, null, null, null, List.of(new ToolCallExpectation("post_courses", null)), null, null, null,
                null);
        assertEquals("toolCalled", ExpectationEvaluator.evaluate(executed, observed).getFirst().expectation());
    }

    @Test
    @DisplayName("CapturedValues.read follows JSONPath-lite and nothing more")
    void jsonPathLite() {
        String json = "{\"body\":{\"data\":{\"items\":[{\"id\":\"a\"},{\"id\":\"b\"}]}}}";
        assertEquals("b", CapturedValues.read(json, "$.body.data.items[1].id").orElseThrow());
        assertTrue(CapturedValues.read(json, "$.body.data.items[2].id").isEmpty());
        assertTrue(CapturedValues.read(json, "$.body.*").isEmpty());
        assertTrue(CapturedValues.read("not json", "$.a").isEmpty());
        assertEquals(Map.of("id", "a"), CapturedValues.read(json, "$.body.data.items[0]").orElseThrow());
    }

    @Test
    @DisplayName("CapturedValues.read answers empty, never throws, for an index no list can hold")
    void oversizedIndexIsEmpty() {
        String json = "{\"items\":[{\"id\":\"a\"}]}";
        assertTrue(CapturedValues.read(json, "$.items[999999].id").isEmpty());
        assertTrue(CapturedValues.read(json, "$.items[0000000000000000000000].id").isEmpty());
    }
}
