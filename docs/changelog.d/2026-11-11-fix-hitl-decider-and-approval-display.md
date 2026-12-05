## 🔒 fix(hitl): approvals run only what was shown, and only the right people decide (2026-11-11)

**Repo:** EDDI (`fix/hitl-decider-and-approval-display`)

Six findings from a security review of the HITL approval path, the earned-autonomy API, dead-letter
replay and self-continuation.

### What changed and why

- **Approvers no longer approve arguments they were not shown.** The approver reads
  `argumentsRedacted`, cut to the 32 KB display cap, while `argsTruncated` was only set above the
  256 KB stored cap and the resume ran the full raw arguments. A model could put benign fields first,
  pad past 32 KB and hide the decisive ones behind the cut. `ToolApprovalGateSupport.buildPendingBatch`
  now marks a call truncated whenever the approver copy was cut, so the existing `NOT_EXECUTED` path
  and amendment refusal apply; the Slack and email preview lines append a notice for such calls.
- **`eddi-approver` can no longer apply, dismiss or lift earned autonomy.** `OversightAccess.requireEditor`
  returned on `seesEverything()`, which is true for everyone while workspaces are off (the default), and
  the resource admits approvers. It now requires `eddi-admin` or `eddi-editor` first (plus `EDIT` under
  enforcement), and the three endpoints carry `@RolesAllowed({"eddi-admin","eddi-editor"})`. Suspend
  stays open to reviewers.
- **Who decides a tool call is configurable** — three `toolApprovals` fields, all defaulting to today's
  behaviour: `deciders` (`OWNER_OR_ROLE` | `ROLE_ONLY`, enforced in `HitlAccessGuard`, shared by REST and
  MCP; the owner keeps the listing and status reads), `allowArgumentAmendments` (`false` refuses
  `amendedArguments` with 400) and `requirePauseId` (a person's decision must name its pause; also
  deployment-wide as `eddi.hitl.require-pause-id`, which covers group approvals too). The strict
  task-level merge lets a task narrow these, never widen them; the suspension overlay copy carries them.
- **The resumed tool loop sees earned-autonomy suspensions.** `ToolLoopResumer` applied only
  `TaskToolApprovalsResolver`; under `task-approvals.mode=replace` a task-level config dropped the
  overlay, so after any approval a suspended pattern ran ungated. `AutonomyOverlayService.resolveEffective`
  is now the one resolution the live and resumed loops share.
- **A dead-letter replay no longer runs as the administrator.** `say` captured the caller from the
  admin's request thread, so a user's replayed turn spent the admin's `${caller:token}` and connection
  credentials. `ClusterAdminService` now submits the replay on `replayCompletions` with no caller bound;
  the claim, idempotency key, audit entry and synchronous outcome are unchanged.
- **Continuation fires re-check `USE`.** Continuations were routed past `creatorUseCheck`, so a user whose
  access to the agent was revoked under enforced workspaces still had the chain run. `ContinuationFireHandler`
  now calls `ResourceAccessGuard.checkPrincipalUse` for the owner (teams from the user directory) and
  stops the chain (`access_revoked`); an unanswerable descriptor store fails the fire for a retry.

### Design decisions

- `deciders` is enforced at the guard both human surfaces call, not in the resume service, so engine
  decisions (`system:timeout`, `system:group`) and Slack's approver lists are untouched.
- `requirePauseId` is checked on the snapshot the resume runs on, after the state CAS, and restores the
  pause on refusal (as a pause mismatch does) — no extra load on the common resume path.
- The continuation re-check leaves an owner the directory has no record of alone, and a chain without a
  `bookedByAdmin` marker, mirroring `creatorUseCheck` for schedules without an access snapshot.

