/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Approval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.CallApproval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Capture;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Defaults;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolCallExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AgentTestSuiteValidator — HITL decisions, captures, comparisons")
class AgentTestSuiteValidatorHitlTest {

    private static AgentTestSuite suite(Defaults defaults, TestCase... cases) {
        return new AgentTestSuite("s", null, defaults, null, null, List.of(cases));
    }

    private static TestCase withTurns(Turn... turns) {
        return new TestCase("c", null, null, null, List.of(turns));
    }

    private static Turn decided(Approval approval) {
        return new Turn("hi", null, null, approval, null);
    }

    private static Expectation calling(String tool, Map<String, Object> subset) {
        return new Expectation(null, null, null, null, null, List.of(new ToolCallExpectation(tool, subset)), null, null, null, null);
    }

    private static String message(AgentTestSuite suite) {
        return assertThrows(IllegalArgumentException.class, () -> AgentTestSuiteValidator.validate(suite)).getMessage();
    }

    @Test
    @DisplayName("a suite using every new field validates")
    void fullSuiteValidates() {
        var create = new Turn("create", null,
                new Expectation(null, null, null, null, null, null, null, null, null, null,
                        List.of(new ToolCallExpectation("post_courses", Map.of("seats", Map.of("gte", 21)))), null),
                new Approval("APPROVED", "ok", Map.of("post_mail", new CallApproval("REJECTED", "later"))),
                Map.of("createdId", new Capture("post_courses", "$.body.data.course.id")));
        var next = new Turn("sessions", null, calling("post_sessions", Map.of("courseId", "${createdId}")), new Approval("TIMEOUT", null, null),
                null);
        var testCase = new TestCase("c", null, null, null, List.of(create, next), new Approval("REJECTED", null, null),
                Map.of("token", "fixture-test-token", "apiKey", "${vault:crm-test-key}"));
        assertDoesNotThrow(() -> AgentTestSuiteValidator.validate(
                suite(new Defaults(null, null, null, null, null, new Approval("APPROVED", null, null), 5_000), testCase)));
    }

    @Test
    @DisplayName("a decision must be APPROVED, REJECTED or TIMEOUT, wherever it is")
    void unknownDecision() {
        assertTrue(message(suite(null, withTurns(decided(new Approval("MAYBE", null, null))))).contains("cases[0].turns[0].approval.decision"));
        assertTrue(message(suite(new Defaults(null, null, null, null, null, new Approval(null, null, null), null), withTurns(decided(null))))
                .contains("defaults.approval.decision"));
        assertTrue(message(suite(null, new TestCase("c", null, null, null, List.of(decided(null)), new Approval("approve", null, null), null)))
                .contains("cases[0].approval.decision"));
    }

    @Test
    @DisplayName("perCall: not with TIMEOUT, only APPROVED/REJECTED, and never approving inside a REJECTED pause")
    void perCallRules() {
        assertTrue(message(suite(null, withTurns(decided(new Approval("TIMEOUT", null, Map.of("x", new CallApproval("APPROVED", null)))))))
                .contains("cannot be combined with TIMEOUT"));
        assertTrue(message(suite(null, withTurns(decided(new Approval("APPROVED", null, Map.of("x", new CallApproval("TIMEOUT", null)))))))
                .contains("perCall.x.decision"));
        assertTrue(message(suite(null, withTurns(decided(new Approval("REJECTED", null, Map.of("x", new CallApproval("APPROVED", null)))))))
                .contains("to mix outcomes"));
    }

    @Test
    @DisplayName("a note longer than the engine accepts is refused at save time")
    void noteLength() {
        assertTrue(message(suite(null, withTurns(decided(new Approval("REJECTED", "n".repeat(4097), null))))).contains("approval.note"));
    }

    @Test
    @DisplayName("capture: identifier names and JSONPath-lite paths only")
    void captureRules() {
        assertTrue(message(suite(null, withTurns(new Turn("hi", null, null, null, Map.of("1bad", new Capture(null, "$.id"))))))
                .contains("invalid name"));
        assertTrue(message(suite(null, withTurns(new Turn("hi", null, null, null, Map.of("id", new Capture(null, "$..id"))))))
                .contains("JSONPath-lite"));
        assertTrue(message(suite(null, withTurns(new Turn("hi", null, null, null, Map.of("id", new Capture(null, null)))))).contains("path"));
    }

    @Test
    @DisplayName("a ${name} must be captured by an EARLIER turn of the same case")
    void referencesNeedAnEarlierCapture() {
        var unknown = withTurns(new Turn("a", null, calling("t", Map.of("id", "${nope}"))));
        assertTrue(message(suite(null, unknown)).contains("${nope}"));
        var sameTurn = withTurns(new Turn("a", null, calling("t", Map.of("id", "${id}")), null, Map.of("id", new Capture(null, "$.id"))));
        assertTrue(message(suite(null, sameTurn)).contains("${id}"));
    }

    @Test
    @DisplayName("a comparison's bound must be a number")
    void comparisonBounds() {
        assertTrue(message(suite(null, withTurns(new Turn("a", null, calling("t", Map.of("limit", Map.of("gte", "21")))))))
                .contains("limit.gte must be a number"));
    }

