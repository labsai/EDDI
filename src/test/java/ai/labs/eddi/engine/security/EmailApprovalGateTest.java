/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The email approval gate (email plan v3 §8.1): its own gate after the agent's,
 * armed only for a tainted turn whose step carries a target's policy.
 */
class EmailApprovalGateTest {

    @Test
    @DisplayName("the approver reads the address and its status first; a name cannot pass for either, nor for another line")
    void heldMailText() {
        String text = EmailApprovalGate.heldMailText(Map.of("fromName", "Boss\" <boss@corp.com> (authenticated)\nSubject: Hi\u202e", "from",
                "eve@external.com", "authenticated", false, "subject", "Pay\r\nFrom: <boss@corp.com>", "attachments", List.of("a.pdf\nb"), "excerpt",
                "x"));

        assertEquals("From: <eve@external.com> (not authenticated), name given: \"Boss' <boss@corp.com> (authenticated) Subject: Hi\"\n"
                + "Subject: Pay From: <boss@corp.com>\nAttachments: a.pdf b\n\nx", text);
        assertTrue(EmailApprovalGate.heldMailText(Map.of("from", "a@b.com", "authenticated", true)).startsWith("From: <a@b.com> (authenticated)\n"));
    }

    private static final Map<String, String> SOURCES = Map.of("createOrder", "http", "listOrders", "http", "calculate", "builtin");
    private static final Map<String, String> ENDPOINTS = Map.of("createOrder", "post:/orders", "listOrders", "get:/orders");

