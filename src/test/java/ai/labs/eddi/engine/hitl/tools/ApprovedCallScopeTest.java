/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovedCallScopeTest {

    private static final String AGENT = "68f1c0ffee0000000000a9e7";
    private static final String OWN_WRITE = "http://x/agentstore/agents/" + AGENT + "/updateResourceUri";

    @Test
    void checksOnlyInsideAnApprovedExecution() {
        assertDoesNotThrow(() -> ApprovedCallScope.checkOutgoing("PUT", OWN_WRITE, null));
        assertThrows(IllegalArgumentException.class, () -> ApprovedCallScope.run(AGENT, () -> {
            ApprovedCallScope.checkOutgoing("PUT", OWN_WRITE, null);
            return null;
        }));
        assertFalse(ApprovedCallScope.isActive(), "the binding is removed afterwards");
    }

    /**
     * The approval of conversation A's call is stated only on A's own tool calls: a
     * conversation that call runs inline runs its tool calls on the same thread.
     */
    @Test
    void approvesOnlyTheToolCallsOfTheApprovedConversation() {
        var protection = SelfUngatingGuard.Protection.ofAgent(AGENT);
        assertFalse(ApprovedCallScope.approvesHere(), "nothing approved");
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a", ApprovedCallScope::approvesHere)));
        assertFalse(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a",
                () -> ApprovedCallScope.inConversation("conv-b", ApprovedCallScope::approvesHere))), "a nested conversation's tool call");
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a", () -> {
            ApprovedCallScope.inConversation("conv-b", () -> null);
            return ApprovedCallScope.approvesHere();
        })), "restored after the nested call");
        assertFalse(ApprovedCallScope.run(protection, "conv-a", ApprovedCallScope::approvesHere), "no tool call bound");
        assertFalse(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation(null, ApprovedCallScope::approvesHere)));
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-b", ApprovedCallScope::isActive)),
                "isActive still restricts there");
    }

    /**
     * A conversation an approved call of A runs inline binds itself for its whole
     * turn: its requests that are not tool calls (a pipeline httpcall) do not state
     * A's approval, and A's own call states it again once that turn returns.
     */
    @Test
    void aNestedTurnDoesNotStateTheOuterApproval() {
        var protection = SelfUngatingGuard.Protection.ofAgent(AGENT);
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a", () -> {
            boolean nestedNonToolRequest = call(ApprovedCallScope.asTurnOf("conv-b", ApprovedCallScope::approvesHere));
            boolean nestedToolCall = call(
                    ApprovedCallScope.asTurnOf("conv-b", () -> ApprovedCallScope.inConversation("conv-b", ApprovedCallScope::approvesHere)));
            assertFalse(nestedNonToolRequest, "a nested turn's non-tool request");
            assertFalse(nestedToolCall, "a nested turn's tool call");
            assertTrue(call(ApprovedCallScope.asTurnOf("conv-b", ApprovedCallScope::isActive)), "isActive still restricts there");
            return ApprovedCallScope.approvesHere();
        })), "restored after the nested turn");
        // A's own resumed turn: its approved tool call still states the approval
        // inside A's turn binding.
        assertTrue(call(ApprovedCallScope.asTurnOf("conv-a", () -> ApprovedCallScope.run(protection, "conv-a",
                () -> ApprovedCallScope.inConversation("conv-a", ApprovedCallScope::approvesHere)))));
        assertFalse(ApprovedCallScope.inToolCall(), "nothing bound afterwards");
        assertTrue(call(ApprovedCallScope.asTurnOf("conv-a", ApprovedCallScope::inToolCall)), "a turn counts as work inside a turn");
    }

    /**
     * The CONVERSATION_START turn of a conversation an approved call starts runs
     * inline, before its id exists: bound as "no conversation", it never states the
     * outer approval, and the outer call states it again once it is closed.
     */
    @Test
    void anInlineStartTurnDoesNotStateTheOuterApproval() {
        var protection = SelfUngatingGuard.Protection.ofAgent(AGENT);
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a", () -> {
            try (ApprovedCallScope.TurnBinding start = ApprovedCallScope.enterTurn(null)) {
                assertFalse(ApprovedCallScope.approvesHere(), "the start turn's non-tool request");
            }
            return ApprovedCallScope.approvesHere();
        })), "restored once the start turn is closed");
    }

    /**
     * A timeout's AUTO_APPROVE executes the call inside the scope, so it is
     * restricted like any approved call, but it is nobody's approval: nothing that
     * grants may answer true for it, on the worker thread either.
     */
    @Test
    void anAutomatedApprovalRestrictsButGrantsNothing() throws Exception {
        var protection = SelfUngatingGuard.Protection.ofAgent(AGENT);
        assertTrue(ApprovedCallScope.run(protection, "conv-a", null, false, ApprovedCallScope::isActive), "still restricted");
        assertThrows(IllegalArgumentException.class, () -> ApprovedCallScope.run(protection, "conv-a", null, false, () -> {
            ApprovedCallScope.checkOutgoing("PUT", OWN_WRITE, null);
            return null;
        }));
        assertFalse(ApprovedCallScope.run(protection, "conv-a", null, false, () -> ApprovedCallScope.isActiveFor("conv-a")));
        assertFalse(ApprovedCallScope.run(protection, null, null, false, () -> ApprovedCallScope.isActiveFor("conv-a")),
                "nor without a conversation");
        assertFalse(ApprovedCallScope.run(protection, "conv-a", null, false, ApprovedCallScope::isApprovedByPerson));
        assertFalse(ApprovedCallScope.run(protection, "conv-a", null, false,
                () -> ApprovedCallScope.inConversation("conv-a", ApprovedCallScope::approvesHere)));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = ApprovedCallScope.run(protection, "conv-a", null, false,
                    () -> executor
                            .submit(ApprovedCallScope.propagate(() -> ApprovedCallScope.isActive() && !ApprovedCallScope.isActiveFor("conv-a"))));
            assertTrue(future.get(), "the worker thread sees the same binding");
        } finally {
            executor.shutdownNow();
        }
        // a person's approval is the default of every other overload
        assertTrue(ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.isActiveFor("conv-a")));
        assertTrue(ApprovedCallScope.run(protection, "conv-a", ApprovedCallScope::isApprovedByPerson));
        assertFalse(ApprovedCallScope.isApprovedByPerson(), "nothing bound");
    }

    private static <T> T call(Callable<T> work) {
        try {
            return work.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void followsTheCallOntoTheToolExecutorThread() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = ApprovedCallScope.run(AGENT, () -> executor.submit(ApprovedCallScope.propagate(() -> {
                ApprovedCallScope.checkOutgoing("PUT", OWN_WRITE, null);
                return "sent";
            })));
            var e = assertThrows(ExecutionException.class, future::get);
            assertTrue(e.getCause() instanceof IllegalArgumentException);
            assertTrue(e.getCause().getMessage().startsWith("NOT_EXECUTED"));
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * A preRequest instruction can point the final URI at the agent's own
     * conversation after the preview was checked; the request as sent is held to
     * the self-conversation rule too.
     */
    @Test
    void refusesARequestAimedAtTheRunningConversation() {
        String conversationId = "0123456789abcdef01234567";
        var refused = assertThrows(IllegalArgumentException.class,
                () -> ApprovedCallScope.run(SelfUngatingGuard.Protection.ofAgent("aaaabbbbccccddddeeeeffff"), conversationId, () -> {
                    ApprovedCallScope.checkOutgoing("POST", "http://eddi/agents/" + conversationId.toUpperCase(), "{\"input\":\"hi\"}");
                    return null;
                }));
        assertTrue(refused.getMessage().contains(ApprovedCallScope.OWN_CONVERSATION_REASON), refused.getMessage());

        assertDoesNotThrow(() -> ApprovedCallScope.run(SelfUngatingGuard.Protection.ofAgent("aaaabbbbccccddddeeeeffff"), conversationId, () -> {
            ApprovedCallScope.checkOutgoing("POST", "http://eddi/agents/ffffeeeeddddccccbbbbaaaa", null);
            return null;
        }));
    }

    /**
     * Raw MCP arguments are JSON: the receiver decodes string escapes, so an id
     * spelled with them still names the running conversation.
     */
    @Test
    void seesAnIdSpelledWithJsonEscapes() {
        String conversationId = "0123456789abcdef01234567";
        String backslash = String.valueOf((char) 92);

        assertTrue(ApprovedCallScope.targetsConversation("{\"id\":\"0123" + backslash + "u0034" + "56789abcdef01234567\"}", conversationId));
        assertFalse(ApprovedCallScope.targetsConversation("{\"id\":\"ffffeeeeddddccccbbbbaaaa\"}", conversationId));
    }
}
