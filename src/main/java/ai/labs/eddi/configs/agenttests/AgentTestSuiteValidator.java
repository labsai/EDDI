/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Approval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.CallApproval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Capture;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.PropertyExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolCallExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolMock;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.engine.agenttests.AgentTestSecrets;
import ai.labs.eddi.engine.agenttests.BoundedRegex;
import ai.labs.eddi.engine.agenttests.CapturedValues;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Save-time checks for an {@link AgentTestSuite}. A violation is the author's
 * mistake, so it is an {@link IllegalArgumentException} — a 400 naming the
 * field, never a 500.
 * <p>
 * The caps exist because a suite is executed: every case × repetition is a real
 * conversation that can call a real model, and the run's result document has to
 * stay well below the 16 MB a MongoDB document may hold. They bound what one
 * run can cost before {@code maxCostPerRun} ever has to.
 *
 * @since 6.5.0
 */
public final class AgentTestSuiteValidator {

    public static final int MAX_CASES = 200;
    public static final int MAX_TURNS_PER_CASE = 50;
    public static final int MAX_REPETITIONS = 20;
    /** Turns one run may execute in total, cases × repetitions × turns. */
    public static final int MAX_TURNS_PER_RUN = 2_000;
    public static final int MAX_TOOL_MOCKS = 500;
    public static final int MAX_INPUT_CHARS = 20_000;
    public static final int MAX_TURN_TIMEOUT_SECONDS = 900;
    public static final double MAX_COST_PER_RUN_CEILING = 100.0;

    /**
     * Longest regex an expectation may carry. Together with the time-bounded
     * matcher the runner uses, this is the ReDoS guard: a short pattern cannot
     * encode much backtracking, and the matcher gives up after a fixed time
     * regardless.
     */
    public static final int MAX_PATTERN_LENGTH = 500;

    /** Ceiling of {@code defaults.maxOutputChars}. */
    public static final int MAX_OUTPUT_CHARS = 20_000;
    /**
     * Output characters one run record may hold in total (turns ×
     * {@code maxOutputChars}), well below the 16 MB a MongoDB document may hold.
     */
    public static final long MAX_OUTPUT_CHARS_PER_RUN = 4_000_000L;
    public static final int MAX_PER_CALL_DECISIONS = 50;
    public static final int MAX_SECRET_CONTEXT_ENTRIES = 20;

    private static final Set<String> DECISIONS = Set.of(AgentTestSuite.DECISION_APPROVED, AgentTestSuite.DECISION_REJECTED,
            AgentTestSuite.DECISION_TIMEOUT);
    private static final Set<String> CALL_DECISIONS = Set.of(AgentTestSuite.DECISION_APPROVED, AgentTestSuite.DECISION_REJECTED);
    private static final Set<String> COMPARISONS = Set.of("gt", "gte", "lt", "lte");

    private static final Set<String> TOOL_MODES = Set.of(AgentTestSuite.TOOL_MODE_MOCK, AgentTestSuite.TOOL_MODE_LIVE);
    private static final Set<String> UNMOCKED_MODES = Set.of(AgentTestSuite.UNMOCKED_FAIL, AgentTestSuite.UNMOCKED_LIVE);
    private static final Set<String> CONVERSATION_STATES = Set.of("READY", "IN_PROGRESS", "ENDED", "EXECUTION_INTERRUPTED", "ERROR",
            "AWAITING_HUMAN");

    private AgentTestSuiteValidator() {
    }

