/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agenttests.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * A suite of "golden conversations" for one agent: scripted turns, what each
 * turn is expected to do, and the tool responses to substitute while it runs.
 * <p>
 * Stored as a versioned configuration document like every other config, so a
 * suite has a history and can travel with its agent later. The runner that
 * executes it is {@code AgentTestRunner}; this record is pure data.
 * <p>
 * Every field is optional on the wire. Absent means the default documented on
 * the field, which is what {@link Defaults#EFFECTIVE} spells out — a suite
 * written before a field existed runs exactly as it did.
 *
 * @param name
 *            human-readable name of the suite
 * @param description
 *            free text for the author
 * @param defaults
 *            per-case defaults (tool mode, repetitions, pass rate, timeouts)
 * @param maxCostPerRun
 *            dollar ceiling for one run of the whole suite, checked between
 *            turns; default {@value #DEFAULT_MAX_COST_PER_RUN}
 * @param toolMocks
 *            the tool responses a run substitutes for real calls
 * @param cases
 *            the scripted conversations
 * @since 6.5.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentTestSuite(String name, String description, Defaults defaults, Double maxCostPerRun, List<ToolMock> toolMocks,
        List<TestCase> cases) {

    /** Dollar ceiling for one run when {@link #maxCostPerRun} is absent. */
    public static final double DEFAULT_MAX_COST_PER_RUN = 1.0;

    /**
     * Substitute mocks for tool calls; unmocked calls follow {@code unmockedTools}.
     */
    public static final String TOOL_MODE_MOCK = "mock";

    /** Every tool call runs for real. An explicit opt-in. */
    public static final String TOOL_MODE_LIVE = "live";

    /** An unmocked call is not executed and fails the case. */
    public static final String UNMOCKED_FAIL = "fail";

    /** An unmocked call runs for real. An explicit opt-in. */
    public static final String UNMOCKED_LIVE = "live";

    /**
     * Output characters a turn result keeps when {@code maxOutputChars} is absent.
     */
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 2_000;

    /**
     * Approve the pause: every gated call runs, unless {@code perCall} says
     * otherwise.
     */
    public static final String DECISION_APPROVED = "APPROVED";

    /**
     * Reject the pause: no gated call runs, unless {@code perCall} says otherwise.
     */
    public static final String DECISION_REJECTED = "REJECTED";

    /** Let the pause time out: the agent's effective timeout policy decides it. */
    public static final String DECISION_TIMEOUT = "TIMEOUT";

    public double effectiveMaxCostPerRun() {
        return maxCostPerRun != null ? maxCostPerRun : DEFAULT_MAX_COST_PER_RUN;
    }

    public Defaults effectiveDefaults() {
        return Defaults.EFFECTIVE.overriddenBy(defaults);
    }

    /**
     * Per-case defaults. A case may override {@code repetitions} and
     * {@code passRate}.
     *
     * @param toolMode
     *            {@value AgentTestSuite#TOOL_MODE_MOCK} (default) or
     *            {@value AgentTestSuite#TOOL_MODE_LIVE}
     * @param unmockedTools
     *            {@value AgentTestSuite#UNMOCKED_FAIL} (default) or
     *            {@value AgentTestSuite#UNMOCKED_LIVE}
     * @param repetitions
     *            how often each case runs (default 1)
     * @param passRate
     *            fraction of repetitions that must pass, 0..1 (default 1.0)
     * @param turnTimeoutSeconds
     *            how long one turn may take before it counts as failed (default
     *            120); a turn that pauses and is resumed shares this budget
     * @param approval
     *            how a HITL pause is decided when neither the turn nor its case
     *            names a decision; absent leaves a pause undecided, as before
     * @param maxOutputChars
     *            how much of a turn's output text the run record keeps (default
     *            {@value AgentTestSuite#DEFAULT_MAX_OUTPUT_CHARS})
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Defaults(String toolMode, String unmockedTools, Integer repetitions, Double passRate, Integer turnTimeoutSeconds,
            Approval approval, Integer maxOutputChars) {

        public static final Defaults EFFECTIVE = new Defaults(TOOL_MODE_MOCK, UNMOCKED_FAIL, 1, 1.0, 120, null, DEFAULT_MAX_OUTPUT_CHARS);

        /**
         * The fields that existed before {@code approval} and {@code maxOutputChars}.
         */
        public Defaults(String toolMode, String unmockedTools, Integer repetitions, Double passRate, Integer turnTimeoutSeconds) {
            this(toolMode, unmockedTools, repetitions, passRate, turnTimeoutSeconds, null, null);
        }

        /** This record with every non-null field of {@code other} applied on top. */
        public Defaults overriddenBy(Defaults other) {
            if (other == null) {
                return this;
            }
            return new Defaults(other.toolMode != null ? other.toolMode : toolMode,
                    other.unmockedTools != null ? other.unmockedTools : unmockedTools,
                    other.repetitions != null ? other.repetitions : repetitions,
                    other.passRate != null ? other.passRate : passRate,
                    other.turnTimeoutSeconds != null ? other.turnTimeoutSeconds : turnTimeoutSeconds,
                    other.approval != null ? other.approval : approval,
                    other.maxOutputChars != null ? other.maxOutputChars : maxOutputChars);
        }
    }

    /**
     * A substitute response for a tool call.
     *
     * @param tool
     *            the tool name as the agent calls it — an httpcall's {@code name},
     *            an MCP tool name, a built-in tool name
     * @param argsSubset
     *            only calls whose arguments contain these key/values match; absent
     *            matches any call. Applies to LLM tool calls — rule-triggered
     *            httpcalls and MCP calls match on {@code tool} alone
     * @param response
     *            what the call returns instead of running
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMock(String tool, Map<String, Object> argsSubset, MockResponse response) {
    }

    /**
     * The shape an httpcall returns — {@code httpCode} and {@code body} — used for
     * every tool source: an MCP or built-in tool receives {@code body} (a string
     * as-is, anything else as JSON).
     *
     * @param httpCode
     *            default 200
     * @param body
     *            string, number, object or array
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MockResponse(Integer httpCode, Object body) {
        public int effectiveHttpCode() {
            return httpCode != null ? httpCode : 200;
        }
    }

    /**
     * One scripted conversation.
     *
     * @param name
     *            shown in results
     * @param context
     *            context values sent with every turn (string → string context, map
     *            → object, list → array)
     * @param repetitions
     *            overrides {@link Defaults#repetitions}
     * @param passRate
     *            overrides {@link Defaults#passRate}
     * @param turns
     *            the user inputs and their expectations, in order
     * @param approval
     *            how a pause of this case is decided when the turn names no
     *            decision; overrides {@link Defaults#approval}
     * @param secretContext
     *            values sent as <em>secret</em> context with every turn, and sent
     *            again when a pause is resumed (the engine replaces secret context
     *            with a placeholder when a turn pauses). Each value is a
     *            {@code ${vault:...}} reference, resolved in memory for the agent
     *            under test when it is sent, or a fixture marker
     *            ({@code fixture-…}) sent as it is — never a stored credential
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TestCase(String name, Map<String, Object> context, Integer repetitions, Double passRate, List<Turn> turns, Approval approval,
            Map<String, String> secretContext) {

        public TestCase(String name, Map<String, Object> context, Integer repetitions, Double passRate, List<Turn> turns) {
            this(name, context, repetitions, passRate, turns, null, null);
        }
    }

    /**
     * One user input.
     *
     * @param input
     *            the text the user sends
     * @param context
     *            extra context values for this turn only, on top of the case's
     * @param expect
     *            what must be true after the turn; absent asserts nothing
     * @param approval
     *            how a HITL pause of this turn is decided; overrides the case's and
     *            the suite's default. Absent everywhere: the pause is left
     *            undecided and the case stops there, as before
     * @param capture
     *            values to take from this turn's tool results, by name; a later
     *            turn's {@code argsSubset} refers to one as {@code ${name}}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Turn(String input, Map<String, Object> context, Expectation expect, Approval approval, Map<String, Capture> capture) {

        public Turn(String input, Map<String, Object> context, Expectation expect) {
            this(input, context, expect, null, null);
        }
    }

    /**
     * How the runner decides a HITL pause: a gated tool call
     * ({@code hitlConfig.toolApprovals}) or a turn-level
     * {@code PAUSE_CONVERSATION}. The decision goes through the resume the REST
     * {@code /agents/{conversationId}/resume} uses; {@code TIMEOUT} runs the
     * pause's real timeout policy without waiting for it.
     *
     * @param decision
     *            {@value AgentTestSuite#DECISION_APPROVED},
     *            {@value AgentTestSuite#DECISION_REJECTED} or
     *            {@value AgentTestSuite#DECISION_TIMEOUT}
     * @param note
     *            the reviewer's note; a rejected tool call hands it to the model
     * @param perCall
     *            per gated call, keyed by tool name or by {@code callId}: APPROVED
     *            or REJECTED. Calls not listed take {@code decision}. Tool pauses
     *            only, and not with {@code TIMEOUT}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Approval(String decision, String note, Map<String, CallApproval> perCall) {
    }

    /**
     * @param decision
     *            {@value AgentTestSuite#DECISION_APPROVED} or
     *            {@value AgentTestSuite#DECISION_REJECTED}
     * @param note
     *            this call's note; a rejection without one uses the pause's note
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CallApproval(String decision, String note) {
    }

    /**
     * A value taken from a tool result of the turn.
     *
     * @param tool
     *            the tool whose result to read; absent: the first result the path
     *            resolves in
     * @param path
     *            JSONPath-lite: {@code $}, then {@code .name} and {@code [index]}
     *            steps, e.g. {@code $.body.data.course.id}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Capture(String tool, String path) {
    }

    /**
     * Assertions on one turn. Every present field must hold.
     *
     * @param actionsContain
     *            every listed action fired this turn
     * @param actionsExact
     *            exactly these actions fired this turn, in this order
     * @param properties
     *            conversation property name → condition, read after the turn
     * @param outputContains
     *            the turn's output text contains this (case-sensitive)
     * @param outputMatches
     *            the turn's output text matches this regex (find, not full match)
     * @param toolCalled
     *            each listed tool was called this turn (optionally with these
     *            arguments)
     * @param toolNotCalled
     *            none of these tools was called this turn
     * @param maxToolCalls
     *            at most this many tool calls this turn
     * @param maxCostUsd
     *            the turn cost at most this much
     * @param conversationState
     *            the conversation state after the turn, e.g. {@code READY},
     *            {@code AWAITING_HUMAN}, {@code ENDED}
     * @param approvalRequested
     *            each listed tool call was gated for human approval this turn
     *            (optionally with these arguments)
     * @param noApprovalRequested
     *            {@code true}: the turn did not pause for a human at all
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Expectation(List<String> actionsContain, List<String> actionsExact, Map<String, PropertyExpectation> properties,
            String outputContains, String outputMatches, List<ToolCallExpectation> toolCalled, List<String> toolNotCalled,
            Integer maxToolCalls, Double maxCostUsd, String conversationState, List<ToolCallExpectation> approvalRequested,
            Boolean noApprovalRequested) {

        public Expectation(List<String> actionsContain, List<String> actionsExact, Map<String, PropertyExpectation> properties,
                String outputContains, String outputMatches, List<ToolCallExpectation> toolCalled, List<String> toolNotCalled,
                Integer maxToolCalls, Double maxCostUsd, String conversationState) {
            this(actionsContain, actionsExact, properties, outputContains, outputMatches, toolCalled, toolNotCalled, maxToolCalls,
                    maxCostUsd, conversationState, null, null);
        }
    }

    /**
     * A condition on one conversation property. Exactly one field is expected to be
     * set; when several are, all must hold.
     *
     * @param equalTo
     *            JSON {@code equals}: the property's value equals this (string,
     *            number, boolean, object or list)
     * @param matches
     *            the property's value, as text, matches this regex
     * @param exists
     *            {@code true}: the property is set
     * @param absent
     *            {@code true}: the property is not set
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PropertyExpectation(@JsonProperty("equals") Object equalTo, String matches, Boolean exists, Boolean absent) {
    }

    /**
     * @param tool
     *            the tool name
     * @param argsSubset
     *            the call's arguments contain these key/values; absent matches any
     *            call of the tool. A value may be a numeric comparison
     *            ({@code {"gte": 21}}; {@code gt}, {@code gte}, {@code lt},
     *            {@code lte}) when the argument itself is not an object, and a
     *            string may name a captured value as {@code ${name}}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolCallExpectation(String tool, Map<String, Object> argsSubset) {
    }
}
