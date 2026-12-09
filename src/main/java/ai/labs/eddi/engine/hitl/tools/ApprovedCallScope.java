/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;

import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Marks the execution of a human-approved tool call, so the request it finally
 * sends is held to {@link SelfUngatingGuard} at the moment of dispatch.
 * <p>
 * {@code ToolLoopResumer} checks the request it can resolve ahead of execution,
 * but an http call's {@code preRequest.propertyInstructions} run only inside
 * {@code ApiCallExecutor.execute} and can change the URI or body the template
 * builds. The resolved preview is therefore not proof of what is sent. The
 * resumer binds the acting agent here around the approved execution;
 * {@code ApiCallExecutor} checks every request it builds while a binding is
 * present, immediately before sending it. Outside an approved execution nothing
 * is bound and nothing is checked — a designer's own pipeline http calls are
 * not this rule's business.
 * <p>
 * The binding also carries the conversation the call runs in: "an agent may not
 * send a request to its own conversation" is checked on the preview too, and a
 * {@code preRequest} instruction can point the final URI at
 * {@code /agents/<own conversation>} just as it can at the agent's own
 * configuration.
 * <p>
 * A {@link ThreadLocal}: {@link #propagate} carries it onto the thread a tool
 * call is run on (ToolExecutionService runs tools on a timeout executor).
 */
public final class ApprovedCallScope {

    /**
     * What an approved execution is held to: the agent's protection and its
     * conversation.
     */
    private record Binding(Protection protection, String conversationId, MandatoryApprovalAttribution attribution) {
    }

    private static final ThreadLocal<Binding> ACTING_AGENT = new ThreadLocal<>();

    /**
     * The conversation whose work runs on this thread: bound for a whole turn
     * ({@link #asTurnOf} and {@link #enterTurn}: around every turn
     * {@code ConversationService} and the HITL resume run, and around the
     * {@code CONVERSATION_START} turn, which runs inline on the starting thread)
     * and again by {@code ToolExecutionService} around every tool it runs
     * ({@link #inConversation}). A tool that starts another conversation runs that
     * conversation's {@code CONVERSATION_START} turn on its own thread, under the
     * approval binding of the outer call; this is what tells the two apart where an
     * approval is stated to a receiving side ({@link #approvesHere}) — for the
     * nested turn's tool calls and for its other requests (its pipeline httpcalls,
     * say) alike. Later turns run on a runtime pool thread, where the approval
     * binding is not carried at all; they are bound the same way all the same, so
     * the rule does not rest on which thread a turn happens to run on.
     */
    private static final ThreadLocal<Executing> EXECUTING_CONVERSATION = new ThreadLocal<>();

    /**
     * A tool call executing on this thread, of conversation {@code conversationId}
     * ({@code null}: of no conversation) — a holder, so "a tool call of no
     * conversation" and "no tool call" stay apart.
     */
    private record Executing(String conversationId) {
    }

    /** The reason a request aimed at the running conversation is refused with. */
    public static final String OWN_CONVERSATION_REASON = "the request targets the conversation the agent is running in";

    private ApprovedCallScope() {
    }

    /**
     * Runs {@code work} as the approved execution of a call by
     * {@code actingAgentId}.
     */
    public static <T> T run(String actingAgentId, Supplier<T> work) {
        return run(Protection.ofAgent(actingAgentId), work);
    }

    /**
     * Runs {@code work} as the approved execution of a call under
     * {@code protection} — the acting agent and the resources it runs on, as
     * {@code ToolLoopResumer} resolved them (L13).
     */
    public static <T> T run(Protection protection, Supplier<T> work) {
        return run(protection, null, work);
    }

    /**
     * As {@link #run(Protection, Supplier)}, also refusing a request aimed at
     * {@code conversationId} — the conversation the approved call runs in.
     */
    public static <T> T run(Protection protection, String conversationId, Supplier<T> work) {
        return run(protection, conversationId, null, work);
    }

    /**
     * As {@link #run(Protection, String, Supplier)}, also binding how a mandatory
     * approval of this call was accepted ({@link #attribution()}); null for a call
     * no mandatory rule gated.
     */
    public static <T> T run(Protection protection, String conversationId, MandatoryApprovalAttribution attribution, Supplier<T> work) {
        Binding previous = ACTING_AGENT.get();
        ACTING_AGENT.set(new Binding(protection == null ? Protection.ofAgent(null) : protection, conversationId, attribution));
        try {
            return work.get();
        } finally {
            restore(previous);
        }
    }

    /**
     * {@code work}, carrying the current binding (if any) onto whichever thread
     * runs it.
     */
    public static <T> Callable<T> propagate(Callable<T> work) {
        Binding captured = ACTING_AGENT.get();
        if (captured == null) {
            return work;
        }
        return () -> {
            Binding previous = ACTING_AGENT.get();
            ACTING_AGENT.set(captured);
            try {
                return work.call();
            } finally {
                restore(previous);
            }
        };
    }

    /**
     * Who approved the mandatorily gated call executing on this thread, and on
     * whose behalf — for the record the call creates ({@code approvedBy},
     * {@code onBehalfOf}). Empty outside an approved execution and for a call no
     * mandatory rule gated.
     */
    public static Optional<MandatoryApprovalAttribution> attribution() {
        Binding binding = ACTING_AGENT.get();
        return binding == null ? Optional.empty() : Optional.ofNullable(binding.attribution());
    }

    /**
     * Whether an approved call is executing on this thread — of any conversation.
     * Right where it restricts ({@link #checkOutgoing}); never use it to grant:
     * that is {@link #isActiveFor} or {@link #approvesHere}.
     */
    public static boolean isActive() {
        return ACTING_AGENT.get() != null;
    }

    /**
     * Runs {@code work} as a tool call of conversation {@code conversationId}, so
     * {@link #approvesHere} judges an approval binding against that conversation. A
     * {@code null} id is bound as "no conversation", which an approval made for a
     * conversation never covers.
     */
    public static <T> T inConversation(String conversationId, Supplier<T> work) {
        Executing previous = EXECUTING_CONVERSATION.get();
        EXECUTING_CONVERSATION.set(new Executing(conversationId));
        try {
            return work.get();
        } finally {
            restoreExecuting(previous);
        }
    }

    /**
     * {@code work} as the turn of conversation {@code conversationId}: whichever
     * thread runs it has that conversation bound as the executing one
     * ({@link #inConversation}) for the whole turn, and the previous binding back
     * afterwards. A turn of another conversation that ran on an approved call's
     * thread would otherwise see the outer conversation as the executing one for
     * its requests that are not tool calls, and {@link #approvesHere} would let
     * them claim the outer approval.
     */
    public static <T> Callable<T> asTurnOf(String conversationId, Callable<T> work) {
        return () -> {
            try (TurnBinding ignored = enterTurn(conversationId)) {
                return work.call();
            }
        };
    }

    /**
     * Binds {@code conversationId} as the executing conversation on this thread
     * until the returned binding is closed, which restores the previous one — for a
     * turn that runs inline, such as the {@code CONVERSATION_START} turn, whose
     * conversation id does not exist yet when it starts: {@code null} is bound as
     * "no conversation", which an approval made for a conversation never covers.
     */
    public static TurnBinding enterTurn(String conversationId) {
        Executing previous = EXECUTING_CONVERSATION.get();
        EXECUTING_CONVERSATION.set(new Executing(conversationId));
        return () -> restoreExecuting(previous);
    }

    /**
     * An executing-conversation binding ({@link #enterTurn}); closing it never
     * throws.
     */
    @FunctionalInterface
    public interface TurnBinding extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Whether a request sent from this thread may state that a person approved it
     * ({@code X-Eddi-Approved-Call}, the MCP {@code approvedCall} meta): an
     * approved call is executing, and the tool call running here
     * ({@link #inConversation}) belongs to the conversation the approval was made
     * in. A conversation that the approved call started or continued inline runs
     * its own tool calls on this thread too, and the approval of the outer call
     * must not extend to them. A binding without a conversation counts for any, as
     * in {@link #isActiveFor}.
     */
    public static boolean approvesHere() {
        Binding binding = ACTING_AGENT.get();
        Executing executing = EXECUTING_CONVERSATION.get();
        return binding != null && (binding.conversationId() == null
                || binding.conversationId().equals(executing == null ? null : executing.conversationId()));
    }

    /**
     * Whether a turn ({@link #asTurnOf}) or a tool call ({@link #inConversation})
     * of some conversation is executing on this thread — work inside a turn, where
     * an approval is only ever the one {@link #approvesHere} states, never the
     * inbound request's.
     */
    public static boolean inToolCall() {
        return EXECUTING_CONVERSATION.get() != null;
    }

    /**
     * Whether an approved call of conversation {@code conversationId} is executing
     * on this thread: a binding made for another conversation does not count, so
     * the approval of one call never extends to a turn that call happens to run on
     * the same thread. A binding without a conversation counts for any.
     */
    public static boolean isActiveFor(String conversationId) {
        Binding binding = ACTING_AGENT.get();
        return binding != null && (binding.conversationId() == null || binding.conversationId().equals(conversationId));
    }

    /**
     * Refuses a request about to be sent during an approved execution when
     * {@link SelfUngatingGuard} would refuse it. Does nothing outside one.
     *
     * @throws IllegalArgumentException
     *             naming the reason; nothing has been sent
     */
    public static void checkOutgoing(String method, String uri, String body) {
        Binding binding = ACTING_AGENT.get();
        if (binding == null) {
            return;
        }
        String refusal = SelfUngatingGuard.refusal(method, uri, body, binding.protection());
        if (refusal == null && targetsConversation(uri, binding.conversationId())) {
            refusal = OWN_CONVERSATION_REASON;
        }
        if (refusal != null) {
            throw new IllegalArgumentException("NOT_EXECUTED: " + refusal + " (refused before sending)");
        }
    }

    /**
     * Whether {@code candidate} (a URI, or raw tool arguments) names
     * {@code conversationId}: case-insensitive containment in the
     * {@linkplain GuardText#haystack decoded text}, the same decoding
     * {@link SelfUngatingGuard#refusalFromArguments} searches. Raw tool arguments
     * are JSON, and the receiver decodes a backslash-u escape of {@code 0061} to
     * {@code a}, so an id spelled with escapes or percent-encoding must not slip
     * past a check on the undecoded text. A false positive costs one refused call,
     * a false negative the boundary.
     */
    public static boolean targetsConversation(String candidate, String conversationId) {
        return GuardText.containsId(GuardText.haystack(candidate), conversationId);
    }

    private static void restoreExecuting(Executing previous) {
        if (previous == null) {
            EXECUTING_CONVERSATION.remove();
        } else {
            EXECUTING_CONVERSATION.set(previous);
        }
    }

    private static void restore(Binding previous) {
        if (previous == null) {
            ACTING_AGENT.remove();
        } else {
            ACTING_AGENT.set(previous);
        }
    }
}