    /**
     * @throws IllegalArgumentException
     *             naming the first violation
     */
    public static void validate(AgentTestSuite suite) {
        if (suite == null) {
            throw new IllegalArgumentException("A test suite body is required.");
        }
        // Written as "not inside the range" so NaN is refused too: every comparison
        // with NaN is false, so "< 0 || > ceiling" let it through, and the runner's
        // "spent > budget" check then never stopped a run.
        if (suite.maxCostPerRun() != null && !(suite.maxCostPerRun() >= 0 && suite.maxCostPerRun() <= MAX_COST_PER_RUN_CEILING)) {
            throw new IllegalArgumentException("maxCostPerRun must be between 0 and " + MAX_COST_PER_RUN_CEILING + " (USD).");
        }
        validateDefaults(suite.defaults());

        List<ToolMock> mocks = suite.toolMocks();
        if (mocks != null) {
            if (mocks.size() > MAX_TOOL_MOCKS) {
                throw new IllegalArgumentException("A suite may define at most " + MAX_TOOL_MOCKS + " toolMocks.");
            }
            for (int i = 0; i < mocks.size(); i++) {
                ToolMock mock = mocks.get(i);
                if (mock == null || isBlank(mock.tool())) {
                    throw new IllegalArgumentException("toolMocks[" + i + "].tool is required.");
                }
                if (mock.response() == null) {
                    throw new IllegalArgumentException("toolMocks[" + i + "].response is required.");
                }
                Integer code = mock.response().httpCode();
                if (code != null && (code < 100 || code > 599)) {
                    throw new IllegalArgumentException("toolMocks[" + i + "].response.httpCode must be a valid HTTP status.");
                }
            }
        }

        List<TestCase> cases = suite.cases();
        if (cases == null) {
            return;
        }
        if (cases.size() > MAX_CASES) {
            throw new IllegalArgumentException("A suite may define at most " + MAX_CASES + " cases.");
        }
        var effective = suite.effectiveDefaults();
        long totalTurns = 0;
        for (int c = 0; c < cases.size(); c++) {
            TestCase testCase = cases.get(c);
            String where = "cases[" + c + "]";
            if (testCase == null) {
                throw new IllegalArgumentException(where + " is empty.");
            }
            validateRepetitions(testCase.repetitions(), where + ".repetitions");
            validatePassRate(testCase.passRate(), where + ".passRate");
            validateApproval(testCase.approval(), where + ".approval");
            validateSecretContext(testCase, where);
            // Names captured by the turns so far: a turn may only name a value an
            // EARLIER turn captured (its own captures are taken after it ran).
            var captured = new HashSet<String>();
            List<Turn> turns = testCase.turns();
            if (turns == null || turns.isEmpty()) {
                throw new IllegalArgumentException(where + ".turns needs at least one turn.");
            }
            if (turns.size() > MAX_TURNS_PER_CASE) {
                throw new IllegalArgumentException(where + " has " + turns.size() + " turns; at most " + MAX_TURNS_PER_CASE + " are allowed.");
            }
            for (int t = 0; t < turns.size(); t++) {
                Turn turn = turns.get(t);
                String turnWhere = where + ".turns[" + t + "]";
                if (turn == null || turn.input() == null) {
                    throw new IllegalArgumentException(turnWhere + ".input is required (use \"\" for an empty input).");
                }
                if (turn.input().length() > MAX_INPUT_CHARS) {
                    throw new IllegalArgumentException(turnWhere + ".input is longer than " + MAX_INPUT_CHARS + " characters.");
                }
                validateExpectation(turn.expect(), turnWhere + ".expect");
                validateApproval(turn.approval(), turnWhere + ".approval");
                validateReferences(turn.expect(), turnWhere + ".expect", captured);
                validateCaptures(turn, turnWhere, captured);
            }
            int repetitions = testCase.repetitions() != null ? testCase.repetitions() : effective.repetitions();
            totalTurns += (long) repetitions * turns.size();
        }
        if (totalTurns > MAX_TURNS_PER_RUN) {
            throw new IllegalArgumentException("This suite would run " + totalTurns + " turns (cases × repetitions × turns); at most "
                    + MAX_TURNS_PER_RUN + " are allowed per run. Split it into several suites.");
        }
        long outputChars = totalTurns * effective.maxOutputChars();
        if (outputChars > MAX_OUTPUT_CHARS_PER_RUN) {
            throw new IllegalArgumentException("defaults.maxOutputChars × turns per run is " + outputChars + "; at most "
                    + MAX_OUTPUT_CHARS_PER_RUN + " output characters fit in one run record. Lower maxOutputChars or split the suite.");
        }
    }

