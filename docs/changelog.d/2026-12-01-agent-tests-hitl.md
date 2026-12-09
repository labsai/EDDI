## feat(agent-tests): suites can decide human approvals and see the gated calls (2026-12-01)

**Repo:** EDDI · **Branch:** `feat/agent-tests-hitl`

An agent test suite could not test an agent that gates tool calls with
`hitlConfig.toolApprovals`: a paused turn simply ended the case, so nothing after an
approval could be asserted, and the gated call's arguments were visible nowhere a
suite could read them. Suites can now decide every pause, and the run record shows
what was gated and what each call was sent with.

- **Decisions** (`AgentTestSuite.Approval`): `approval: {decision, note, perCall}` on a
  turn, a case or in `defaults`; `decision` is `APPROVED`, `REJECTED` or `TIMEOUT`,
  `perCall` keys a per-call verdict by tool name (or call id) — a key that matches no
  gated call of the pause refuses the decision, as REST answers an unknown `callId`.
  `AgentTestRunner` resumes through `IConversationService.resumeConversation` — the
  call REST `/agents/{conversationId}/resume` makes — with a decision bound to the
  pause's `pauseId` and `planHash`, decided by the **user who started the run** (a
  person, so a rejection note reaches the model as a reviewer's; a mandatory approval
  is checked against its approver rule as that user's), re-sending the case's
  `secretContext` with `APPROVED`/`REJECTED`. Re-pauses are decided again, up to 10 per
  turn (the engine's ceiling for `maxPausesPerTurn`; its default is 3), inside one turn
  timeout; at 10 the turn records that it stopped deciding. `TIMEOUT` calls
  `HitlTimeoutHandler.handleTimeout` with the metadata the pause armed its schedule
  with, so the real policy decides it without waiting; like every timeout it passes
  no context, it is not counted in `eddi_hitl_timeout_count` (new metadata key
  `HitlSchedules.METADATA_AGENT_TEST_KEY`), and a resumed turn that outlasts the turn
  timeout is abandoned and charged when it settles. `WAIT_INDEFINITELY` is recorded as
  leaving the pause waiting. A rule pause, which the engine stores without a type, is
  recorded as `RULE`.
- **Live approvals take the approver's rights** (`RunAuthority`): the run runs in the
  background, so `AgentTestService.startRun` captures the starter and whether they
  could decide through the resume endpoint (`eddi-admin` or `eddi-approver`, as
  `HitlAccessGuard` and `OwnershipValidator` say; everyone with authorization off).
  An approval that would let a gated call run for real (`toolMode: live` or
  `unmockedTools: live`, and no mock), or let the rest of a live suite's turn run
  after a rule pause, is refused for anyone else and recorded as refused. Approving
  into a mock and rejecting stay open to every run. `TIMEOUT` is an approval when the
  pause's policy is `AUTO_APPROVE`, so it takes the same right when a gated call
  would run live; under `AUTO_REJECT`, `ABORT` and `WAIT_INDEFINITELY` it stays open. The same path serves
  MCP `run_agent_tests`.
- **Secret context without stored credentials** (`AgentTestSecrets`): a case's
  `secretContext` value is either a `${vault:...}` reference or a fixture marker
  (`fixture-…` / `fixture_…`); anything else is refused at save without echoing the
  value. A reference is resolved through `SecretResolver` (one isolated call) in
  memory, for the agent under test, at the start, on every turn and with every
  `APPROVED`/`REJECTED` decision. The secret must exist and be granted to that agent
  (read through `VaultGrantChecker.metadataOf`; an empty or `*` grant counts), and the
  starter must belong to every space tenant the suite's references name
  (`SpaceReferenceGuard.requireMayUse`, as for deploying an agent; otherwise 403 before
  anything is deployed). A missing or ungranted secret fails the case before the
  conversation starts, naming the key and the reason; the reference is never sent as
  its literal text. Fixtures are sent as they are.
- **Resolved values never reach the record** (`RunRecordSanitizer`): every value an
  attempt resolved from the vault is scrubbed — as it is and in its JSON-escaped forms
  — from the turn's input, output, tool-call and gated-call arguments, captured values,
  expectation values and messages, and from the attempt's error, whatever key it turns
  up under. The scrub runs on the whole text before any field limit cuts it (a secret
  crossing a limit would otherwise leave a fragment no whole-value match finds). Every
  occurrence of every form is found in the original text and overlapping or touching
  ones are merged into one span with one marker, so secrets that only partly overlap
  leave nothing of either; replacing form after form would. The longest form is
  listed first for a stable order only.
- **Observability**: the turn result gains `toolCallDetails` (every call, arguments
  secret-redacted through `SecretRedactionFilter`, 1,000 characters per call, 20 calls
  per turn), `approvals` (per pause: type, id, the gated calls with their
  approver-visible arguments and verdicts, the decision, timeout policy, state after,
  refusal reason) and `captured`. Calls an approval let run reach `toolCalled` through
  the mock registry, as before for any call.
- **Expectations**: `approvalRequested` (with `argsSubset`) and `noApprovalRequested`;
  numeric comparisons in expectation `argsSubset` (`{"gte": 21}`, also `gt`, `lt`,
  `lte`), applied only when the argument is not an object; `capture: {name: {tool,
  path}}` with a JSONPath-lite path over the turn's tool results and `${name}` in a
  later turn's `argsSubset` (`CapturedValues`).
- **Bounds**: `defaults.maxOutputChars` (default 2,000, at most 20,000; turns × chars at
  most 4,000,000 per run), and one budget of 8,000,000 UTF-8 bytes per run for all free
  text a run records (half of MongoDB's 16 MB document limit), past which text is
  replaced by a marker — counted in bytes, so CJK output cannot blow the limit.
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
  that called a tool. Two deliberate changes in meaning for older suites: a literal
  `${x}` in an expectation's `argsSubset` is now a capture reference, so a suite saved
  with one is refused at save (and fails at run time when stored before); and a
  `{"gte": …}` (or `gt`/`lt`/`lte`) object in an expectation's `argsSubset` now
  matches a *numeric* argument by comparison, where it used to match only an object
  argument equal to it (object arguments keep the old meaning).
- **Manager**: the run view lists each turn's tool call arguments, its approvals (pause
  type, decision, timeout policy, state after, gated calls) and captured values, with
  the enum values (decision, outcome, pause type, timeout policy) translated; the suite
  and run types mirror the new fields. Keys in all 11 locales.
- **Docs**: [`agent-testing.md`](../agent-testing.md#testing-human-approvals) (reference,
  example suite with an approve, a reject and a timeout), a cross-reference in
  [`hitl.md`](../hitl.md#testing-approvals).

**Files:** [`AgentTestSuite.java`](../../src/main/java/ai/labs/eddi/configs/agenttests/model/AgentTestSuite.java),
[`AgentTestSuiteValidator.java`](../../src/main/java/ai/labs/eddi/configs/agenttests/AgentTestSuiteValidator.java),
[`AgentTestRunner.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/AgentTestRunner.java),
[`AgentTestService.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/AgentTestService.java),
[`AgentTestSecrets.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/AgentTestSecrets.java),
[`RunAuthority.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/RunAuthority.java),
[`RunRecordSanitizer.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/RunRecordSanitizer.java),
[`AgentTestRun.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/model/AgentTestRun.java),
[`ExpectationEvaluator.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/ExpectationEvaluator.java),
[`TurnObservation.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/TurnObservation.java),
[`CapturedValues.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/CapturedValues.java),
[`HitlTimeoutHandler.java`](../../src/main/java/ai/labs/eddi/engine/internal/HitlTimeoutHandler.java).

**Open:**
- The `hitl.approval` audit entry still names the gated tool only; recording its
  redacted arguments there belongs to `ConversationHitlService`, which PR #1396 is
  changing.
- Rule-triggered httpcalls and MCP calls have no LLM trace, so `capture` reads only
  LLM tool results.
- **Merge friction:** PR #1463 changes `SecretResolver.resolveValue(String)` to
  `(String, SecretAccess)`; `AgentTestSecrets.resolveVaultValue` is the one call to
  adapt. PR #1396 (`deciders: ROLE_ONLY`, `requirePauseId`) is honoured by design: the
  runner always sends `pauseId`, and live approvals already require the approver
  role; a `ROLE_ONLY` agent's mocked approvals are still decided by the starter, which
  reaches nothing outside. PR #1393 refuses agent-originated decisions at REST/MCP; once
  it merges, an agent-originated `run_agent_tests` start should also yield
  `mayApproveLive = false`. PRs #1438 (Slack approval cards) and #1434 (approval
  analytics) do not filter `AgentTestConversations.isTestUserId`, so test-run pauses
  and decisions would appear in real approver channels and analytics.
- **Follow-up fixes on this branch:** unused `RunContext` parameters were removed from the
  recording helpers; `CapturedValues.read` answers empty if an index cannot be parsed;
  `AttachmentContextExtractor` no longer logs the caller-chosen context key (CodeQL
  `java/sensitive-log` flagged it once agent-test contexts could carry resolved secrets).
  Two test literals that gitleaks' `generic-api-key` rule matched were rewritten so the tree no
  longer looks like a credential (the straddle test's stand-in secret is now low-entropy; the
  accepted `fixture_` marker no longer sits next to a `token` literal); the commits that
  introduced them need `.gitleaksignore` fingerprints on main. `ScriptedEngine`'s cancel now
  honours the `pauseId` it is bound to, as `IConversationService` specifies, and the ABORT test
  asserts the handler binds its cancel to the pause.
- A resumed turn whose wait is interrupted is not registered for late charging and
  post-settlement purge; an ordinary interrupted turn already behaves so at base. The attempt's
  cleanup still unregisters the mock session. Left as it is.