    @Test
    @DisplayName("approvalRequested needs a tool, and cannot be combined with noApprovalRequested")
    void approvalExpectations() {
        var noTool = new Expectation(null, null, null, null, null, null, null, null, null, null, List.of(new ToolCallExpectation(null, null)),
                null);
        assertTrue(message(suite(null, withTurns(new Turn("a", null, noTool)))).contains("approvalRequested[0].tool"));
        var both = new Expectation(null, null, null, null, null, null, null, null, null, null, List.of(new ToolCallExpectation("t", null)),
                true);
        assertTrue(message(suite(null, withTurns(new Turn("a", null, both)))).contains("both"));
    }

    @Test
    @DisplayName("maxOutputChars: 0..20000, and turns × maxOutputChars bounded per run")
    void outputBounds() {
        assertTrue(message(suite(new Defaults(null, null, null, null, null, null, 20_001), withTurns(decided(null))))
                .contains("maxOutputChars"));
        var many = new TestCase("c", null, 20, null, Collections.nCopies(50, new Turn("x", null, null)));
        assertTrue(message(suite(new Defaults(null, null, null, null, null, null, 20_000), many)).contains("output characters"));
    }

    @Test
    @DisplayName("secretContext: no blank names, no clash with plain context")
    void secretContextRules() {
        var clash = new TestCase("c", Map.of("token", "plain"), null, null, List.of(decided(null)), null, Map.of("token", "fixture-token"));
        assertTrue(message(suite(null, clash)).contains("secretContext.token"));
    }

    @Test
    @DisplayName("secretContext refuses a plaintext value, without echoing it, and accepts vault references and fixture markers")
    void secretContextValues() {
        for (String plain : List.of("sk-live-0123456789abcdef", "Hunter2-plain", "fixture-!bad", "fixtureX9", "${vault:a} and more", "")) {
            var testCase = new TestCase("c", null, null, null, List.of(decided(null)), null, Map.of("token", plain));
            String message = message(suite(null, testCase));
            assertTrue(message.contains("cases[0].secretContext.token"), message);
            assertTrue(message.contains("${vault:...}") && message.contains("fixture"), message);
            if (!plain.isEmpty()) {
                assertFalse(message.contains(plain), "the value is never echoed: " + message);
            }
        }
        for (String accepted : List.of("${vault:crm-test-key}", "${vault:acme/crm-test-key}", "fixture-test-token", "fixture_abc.1")) {
            var testCase = new TestCase("c", null, null, null, List.of(decided(null)), null, Map.of("token", accepted));
            assertDoesNotThrow(() -> AgentTestSuiteValidator.validate(suite(null, testCase)), accepted);
        }
    }

    @Test
    @DisplayName("the new fields round-trip through JSON, and an old suite reads with all of them absent")
    void jsonShape() throws Exception {
        var mapper = new ObjectMapper();
        String json = """
                {"defaults":{"approval":{"decision":"APPROVED"},"maxOutputChars":4000},
                 "cases":[{"name":"c","secretContext":{"token":"fixture-t"},"approval":{"decision":"REJECTED","note":"no"},
                   "turns":[{"input":"create","approval":{"decision":"APPROVED","perCall":{"post_mail":{"decision":"REJECTED"}}},
                             "capture":{"createdId":{"tool":"post_courses","path":"$.body.id"}},
                             "expect":{"approvalRequested":[{"tool":"post_courses","argsSubset":{"seats":{"gte":21}}}]}},
                            {"input":"next","expect":{"noApprovalRequested":true,
                              "toolCalled":[{"tool":"post_sessions","argsSubset":{"courseId":"${createdId}"}}]}}]}]}
                """;
        AgentTestSuite suite = mapper.readValue(json, AgentTestSuite.class);
        AgentTestSuiteValidator.validate(suite);
        assertEquals("APPROVED", suite.effectiveDefaults().approval().decision());
        assertEquals(4000, suite.effectiveDefaults().maxOutputChars());
        assertEquals("REJECTED", suite.cases().getFirst().turns().getFirst().approval().perCall().get("post_mail").decision());
        assertEquals("$.body.id", suite.cases().getFirst().turns().getFirst().capture().get("createdId").path());
        assertEquals(suite, mapper.readValue(mapper.writeValueAsString(suite), AgentTestSuite.class));

        AgentTestSuite old = mapper.readValue("{\"cases\":[{\"turns\":[{\"input\":\"hi\",\"expect\":{\"actionsContain\":[\"greet\"]}}]}]}",
                AgentTestSuite.class);
        var turn = old.cases().getFirst().turns().getFirst();
        assertNull(turn.approval());
        assertNull(turn.capture());
        assertNull(turn.expect().approvalRequested());
        assertNull(old.effectiveDefaults().approval());
        assertEquals(AgentTestSuite.DEFAULT_MAX_OUTPUT_CHARS, old.effectiveDefaults().maxOutputChars());
        assertEquals("{\"cases\":[{\"turns\":[{\"input\":\"hi\",\"expect\":{\"actionsContain\":[\"greet\"]}}]}]}", mapper.writeValueAsString(old),
                "an old suite writes back exactly as it was read");
    }
}
