/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.MockResponse;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.PropertyExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolCallExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolMock;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.engine.agenttests.ScriptedEngine.Step;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.model.ConversationState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * A suite written before the HITL fields existed runs exactly as it did: the
 * golden below is the run record the runner produced for it before those fields
 * were added (wall-clock durations zeroed). Every field and verdict is pinned.
 * The one additive field is {@code toolCallDetails}, which a turn that called a
 * tool now carries — the test removes it and compares the rest byte for byte.
 */
@DisplayName("AgentTestRunner — a suite without the new fields runs unchanged")
class AgentTestRunnerCompatibilityTest {

    private static final String RUN_ID = "0123456789abcdef01234567";
    private static final String AGENT_ID = "abcdefabcdefabcdefabcdef";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Function<String, Step> AGENT = input -> switch (input) {
        case "hello" -> Step.of(List.of("greet", "ask_city"), "Hi! Which city?");
        case "Vienna" -> Step.of(List.of("store_city", "confirm"), "Vienna it is - 3 rooms free.").withProperties(Map.of("city", "Vienna"))
                .costing(0.01);
        case "book" -> Step.of(List.of("book"), "Booked.");
        case "approve me" -> Step.of(List.of("request_approval"), "Waiting for a human.").ending(ConversationState.AWAITING_HUMAN);
        default -> Step.of(List.of("fallback"), "Sorry?");
    };

    /**
     * The run record of {@link #oldSuite()}, recorded on the code before the HITL
     * fields existed.
     */
    static String golden() throws Exception {
        try (var in = AgentTestRunnerCompatibilityTest.class.getResourceAsStream("/agenttests/old-suite-run.golden.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    static AgentTestSuite oldSuite() {
        var happy = new TestCase("happy path", Map.of("language", "en"), null, null,
                List.of(new Turn("hello", null, new Expectation(List.of("greet"), null, null, null, null, null, null, null, null, null)),
                        new Turn("Vienna", null, new Expectation(List.of("store_city"), null,
                                Map.of("city", new PropertyExpectation("Vienna", null, null, null)), null, "(?i)3 rooms", null, null, 0, 0.5,
                                "READY"))));
        var tools = new TestCase("tools", null, null, null,
                List.of(new Turn("book", null, new Expectation(null, null, null, "Booked", null,
                        List.of(new ToolCallExpectation("createBooking", null)), List.of("cancelBooking"), 2, null, null))));
        var wrong = new TestCase("wrong", null, 2, 0.5,
                List.of(new Turn("hello", null, new Expectation(null, List.of("greet"), null, "Bye", null, null, null, null, null, null))));
        var paused = new TestCase("paused", null, null, null, List.of(
                new Turn("approve me", null, new Expectation(null, null, null, null, null, null, null, null, null, "AWAITING_HUMAN")),
                new Turn("hello", null, null)));
        var unmocked = new TestCase("unmocked", null, null, null, List.of(new Turn("search", null, null)));
        return new AgentTestSuite("compat", null, null, null,
                List.of(new ToolMock("createBooking", null, new MockResponse(201, Map.of("id", "b-1")))),
                List.of(happy, tools, wrong, paused, unmocked));
    }

    static AgentTestRun runOldSuite() throws Exception {
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"), AGENT);
        engine.toolCallsByInput.put("book", List.of("createBooking"));
        engine.toolCallsByInput.put("search", List.of("searchRooms"));
        var runner = new AgentTestRunner(engine.service, mock(IAgentTestRunStore.class), mock(ConversationPurgeService.class),
                mock(AuditLedgerService.class), new SimpleMeterRegistry(), 1, 50);
        var started = new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 3, "compat", AGENT_ID, 7, AgentTestRun.Status.RUNNING, "alice", 1L,
                null, null, null, null, null, null, null, null, null, null, false, null, null, null);
        return runner.run(started, oldSuite());
    }

    /** The record as JSON, wall-clock fields zeroed. */
    static String normalized(AgentTestRun run, boolean dropAdditive) {
        JsonNode tree = MAPPER.valueToTree(run);
        normalize(tree, dropAdditive);
        return tree.toString();
    }

    private static void normalize(JsonNode node, boolean dropAdditive) {
        if (node instanceof ObjectNode object) {
            for (String field : List.of("durationMs", "finishedAt", "heartbeatAt")) {
                if (object.has(field)) {
                    object.put(field, 0);
                }
            }
            if (dropAdditive) {
                object.remove("toolCallDetails");
            }
            object.forEach(child -> normalize(child, dropAdditive));
        } else if (node != null && node.isArray()) {
            node.forEach(child -> normalize(child, dropAdditive));
        }
    }

    @Test
    @DisplayName("the run record of an old suite equals the golden recorded before the HITL fields existed")
    void oldSuiteRunsUnchanged() throws Exception {
        AgentTestRun run = runOldSuite();
        assertEquals(golden(), normalized(run, true));
        // The additive field: the turn that called a tool lists the call with its
        // arguments; no other turn carries anything new.
        var toolTurn = run.cases().get(1).attempts().getFirst().turns().getFirst();
        assertEquals("createBooking", toolTurn.toolCallDetails().getFirst().tool());
        assertEquals("{}", toolTurn.toolCallDetails().getFirst().arguments());
        assertEquals("MOCKED", toolTurn.toolCallDetails().getFirst().outcome());
        var pausedTurn = run.cases().get(3).attempts().getFirst().turns().getFirst();
        assertNull(pausedTurn.approvals(), "a pause the suite decides nothing about records nothing new");
        assertNull(pausedTurn.captured());
    }

    @Test
    @DisplayName("an old suite never resumes a pause")
    void oldSuiteNeverResumes() throws Exception {
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"), AGENT);
        var runner = new AgentTestRunner(engine.service, mock(IAgentTestRunStore.class), mock(ConversationPurgeService.class),
                mock(AuditLedgerService.class), new SimpleMeterRegistry(), 1, 50);
        var started = new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 3, "compat", AGENT_ID, 7, AgentTestRun.Status.RUNNING, "alice", 1L,
                null, null, null, null, null, null, null, null, null, null, false, null, null, null);
        runner.run(started, new AgentTestSuite("s", null, null, null, null, List.of(oldSuite().cases().get(3))));
        verify(engine.service, never()).resumeConversation(anyString(), any(), any(), any(), any(), any());
        verify(engine.service, never()).resumeConversation(anyString(), any(), any());
    }
}
