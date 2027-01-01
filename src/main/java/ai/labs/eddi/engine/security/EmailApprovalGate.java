/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.model.Context;
import dev.langchain4j.agent.tool.ToolExecutionRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * The email approval gate (email plan v3 §8.1): its own gate, applied to a turn
 * a mail started after the agent's own {@code toolApprovals} have been resolved
 * ({@code TaskToolApprovalsResolver}), and never merged into them.
 * <p>
 * Merging {@code requireApproval: ["*"]} into the agent's block would be undone
 * by the agent's {@code exempt} (an exemption always wins), by
 * {@code task-approvals.mode=replace} and by an agent
 * {@code timeoutPolicy: AUTO_APPROVE}. So instead:
 * <ul>
 * <li><b>Tool calls</b> of the LLM task: after the agent's gate split a batch,
 * every call it <em>allowed</em> that is not in the target's
 * {@code readOnlyTools} moves to the gated side ({@link #overlay}). Never the
 * other way: {@code readOnlyTools} cannot un-gate what the agent gates. Such a
 * pause times out as {@code AUTO_REJECT} (see
 * {@code ConversationHitlService}).</li>
 * <li><b>Rule-driven calls</b> ({@code httpcalls}, {@code mcpcalls}) have no
 * loop to pause in, so they are refused unless named in {@code readOnlyTools}
 * ({@link #refusesRuleCall}).</li>
 * <li><b>Before the agent runs</b> ({@code firstContact}, {@code everyTurn}):
 * the conversation pauses before its first task, with no step run yet — before
 * {@code CONVERSATION_START} for a new conversation
 * ({@link #preRunRequested}).</li>
 * </ul>
 * The target's settings reach the turn in the reserved context key
 * {@link #CONTEXT_KEY}, which only the email channel writes
 * ({@link ClientContextGuard} removes it from client context) and which is read
 * exactly, on the current step only — so a HITL resume next week reads what the
 * mail's turn carried. The gate is armed only for a turn that is also tainted
 * {@code origin=email} ({@link TurnOrigin}). A conversation a mail turn starts
 * (a delegation, a group member) is tainted but carries no target, so it has no
 * email gate of its own: the delegating tool call is itself gated. The
 * exception is a discussion a team cadence starts from a schedule that carries
 * a gate: nobody decides on its later runs, so the discussion carries the gate
 * and hands it to every member turn ({@link #callWithDiscussionGate}).
 */
public final class EmailApprovalGate {

    /** The reserved context key the email channel puts the target's gate in. */
    public static final String CONTEXT_KEY = "emailApproval";

    /** Exact step-data key of {@link #CONTEXT_KEY}. */
    static final String STEP_KEY = "context:" + CONTEXT_KEY;

    /**
     * Step datum written when a turn paused before it ran: the resume reads it to
     * apply {@code rejectedReply} on a rejection.
     */
    public static final String PRE_RUN_MARKER = "emailGate:preRun";

    /**
     * Value of {@link #PRE_RUN_MARKER} when the held turn is the conversation's
     * {@code CONVERSATION_START}: a rejection then ends the conversation.
     */
    public static final String PRE_RUN_START = "start";

    /**
     * Value of {@link #PRE_RUN_MARKER} when the held turn inherited the wait from
     * the conversation's recorded gate: no mail started it.
     */
    public static final String PRE_RUN_INHERITED = "inherited";

    /**
     * What the approver is shown for a turn that inherited the wait: there is no
     * mail to show, so the target's mail-specific reason does not fit.
     */
    public static final String INHERITED_PRE_RUN_REASON = "A turn of a mail conversation that no new mail started (a continuation or a "
            + "scheduled check-back) waits for approval before the agent runs.";

    /**
     * Conversation-output key written on the step a pre-run rejection answered, so
     * the email reply path sends {@code rejectedReply} instead of a generic text.
     */
    public static final String REJECTED_OUTPUT_KEY = "emailGate";
    public static final String REJECTED_OUTPUT_VALUE = "rejected";

    /**
     * Value of {@link #REJECTED_OUTPUT_KEY} on a step whose pre-run pause was
     * approved. Written apart from the step's {@code hitlDecision}, which every
     * later resume of the same step overwrites: a tool call of the approved turn
     * that is rejected afterwards must not read as a rejection of the mail.
     */
    public static final String APPROVED_OUTPUT_VALUE = "approved";

    /**
     * Suffix of the {@code llm:input_withheld:} flag a pre-run rejection puts on
     * its step: the rejected mail is kept out of every later model request.
     */
    public static final String WITHHELD_BY = "emailGate";

    /** Gate reason of a call the email gate gated. */
    public static final String GATE_REASON = "email-gate:not-read-only";

    /**
     * EDDI's own loop helpers, which only read what the turn already has: LAZY tool
     * discovery and the page of a truncated tool response. Never gated by the email
     * gate when they are the built-in ones — pausing them would hold every answer
     * of a LAZY agent while changing nothing.
     */
    static final Set<String> LOOP_CONTROL_TOOLS = Set.of("discover_tools", "fetch_tool_response_page");

    /**
     * Only the built-in ones: a tool of another source (an MCP server, an httpcall)
     * that happens to share the name, or one whose source is unknown, is gated like
     * any other call.
     */
    static boolean isLoopControl(String name, Map<String, String> toolSources) {
        String source = toolSources != null ? toolSources.get(name) : null;
        return LOOP_CONTROL_TOOLS.contains(name) && "builtin".equals(source);
    }

    /** Pause reason when the mail itself waits before the agent runs. */
    public static final String DEFAULT_PRE_RUN_REASON = "A mail is waiting for approval before the agent runs.";

    private static final String FIELD_POLICY = "policy";
    private static final String FIELD_READ_ONLY = "readOnlyTools";
    private static final String FIELD_PRE_RUN = "preRun";
    private static final String FIELD_REJECTED_REPLY = "rejectedReply";
    private static final String FIELD_PAUSE_REASON = "pauseReason";
    private static final String FIELD_MAIL = "mail";
    private static final String FIELD_READ_ONLY_ONLY = "readOnlyOnly";

    /**
     * Gate reason of a call refused because the turn may use only
     * {@code readOnlyTools}: a held mail released without an aligned sender
     * authentication (v3 plan §7.3).
     */
    public static final String READ_ONLY_ONLY_REASON = "email-gate:released-unauthenticated";

    /** The policy name of a target without an email gate. */
    public static final String POLICY_NONE = "none";
    /** The policy a gate that cannot be read falls back to. */
    public static final String POLICY_ACTIONS = "actions";
    /** The policy whose every turn waits before the agent runs. */
    public static final String POLICY_EVERY_TURN = "everyTurn";

    /**
     * Exact step-data key of the email channel's integration id
     * ({@code EmailInboundProcessor.INTEGRATION_CONTEXT_KEY}), which only the email
     * channel writes: on every mail turn and on the start of the conversation it
     * opens. A delegation or a group member conversation never carries it.
     */
    public static final String INTEGRATION_STEP_KEY = "context:emailIntegration";

    /**
     * The gate of a turn whose gate is unknown or unreadable: every tool call waits
     * for approval and rule-driven calls are refused (fail closed).
     */
    static final Policy FAIL_CLOSED = new Policy(POLICY_ACTIONS, List.of(), false, null, null, null, false);

    private EmailApprovalGate() {
    }

    /**
     * The gate a mail turn carries.
     *
     * @param policy
     *            the target's {@code approvalPolicy} JSON name, never {@code none}
     * @param readOnlyTools
     *            patterns of the calls that may run without the gate
     * @param preRun
     *            whether this turn pauses before the agent runs
     * @param rejectedReply
     *            what a rejected pre-run pause answers, or null for nothing
     * @param pauseReason
     *            what the approver is shown for a pre-run pause
     * @param mail
     *            what the approver is shown of the held mail on a pre-run pause
     *            (sender, subject, a body excerpt, attachment names), or null;
     *            never persisted on the conversation's sticky gate
     * @param readOnlyOnly
     *            whether the turn may use only {@code readOnlyTools}: every other
     *            tool call is refused, never paused for approval — a held mail a
     *            reviewer released without an aligned sender authentication (v3
     *            plan §7.3). Recorded on the conversation, so its later turns stay
     *            restricted too.
     */
    public record Policy(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply, String pauseReason,
            Map<String, Object> mail, boolean readOnlyOnly) {

        public Policy {
            readOnlyTools = readOnlyTools == null ? List.of() : List.copyOf(readOnlyTools);
            mail = mail == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(mail));
        }

        public Policy(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply, String pauseReason,
                Map<String, Object> mail) {
            this(policy, readOnlyTools, preRun, rejectedReply, pauseReason, mail, false);
        }

        public Policy(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply, String pauseReason) {
            this(policy, readOnlyTools, preRun, rejectedReply, pauseReason, null, false);
        }

        /** Whether one of {@code addresses} matches a {@code readOnlyTools} pattern. */
        public boolean isReadOnly(List<String> addresses) {
            for (String pattern : readOnlyTools) {
                for (String address : addresses) {
                    if (ToolApprovalPatterns.matches(pattern, address)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /**
     * The context value the email channel writes for a target: a map, because a
     * {@link Context} carries one value. Written for every mail turn, also for a
     * target without a gate ({@code policy: "none"}), so the conversation records
     * that it has none — a gate that is unknown fails closed.
     */
    public static Context contextValue(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply,
                                       String pauseReason) {
        return contextValue(policy, readOnlyTools, preRun, rejectedReply, pauseReason, null);
    }

    /**
     * As {@link #contextValue(String, List, boolean, String, String)}, with what
     * the approver is shown of a held mail ({@code mail}, only with
     * {@code preRun}).
     */
    public static Context contextValue(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply,
                                       String pauseReason, Map<String, Object> mail) {
        return contextValue(policy, readOnlyTools, preRun, rejectedReply, pauseReason, mail, false);
    }

    /**
     * As {@link #contextValue(String, List, boolean, String, String, Map)};
     * {@code readOnlyOnly} restricts the turn to {@code readOnlyTools} (refusing
     * every other call) and arms the gate even when {@code policy} is {@code none}
     * (as {@code actions}).
     */
    public static Context contextValue(String policy, List<String> readOnlyTools, boolean preRun, String rejectedReply,
                                       String pauseReason, Map<String, Object> mail, boolean readOnlyOnly) {
        Map<String, Object> value = new LinkedHashMap<>();
        if (readOnlyOnly && (policy == null || policy.isBlank() || POLICY_NONE.equalsIgnoreCase(policy))) {
            policy = POLICY_ACTIONS;
        }
        if (policy == null || policy.isBlank() || POLICY_NONE.equalsIgnoreCase(policy)) {
            value.put(FIELD_POLICY, POLICY_NONE);
            return new Context(Context.ContextType.object, value);
        }
        value.put(FIELD_POLICY, policy);
        value.put(FIELD_READ_ONLY, readOnlyTools == null ? List.of() : new ArrayList<>(readOnlyTools));
        value.put(FIELD_PRE_RUN, preRun);
        if (rejectedReply != null) {
            value.put(FIELD_REJECTED_REPLY, rejectedReply);
        }
        if (pauseReason != null) {
            value.put(FIELD_PAUSE_REASON, pauseReason);
        }
        if (preRun && mail != null && !mail.isEmpty()) {
            value.put(FIELD_MAIL, new LinkedHashMap<>(mail));
        }
        if (readOnlyOnly) {
            value.put(FIELD_READ_ONLY_ONLY, true);
        }
        return new Context(Context.ContextType.object, value);
    }

    /**
     * The gate of the turn {@code memory} is running, or null for none. Only a turn
     * tainted {@code origin=email} has one. In order:
     * <ol>
     * <li>the gate the current step carries (a mail turn, and its HITL
     * resume);</li>
     * <li>else the gate the conversation's latest mail turn recorded
     * ({@link IConversationMemory#getEmailApprovalGate()}) — a self-continuation, a
     * scheduled check-back or any other later turn carries none of its own;</li>
     * <li>else, for a conversation the email channel started (a step carries
     * {@link #INTEGRATION_STEP_KEY}), {@link #FAIL_CLOSED}: its gate is unknown (a
     * conversation from before the gate was recorded).</li>
     * </ol>
     * A gate that is present but cannot be read fails closed too. A tainted
     * conversation the email channel did not start (a delegation, a group member)
     * has no gate of its own: the call that started it was gated. A member of a
     * discussion that carries a gate has it on its step ({@link #putGate}).
     */
    public static Policy of(IConversationMemory memory) {
        if (memory == null) {
            return null;
        }
        IConversationMemory.IConversationStep step;
        try {
            step = memory.getCurrentStep();
        } catch (RuntimeException e) {
            step = null;
        }
        boolean tainted;
        try {
            tainted = isTainted(memory) || step != null && EMAIL_TAINT.equals(stepTaint(step.getData(TAINT_STEP_KEY)));
        } catch (RuntimeException e) {
            return null;
        }
        if (!tainted) {
            return null;
        }
        try {
            IData<Object> data = step == null ? null : step.getData(STEP_KEY);
            if (data != null) {
                return parse(data.getResult());
            }
            Map<String, Object> recorded = memory.getEmailApprovalGate();
            if (recorded != null && !recorded.isEmpty()) {
                return parse(recorded);
            }
            return startedByEmailChannel(memory) ? FAIL_CLOSED : null;
        } catch (RuntimeException e) {
            return FAIL_CLOSED;
        }
    }

    /**
     * Whether the email channel started {@code memory}'s conversation or ran a turn
     * in it: a step carries its integration id.
     */
    static boolean startedByEmailChannel(IConversationMemory memory) {
        var steps = memory.getAllSteps();
        if (steps == null) {
            return false;
        }
        for (IData<Object> datum : steps.<Object>getExactDataPerStep(INTEGRATION_STEP_KEY)) {
            if (datum != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Records the gate a mail turn carries on its conversation
     * ({@link IConversationMemory#setEmailApprovalGate}), so later turns without a
     * gate of their own are gated as it was. The per-turn {@code preRun} flag and
     * the held mail are not recorded. Only for a tainted turn: the key is reserved
     * to the email channel.
     */
    public static void record(IConversationMemory memory, List<IData<?>> lifecycleData) {
        if (memory == null || lifecycleData == null) {
            return;
        }
        IData<?> gateDatum = null;
        boolean tainted = isTainted(memory);
        for (IData<?> datum : lifecycleData) {
            if (datum == null) {
                continue;
            }
            if (STEP_KEY.equals(datum.getKey())) {
                gateDatum = datum;
            } else if (TAINT_STEP_KEY.equals(datum.getKey()) && EMAIL_TAINT.equals(stepTaint(datum))) {
                tainted = true;
            }
        }
        if (gateDatum == null || !tainted) {
            return;
        }
        memory.setEmailApprovalGate(recordable(parse(gateDatum.getResult())));
    }

    /**
     * Key of a schedule's metadata that carries the gate of the mail-started turn
     * which booked it (a check-back, {@code FollowUpTools}), next to the origin.
     */
    public static final String SCHEDULE_METADATA_KEY = "emailApprovalGate";

    /**
     * The gate {@code memory}'s turn is running under, in its sticky (recordable)
     * form, for a check-back booked in that turn to carry to the conversation it
     * starts; null when the turn has no gate (untainted, or {@code none}). A gate
     * that cannot be read is carried as {@link #FAIL_CLOSED} (fail closed).
     */
    public static Map<String, Object> carriedBy(IConversationMemory memory) {
        Policy gate = of(memory);
        return gate == null ? null : recordable(gate);
    }

    /**
     * The metadata an edit of a schedule writes: {@code edited} with the gate
     * {@code stored} carries ({@link #SCHEDULE_METADATA_KEY}). The gate is sticky
     * like the origin it travels with: an edit's body cannot drop it (the
     * check-back would then start its conversation ungated) nor set one of its own.
     */
    public static Map<String, Object> keepStoredGate(Map<String, Object> edited, Map<String, Object> stored) {
        Object gate = stored == null ? null : stored.get(SCHEDULE_METADATA_KEY);
        if (gate == null && (edited == null || !edited.containsKey(SCHEDULE_METADATA_KEY))) {
            return edited;
        }
        Map<String, Object> kept = edited == null ? new LinkedHashMap<>() : new LinkedHashMap<>(edited);
        if (gate == null) {
            kept.remove(SCHEDULE_METADATA_KEY);
        } else {
            kept.put(SCHEDULE_METADATA_KEY, gate);
        }
        return kept;
    }

    /**
     * The sticky form of {@link #FAIL_CLOSED} ({@code actions}, nothing read-only):
     * the gate a schedule carries when a tainted request created or changed it and
     * the gate of the turn behind that request is unknown.
     */
    public static Map<String, Object> failClosedCarried() {
        return recordable(FAIL_CLOSED);
    }

    /**
     * The metadata a schedule created through the schedule API is stored with:
     * {@code metadata} without any gate the body named (only EDDI may set one),
     * and, when the result is tainted ({@link TurnOrigin#fromMetadata}: by the
     * creating request or by the body itself), with {@code carried} under
     * {@link #SCHEDULE_METADATA_KEY} — or {@link #failClosedCarried()} when
     * {@code carried} is null, because the gate of the turn behind the request
     * could not be resolved. A tainted schedule never leaves here ungated by
     * omission: an explicit {@code policy: "none"} is the only ungated form.
     *
     * @param metadata
     *            the schedule's metadata, origin already stamped
     * @param carried
     *            the gate the creating turn runs under, in its sticky form
     *            ({@code none} explicit), or null when it is not known
     */
    public static Map<String, Object> gateCreatedSchedule(Map<String, Object> metadata, Map<String, Object> carried) {
        boolean tainted = TurnOrigin.EMAIL.equals(TurnOrigin.fromMetadata(metadata));
        if (!tainted && (metadata == null || !metadata.containsKey(SCHEDULE_METADATA_KEY))) {
            return metadata;
        }
        Map<String, Object> gated = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        gated.remove(SCHEDULE_METADATA_KEY);
        if (tainted) {
            gated.put(SCHEDULE_METADATA_KEY, carried != null ? new LinkedHashMap<>(carried) : failClosedCarried());
        }
        return gated;
    }

    /**
     * The metadata an edit of a schedule writes, after {@link #keepStoredGate}:
     * when the result is tainted, {@code gateable} says the edit is the one that
     * taints it (a tainted request, or a body bringing a taint the stored row did
     * not have) and the stored row carries no armed gate (none at all, or
     * {@code policy: "none"}), the edit is gated as a create would be
     * ({@code carried}, or {@link #failClosedCarried()} when unknown) — otherwise
     * rewriting the message of an ungated schedule would be an ungated conversation
     * start. A stored armed gate is kept as it is. An untainted edit of a row that
     * was already tainted without a gate (stored before schedules were gated) adds
     * none.
     *
     * @param kept
     *            the edit's metadata, the stored gate already kept
     * @param gateable
     *            whether the edit is gateable: the editing request is tainted, or
     *            the stored row was not
     * @param carried
     *            the gate the editing turn runs under, or null when unknown
     */
    public static Map<String, Object> gateEditedSchedule(Map<String, Object> kept, boolean gateable, Map<String, Object> carried) {
        if (!gateable || !TurnOrigin.EMAIL.equals(TurnOrigin.fromMetadata(kept))) {
            return kept;
        }
        Object stored = kept.get(SCHEDULE_METADATA_KEY);
        if (stored != null && parse(stored) != null) {
            return kept;
        }
        Map<String, Object> gated = new LinkedHashMap<>(kept);
        gated.put(SCHEDULE_METADATA_KEY, carried != null ? new LinkedHashMap<>(carried) : failClosedCarried());
        return gated;
    }

    /**
     * Whether {@code recorded}, the gate a conversation recorded
     * ({@link IConversationMemory#getEmailApprovalGate()}), is the gate
     * {@code carried} describes, as far as a later turn of that conversation is
     * concerned (policy, read-only tools, replies — not the per-turn {@code preRun}
     * or held mail). A conversation that recorded none records no armed gate.
     */
    public static boolean records(Map<String, Object> recorded, Map<String, Object> carried) {
        Policy wanted = carried == null || carried.isEmpty() ? null : parse(carried);
        Policy has = recorded == null || recorded.isEmpty() ? null : parse(recorded);
        return recordable(wanted).equals(recordable(has));
    }

    /**
     * The start-context value for a conversation a check-back opens, from the gate
     * the booking turn carried ({@link #SCHEDULE_METADATA_KEY}); null for none.
     * <p>
     * Deliberately <em>without</em> {@code preRun}: the start turn
     * ({@code CONVERSATION_START}) holds nothing a mail wrote. The conversation
     * records the gate ({@link #record}) and the scheduled message, which is the
     * turn that carries what the mail influenced, inherits {@code everyTurn}'s wait
     * through {@link #preRunRequested} — so the message is held on its own step and
     * runs once, after the approval, instead of being dropped by a paused start.
     * Every policy still gets the tool overlay and the rule-call refusal. A value
     * that cannot be read becomes the fail-closed gate.
     */
    public static Context startContextValue(Map<String, Object> carried) {
        if (carried == null || carried.isEmpty()) {
            return null;
        }
        return contextOf(parse(carried));
    }

    private static Context contextOf(Policy gate) {
        if (gate == null) {
            return null;
        }
        return contextValue(gate.policy(), gate.readOnlyTools(), false, gate.rejectedReply(), gate.pauseReason(), null, gate.readOnlyOnly());
    }

    /**
     * The gate a schedule's metadata carries ({@link #SCHEDULE_METADATA_KEY}), or
     * null for none. A value that is not a map cannot be read, and an unreadable
     * gate fails closed: it comes back as a policy no gate knows, which every
     * reader takes for {@link #FAIL_CLOSED}.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> carriedIn(Map<String, Object> metadata) {
        Object carried = metadata == null ? null : metadata.get(SCHEDULE_METADATA_KEY);
        if (carried == null) {
            return null;
        }
        return carried instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of(FIELD_POLICY, "unreadable");
    }

    /**
     * The gate a team cadence's fire hands to its discussion: {@link #carriedIn},
     * except that a schedule a mail touched ({@link TurnOrigin#fromMetadata})
     * without any gate gets {@link #failClosedCarried()}. Either a mail added or
     * edited it before schedules carried a gate, or a person made it and a
     * mail-started turn has fired, retried or enabled it since, which records the
     * origin alone. The two look the same in storage, so both are gated.
     */
    public static Map<String, Object> carriedByCadence(Map<String, Object> metadata) {
        Map<String, Object> carried = carriedIn(metadata);
        return carried == null && TurnOrigin.EMAIL.equals(TurnOrigin.fromMetadata(metadata)) ? failClosedCarried() : carried;
    }

    /**
     * {@code metadata} with the gate {@code source} carries, as a new map. Only
     * ever adds or replaces a gate: a {@code source} without one leaves
     * {@code metadata} as it is, and one that says {@code none} never replaces a
     * gate {@code metadata} already carries.
     */
    public static Map<String, Object> withGateOf(Map<String, Object> source, Map<String, Object> metadata) {
        Object gate = source == null ? null : source.get(SCHEDULE_METADATA_KEY);
        if (gate == null || (parse(gate) == null && metadata != null && metadata.get(SCHEDULE_METADATA_KEY) != null)) {
            return metadata;
        }
        Map<String, Object> gated = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        gated.put(SCHEDULE_METADATA_KEY, gate);
        return gated;
    }

    /**
     * The gate of the group discussion being created on this thread, in its sticky
     * form; set only while {@link #callWithDiscussionGate} runs.
     */
    private static final ThreadLocal<Map<String, Object>> DISCUSSION_GATE = new ThreadLocal<>();

    /**
     * Runs {@code work}, with every group discussion it creates on this thread
     * carrying the gate {@code carried} describes, the way
     * {@link TurnOrigin#callWith} carries the taint: a team cadence's fire, and a
     * gated discussion starting a nested one. {@code carried} is null or an
     * explicit {@code none} for no gate, which leaves a gate already bound in
     * place; one that cannot be read binds the fail-closed gate.
     */
    public static <T> T callWithDiscussionGate(Map<String, Object> carried, Callable<T> work) throws Exception {
        Policy gate = carried == null ? null : parse(carried);
        if (gate == null) {
            return work.call();
        }
        Map<String, Object> previous = DISCUSSION_GATE.get();
        DISCUSSION_GATE.set(recordable(gate));
        try {
            return work.call();
        } finally {
            if (previous == null) {
                DISCUSSION_GATE.remove();
            } else {
                DISCUSSION_GATE.set(previous);
            }
        }
    }

    /**
     * The gate a group discussion created on this thread carries, or null for none.
     */
    public static Map<String, Object> discussionGate() {
        return DISCUSSION_GATE.get();
    }

    /**
     * Puts the gate a group discussion carries into the context of a member's
     * conversation start or turn ({@link #startContextValue}); nothing for a
     * discussion without one. On every turn, not only the start: a turn that names
     * its gate never inherits the wait of {@code everyTurn}, which nobody in a
     * group could answer.
     */
    public static void putGate(Map<String, Context> context, Map<String, Object> carried) {
        Context gate = carried == null ? null : contextOf(parse(carried));
        if (gate != null) {
            context.put(CONTEXT_KEY, gate);
        }
    }

    /** The sticky form of {@code policy}: null (no gate) is {@code none}. */
    static Map<String, Object> recordable(Policy policy) {
        Map<String, Object> value = new LinkedHashMap<>();
        if (policy == null) {
            value.put(FIELD_POLICY, POLICY_NONE);
            return value;
        }
        value.put(FIELD_POLICY, policy.policy());
        value.put(FIELD_READ_ONLY, new ArrayList<>(policy.readOnlyTools()));
        if (policy.rejectedReply() != null) {
            value.put(FIELD_REJECTED_REPLY, policy.rejectedReply());
        }
        if (policy.pauseReason() != null) {
            value.put(FIELD_PAUSE_REASON, policy.pauseReason());
        }
        if (policy.readOnlyOnly()) {
            value.put(FIELD_READ_ONLY_ONLY, true);
        }
        return value;
    }

    /**
     * Exact step-data key of the turn's own taint ({@link TurnOrigin#CONTEXT_KEY}).
     */
    static final String TAINT_STEP_KEY = "context:" + TurnOrigin.CONTEXT_KEY;
    private static final String EMAIL_TAINT = TurnOrigin.EMAIL;

    /**
     * The taint the turn's own context carries. Read as well as the memory's and
     * the thread's: a new conversation's {@code CONVERSATION_START} turn runs
     * before the memory records the taint, and a cascade step can run on a pool
     * thread with no principal bound — the context is on the step in both cases.
     */
    private static String stepTaint(IData<?> datum) {
        Object value = datum == null ? null : datum.getResult();
        if (value instanceof Context context) {
            value = context.getValue();
        } else if (value instanceof Map<?, ?> map) {
            value = map.get("value");
        }
        return value == null ? null : TurnOrigin.normalise(String.valueOf(value));
    }

    /**
     * Whether the data a turn is about to run with asks for a pause before the
     * agent runs. Read from the data supplied for this run, not from the step, so a
     * rerun of a step that once paused does not pause again.
     * <p>
     * A mail turn says so itself ({@code preRun}). A new turn of a tainted
     * conversation that carries no gate of its own — a self-continuation, a
     * scheduled check-back — inherits the conversation's recorded gate
     * ({@link IConversationMemory#getEmailApprovalGate()}): under {@code everyTurn}
     * it waits too. {@code firstContact} was decided by the mail that started the
     * conversation, so it never holds a later turn.
     *
     * @param newTurn
     *            whether this run starts a new step (not a rerun, not the
     *            conversation's start); only such a turn inherits a pause
     */
    public static Policy preRunRequested(IConversationMemory memory, List<IData<?>> lifecycleData, boolean newTurn) {
        if (memory == null || lifecycleData == null) {
            return null;
        }
        boolean tainted = isTainted(memory);
        boolean fresh = false;
        Policy requested = null;
        for (IData<?> datum : lifecycleData) {
            if (datum == null) {
                continue;
            }
            if (STEP_KEY.equals(datum.getKey())) {
                fresh = true;
                Policy policy = parse(datum.getResult());
                requested = policy != null && policy.preRun() ? policy : null;
            } else if (TAINT_STEP_KEY.equals(datum.getKey()) && EMAIL_TAINT.equals(stepTaint(datum))) {
                tainted = true;
            }
        }
        if (!tainted) {
            return null;
        }
        if (fresh || !newTurn) {
            return requested;
        }
        Map<String, Object> recorded = memory.getEmailApprovalGate();
        Policy inherited = recorded == null || recorded.isEmpty() ? null : parse(recorded);
        if (inherited == null || !POLICY_EVERY_TURN.equalsIgnoreCase(inherited.policy())) {
            return null;
        }
        return new Policy(inherited.policy(), inherited.readOnlyTools(), true, inherited.rejectedReply(), INHERITED_PRE_RUN_REASON, null,
                inherited.readOnlyOnly());
    }

    /**
     * A copy of the turn's tool-approval config the tool loop can pause with while
     * the email gate is armed: an empty config instead of none (an agent without
     * {@code toolApprovals}, or the tool-HITL kill switch), so the pause machinery
     * (call ids, the pause budget, the batch) is in force. What the agent's gate
     * itself gates is unchanged: an empty {@code requireApproval} gates nothing.
     */
    public static ToolApprovalsConfig ensureConfig(Policy gate, ToolApprovalsConfig effective) {
        if (gate == null || effective != null) {
            return effective;
        }
        return new ToolApprovalsConfig();
    }

    /**
     * The agent gate's split of a batch, with every allowed call that is not
     * read-only moved to the gated side. Calls the agent gated stay gated.
     */
    public static ToolApprovalGate.GateResult overlay(Policy gate, ToolApprovalGate.GateResult result, Map<String, String> toolSources,
                                                      Map<String, String> toolEndpoints) {
        return overlay(gate, result, toolSources, toolEndpoints, null);
    }

    /**
     * As {@link #overlay(Policy, ToolApprovalGate.GateResult, Map, Map)}, with the
     * calls in the order the model requested them: the gated calls keep that order,
     * so approving them runs a delete before the create that follows it, as it did
     * before the email gate added to them.
     */
    public static ToolApprovalGate.GateResult overlay(Policy gate, ToolApprovalGate.GateResult result, Map<String, String> toolSources,
                                                      Map<String, String> toolEndpoints, List<ToolExecutionRequest> requestedOrder) {
        if (gate == null || result == null || result.allowed().isEmpty()) {
            return result;
        }
        List<ToolExecutionRequest> gated = new ArrayList<>(result.gated());
        List<ToolExecutionRequest> allowed = new ArrayList<>();
        Map<String, String> reasons = new HashMap<>(result.gateReasonByCallId());
        for (ToolExecutionRequest request : result.allowed()) {
            if (request.name() == null) {
                // A malformed call names no tool; it runs nothing ("tool not found").
                allowed.add(request);
                continue;
            }
            List<String> addresses = ToolApprovalGate.addressesOf(request.name(), toolSources != null ? toolSources : Map.of(),
                    toolEndpoints != null ? toolEndpoints : Map.of());
            if (gate.isReadOnly(addresses) || isLoopControl(request.name(), toolSources)) {
                allowed.add(request);
            } else {
                gated.add(request);
                if (request.id() != null && !request.id().isBlank()) {
                    reasons.put(request.id(), GATE_REASON);
                }
            }
        }
        if (allowed.size() == result.allowed().size()) {
            return result;
        }
        if (requestedOrder != null && !requestedOrder.isEmpty()) {
            Map<ToolExecutionRequest, Integer> position = new IdentityHashMap<>();
            for (int i = 0; i < requestedOrder.size(); i++) {
                position.putIfAbsent(requestedOrder.get(i), i);
            }
            gated.sort(Comparator.comparingInt(request -> position.getOrDefault(request, Integer.MAX_VALUE)));
        }
        return new ToolApprovalGate.GateResult(gated, allowed, reasons, result.mandatoryByCallId());
    }

    /**
     * Under {@link Policy#readOnlyOnly()}, the gated side of a batch is refused
     * instead of paused: the turn may use only {@code readOnlyTools}, and no
     * approver can widen that (v3 plan §7.3). Returns the calls to refuse — every
     * gated call, whichever gate gated it — or an empty list.
     */
    public static List<ToolExecutionRequest> refusedAsReadOnlyOnly(Policy gate, ToolApprovalGate.GateResult result) {
        if (gate == null || !gate.readOnlyOnly() || result == null) {
            return List.of();
        }
        return List.copyOf(result.gated());
    }

    /**
     * Whether a rule-driven call ({@code httpcalls}, {@code mcpcalls}) of the turn
     * {@code memory} is running must be refused: the email gate is armed and none
     * of the call's {@code addresses} is read-only.
     */
    public static boolean refusesRuleCall(IConversationMemory memory, List<String> addresses) {
        Policy gate = of(memory);
        return gate != null && !gate.isReadOnly(addresses);
    }

    /**
     * The addresses of a rule-driven httpcall, as the LLM loop addresses its http
     * tools: {@code http.<method>:<path>}, {@code http:<name>}, {@code <name>}.
     * {@code path} is expected normalised as the http tools' endpoints are
     * ({@code HttpCallToolsProvider.normalizeEndpointPath}); a leading slash is
     * added here only as a last resort.
     */
    public static List<String> httpCallAddresses(String name, String method, String path) {
        List<String> addresses = new ArrayList<>(3);
        if (method != null && path != null) {
            String normalised = path.startsWith("/") ? path : "/" + path;
            addresses.add("http." + method.toLowerCase(Locale.ROOT) + ":" + normalised);
        }
        if (name != null) {
            addresses.add("http:" + name);
            addresses.add(name);
        }
        return addresses;
    }

    /**
     * The addresses of a rule-driven mcpcall: {@code mcp:<tool>}, {@code <tool>}
     * and the call's own name.
     */
    public static List<String> mcpCallAddresses(String callName, String toolName) {
        List<String> addresses = new ArrayList<>(3);
        if (toolName != null) {
            addresses.add("mcp:" + toolName);
            addresses.add(toolName);
        }
        if (callName != null && !callName.equals(toolName)) {
            addresses.add(callName);
        }
        return addresses;
    }

    /**
     * Whether the paused tool batch holds a call this gate gated.
     */
    public static boolean gatedByEmail(Map<String, String> gateReasonByCallId) {
        return gateReasonByCallId != null && gateReasonByCallId.containsValue(GATE_REASON);
    }

    private static boolean isTainted(IConversationMemory memory) {
        return TurnOrigin.EMAIL.equals(memory.getOrigin()) || TurnOrigin.currentIsEmail();
    }

    /**
     * The gate a stored value describes: null only for an explicit
     * {@code policy: "none"}. A value of any other shape — no map, no policy, a
     * policy EDDI does not know, a {@code readOnlyTools} that is not a list — is
     * {@link #FAIL_CLOSED}: the key is reserved to the email channel, so a value
     * that cannot be read is a fault, and a fault must not lift the gate.
     */
    @SuppressWarnings("unchecked")
    static Policy parse(Object stored) {
        try {
            Object value = stored;
            if (value instanceof Context context) {
                value = context.getValue();
            } else if (value instanceof Map<?, ?> map && map.containsKey("value") && !map.containsKey(FIELD_POLICY)) {
                value = map.get("value");
            }
            if (!(value instanceof Map<?, ?> raw)) {
                return FAIL_CLOSED;
            }
            Map<String, Object> map = (Map<String, Object>) raw;
            Object policy = map.get(FIELD_POLICY);
            if (policy == null) {
                return FAIL_CLOSED;
            }
            String name = String.valueOf(policy).trim();
            if (POLICY_NONE.equalsIgnoreCase(name)) {
                return null;
            }
            if (KNOWN_POLICIES.stream().noneMatch(name::equalsIgnoreCase)) {
                return FAIL_CLOSED;
            }
            Object rawReadOnly = map.get(FIELD_READ_ONLY);
            if (rawReadOnly != null && !(rawReadOnly instanceof List<?>)) {
                return FAIL_CLOSED;
            }
            List<String> readOnly = new ArrayList<>();
            if (rawReadOnly instanceof List<?> list) {
                for (Object entry : list) {
                    if (entry != null && !String.valueOf(entry).isBlank()) {
                        readOnly.add(String.valueOf(entry).trim());
                    }
                }
            }
            Object preRun = map.get(FIELD_PRE_RUN);
            Object rejected = map.get(FIELD_REJECTED_REPLY);
            Object reason = map.get(FIELD_PAUSE_REASON);
            Map<String, Object> mail = map.get(FIELD_MAIL) instanceof Map<?, ?> held ? (Map<String, Object>) held : null;
            Object readOnlyOnly = map.get(FIELD_READ_ONLY_ONLY);
            return new Policy(name, readOnly, Boolean.TRUE.equals(preRun) || "true".equalsIgnoreCase(String.valueOf(preRun)),
                    rejected == null ? null : String.valueOf(rejected), reason == null ? null : String.valueOf(reason), mail,
                    Boolean.TRUE.equals(readOnlyOnly) || "true".equalsIgnoreCase(String.valueOf(readOnlyOnly)));
        } catch (RuntimeException e) {
            return FAIL_CLOSED;
        }
    }

    /** Label of the approval-context item that shows the approver a held mail. */
    public static final String HELD_MAIL_LABEL = "Mail";
    /** Source of that item ({@code RenderedApprovalContext.Item#getSource}). */
    public static final String HELD_MAIL_SOURCE = "email";

    /**
     * The held mail as the approver reads it: the sender's address, whether it was
     * authenticated, then the name the sender gave, in quotes; subject, attachment
     * names, then the start of the text. Each value stays on the line of its label.
     * Data only — the values are never treated as a template.
     *
     * @return the text, or null when {@code mail} is null
     */
    public static String heldMailText(Map<String, Object> mail) {
        if (mail == null) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        Object fromName = mail.get("fromName");
        Object from = mail.get("from");
        text.append("From: <").append(from == null ? "unknown" : oneLine(from)).append('>');
        text.append(Boolean.TRUE.equals(mail.get("authenticated")) ? " (authenticated)" : " (not authenticated)");
        if (fromName != null && !String.valueOf(fromName).isBlank()) {
            text.append(", name given: \"").append(oneLine(fromName).replace('"', '\'')).append('"');
        }
        text.append('\n');
        Object subject = mail.get("subject");
        text.append("Subject: ").append(subject == null ? "" : oneLine(subject)).append('\n');
        if (mail.get("attachments") instanceof List<?> attachments && !attachments.isEmpty()) {
            text.append("Attachments: ");
            for (int i = 0; i < attachments.size(); i++) {
                text.append(i > 0 ? ", " : "").append(oneLine(attachments.get(i)));
            }
            text.append('\n');
        }
        Object excerpt = mail.get("excerpt");
        if (excerpt != null && !String.valueOf(excerpt).isBlank()) {
            text.append('\n').append(excerpt);
            if (Boolean.TRUE.equals(mail.get("excerptTruncated"))) {
                text.append("\n[…]");
            }
        }
        return text.toString();
    }

    /** Without line breaks, other control characters and marks that turn text. */
    private static String oneLine(Object value) {
        return NOT_ON_ONE_LINE.matcher(String.valueOf(value)).replaceAll(" ").strip();
    }

    private static final Pattern NOT_ON_ONE_LINE = Pattern
            .compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\x{061C}\\x{200E}\\x{200F}\\x{202A}-\\x{202E}\\x{2066}-\\x{2069}]+");

    /** The policies a gate can carry ({@code ChannelTarget.ApprovalPolicy}). */
    private static final Set<String> KNOWN_POLICIES = Set.of(POLICY_ACTIONS, "firstContact", POLICY_EVERY_TURN);
}
