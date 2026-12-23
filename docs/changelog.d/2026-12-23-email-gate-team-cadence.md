## 🔒 fix(email): the discussions of a team cadence a mail-started turn adds run under the email approval gate (2026-12-23)

**Repo:** EDDI (`fix/email-gate-team-cadence`). Closes the first "What's next" of the email schedule gate (#1707): a team
cadence added by a mail-tainted turn was stored with the taint and no gate, and a group member's conversation has no
email gate of its own, so the members' tool calls and rule-driven calls ran without any approval.

### What changed and why

- **Create (`RestGroupWorkspace.addCadence`, REST and MCP `create_team_cadence`).** A tainted request stores the
  cadence's schedule with the fail-closed gate (`EmailApprovalGate.gateCreatedSchedule`), as the schedule API does: only
  the taint crosses the hop, not the gate of the turn behind it.
- **Fire (`TeamCadenceService`).** The schedule's gate is bound around the creation of the discussion
  (`EmailApprovalGate.callWithDiscussionGate`), next to the taint. A stored gate that cannot be read is the fail-closed
  gate. A tainted `PUT` to a cadence's schedule already stored a gate that no fire read; it applies now.
- **Discussion (`GroupConversation.emailApprovalGate`).** Written with the discussion's first write, set once. The member
  start, every member turn, a follow-up and a nested group's discussion get it from there (`MemberTurnExecutor`,
  `GroupLifecycleOps`), so the existing tool overlay and rule-call refusal apply to them unchanged.
- **Follow-up pauses (`GroupLifecycleOps`, `GroupConversationService.rejectGatedFollowUpPause`).** A follow-up did not
  handle a member's approval pause: the pending text became the answer and the member stayed paused. In a gated
  discussion the group now rejects the call as a phase turn does, and cancels a pause that yields no answer; a blank
  answer fails the follow-up, and a rejection that times out is stopped, so that its spend is booked unless it ends
  later still. Without a gate a follow-up behaves as before.
- **Schema version 11.** The field is read again when a paused discussion resumes. An older node that re-saved the
  document would drop the gate, so it must refuse the document instead.
- **Claim of a schedule (`SchedulePollerService.adoptClaimedState`).** A fire took the mail taint from the row it claimed
  but not the gate stored next to it, so a manual fire that had read the cadence just before an edit gated it ran without
  the gate. It takes both now.
- Docs: `docs/email-integration.md`, `docs/scheduling.md`, `docs/group-conversations.md`.
- Platform Operator: no change. Its prompt sends email approval questions to the `email-integration` page, which now
  covers this. The `integrations/claude-plugin/` skills do not describe the gate.

### Design decisions

- **Such a cadence runs without tools.** A group has nobody to decide a member's tool call: it rejects the call at once
  and the member answers without it. That is the fail-closed outcome; a person who wants the cadence to use tools adds it
  again themselves.
- **The gate is in every turn's context, not only the start's.** A turn that names its gate never inherits the wait of
  `everyTurn`, which would skip every member of the discussion.
- **An older server ignores the stored gate.** Nothing in the new version can stop it, so `docs/email-integration.md` says
  to switch cadences added by mail off during a rolling update or a rollback.
- **Late spend of a timed-out follow-up stays out of the discussion's cost**, as for any member turn that outlives its
  timeout. The wait is bounded, the timeout is logged, and the docs say it.
- **Lesson consolidation gets no gate.** It makes one summarisation call and has no tools.
- **Approved-result actions (`onApproved`) are not refused.** They run only after a person approved that very result.

### Tests

`EmailApprovalGateTest` (`Discussions`), `RestGroupWorkspaceTest`, `TeamCadenceServiceTest` (gate handed on, unreadable
fails closed, none without a gate), `GroupConversationServiceExtendedTest` (in the first write and on every member start),
`GroupConversationServiceTest` (follow-up and its pauses), `MemberTurnExecutorTest` (start, first and later turn, nested group),
`GroupConversationSchemaMigrationsTest`, `GroupEmailGatePersistenceTest` (the real MongoDB and PostgreSQL stores).
Each link (create, fire, discussion, member start, member turn, follow-up, nested group, unreadable gate, schema version)
was mutation-checked: removed on its own, a test fails.

### What's next

- **A cadence no mail touched that pulls a tainted backlog task** runs a tainted discussion without a gate: a task stores
  the taint, not a gate. That covers a task a mail filed, a task a gated cadence pulled and put back unfinished, and
  work a gated discussion handed to another team. Gating those runs would take the tools from cadences people added, so
  it is a product decision.
- Cadences a mail-tainted turn added before this fix have the taint and no gate, and still fire ungated until a tainted
  edit gates them or they are added again. They cannot be told from a cadence that a mail-started turn merely fired or
  enabled, which #1707 deliberately leaves ungated.
