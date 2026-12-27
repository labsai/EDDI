/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * The record of one run of an agent test suite — evidence that a given agent
 * version behaved (or did not behave) as its suite says.
 * <p>
 * Not configuration: runs are written by the runner, never edited, and kept for
 * a bounded number per agent ({@code eddi.agent-tests.max-runs-per-agent}).
 *
 * @param id
 *            run id, assigned on creation
 * @param suiteId
 *            the suite that ran
 * @param suiteVersion
 *            its version
 * @param suiteName
 *            its name at the time, for display
 * @param agentId
 *            the agent under test
 * @param agentVersion
 *            the version that was deployed to the {@code test} environment and
 *            ran
 * @param status
 *            {@link Status}
 * @param startedBy
 *            principal that started the run, or {@code system:*}
 * @param startedAt
 *            epoch milliseconds; also the listing sort key
 * @param finishedAt
 *            epoch milliseconds, absent while running
 * @param durationMs
 *            wall time of the run
 * @param totalCostUsd
 *            summed {@code audit:cost} of every turn, including each
 *            conversation's start turn
 * @param maxCostPerRun
 *            the ceiling that applied
 * @param costCeilingReached
 *            the run stopped early because of it
 * @param models
 *            distinct model names the turns reported ({@code audit:model_name})
 * @param casesTotal
 *            number of cases
 * @param casesPassed
 *            cases that met their pass rate
 * @param casesFailed
 *            cases that did not
 * @param cases
 *            per-case results
 * @param keepConversations
 *            whether the test conversations were kept after the run
 * @param error
 *            why the run could not complete, for {@link Status#ERROR},
 *            {@link Status#ABORTED} and {@link Status#CANCELLED}
 * @param ownerNode
 *            the node executing the run, as {@code <nodeId>/<bootId>}; absent
 *            on runs recorded before 6.6
 * @param heartbeatAt
 *            epoch milliseconds of the owner's last sign of life while the run
 *            is {@code RUNNING}; a run whose heartbeat has gone stale is an
 *            orphan any node may close
 * @param cancelledBy
 *            the principal that asked to cancel the run, whatever became of it
 *            afterwards; absent when nobody did, and on runs recorded before
 *            this field, whose {@code error} alone names them
 * @param conversationCleanup
 *            {@link #CLEANUP_PENDING} on a run that has ended but left test
 *            conversations to delete, because it was closed before its owner
 *            finished it or a delete failed; absent when none are left, and
 *            when the conversations are to be kept. Says nothing about the
 *            result of the run
 * @since 6.5.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentTestRun(String id, String suiteId, Integer suiteVersion, String suiteName, String agentId, Integer agentVersion,
        Status status, String startedBy, Long startedAt, Long finishedAt, Long durationMs, Double totalCostUsd, Double maxCostPerRun,
        Boolean costCeilingReached, List<String> models, Integer casesTotal, Integer casesPassed, Integer casesFailed,
        List<CaseResult> cases, Boolean keepConversations, String error, String ownerNode, Long heartbeatAt, String cancelledBy,
        String conversationCleanup) {

    /** The {@link #conversationCleanup} of a closed run with conversations left. */
    public static final String CLEANUP_PENDING = "PENDING";

    public enum Status {
        /** Accepted and executing. */
        RUNNING,
        /** Every case met its pass rate. */
        PASSED,
        /** At least one case did not, or the cost ceiling stopped the run. */
        FAILED,
        /** The run could not be executed (agent not deployable, runner failure). */
        ERROR,
        /**
         * The node executing the run stopped before it finished (restart, crash); found
         * {@code RUNNING} at the next startup. Its results are incomplete.
         */
        ABORTED,
        /**
         * Stopped on request ({@code POST /agenttests/runs/{runId}/cancel}). The cases
         * that finished keep their results; the rest did not run to the end.
         */
        CANCELLED
    }

    /** A run that nobody asked to cancel. */
    public AgentTestRun(String id, String suiteId, Integer suiteVersion, String suiteName, String agentId, Integer agentVersion, Status status,
            String startedBy, Long startedAt, Long finishedAt, Long durationMs, Double totalCostUsd, Double maxCostPerRun,
            Boolean costCeilingReached, List<String> models, Integer casesTotal, Integer casesPassed, Integer casesFailed, List<CaseResult> cases,
            Boolean keepConversations, String error, String ownerNode, Long heartbeatAt) {
        this(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, status, startedBy, startedAt, finishedAt, durationMs, totalCostUsd,
                maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases, keepConversations, error, ownerNode,
                heartbeatAt, null, null);
    }

    /**
     * This run, finished as {@link Status#ABORTED} with {@code reason}. The
     * heartbeat is cleared, so the owner's next compare-and-swap on it fails and
     * the owner learns its run was closed. Who asked to cancel it stays recorded.
     * Unless its conversations are to be kept, the run says that they still have to
     * be deleted: its owner may be gone before it does so.
     */
    public AgentTestRun aborted(String reason, long now) {
        return new AgentTestRun(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, Status.ABORTED, startedBy, startedAt, now,
                startedAt != null ? now - startedAt : null, totalCostUsd, maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed,
                casesFailed, cases, keepConversations, reason, ownerNode, null, cancelledBy,
                Boolean.TRUE.equals(keepConversations) ? null : CLEANUP_PENDING);
    }

    public AgentTestRun withId(String newId) {
        return new AgentTestRun(newId, suiteId, suiteVersion, suiteName, agentId, agentVersion, status, startedBy, startedAt, finishedAt,
                durationMs, totalCostUsd, maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases,
                keepConversations, error, ownerNode, heartbeatAt, cancelledBy, conversationCleanup);
    }

    /** The {@link #error} of a cancelled run whose canceller is not recorded. */
    public static final String CANCELLED_TEXT = "Cancelled before it finished; the cases that did not run to the end are failed.";

    /** The {@link #error} of a run that {@code who} cancelled. */
    public static String cancelledText(String who) {
        return "Cancelled by " + who + " before it finished; the cases that did not run to the end are failed.";
    }

    /**
     * This run naming {@code pseudonym} wherever it named {@code person}: as the
     * principal that started it and as the one that cancelled it. The heartbeat
     * moves by one, so a writer that read the run before this change does not
     * overwrite it.
     */
    public AgentTestRun withoutPerson(String person, String pseudonym) {
        return new AgentTestRun(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, status,
                person.equals(startedBy) ? pseudonym : startedBy, startedAt, finishedAt, durationMs, totalCostUsd, maxCostPerRun,
                costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases, keepConversations,
                cancelledText(person).equals(error) ? cancelledText(pseudonym) : error, ownerNode, heartbeatAt != null ? heartbeatAt + 1 : null,
                person.equals(cancelledBy) ? pseudonym : cancelledBy, conversationCleanup);
    }

    /** Whether {@code person} asked to cancel this run. */
    public boolean isCancelledBy(String person) {
        return person.equals(cancelledBy) || cancelledText(person).equals(error);
    }

    /** This run with another {@link #error} and {@link #cancelledBy}. */
    public AgentTestRun withCancellation(String text, String who) {
        return new AgentTestRun(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, status, startedBy, startedAt, finishedAt,
                durationMs, totalCostUsd, maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases,
                keepConversations, text, ownerNode, heartbeatAt, who, conversationCleanup);
    }

    /** This run with a fresh heartbeat. */
    public AgentTestRun withHeartbeat(long now) {
        return new AgentTestRun(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, status, startedBy, startedAt, finishedAt,
                durationMs, totalCostUsd, maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases,
                keepConversations, error, ownerNode, now, cancelledBy, conversationCleanup);
    }

    /** This run while test conversations of it still have to be deleted. */
    public AgentTestRun withPendingCleanup() {
        return withCleanup(CLEANUP_PENDING);
    }

    /** This run once its test conversations are deleted. */
    public AgentTestRun withoutPendingCleanup() {
        return withCleanup(null);
    }

    private AgentTestRun withCleanup(String cleanup) {
        return new AgentTestRun(id, suiteId, suiteVersion, suiteName, agentId, agentVersion, status, startedBy, startedAt, finishedAt,
                durationMs, totalCostUsd, maxCostPerRun, costCeilingReached, models, casesTotal, casesPassed, casesFailed, cases,
                keepConversations, error, ownerNode, heartbeatAt, cancelledBy, cleanup);
    }

    /**
     * @param name
     *            the case name
     * @param repetitions
     *            how often it ran
     * @param passRate
     *            the fraction that had to pass
     * @param passedRepetitions
     *            how many did
     * @param passed
     *            {@code passedRepetitions / repetitions >= passRate}
     * @param attempts
     *            one entry per repetition
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CaseResult(String name, int repetitions, double passRate, int passedRepetitions, boolean passed,
            List<AttemptResult> attempts) {
    }

    /**
     * One repetition of a case — one conversation.
     *
     * @param repetition
     *            1-based
     * @param conversationId
     *            the test conversation; only kept when the conversations were
     * @param passed
     *            every turn passed and nothing unmocked was called
     * @param costUsd
     *            this conversation's cost
     * @param durationMs
     *            wall time
     * @param finalState
     *            the conversation state after the last executed turn
     * @param unmockedToolCalls
     *            tools called without a mock while unmocked calls fail — each one
     *            fails the attempt, and none of them was executed
     * @param turns
     *            per-turn results
     * @param error
     *            why the attempt could not run to the end
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AttemptResult(int repetition, String conversationId, boolean passed, double costUsd, long durationMs, String finalState,
            List<String> unmockedToolCalls, List<TurnResult> turns, String error) {
    }

    /**
     * @param index
     *            1-based turn number within the case
     * @param input
     *            what was sent
     * @param passed
     *            every expectation held
     * @param costUsd
     *            the turn's {@code audit:cost}
     * @param durationMs
     *            wall time
     * @param actions
     *            the actions that fired
     * @param output
     *            the output text, truncated
     * @param toolCalls
     *            the tools called, in order
     * @param conversationState
     *            the state after the turn
     * @param failures
     *            the expectations that did not hold
     * @param toolCallDetails
     *            every tool call of the turn with its arguments, redacted and
     *            bounded; absent when the turn called no tool
     * @param approvals
     *            the HITL pauses of the turn and how each was decided; absent when
     *            the turn did not pause
     * @param captured
     *            the values captured from the turn's tool results, as text; absent
     *            when the turn captured nothing
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnResult(int index, String input, boolean passed, double costUsd, long durationMs, List<String> actions, String output,
            List<String> toolCalls, String conversationState, List<ExpectationFailure> failures, List<ToolCallDetail> toolCallDetails,
            List<ApprovalRecord> approvals, Map<String, String> captured) {

        public TurnResult(int index, String input, boolean passed, double costUsd, long durationMs, List<String> actions, String output,
                List<String> toolCalls, String conversationState, List<ExpectationFailure> failures) {
            this(index, input, passed, costUsd, durationMs, actions, output, toolCalls, conversationState, failures, null, null, null);
        }
    }

    /**
     * One tool call of a turn.
     *
     * @param tool
     *            the name it was called by
     * @param arguments
     *            its JSON arguments, secret-redacted and cut to a bound; absent
     *            when it had none, or when the run's budget for recorded arguments
     *            was spent
     * @param argumentsTruncated
     *            {@code true} when the arguments were cut or left out
     * @param outcome
     *            {@code MOCKED}, {@code LIVE}, {@code NOT_EXECUTED} or
     *            {@code BLOCKED}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolCallDetail(String tool, String arguments, Boolean argumentsTruncated, String outcome) {
    }

    /**
     * One HITL pause of a turn.
     *
     * @param pauseType
     *            {@code TOOL_CALL} or {@code RULE}
     * @param pauseId
     *            the pause's id
     * @param calls
     *            the gated calls of a tool pause
     * @param decision
     *            {@code APPROVED}, {@code REJECTED}, {@code TIMEOUT}; absent when
     *            the suite named no decision and the pause was left waiting
     * @param timeoutPolicy
     *            for a {@code TIMEOUT}: the pause's effective policy, which decided
     *            it
     * @param stateAfter
     *            the conversation state once the decision was applied
     * @param error
     *            why the decision could not be applied
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalRecord(String pauseType, String pauseId, List<GatedCall> calls, String decision, String timeoutPolicy,
            String stateAfter, String error) {
    }

    /**
     * A tool call that waited for approval.
     *
     * @param callId
     *            the call id the model gave it
     * @param tool
     *            the tool name
     * @param arguments
     *            its arguments as an approver sees them (redacted), bounded
     * @param argumentsTruncated
     *            {@code true} when the arguments were cut or left out
     * @param decision
     *            {@code APPROVED} or {@code REJECTED} as sent; absent for a timeout
     *            or when nothing was decided
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GatedCall(String callId, String tool, String arguments, Boolean argumentsTruncated, String decision) {
    }

    /**
     * One expectation that did not hold.
     *
     * @param expectation
     *            which one, e.g. {@code actionsContain}, {@code properties.city}
     * @param expected
     *            what the suite asked for
     * @param actual
     *            what the turn produced
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExpectationFailure(String expectation, Object expected, Object actual) {
    }
}