**Docs:** [HITL](../hitl.md#who-may-decide), [HITL Oversight](../hitl-oversight.md),
[Configuration reference](../configuration-reference.md), [Long Jobs](../long-jobs.md),
[Coordinator admin](../coordinator-admin.md), [Scheduling](../scheduling.md), [Metrics](../metrics.md)

**Files:** [`ToolApprovalGateSupport.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/orchestration/ToolApprovalGateSupport.java),
[`OversightAccess.java`](../../src/main/java/ai/labs/eddi/engine/hitl/oversight/rest/OversightAccess.java),
[`HitlAccessGuard.java`](../../src/main/java/ai/labs/eddi/engine/hitl/HitlAccessGuard.java),
[`HitlPauseIdPolicy.java`](../../src/main/java/ai/labs/eddi/engine/hitl/HitlPauseIdPolicy.java),
[`ToolLoopResumer.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ToolLoopResumer.java),
[`ClusterAdminService.java`](../../src/main/java/ai/labs/eddi/engine/cluster/admin/ClusterAdminService.java),
[`ContinuationFireHandler.java`](../../src/main/java/ai/labs/eddi/engine/continuation/ContinuationFireHandler.java)

### Review follow-ups

- **Decision restrictions survive `task-approvals.mode=replace`.** `deciders`, `allowArgumentAmendments`
  and `requirePauseId` are exempt from replace semantics: the stricter of agent and task wins in both
  modes, so a task-level config can never loosen an agent-level `ROLE_ONLY`.
- **Every decision route checked for `ROLE_ONLY`:** REST `/resume` and `/resume/stream` and MCP
  `resume_conversation` share `HitlAccessGuard`; Slack decides only for its approver list; email
  carries no decision; a group member's gated call is auto-rejected (`system:group`) and never reaches
  the group approve endpoints; timeout and no-progress decisions are untouched.
- **Administrators' long jobs keep running.** The continuation schedule records `bookedByAdmin` from the
  live caller (an admin in their own conversation) and hands it from link to link through the turn;
  the fire-time `USE` re-check treats it like a schedule's `creatorAdmin`. A chain booked before the
  marker existed carries none and is not re-checked.
- `ClusterAdminService` uses the injected `CallerIdentityContext` instead of a private instance, and a
  replay whose waiting thread is interrupted keeps waiting for the submission (then restores the
  interrupt) instead of reporting REJECTED and releasing the claim while the turn may still be submitted.
- The continuation `bookedByAdmin` status is recorded on the step while the turn's caller is bound (say,
  rerun and CONVERSATION_START), because the arm runs from the completion callback after the binding
  ended; and a directory store failure during the owner's `USE` re-check fails the fire for a retry
  (`UserDirectory.findForAccessCheck` reads through) instead of skipping the check. Without a directory
  (switched off, or no record of the owner) the owner's own access is still checked without teams; a
  denial stops the chain unless the agent is shared with a team (`ResourceAccessGuard.someTeamMayUse`).
- The Platform Operator prompt separates `argsTruncated` (never executed) from the Slack/email cards'
  300-character display limit (their Approve runs the whole call); operator revision 84.
- The Slack/email approval card says when a call's arguments are longer than the card shows and points
  to the full view (Manager approval inbox, `approval-status`).
- Manager: `ToolApprovalsConfig` gains the three fields (the editor already preserves them — it commits
  partial updates that both parents spread over the current value); the Oversight page no longer offers
  apply, dismiss and lift to a caller without `eddi-admin` / `eddi-editor`. Platform Operator prompt
  documents the decision fields (revision bump).
- A decision's `toolDecisions` are validated again after the state CAS, against the batch the resume
  runs (`ConversationHitlService.doResume`). Before, only the pre-CAS read was checked, so a decision
  without a `pauseId` that lost a race to a newer pause reusing a call id could amend a call that
  pause's `allowArgumentAmendments=false` (or its truncation or mandatory rule) forbids. The refusal is
  a 400 and the pause is put back untouched.
- `deciders=ROLE_ONLY` is enforced on the pause the resume commits, not only on the one
  `HitlAccessGuard` read. The guard binds an owner's admission (neither admin nor approver) to the id of
  the pause it checked (`HitlDecision.bindOwnerCheck`, server-side only, `@JsonIgnore`); both REST
  `/resume` and MCP `resume_conversation` pass the decision to it. After the state CAS,
  `ConversationHitlService.doResume` refuses an owner-bound decision whose committed pause is another
  one with the usual changed-pause 409 (the pause is put back; the retry passes the guard again), and
  refuses one on a committed `ROLE_ONLY` tool pause with a 403. Before, a decision without a `pauseId`
  could be checked against pause A and commit a newer `ROLE_ONLY` pause B. Admin, approver, timeout,
  Slack and system decisions are not bound and behave as before.
- A tool-call pause written before `argsTruncated` covered the approver's copy (the old writer set it
  only for a raw-cap overflow, so a call whose redacted copy was cut to 32 KB was stored with the flag
  `false`, and a node on the old version still writes it so during a rolling upgrade) is judged again
  from its raw arguments, which that writer kept whole: `HitlToolCallPreview.argsTruncated` is the
  one predicate the batch writer, the resume (`ToolLoopResumer`: approving yields `NOT_EXECUTED`), the
  amendment validation, the approval-status view, the Slack/email card and the Slack edit modal share.
  It only ever widens the flag. The plan hash still reads the stored flag, so committed hashes do not
  move. (CodeRabbit review of `7e08a24`, first item.)