    private static void validateApproval(Approval approval, String where) {
        if (approval == null) {
            return;
        }
        // Set.of(...).contains(null) throws: check for absence first.
        if (approval.decision() == null || !DECISIONS.contains(approval.decision())) {
            throw new IllegalArgumentException(where + ".decision must be one of " + DECISIONS + ".");
        }
        if (approval.note() != null && approval.note().length() > HitlDecision.MAX_NOTE_LENGTH) {
            throw new IllegalArgumentException(where + ".note is longer than " + HitlDecision.MAX_NOTE_LENGTH + " characters.");
        }
        Map<String, CallApproval> perCall = approval.perCall();
        if (perCall == null || perCall.isEmpty()) {
            return;
        }
        if (AgentTestSuite.DECISION_TIMEOUT.equals(approval.decision())) {
            throw new IllegalArgumentException(where + ".perCall cannot be combined with TIMEOUT: a timeout decides the whole pause.");
        }
        if (perCall.size() > MAX_PER_CALL_DECISIONS) {
            throw new IllegalArgumentException(where + ".perCall may list at most " + MAX_PER_CALL_DECISIONS + " calls.");
        }
        for (var entry : perCall.entrySet()) {
            String callWhere = where + ".perCall." + entry.getKey();
            if (isBlank(entry.getKey())) {
                throw new IllegalArgumentException(where + ".perCall has a blank tool name or callId.");
            }
            CallApproval call = entry.getValue();
            if (call == null || call.decision() == null || !CALL_DECISIONS.contains(call.decision())) {
                throw new IllegalArgumentException(callWhere + ".decision must be one of " + CALL_DECISIONS + ".");
            }
            if (call.note() != null && call.note().length() > ToolCallDecision.MAX_NOTE_LENGTH) {
                throw new IllegalArgumentException(callWhere + ".note is longer than " + ToolCallDecision.MAX_NOTE_LENGTH + " characters.");
            }
            // The engine refuses this combination (400) after the pause: say so now.
            if (AgentTestSuite.DECISION_REJECTED.equals(approval.decision()) && AgentTestSuite.DECISION_APPROVED.equals(call.decision())) {
                throw new IllegalArgumentException(callWhere + " approves a call of a REJECTED pause; set " + where
                        + ".decision to APPROVED to mix outcomes.");
            }
        }
    }

    private static void validateSecretContext(TestCase testCase, String where) {
        Map<String, String> secrets = testCase.secretContext();
        if (secrets == null) {
            return;
        }
        if (secrets.size() > MAX_SECRET_CONTEXT_ENTRIES) {
            throw new IllegalArgumentException(where + ".secretContext may hold at most " + MAX_SECRET_CONTEXT_ENTRIES + " entries.");
        }
        for (var entry : secrets.entrySet()) {
            if (isBlank(entry.getKey()) || entry.getValue() == null) {
                throw new IllegalArgumentException(where + ".secretContext needs a name and a value for every entry.");
            }
            // A stored suite never holds a credential: a vault reference (resolved for
            // the agent under test at run time) or a value that is a test token by
            // construction. Messages never echo the value: it may be a real secret.
            if (!AgentTestSecrets.isVaultReference(entry.getValue()) && !AgentTestSecrets.isFixture(entry.getValue())) {
                throw new IllegalArgumentException(where + ".secretContext." + entry.getKey()
                        + " must be a ${vault:...} reference or a fixture marker such as \"fixture-test-token\" "
                        + "(fixture- or fixture_ followed by letters, digits, '.', '_' or '-'); a credential is never stored in a suite.");
            }
            if (testCase.context() != null && testCase.context().containsKey(entry.getKey())) {
                throw new IllegalArgumentException(where + ".secretContext." + entry.getKey() + " is also a plain context value.");
            }
        }
    }

