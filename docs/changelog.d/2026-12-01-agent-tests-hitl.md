## feat(agent-tests): suites can decide human approvals and see the gated calls (2026-12-01)

**Repo:** EDDI · **Branch:** `feat/agent-tests-hitl`

An agent test suite could not test an agent that gates tool calls with
`hitlConfig.toolApprovals`: a paused turn simply ended the case, so nothing after an
approval could be asserted, and the gated call's arguments were visible nowhere a
suite could read them. Suites can now decide every pause, and the run record shows
what was gated and what each call was sent with.

- **Decisions** (`AgentTestSuite.Approval`): `approval: {decision, note, perCall}` on a
  turn, a case or in `defaults`; `decision` is `APPROVED`, `REJECTED` or `TIMEOUT`,
  `perCall` keys a per-call verdict by tool name (or call id). `AgentTestRunner`
  resumes through `IConversationService.resumeConversation` — the call REST
  `/agents/{conversationId}/resume` makes — with a decision bound to the pause's
  `pauseId` and `planHash`, decided by the test conversation's own user (a person, so
  a rejection note reaches the model as a reviewer's), re-sending the case's new
  `secretContext`. Re-pauses are decided again, up to 10 per turn, inside one turn
  timeout. `TIMEOUT` calls `HitlTimeoutHandler.handleTimeout` with the metadata the
  pause armed its schedule with, so the real policy decides it without waiting;
  `WAIT_INDEFINITELY` is recorded as leaving the pause waiting.
- **Secret context without stored credentials** (`AgentTestSecrets`): a case's
  `secretContext` value is either a `${vault:...}` reference or a fixture marker
  (`fixture-…` / `fixture_…`); anything else is refused at save without echoing the
  value. A reference is resolved through `SecretResolver` in memory, for the agent
  under test, at the start, on every turn and on every resume, and never reaches the
  run record, a turn result or a log. The secret must exist and be granted to that
  agent (read through `VaultGrantChecker.metadataOf`; an empty or `*` grant counts):
  otherwise the case fails before the conversation starts, naming the key and the
  reason, and the reference is never sent as its literal text. Fixtures are sent as
  they are.
- **Observability**: the turn result gains `toolCallDetails` (every call, arguments
  secret-redacted through `SecretRedactionFilter`, 1,000 characters per call, 20 calls
  per turn, 2,000,000 characters per run), `approvals` (per pause: type, id, the gated
  calls with their approver-visible arguments and verdicts, the decision, timeout
  policy, state after, refusal reason) and `captured`. Calls an approval let run reach
  `toolCalled` through the mock registry, as before for any call.
- **Expectations**: `approvalRequested` (with `argsSubset`) and `noApprovalRequested`;
  numeric comparisons in expectation `argsSubset` (`{"gte": 21}`, also `gt`, `lt`,
  `lte`), applied only when the argument is not an object so older subsets keep their
  meaning; `capture: {name: {tool, path}}` with a JSONPath-lite path over the turn's
  tool results and `${name}` in a later turn's `argsSubset` (`CapturedValues`).
- **Bounded output**: `defaults.maxOutputChars` (default 2,000, at most 20,000; turns ×
  chars at most 4,000,000 per run).
- **Validation** (`AgentTestSuiteValidator`): decisions, notes within the engine's
  limits, `perCall` rules the engine would refuse after the pause (TIMEOUT, an approval
  inside a REJECTED pause), capture names and paths, `${name}` only after an earlier
  capture in the same case, numeric comparison bounds, `secretContext` values (vault
  reference or fixture marker only) and clashes.
- **Backward compatibility**: every field is optional and null keeps today's path — no
  decision and no approval expectation leaves a pause undecided and stops the case.
  `AgentTestRunnerCompatibilityTest` replays a suite written before these fields
  against a golden run record captured on the code before the change: every existing
  field and verdict is byte-identical; the one addition is `toolCallDetails` on a turn
  that called a tool.
- **Manager**: the run view lists each turn's tool call arguments, its approvals (pause
  type, decision, timeout policy, state after, gated calls) and captured values; the
  suite and run types mirror the new fields. Six keys in all 11 locales.
- **Docs**: [`agent-testing.md`](../agent-testing.md#testing-human-approvals) (reference,
  example suite with an approve, a reject and a timeout), a cross-reference in
  [`hitl.md`](../hitl.md#testing-approvals).

**Files:** [`AgentTestSuite.java`](../../src/main/java/ai/labs/eddi/configs/agenttests/model/AgentTestSuite.java),
[`AgentTestSuiteValidator.java`](../../src/main/java/ai/labs/eddi/configs/agenttests/AgentTestSuiteValidator.java),
[`AgentTestRunner.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/AgentTestRunner.java),
[`AgentTestRun.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/model/AgentTestRun.java),
[`ExpectationEvaluator.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/ExpectationEvaluator.java),
[`TurnObservation.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/TurnObservation.java),
[`CapturedValues.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/CapturedValues.java).

**Open:** the `hitl.approval` audit entry still names the gated tool only; recording
its redacted arguments there belongs to `ConversationHitlService`, which PR #1396 is
changing. A test user cannot give a *mandatory* approval (it is refused and recorded
as such). Rule-triggered httpcalls and MCP calls have no LLM trace, so `capture` reads
only LLM tool results.
