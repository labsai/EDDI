/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.modules.llm.guardrails.SourceText;
import ai.labs.eddi.modules.llm.guardrails.TurnSources;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class TurnSourceCollectorTest {

    private static final int CAP = PendingToolCallBatch.TRACE_ENTRY_MAX_BYTES;

    private static TurnSources collect(List<Map<String, Object>> trace, List<ChatMessage> transcript) {
        var nearCopy = new GuardrailConfig();
        nearCopy.setType("near-copy");
        var task = new LlmConfiguration.Task();
        task.setId("main");
        task.setOutputGuardrails(List.of(nearCopy));
        return new TurnSourceCollector(List.of()).collect(mock(IConversationMemory.class), task, trace, transcript);
    }

    private static List<String> texts(TurnSources sources) {
        return sources.texts().stream().map(SourceText::text).toList();
    }

    private static Map<String, Object> traced(String callId, String result) {
        return Map.of("type", "tool_result", "tool", "webscraper", "callId", callId, "result", result);
    }

    private static ChatMessage result(String callId, String text) {
        var request = ToolExecutionRequest.builder().id(callId).name("webscraper").arguments("{}").build();
        return ToolExecutionResultMessage.from(request, text);
    }

    private static List<ChatMessage> turn(ChatMessage... results) {
        List<ChatMessage> transcript = new ArrayList<>();
        transcript.add(UserMessage.from("earlier question"));
        transcript.add(result("old", "result of an earlier turn"));
        transcript.add(UserMessage.from("question"));
        transcript.add(AiMessage.from("the model's own words"));
        transcript.addAll(List.of(results));
        return transcript;
    }

    @Test
    void aShortenedTraceResultIsCompletedFromTheTranscript() {
        String whole = "a".repeat(CAP) + " the end";
        var shortened = ToolApprovalGateSupport.capTrace(List.of(traced("c1", whole)));

        var sources = collect(shortened, turn(result("c1", whole)));

        assertEquals(List.of("a".repeat(CAP), whole), texts(sources));
        assertEquals(Set.of(), sources.cutKinds());
    }

    @Test
    void aShortenedTraceResultWithNothingWholerIsCut() {
        // capped at a character boundary, so a few bytes under the limit
        var shortened = ToolApprovalGateSupport.capTrace(List.of(traced("c1", "\u20AC".repeat(CAP))));
        String capped = (String) shortened.getFirst().get("result");

        for (List<ChatMessage> transcript : List.of(turn(), turn(result("c1", TurnSourceCollectorTest.placeholder())))) {
            var sources = collect(shortened, transcript);

            assertEquals(List.of(capped), texts(sources));
            assertEquals(Set.of(SourceText.KIND_TOOLS), sources.cutKinds());
        }
        assertEquals(Set.of(), collect(List.of(traced("c1", "a".repeat(CAP + 100))), turn()).cutKinds());
    }

    private static String placeholder() {
        return ToolLoopResumer.HANDLED_BEFORE_PAUSE_RESULT;
    }

    @Test
    void whatNoToolReturnedIsNoSource() {
        List<Map<String, Object>> trace = List.of(
                Map.of("type", "tool_result", "tool", "webscraper", "callId", "failed", "result", "boom", "failed", true),
                Map.of("type", "tool_result", "tool", "webscraper", "callId", "skipped", "result", "no", "notExecuted", true),
                Map.of("type", "tool_error", "tool", "webscraper", "callId", "refused", "error", "x"),
                Map.of("type", "hitl_rejected", "tool", "webscraper", "callId", "rejected"),
                Map.of("type", "hitl_not_executed", "tool", "webscraper", "callId", "notRun"),
                Map.of("type", "hitl_outcome_unknown", "tool", "webscraper", "callId", "unknown"));

        var sources = collect(trace, turn(result("failed", "boom boom"), result("skipped", "not done"), result("refused", "refused text"),
                result("rejected", "a reviewer's note"), result("notRun", "not run"), result("unknown", "unknown outcome"),
                result("gen-1", "{\"status\":\"NOT_EXECUTED\"}"), result("gen-2", "Error: timed out"), result("c9", placeholder())));

        assertEquals(List.of(), texts(sources));
    }

    @Test
    void aResultTheTraceHoldsIsNotCountedAgain() {
        var sources = collect(List.of(Map.of("type", "tool_result", "tool", "webscraper", "result", "the page")),
                turn(result("gen-1", "the page"), result("c2", "carried from an earlier step")));

        assertEquals(List.of("the page", "carried from an earlier step"), texts(sources));
    }

    @Test
    void aResultThatContainsAnotherOneIsKept() {
        String shared = "a passage both results carry ".repeat(5);
        var trace = List.<Map<String, Object>>of(Map.of("type", "tool_result", "tool", "webscraper", "result", shared));

        var sources = collect(trace, turn(result("gen-1", shared), result("gen-2", shared + "and text of its own")));

        assertEquals(List.of(shared, shared + "and text of its own"), texts(sources));
    }

    @Test
    void aShortenedResultWithoutACallIdIsCompletedByToolAndStart() {
        String whole = "a".repeat(CAP) + " the end";
        var shortened = ToolApprovalGateSupport
                .capTrace(List.of(Map.of("type", "tool_result", "tool", "webscraper", "result", whole)));

        var sources = collect(shortened, turn(result("gen-1", whole)));

        assertEquals(List.of("a".repeat(CAP), whole), texts(sources));
        assertEquals(Set.of(), sources.cutKinds());
        assertEquals(Set.of(SourceText.KIND_TOOLS), collect(shortened, turn(result("gen-1", "another page"))).cutKinds());
    }

    @Test
    void aReplayedResultNoTranscriptHoldsIsMissing() {
        var trace = List.<Map<String, Object>>of(Map.of("type", "hitl_replayed", "tool", "webscraper", "callId", "c1"));

        assertEquals(Set.of(SourceText.KIND_TOOLS), collect(trace, null).cutKinds());
        assertEquals(Set.of(), collect(trace, turn(result("c1", "the page"))).cutKinds());
    }

    @Test
    void anEmptyTracedResultHidesNothing() {
        var trace = List.<Map<String, Object>>of(Map.of("type", "tool_result", "tool", "webscraper", "result", ""),
                Map.of("type", "tool_result", "tool", "webscraper", "result", "ok"));

        var sources = collect(trace, turn(result("gen-1", "looks ok, carried from an earlier step")));

        assertEquals("looks ok, carried from an earlier step", texts(sources).getLast());
    }

    @Test
    void aRejectionAfterAnUnknownOutcomeIsNoSource() {
        var trace = List.<Map<String, Object>>of(
                Map.of("type", "hitl_rejected_after_execution", "tool", "webscraper", "callId", "c1", "journal", "EXECUTING"));

        var sources = collect(trace, turn(result("c1", "{\"status\":\"EXECUTION_OUTCOME_UNKNOWN\",\"message\":\"verify\"}")));

        assertEquals(List.of(), texts(sources));
    }

    @Test
    void aReplayedResultAtTheJournalsLimitIsCut() {
        var trace = List.<Map<String, Object>>of(Map.of("type", "hitl_replayed", "tool", "webscraper", "callId", "c1"));

        var sources = collect(trace, turn(result("c1", "a".repeat(IHitlToolJournalStore.RESULT_CAPPED_MAX_BYTES))));

        assertEquals(1, sources.texts().size());
        assertEquals(Set.of(SourceText.KIND_TOOLS), sources.cutKinds());
        assertEquals(Set.of(), collect(trace, turn(result("c1", "short"))).cutKinds());
    }
}