    private static void validateCaptures(Turn turn, String where, Set<String> captured) {
        Map<String, Capture> captures = turn.capture();
        if (captures == null) {
            return;
        }
        if (captures.size() > CapturedValues.MAX_CAPTURES_PER_TURN) {
            throw new IllegalArgumentException(where + ".capture may declare at most " + CapturedValues.MAX_CAPTURES_PER_TURN + " values.");
        }
        for (var entry : captures.entrySet()) {
            String captureWhere = where + ".capture." + entry.getKey();
            if (entry.getKey() == null || !CapturedValues.NAME.matcher(entry.getKey()).matches()) {
                throw new IllegalArgumentException(where + ".capture has an invalid name '" + entry.getKey()
                        + "': letters, digits and _, starting with a letter or _.");
            }
            Capture capture = entry.getValue();
            if (capture == null || isBlank(capture.path())) {
                throw new IllegalArgumentException(captureWhere + ".path is required.");
            }
            if (capture.path().length() > CapturedValues.MAX_PATH_LENGTH || !CapturedValues.PATH.matcher(capture.path()).matches()) {
                throw new IllegalArgumentException(captureWhere + ".path must be JSONPath-lite: $ followed by .name and [index] steps, "
                        + "e.g. $.body.data.id (at most " + CapturedValues.MAX_PATH_LENGTH + " characters).");
            }
        }
        captured.addAll(captures.keySet());
    }

    /**
     * Every ${name} an expectation uses must have been captured by an earlier turn.
     */
    private static void validateReferences(Expectation expect, String where, Set<String> captured) {
        if (expect == null) {
            return;
        }
        checkReferences(expect.toolCalled(), where + ".toolCalled", captured);
        checkReferences(expect.approvalRequested(), where + ".approvalRequested", captured);
    }