- A continuation chain no person started in a conversation an inbound channel owns — its first turn
  ran with no signed-in caller bound, and the conversation's owner is the user id a Slack, email or
  webhook channel minted for its sender (`slack:…`, `email:…`, `email-anon:…`, `webhook:…`) — is no
  longer re-checked against that owner at each fire. That id is no signed-in user and is not what
  admitted the turn (the integration's creator passed a `USE` check on its targets when it was
  configured), so the re-check stopped every channel chain on its first link.
  `ConversationContinuations.recordBookingCaller` records `continuation:startedByNoPerson` on such a
  turn and the armed schedule then carries no `bookedByAdmin`, as a chain booked before the marker
  existed. A continuation turn, which runs without a caller by design, keeps its chain's marker.
- The first cut of that change keyed on the missing caller alone, and an independent review found it
  too wide: `ScheduleFireExecutor` calls `say` with no caller bound in the conversation of the person
  the schedule runs as, and its creator check covers that one fire, not the chain it arms — so a person
  whose access to the agent was revoked kept the rest of such a chain running. Keying on every
  reserved principal instead would still have exempted `system:scheduler`, which any non-admin may
  create a schedule to run as. The marker is now written only for a channel user
  (`ConversationContinuations.isChannelUser`), and read only while the owner is one, so a stray marker
  never exempts anybody else's conversation. A chain started by an unbound turn anywhere else is
  re-checked against its owner, as on `main`; a shared schedule's chain (owner `system:scheduler`)
  therefore still stops at its first link, as it does on `main`.
- A resume refused after its compare-and-set moved the pause to `IN_PROGRESS` restores it with a second
  compare-and-set; when that write failed too, the failure was only logged and the conversation stayed
  `IN_PROGRESS` with no runner, refusing every further decision until crash recovery, which on a single
  node runs only at the next restart. `ConversationHitlService` now retries the restore on the runtime's
  scheduler (after 1 s, 5 s, 30 s, 2 min and 10 min), fenced twice: the compare-and-set still expects
  `IN_PROGRESS`, and an attempt is dropped while any turn of the conversation is in flight on the node
  (a new resume claims only from `AWAITING_HUMAN`, which only a successful restore produces). After the
  last attempt a single node is left to crash recovery at the next restart, as before. In a cluster
  nothing is deferred, because
  another node may own the conversation; the leader's HITL recovery sweep already restores a pause no
  lease holds after `eddi.cluster.hitl-recovery.min-age`. (CodeRabbit reviews of `9a0a869` and
  `7e08a24`, the restore item.)
- CodeRabbit review of `796bcff`:
  - **A deferred pause restore could reopen a pause a later resume had claimed.** A restore that
    commits and then throws leaves the pause `AWAITING_HUMAN` with retries still scheduled; a later
    decision could claim it and, before it registered in flight, a retry's `IN_PROGRESS` →
    `AWAITING_HUMAN` compare-and-set would match that resume's state. Each failed resume now registers
    a token (`owedPauseRestores`) before its first restore attempt; a resume that claims the pause
    removes it in the same critical section as its compare-and-set (striped per-conversation locks),
    and a retry checks its token and restores under that lock, so it runs only for the resume it was
    scheduled for.
  - **Legacy cut pauses lost their journal outcome.** A pause the old writer persisted with a cut
    shown copy and `argsTruncated=false` may have executed before a crash; `ToolLoopResumer` refused
    it as `NOT_EXECUTED` before looking at the journal. It now replays an `EXECUTED` entry and reports
    an `EXECUTING` one as outcome unknown, and refuses only a call with no journal entry.
  - **A rerun inherited an administrator's booking marker.** A rerun reuses the turn's step, and
    `recordBookingCaller` wrote `continuation:bookedByAdmin` only for an administrator, so an ordinary
    caller's rerun of an administrator's turn armed a successor schedule with `bookedByAdmin=true`. It
    now writes the current caller's classification every time (`false` for anyone else, and for an
    unbound turn in a person's conversation); a no-person turn in a channel user's conversation
    replaces a stale marker with `false` too.
  - **Directory outages failed administrators' chains.** `ContinuationFireHandler` read the user
    directory before the administrator exemption applied, so a directory that threw failed (and in
    the end dead-lettered) a chain the check admits anyway. An administrator's chain now returns
    before the directory is read; ordinary chains keep the fail-closed lookup.
  - **Slack offered "Edit & approve" when amendments are off.** `SlackHitlEditModal.forCard` now also
    requires the batch's effective `toolApprovals.allowArgumentAmendments`; Approve and Reject stay
    ([HITL Review & Audit](../hitl-review-and-audit.md) says so).
  - [Scheduling](../scheduling.md) now names the three kinds of chain the owner re-check skips, and
    [Long Jobs](../long-jobs.md) says that an administrator's chain does not read the directory and
    that a rerun records the booking afresh.

### Still open

- The Slack card's one-click Approve still decides a call whose arguments are longer than the card shows
  (now stated on the card). Refusing it there needs the card to know about the full view's state and
  is left for a follow-up. The Manager's tool-approvals form does not offer the three fields as
  inputs yet (they are preserved, not editable there).
