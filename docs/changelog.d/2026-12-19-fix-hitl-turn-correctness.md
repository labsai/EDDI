## HITL and turn correctness: restart race, approver pin re-check, ended turns, unparseable arguments (2026-12-19)

**Repo:** EDDI · **Branch:** `fix/hitl-turn-correctness`

Five defects found in the rt681 pre-release test (area hitl-engine). All were already in 6.7.1; none is a
regression. Each was reproduced live on MongoDB and PostgreSQL before the fix.

- **A timeout that fires while the node starts no longer loses the pause's timeout (F1).** The schedule
  poller fires overdue timeouts concurrently with the startup crash recovery. A timeout's resume claimed its
  pause (AWAITING_HUMAN -> IN_PROGRESS) and then waited for its agent to deploy; the recovery took that
  IN_PROGRESS for a crashed resume and restored the pause from under it. The resume then deleted the pause's
  only timeout row, lost its compare-and-store ("not persisted … discarding"), and the pause waited without
  a timeout until the next restart — a finite `AUTO_REJECT`/`ABORT`/`AUTO_APPROVE` silently became
  wait-forever. The log showed no crashed resume at all: the pauses were not due before the restart.
  - `HitlCrashRecoveryObserver.recoverRegularInProgress` skips a conversation `IConversationService.mayHaveLiveTurn`
    reports busy. `ConversationHitlService` marks a resume claim in the critical section of its successful
    compare-and-set and lowers the mark once the resume is registered in flight, so `mayHaveLiveTurn` covers it
    until then. A refused claim is never marked, so a conversation that really is stuck stays visible.
  - Second line: a resume whose outcome is discarded re-arms the timeout of the pause when the store holds that
    same pause again (`rearmTimeoutOfRestoredPause`, built from the stored bookmark). It calls the recovery's own
    re-arm (`HitlCrashRecoveryObserver.rearmRestoredRegularPause` -> `rearmSchedule(…, replace=true)`), so an armed or
    hand-disabled row is kept and the pause is re-checked around the create, rather than a count-then-create of its own.
    The claim mark is also released when an `Error` escapes between the claim and the in-flight registration.
- **An approver's approval of a `${caller:…}` httpcall runs (F2).** The pin re-check before execution re-resolved
  the request outside the approver binding, so with no caller a `${caller:token}` / `${caller:userId}` call
  could not be built and was refused as "the request changed after it was approved". `ToolLoopResumer` now runs
  the re-check and the two self-protection checks with `callAsApprover`, like the execution. That alone left
  `${caller:userId}` failing: the header was hashed with the owner's id at gate time and the approver's at the
  re-check. `ApiCallExecutor.resolve` now fingerprints and previews a header or query value a caller reference
  was resolved into in its unresolved form; everything else in it stays pinned. A pause taken before this
  change whose pinned call carries `${caller:userId}` is refused once as changed (fail closed) and can be
  approved with `amendedArguments` or raised again.
- **A turn that loses to an end or a delete is answered `410 conversation_ended` (F3).** The cancelled-turn branch
  of `ConversationStepRunner` discarded the turn but delivered its output with the stored state (200,
  `ENDED`, the discarded answer). When the store confirms `ENDED` or the conversation is gone (no state and no revision, judged as the queued-say guard does) it now reports
  `TURN_NOT_STORED` / `conversation_ended` and forgets the turn for idempotency. A plain cancel is unchanged.
- **Arguments that do not parse are refused (N1).** For an httpcall tool without `argumentSchema`, arguments that
  are not one JSON object were dropped and the call ran with empty parameters after the approver had been shown
  them. `HttpCallToolsProvider.violationsOf` refuses them before the gate and again before sending
  (`the arguments are not a valid JSON object`). The parse-failure WARN logs type and length only.
- **No deadline for a pause nothing decides on a timer (N3).** A demoted `AUTO_APPROVE` (now `WAIT_INDEFINITELY`)
  kept its `approvalTimeout`, and approval-status and `list_pending_approvals` reported it. The bookmark now
  stores none under `WAIT_INDEFINITELY` (tool-pause demotion and the no-progress demotion), and
  `HitlTimeoutPolicy.reportedTimeout` hides a stored one on every report surface, pauses stored earlier included —
  only under an explicit `WAIT_INDEFINITELY`: a group HUMAN turn and a tie-break pause store their timer with no
  policy, and the group pending listings keep reporting it.

**Docs.** `docs/hitl.md` (approval-status `approvalTimeout`, the demotion rule, request pinning: re-check as the
approver and caller identity not pinned, crash recovery: live turns left alone and the re-arm),
`docs/httpcalls.md` (unparseable arguments), `docs/conversation-memory.md` (an end or delete during the turn).

**Tests.** New `ConversationHitlResumeRestartRaceTest` (the interleaving: recovery passes during the claim and
while the agent deploys restore nothing; a discarded resume re-arms only the same restored pause with no
armed row), `ApiCallExecutorCallerPinTest`; added cases in `HitlCrashRecoveryObserverTest`,
`AgentOrchestratorResumeToolLoopTest`, `ConversationServiceTurnNotStoredTest`,
`HttpCallToolsProviderArgumentSchemaTest`, `ConversationServiceToolTimeoutTest`, `PendingApprovalSummaryTest`.

**Residual.** A recovery pass that reads between the compare-and-set and the mark still restores the live resume; the re-arm covers that. `${caller:userId}` on a call a non-owner approved now carries the approver's id on the wire, as §Who May Decide says; worth a product look if a receiving API attributes actions by that header. The one-time refusal of pauses pinned before the upgrade also applies to a `${caller:token}` in a header whose name is not redacted.

**Not done.** The Platform Operator needs no change: no setting, endpoint or failure code is new. hitl N2 (a
successful timeout fire logs "no longer holds its claim") is untouched.