    private static void checkReferences(List<ToolCallExpectation> calls, String where, Set<String> captured) {
        if (calls == null) {
            return;
        }
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            if (call == null || call.argsSubset() == null) {
                continue;
            }
            for (String name : CapturedValues.referencesIn(call.argsSubset())) {
                if (!captured.contains(name)) {
                    throw new IllegalArgumentException(where + "[" + i + "].argsSubset refers to ${" + name
                            + "}, which no earlier turn of the case captures.");
                }
            }
            validateComparisons(call.argsSubset(), where + "[" + i + "].argsSubset");
        }
    }

    /** A comparison's bounds must be numbers. */
    private static void validateComparisons(Map<?, ?> subset, String where) {
        for (var entry : subset.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> nested) {
                boolean comparison = !nested.isEmpty()
                        && nested.keySet().stream().allMatch(k -> k instanceof String key && COMPARISONS.contains(key));
                if (comparison) {
                    for (var bound : nested.entrySet()) {
                        if (!(bound.getValue() instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                            throw new IllegalArgumentException(where + "." + entry.getKey() + "." + bound.getKey() + " must be a number.");
                        }
                    }
                } else {
                    validateComparisons(nested, where + "." + entry.getKey());
                }
            }
        }
    }

    private static void validateDefaults(AgentTestSuite.Defaults defaults) {
        if (defaults == null) {
            return;
        }
        if (defaults.toolMode() != null && !TOOL_MODES.contains(defaults.toolMode())) {
            throw new IllegalArgumentException("defaults.toolMode must be one of " + TOOL_MODES + ".");
        }
        if (defaults.unmockedTools() != null && !UNMOCKED_MODES.contains(defaults.unmockedTools())) {
            throw new IllegalArgumentException("defaults.unmockedTools must be one of " + UNMOCKED_MODES + ".");
        }
        validateRepetitions(defaults.repetitions(), "defaults.repetitions");
        validatePassRate(defaults.passRate(), "defaults.passRate");
        Integer timeout = defaults.turnTimeoutSeconds();
        if (timeout != null && (timeout < 1 || timeout > MAX_TURN_TIMEOUT_SECONDS)) {
            throw new IllegalArgumentException("defaults.turnTimeoutSeconds must be between 1 and " + MAX_TURN_TIMEOUT_SECONDS + ".");
        }
        Integer outputChars = defaults.maxOutputChars();
        if (outputChars != null && (outputChars < 0 || outputChars > MAX_OUTPUT_CHARS)) {
            throw new IllegalArgumentException("defaults.maxOutputChars must be between 0 and " + MAX_OUTPUT_CHARS + ".");
        }
        validateApproval(defaults.approval(), "defaults.approval");
    }

    private static void validateRepetitions(Integer repetitions, String where) {
        if (repetitions != null && (repetitions < 1 || repetitions > MAX_REPETITIONS)) {
            throw new IllegalArgumentException(where + " must be between 1 and " + MAX_REPETITIONS + ".");
        }
    }

    private static void validatePassRate(Double passRate, String where) {
        if (passRate != null && (passRate.isNaN() || passRate < 0 || passRate > 1)) {
            throw new IllegalArgumentException(where + " must be between 0 and 1.");
        }
    }

    private static void validateExpectation(Expectation expect, String where) {
        if (expect == null) {
            return;
        }
        validatePattern(expect.outputMatches(), where + ".outputMatches");
        if (expect.properties() != null) {
            for (var entry : expect.properties().entrySet()) {
                if (isBlank(entry.getKey())) {
                    throw new IllegalArgumentException(where + ".properties has a blank property name.");
                }
                PropertyExpectation condition = entry.getValue();
                if (condition == null) {
                    throw new IllegalArgumentException(where + ".properties." + entry.getKey() + " has no condition.");
                }
                if (condition.equalTo() == null && condition.matches() == null && condition.exists() == null && condition.absent() == null) {
                    throw new IllegalArgumentException(where + ".properties." + entry.getKey()
                            + " needs one of equals, matches, exists, absent.");
                }
                validatePattern(condition.matches(), where + ".properties." + entry.getKey() + ".matches");
            }
        }
        if (expect.toolCalled() != null) {
            for (int i = 0; i < expect.toolCalled().size(); i++) {
                var call = expect.toolCalled().get(i);
                if (call == null || isBlank(call.tool())) {
                    throw new IllegalArgumentException(where + ".toolCalled[" + i + "].tool is required.");
                }
            }
        }
        if (expect.approvalRequested() != null) {
            for (int i = 0; i < expect.approvalRequested().size(); i++) {
                var call = expect.approvalRequested().get(i);
                if (call == null || isBlank(call.tool())) {
                    throw new IllegalArgumentException(where + ".approvalRequested[" + i + "].tool is required.");
                }
            }
            if (Boolean.TRUE.equals(expect.noApprovalRequested()) && !expect.approvalRequested().isEmpty()) {
                throw new IllegalArgumentException(where + " cannot expect both approvalRequested and noApprovalRequested.");
            }
        }
        if (expect.maxToolCalls() != null && expect.maxToolCalls() < 0) {
            throw new IllegalArgumentException(where + ".maxToolCalls cannot be negative.");
        }
        if (expect.maxCostUsd() != null && !(expect.maxCostUsd() >= 0 && Double.isFinite(expect.maxCostUsd()))) {
            throw new IllegalArgumentException(where + ".maxCostUsd must be a finite, non-negative amount.");
        }
        if (expect.conversationState() != null && !CONVERSATION_STATES.contains(expect.conversationState())) {
            throw new IllegalArgumentException(where + ".conversationState must be one of " + CONVERSATION_STATES + ".");
        }
    }

    private static void validatePattern(String regex, String where) {
        if (regex == null) {
            return;
        }
        if (regex.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException(where + " is longer than " + MAX_PATTERN_LENGTH + " characters.");
        }
        try {
            Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(where + " is not a valid regular expression: " + e.getDescription());
        }
        BoundedRegex.excessiveRepetition(regex).ifPresent(reason -> {
            throw new IllegalArgumentException(where + " " + reason + ".");
        });
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