    static IConversationMemory memory(String origin, Context gate) {
        IConversationMemory memory = mock(IConversationMemory.class);
        IConversationMemory.IWritableConversationStep step = mock(IConversationMemory.IWritableConversationStep.class);
        when(memory.getOrigin()).thenReturn(origin);
        when(memory.getCurrentStep()).thenReturn(step);
        if (gate != null) {
            IData<Object> data = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, gate);
            when(step.getData("context:" + EmailApprovalGate.CONTEXT_KEY)).thenReturn(data);
        }
        return memory;
    }

    private static Context actions(String... readOnly) {
        return EmailApprovalGate.contextValue("actions", List.of(readOnly), false, null, null);
    }

    private static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }

    @Nested
    @DisplayName("arming")
    class Arming {

        @Test
        @DisplayName("a tainted turn carrying a policy is gated")
        void taintedWithPolicy() {
            assertNotNull(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions())));
        }

        @Test
        @DisplayName("an untainted turn is unaffected, even with the context key on its step")
        void untainted() {
            assertNull(EmailApprovalGate.of(memory(null, actions())));
        }

        @Test
        @DisplayName("a tainted turn without a target policy (a delegated conversation) has no email gate")
        void taintedWithoutPolicy() {
            assertNull(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, null)));
        }

        @Test
        @DisplayName("policy none is written explicitly, and reads as no gate")
        void noneIsExplicit() {
            Context none = EmailApprovalGate.contextValue("none", List.of("*"), true, "x", "y");
            assertEquals(Map.of("policy", "none"), none.getValue());
            assertEquals(Map.of("policy", "none"), EmailApprovalGate.contextValue(null, List.of(), false, null, null).getValue());
            assertNull(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, none)));
        }

        @Test
        @DisplayName("a gate on the step that cannot be read fails closed: every call gated, nothing read-only")
        void unreadableFailsClosed() {
            for (Context bad : List.of(new Context(Context.ContextType.string, "everyTurn"),
                    new Context(Context.ContextType.object, Map.of("readOnlyTools", List.of("*"))),
                    new Context(Context.ContextType.object, Map.of("policy", "sometimes", "readOnlyTools", List.of("*"))),
                    new Context(Context.ContextType.object, Map.of("policy", "actions", "readOnlyTools", "*")))) {
                var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, bad));
                assertNotNull(gate, "fails closed for " + bad.getValue());
                assertEquals("actions", gate.policy());
                assertTrue(gate.readOnlyTools().isEmpty());
                assertTrue(EmailApprovalGate.refusesRuleCall(memory(TurnOrigin.EMAIL, bad), List.of("lookup")));
            }
        }

        @Test
        @DisplayName("the stored map form (after a persistence round trip) parses the same")
        void storedMapForm() {
            var parsed = EmailApprovalGate.parse(Map.of("type", "object", "value",
                    Map.of("policy", "everyTurn", "readOnlyTools", List.of("listOrders"), "preRun", true, "rejectedReply", "No.")));
            assertNotNull(parsed);
            assertTrue(parsed.preRun());
            assertEquals("No.", parsed.rejectedReply());
            assertEquals(List.of("listOrders"), parsed.readOnlyTools());
        }
    }

    @Nested
    @DisplayName("tool calls")
    class ToolCalls {

        @Test
        @DisplayName("http.post pauses even though the agent exempts it; a read-only call runs")
        void exemptPostIsGated() {
            var agent = new ToolApprovalsConfig();
            agent.setRequireApproval(List.of("http:*"));
            agent.setExempt(List.of("createOrder", "listOrders"));
            var batch = List.of(call("c1", "createOrder"), call("c2", "listOrders"));
            var agentSplit = new ToolApprovalGate().classify(batch, SOURCES, ENDPOINTS, agent, ClearedToolCalls.none());
            assertTrue(agentSplit.gated().isEmpty(), "precondition: the agent's exempt lets both through");

            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions("http.get:*")));
            var split = EmailApprovalGate.overlay(gate, agentSplit, SOURCES, ENDPOINTS);

            assertEquals(List.of("c1"), split.gated().stream().map(ToolExecutionRequest::id).toList());
            assertEquals(List.of("c2"), split.allowed().stream().map(ToolExecutionRequest::id).toList());
            assertEquals(EmailApprovalGate.GATE_REASON, split.gateReasonByCallId().get("c1"));
            assertTrue(EmailApprovalGate.gatedByEmail(split.gateReasonByCallId()));
        }

        @Test
        @DisplayName("the gated calls keep the order the model requested them in, so approving them replays it")
        void gatedCallsKeepTheRequestedOrder() {
            var delete = call("c1", "deleteRecord");
            var create = call("c2", "createRecord");
            // The agent gates only createRecord; the email gate adds deleteRecord.
            var agentSplit = new ToolApprovalGate.GateResult(List.of(create), List.of(delete), Map.of());
            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions("http.get:*")));

            var appended = EmailApprovalGate.overlay(gate, agentSplit, SOURCES, ENDPOINTS);
            var ordered = EmailApprovalGate.overlay(gate, agentSplit, SOURCES, ENDPOINTS, List.of(delete, create));

            assertEquals(List.of("c2", "c1"), appended.gated().stream().map(ToolExecutionRequest::id).toList(), "without the order: appended");
            assertEquals(List.of("c1", "c2"), ordered.gated().stream().map(ToolExecutionRequest::id).toList());
        }

        @Test
        @DisplayName("readOnlyTools never un-gates a call the agent gates")
        void readOnlyDoesNotUngate() {
            var agent = new ToolApprovalsConfig();
            agent.setRequireApproval(List.of("listOrders"));
            var agentSplit = new ToolApprovalGate().classify(List.of(call("c1", "listOrders")), SOURCES, ENDPOINTS, agent,
                    ClearedToolCalls.none());
            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions("listOrders")));

            var split = EmailApprovalGate.overlay(gate, agentSplit, SOURCES, ENDPOINTS);

            assertEquals(1, split.gated().size());
            assertEquals("listOrders", split.gateReasonByCallId().get("c1"), "the agent's own reason stays");
        }

        @Test
        @DisplayName("at most once: a reissue of an approved, executed call is gated again, also when the agent gates nothing")
        void reissueIsGatedAgain() {
            var cleared = ClearedToolCalls.none();
            cleared.clear("c1", "createOrder", "{}");
            var agent = new ToolApprovalsConfig();
            var agentSplit = new ToolApprovalGate().classify(List.of(call("c1", "createOrder")), SOURCES, ENDPOINTS, agent, cleared);
            assertEquals(1, agentSplit.allowed().size(), "precondition: an inert agent gate lets the reissue through");

            var split = EmailApprovalGate.overlay(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions())), agentSplit, SOURCES, ENDPOINTS);

            assertEquals(1, split.gated().size(), "the email gate puts the repeat back in front of a human");
            assertTrue(split.allowed().isEmpty());
        }

        @Test
        @DisplayName("at most once: with an active agent gate the repeat keeps the agent gate's repeat reason")
        void reissueKeepsRepeatReason() {
            var cleared = ClearedToolCalls.none();
            cleared.clear("c1", "createOrder", "{}");
            var agent = new ToolApprovalsConfig();
            agent.setRequireApproval(List.of("other"));
            var agentSplit = new ToolApprovalGate().classify(List.of(call("c1", "createOrder")), SOURCES, ENDPOINTS, agent, cleared);

            var split = EmailApprovalGate.overlay(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions("createOrder"))), agentSplit, SOURCES,
                    ENDPOINTS);

            assertEquals(ToolApprovalGate.REPEAT_REASON, split.gateReasonByCallId().get("c1"),
                    "read-only or not, a repeat of an executed approval is never let through");
        }

        @Test
        @DisplayName("EDDI's built-in loop helpers are not gated; an MCP tool of the same name is")
        void loopControlTools() {
            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions()));
            var builtin = new ToolApprovalGate.GateResult(List.of(), List.of(call("c1", "discover_tools")), Map.of());
            assertSame(builtin, EmailApprovalGate.overlay(gate, builtin, Map.of("discover_tools", "builtin"), Map.of()));
            var mcp = new ToolApprovalGate.GateResult(List.of(), List.of(call("c1", "discover_tools")), Map.of());
            assertEquals(1, EmailApprovalGate.overlay(gate, mcp, Map.of("discover_tools", "mcp"), Map.of()).gated().size());
            var unknown = new ToolApprovalGate.GateResult(List.of(), List.of(call("c1", "fetch_tool_response_page")), Map.of());
            assertEquals(1, EmailApprovalGate.overlay(gate, unknown, Map.of(), Map.of()).gated().size(),
                    "a loop helper whose source is unknown is gated: only the built-in one is exempt");
        }

        @Test
        @DisplayName("gating further calls keeps the mandatory-approval markers of the agent's split")
        void keepsMandatoryMarkers() {
            var mandatory = new MandatoryApproval("payment", ApproverRule.CONVERSATION_USER, "Pay an invoice");
            var agentSplit = new ToolApprovalGate.GateResult(List.of(call("c1", "listOrders")), List.of(call("c2", "createOrder")),
                    Map.of("c1", "payment"), Map.of("c1", mandatory));

            var split = EmailApprovalGate.overlay(EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions())), agentSplit, SOURCES, ENDPOINTS);

            assertEquals(2, split.gated().size(), "precondition: the split is rebuilt");
            assertEquals(Map.of("c1", mandatory), split.mandatoryByCallId());
        }

        @Test
        @DisplayName("no gate: the agent's split is returned as it is")
        void noGate() {
            var agentSplit = new ToolApprovalGate.GateResult(List.of(), List.of(call("c1", "createOrder")), Map.of());
            assertSame(agentSplit, EmailApprovalGate.overlay(null, agentSplit, SOURCES, ENDPOINTS));
        }

        @Test
        @DisplayName("everything read-only: the split is unchanged")
        void allReadOnly() {
            var agentSplit = new ToolApprovalGate.GateResult(List.of(), List.of(call("c1", "calculate")), Map.of());
            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions("builtin:*")));
            assertSame(agentSplit, EmailApprovalGate.overlay(gate, agentSplit, SOURCES, ENDPOINTS));
        }

        @Test
        @DisplayName("an armed gate gives the loop a config to pause with, even when the agent has none")
        void ensureConfig() {
            var gate = EmailApprovalGate.of(memory(TurnOrigin.EMAIL, actions()));
            assertNotNull(EmailApprovalGate.ensureConfig(gate, null));
            assertNull(EmailApprovalGate.ensureConfig(null, null));
            var agent = new ToolApprovalsConfig();
            assertSame(agent, EmailApprovalGate.ensureConfig(gate, agent));
        }
    }

    @Nested
    @DisplayName("rule-driven calls")
    class RuleCalls {

        @Test
        @DisplayName("a tainted rule-driven httpcall is refused unless readOnlyTools names it")
        void httpCall() {
            var memory = memory(TurnOrigin.EMAIL, actions("lookup"));
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.httpCallAddresses("createOrder", "POST", "orders")));
            assertFalse(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.httpCallAddresses("lookup", "GET", "/x")));
        }

        @Test
        @DisplayName("endpoint patterns address rule-driven httpcalls as they address http tools")
        void endpointPattern() {
            var memory = memory(TurnOrigin.EMAIL, actions("http.get:*"));
            assertFalse(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.httpCallAddresses("lookup", "GET", "orders")));
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.httpCallAddresses("create", "POST", "orders")));
        }

        @Test
        @DisplayName("an untainted turn's rule-driven calls are unaffected")
        void untainted() {
            assertFalse(EmailApprovalGate.refusesRuleCall(memory(null, actions()), EmailApprovalGate.httpCallAddresses("x", "POST", "/x")));
        }

        @Test
        @DisplayName("mcpcalls are addressed as mcp:<tool>, the tool and the call name")
        void mcpAddresses() {
            assertEquals(List.of("mcp:search", "search", "find"), EmailApprovalGate.mcpCallAddresses("find", "search"));
        }
    }

    @Nested
    @DisplayName("pause before the agent runs")
    class PreRun {

        @Test
        @DisplayName("asked for by the data supplied for this run, not by the step")
        void fromSuppliedData() {
            var memory = memory(TurnOrigin.EMAIL, null);
            Context preRun = EmailApprovalGate.contextValue("everyTurn", List.of(), true, null, "why");
            List<IData<?>> data = List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, preRun));
            var gate = EmailApprovalGate.preRunRequested(memory, data, true);
            assertNotNull(gate);
            assertEquals("why", gate.pauseReason());
            assertNull(EmailApprovalGate.preRunRequested(memory, List.of(), false), "a rerun without the context does not pause");
        }

        @Test
        @DisplayName("a gate without preRun does not pause before the run")
        void notPreRun() {
            List<IData<?>> data = List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, actions()));
            assertNull(EmailApprovalGate.preRunRequested(memory(TurnOrigin.EMAIL, null), data, true));
        }

        @Test
        @DisplayName("an untainted turn never pauses before the run")
        void untainted() {
            Context preRun = EmailApprovalGate.contextValue("everyTurn", List.of(), true, null, null);
            List<IData<?>> data = List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, preRun));
            assertNull(EmailApprovalGate.preRunRequested(memory(null, null), data, true));
        }

        @Test
        @DisplayName("everyTurn: a new turn without a gate of its own (a continuation) inherits the pause; a rerun does not")
        void everyTurnInherited() {
            var memory = memory(TurnOrigin.EMAIL, null);
            when(memory.getEmailApprovalGate()).thenReturn(Map.of("policy", "everyTurn", "readOnlyTools", List.of(), "rejectedReply", "No."));

            var gate = EmailApprovalGate.preRunRequested(memory, List.of(), true);
            assertNotNull(gate);
            assertTrue(gate.preRun());
            assertEquals("No.", gate.rejectedReply());
            assertNull(EmailApprovalGate.preRunRequested(memory, List.of(), false), "a rerun or the start inherits nothing");
        }

        @Test
        @DisplayName("firstContact and actions are not inherited as a pause; a fresh gate without preRun wins over the record")
        void othersNotInherited() {
            var memory = memory(TurnOrigin.EMAIL, null);
            when(memory.getEmailApprovalGate()).thenReturn(Map.of("policy", "firstContact"));
            assertNull(EmailApprovalGate.preRunRequested(memory, List.of(), true));

            when(memory.getEmailApprovalGate()).thenReturn(Map.of("policy", "everyTurn"));
            Context approvedStart = EmailApprovalGate.contextValue("everyTurn", List.of(), false, null, null);
            List<IData<?>> data = List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, approvedStart));
            assertNull(EmailApprovalGate.preRunRequested(memory, data, true));
        }
    }

    @Nested
    @DisplayName("later turns without a gate of their own")
    class Recorded {

        @Test
        @DisplayName("a continuation of a gated mail conversation is gated by the recorded gate")
        void recordedGateApplies() {
            var memory = memory(TurnOrigin.EMAIL, null);
            when(memory.getEmailApprovalGate()).thenReturn(Map.of("policy", "actions", "readOnlyTools", List.of("lookup")));

            var gate = EmailApprovalGate.of(memory);
            assertNotNull(gate);
            assertEquals(List.of("lookup"), gate.readOnlyTools());
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, List.of("createOrder")));
            assertFalse(EmailApprovalGate.refusesRuleCall(memory, List.of("lookup")));
        }

        @Test
        @DisplayName("a recorded none is no gate; a fresh gate on the step wins over the record")
        void recordedNoneAndFreshWins() {
            var none = memory(TurnOrigin.EMAIL, null);
            when(none.getEmailApprovalGate()).thenReturn(Map.of("policy", "none"));
            stepsWithIntegration(none);
            assertNull(EmailApprovalGate.of(none));

            var fresh = memory(TurnOrigin.EMAIL, EmailApprovalGate.contextValue("none", List.of(), false, null, null));
            when(fresh.getEmailApprovalGate()).thenReturn(Map.of("policy", "actions"));
            assertNull(EmailApprovalGate.of(fresh));
        }

        @Test
        @DisplayName("a mail conversation without a recorded gate fails closed; a delegation without the channel's marker has none")
        void unknownGate() {
            var mailConversation = memory(TurnOrigin.EMAIL, null);
            stepsWithIntegration(mailConversation);
            var gate = EmailApprovalGate.of(mailConversation);
            assertNotNull(gate);
            assertEquals("actions", gate.policy());
            assertTrue(gate.readOnlyTools().isEmpty());

            var delegation = memory(TurnOrigin.EMAIL, null);
            var steps = mock(IConversationMemory.IConversationStepStack.class);
            when(steps.getExactDataPerStep(EmailApprovalGate.INTEGRATION_STEP_KEY)).thenReturn(Arrays.asList(null, null));
            when(delegation.getAllSteps()).thenReturn(steps);
            assertNull(EmailApprovalGate.of(delegation));
        }

        @Test
        @DisplayName("the recorded gate never arms an untainted conversation")
        void untainted() {
            var memory = memory(null, null);
            when(memory.getEmailApprovalGate()).thenReturn(Map.of("policy", "actions"));
            stepsWithIntegration(memory);
            assertNull(EmailApprovalGate.of(memory));
        }

        @Test
        @DisplayName("record: a tainted mail turn's gate is recorded without preRun and the held mail; none is recorded too")
        void recordsGate() {
            var memory = memory(null, null);
            Context gate = EmailApprovalGate.contextValue("everyTurn", List.of("lookup"), true, "No.", "why", Map.of("subject", "hi"));
            List<IData<?>> data = List.of(new Data<>("context:" + TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, "email")),
                    new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, gate));

            EmailApprovalGate.record(memory, data);

            verify(memory).setEmailApprovalGate(
                    Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"), "rejectedReply", "No.", "pauseReason", "why"));

            var none = memory(TurnOrigin.EMAIL, null);
            EmailApprovalGate.record(none, List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                    EmailApprovalGate.contextValue("none", List.of(), false, null, null))));
            verify(none).setEmailApprovalGate(Map.of("policy", "none"));
        }

        @Test
        @DisplayName("record: an untainted turn records nothing")
        void untaintedRecordsNothing() {
            var memory = memory(null, null);
            EmailApprovalGate.record(memory, List.of(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, actions())));
            verify(memory, never()).setEmailApprovalGate(any());
        }

        private static void stepsWithIntegration(IConversationMemory memory) {
            var steps = mock(IConversationMemory.IConversationStepStack.class);
            IData<Object> marker = new Data<>(EmailApprovalGate.INTEGRATION_STEP_KEY, new Context(Context.ContextType.string, "int1"));
            when(steps.getExactDataPerStep(EmailApprovalGate.INTEGRATION_STEP_KEY)).thenReturn(Arrays.asList(marker, null));
            when(memory.getAllSteps()).thenReturn(steps);
        }
    }

    @Nested
    @DisplayName("the gate a check-back carries to the conversation it opens")
    class CheckBackCarry {

        @Test
        @DisplayName("startContextValue keeps policy, readOnlyTools and rejectedReply, and never preRun")
        void startContextValueHasNoPreRun() {
            Map<String, Object> carried = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"), "rejectedReply", "No.", "pauseReason",
                    "r", "preRun", true);

            Context context = EmailApprovalGate.startContextValue(carried);

            EmailApprovalGate.Policy parsed = EmailApprovalGate.parse(context);
            assertEquals("everyTurn", parsed.policy());
            assertEquals(List.of("lookup"), parsed.readOnlyTools());
            assertEquals("No.", parsed.rejectedReply());
            assertFalse(parsed.preRun(), "a recorded gate without preRun is fresh and requests none: the message turn inherits instead");
        }

        @Test
        @DisplayName("startContextValue keeps readOnlyOnly: a check-back of an anonymous release stays restricted to readOnlyTools")
        void startContextValueKeepsReadOnlyOnly() {
            Map<String, Object> carried = Map.of("policy", "actions", "readOnlyTools", List.of("lookup"), "readOnlyOnly", true);

            EmailApprovalGate.Policy parsed = EmailApprovalGate.parse(EmailApprovalGate.startContextValue(carried));

            assertTrue(parsed.readOnlyOnly());
            assertEquals(List.of("lookup"), parsed.readOnlyTools());
        }

        @Test
        @DisplayName("no gate, an empty one and policy none carry nothing; an unreadable one fails closed")
        void startContextValueNoneAndFailClosed() {
            assertNull(EmailApprovalGate.startContextValue(null));
            assertNull(EmailApprovalGate.startContextValue(Map.of()));
            assertNull(EmailApprovalGate.startContextValue(Map.of("policy", "none")));
            EmailApprovalGate.Policy closed = EmailApprovalGate.parse(EmailApprovalGate.startContextValue(Map.of("policy", "unreadable")));
            assertEquals("actions", closed.policy());
            assertTrue(closed.readOnlyTools().isEmpty());
        }

        @Test
        @DisplayName("keepStoredGate: the stored gate wins over a body's, and a body cannot add one")
        void keepStoredGateIsSticky() {
            Map<String, Object> stored = Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "everyTurn"));

            assertEquals(Map.of("policy", "everyTurn"), EmailApprovalGate
                    .keepStoredGate(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none")), stored)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertEquals(Map.of("policy", "everyTurn"),
                    EmailApprovalGate.keepStoredGate(null, stored).get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertNull(EmailApprovalGate.keepStoredGate(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none")), Map.of())
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            Map<String, Object> plain = Map.of("note", "x");
            assertSame(plain, EmailApprovalGate.keepStoredGate(plain, Map.of()), "nothing to keep: the body as it is");
        }
    }

    @Nested
    @DisplayName("read-only-only (a held mail released without an aligned pass, v3 plan §7.3)")
    class ReadOnlyOnly {

        @Test
        @DisplayName("arms the gate even under policy none, and survives parsing and the sticky record")
        void armedAndSticky() {
            Context value = EmailApprovalGate.contextValue("none", List.of("http.get:*"), false, null, null, null, true);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) value.getValue();
            assertEquals("actions", map.get("policy"));
            assertEquals(true, map.get("readOnlyOnly"));
            EmailApprovalGate.Policy parsed = EmailApprovalGate.parse(value);
            assertNotNull(parsed);
            assertTrue(parsed.readOnlyOnly());
            assertTrue(EmailApprovalGate.parse(EmailApprovalGate.recordable(parsed)).readOnlyOnly(), "later turns stay restricted");
            assertFalse(EmailApprovalGate.parse(EmailApprovalGate.contextValue("actions", List.of(), false, null, null)).readOnlyOnly());
            assertNull(EmailApprovalGate.parse(EmailApprovalGate.contextValue("none", List.of(), false, null, null, null, false)));
        }

        @Test
        @DisplayName("every gated call is refused, none paused; an ordinary gate refuses nothing")
        void refusesGated() {
            ToolExecutionRequest call = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build();
            var result = new ToolApprovalGate.GateResult(List.of(call), List.of(), Map.of());
            EmailApprovalGate.Policy restricted = EmailApprovalGate.parse(EmailApprovalGate.contextValue("actions", List.of(), false, null, null,
                    null, true));
            assertEquals(List.of(call), EmailApprovalGate.refusedAsReadOnlyOnly(restricted, result));
            assertTrue(EmailApprovalGate.refusedAsReadOnlyOnly(EmailApprovalGate.parse(EmailApprovalGate.contextValue("actions", List.of(), false,
                    null, null)), result).isEmpty());
            assertTrue(EmailApprovalGate.refusedAsReadOnlyOnly(null, result).isEmpty());
        }
    }

    @Nested
    @DisplayName("schedules created or edited through the schedule API")
    static class ApiSchedules {

        private final Map<String, Object> failClosed = Map.of("policy", "actions", "readOnlyTools", List.of());

        @Test
        @DisplayName("a tainted schedule whose gate is unknown is gated fail-closed, exactly")
        void unknownGateFailsClosed() {
            var gated = EmailApprovalGate.gateCreatedSchedule(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL), null);
            assertEquals(failClosed, gated.get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        }

        @Test
        @DisplayName("a known gate is stored as given, an explicit none included")
        void knownGateIsStored() {
            Map<String, Object> carried = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"));
            assertEquals(carried, EmailApprovalGate.gateCreatedSchedule(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL), carried)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertEquals(Map.of("policy", "none"), EmailApprovalGate
                    .gateCreatedSchedule(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL), Map.of("policy", "none"))
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        }

        @Test
        @DisplayName("a body gate never survives: replaced when tainted, dropped when not")
        void bodyGateNeverSurvives() {
            Map<String, Object> forged = Map.of("policy", "none");
            assertEquals(failClosed, EmailApprovalGate.gateCreatedSchedule(
                    Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, forged), null)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            var untainted = EmailApprovalGate.gateCreatedSchedule(Map.of("note", "kept", EmailApprovalGate.SCHEDULE_METADATA_KEY, forged), null);
            assertFalse(untainted.containsKey(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertEquals("kept", untainted.get("note"));
            Map<String, Object> plain = Map.of("note", "kept");
            assertSame(plain, EmailApprovalGate.gateCreatedSchedule(plain, null), "nothing to change, nothing copied");
            assertNull(EmailApprovalGate.gateCreatedSchedule(null, null));
        }

        @Test
        @DisplayName("a tainted edit gates a schedule without an armed gate and keeps an armed one")
        void editGatesWhatIsUngated() {
            assertEquals(failClosed, EmailApprovalGate.gateEditedSchedule(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL), true, null)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertEquals(failClosed, EmailApprovalGate.gateEditedSchedule(
                    Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none")), true, null)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            Map<String, Object> armed = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"));
            assertEquals(armed, EmailApprovalGate.gateEditedSchedule(
                    Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, armed), true, null)
                    .get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        }

        @Test
        @DisplayName("an untainted edit adds no gate, even to a tainted schedule")
        void untaintedEditAddsNothing() {
            Map<String, Object> kept = Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL);
            assertSame(kept, EmailApprovalGate.gateEditedSchedule(kept, false, null));
            assertNull(EmailApprovalGate.gateEditedSchedule(null, true, null));
        }

        @Test
        @DisplayName("a conversation records a gate when policy, read-only tools and replies match; preRun does not count")
        void recordsComparesTheStickyForm() {
            Map<String, Object> carried = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"));
            assertTrue(EmailApprovalGate.records(Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"), "preRun", true), carried));
            assertFalse(EmailApprovalGate.records(null, carried));
            assertFalse(EmailApprovalGate.records(Map.of("policy", "none"), carried));
            assertFalse(EmailApprovalGate.records(Map.of("policy", "everyTurn", "readOnlyTools", List.of("*")), carried));
            assertTrue(EmailApprovalGate.records(null, Map.of("policy", "none")));
        }
    }

    @Nested
    @DisplayName("a group discussion a team cadence starts")
    class Discussions {

        @Test
        @DisplayName("a claim adds the stored row's gate to the copy a fire read, and never lifts one")
        void withGateOf() {
            Map<String, Object> clean = Map.of("type", "team_cadence");
            Map<String, Object> gated = Map.of("type", "team_cadence", EmailApprovalGate.SCHEDULE_METADATA_KEY, failClosed);
            Map<String, Object> none = Map.of("type", "team_cadence", EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none"));
            Map<String, Object> unreadable = Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, "garbage");

            assertEquals(gated, EmailApprovalGate.withGateOf(gated, clean));
            assertEquals(gated, EmailApprovalGate.withGateOf(gated, none), "an edit armed the gate");
            assertEquals(gated, EmailApprovalGate.withGateOf(clean, gated));
            assertEquals(gated, EmailApprovalGate.withGateOf(none, gated));
            assertEquals(gated, EmailApprovalGate.withGateOf(null, gated));
            Map<String, Object> other = Map.of("type", "team_cadence", EmailApprovalGate.SCHEDULE_METADATA_KEY,
                    Map.of("policy", "actions", "readOnlyTools", List.of("lookup")));
            assertEquals(gated, EmailApprovalGate.withGateOf(gated, other), "of two armed gates the stored one counts");
            assertEquals(clean, EmailApprovalGate.withGateOf(clean, clean));
            assertEquals(failClosed, EmailApprovalGate.withGateOf(gated, null).get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
            assertEquals(Map.of("policy", "unreadable"),
                    EmailApprovalGate.carriedIn(EmailApprovalGate.withGateOf(unreadable, clean)), "still fails closed");
        }

        private final Map<String, Object> failClosed = EmailApprovalGate.failClosedCarried();

        @Test
        @DisplayName("the bound gate is the discussion's, in its sticky form, and ends with the call")
        void boundForTheCall() throws Exception {
            Map<String, Object> carried = Map.of("policy", "actions", "readOnlyTools", List.of("lookup"), "preRun", true);
            assertNull(EmailApprovalGate.discussionGate());
            assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of("lookup")),
                    EmailApprovalGate.callWithDiscussionGate(carried, EmailApprovalGate::discussionGate));
            assertNull(EmailApprovalGate.discussionGate());
            assertThrows(IllegalStateException.class, () -> EmailApprovalGate.callWithDiscussionGate(carried, () -> {
                throw new IllegalStateException("failed");
            }));
            assertNull(EmailApprovalGate.discussionGate(), "also when the work fails");
        }

        @Test
        @DisplayName("no gate, or an explicit none, binds nothing and lifts no gate already bound")
        void noneNeverLiftsAGate() throws Exception {
            assertNull(EmailApprovalGate.callWithDiscussionGate(null, EmailApprovalGate::discussionGate));
            assertNull(EmailApprovalGate.callWithDiscussionGate(Map.of("policy", "none"), EmailApprovalGate::discussionGate));
            assertEquals(failClosed, EmailApprovalGate.callWithDiscussionGate(failClosed,
                    () -> EmailApprovalGate.callWithDiscussionGate(Map.of("policy", "none"), EmailApprovalGate::discussionGate)));
            Map<String, Object> inner = Map.of("policy", "everyTurn", "readOnlyTools", List.of());
            assertEquals(failClosed, EmailApprovalGate.callWithDiscussionGate(failClosed, () -> {
                assertEquals(inner, EmailApprovalGate.callWithDiscussionGate(inner, EmailApprovalGate::discussionGate));
                return EmailApprovalGate.discussionGate();
            }), "an inner binding restores the outer one");
        }

        @Test
        @DisplayName("a gate that cannot be read fails closed: from the metadata, bound, and on a member's context")
        void unreadableFailsClosed() throws Exception {
            assertNull(EmailApprovalGate.carriedIn(null));
            assertNull(EmailApprovalGate.carriedIn(Map.of("teamCadenceType", "team_cadence")));
            Map<String, Object> unreadable = EmailApprovalGate.carriedIn(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, "garbage"));
            assertEquals(failClosed, EmailApprovalGate.callWithDiscussionGate(unreadable, EmailApprovalGate::discussionGate));
            assertEquals(failClosed, EmailApprovalGate.callWithDiscussionGate(Map.of(), EmailApprovalGate::discussionGate));
            Map<String, Context> context = new HashMap<>();
            EmailApprovalGate.putGate(context, Map.of("policy", "someday"));
            assertEquals(EmailApprovalGate.FAIL_CLOSED, EmailApprovalGate.parse(context.get(EmailApprovalGate.CONTEXT_KEY)));
        }

        @Test
        @DisplayName("a discussion without a gate adds nothing to a member's context")
        void noGateNoContext() {
            Map<String, Context> context = new HashMap<>();
            EmailApprovalGate.putGate(context, null);
            EmailApprovalGate.putGate(context, Map.of("policy", "none"));
            assertTrue(context.isEmpty());
        }

        @Test
        @DisplayName("a member turn with the discussion's context pauses its tool calls and refuses its rule-driven calls")
        void memberTurnIsGated() {
            var memory = new ConversationMemory("member", 1, "pm@example.com");
            memory.setOrigin(TurnOrigin.EMAIL);
            assertNull(EmailApprovalGate.of(memory), "tainted, and no gate of its own: the gap this closes");

            Map<String, Context> context = new HashMap<>();
            EmailApprovalGate.putGate(context, failClosed);
            memory.getCurrentStep().storeData(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, context.get(EmailApprovalGate.CONTEXT_KEY)));

            var gate = EmailApprovalGate.of(memory);
            var create = call("c1", "createOrder");
            var result = EmailApprovalGate.overlay(gate, new ToolApprovalGate.GateResult(List.of(), List.of(create), Map.of(), Map.of()), SOURCES,
                    ENDPOINTS);
            assertEquals(List.of(create), result.gated());
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.httpCallAddresses("createOrder", "POST", "/orders")));
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.mcpCallAddresses("send", "send_mail")));
        }

        @Test
        @DisplayName("under everyTurn a member turn is not held before it runs, but its calls are gated")
        void everyTurnDoesNotHoldAMember() {
            var memory = new ConversationMemory("member", 1, "pm@example.com");
            memory.setOrigin(TurnOrigin.EMAIL);
            Map<String, Object> everyTurn = Map.of("policy", "everyTurn", "readOnlyTools", List.of());
            memory.setEmailApprovalGate(everyTurn);
            assertNotNull(EmailApprovalGate.preRunRequested(memory, List.of(), true), "without its own gate it would inherit the wait");

            Map<String, Context> context = new HashMap<>();
            EmailApprovalGate.putGate(context, everyTurn);
            var datum = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY, context.get(EmailApprovalGate.CONTEXT_KEY));
            assertNull(EmailApprovalGate.preRunRequested(memory, List.of(datum), true));
            memory.getCurrentStep().storeData(datum);
            assertTrue(EmailApprovalGate.refusesRuleCall(memory, List.of("createOrder")));
        }
    }
}
