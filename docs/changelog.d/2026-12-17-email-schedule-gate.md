## 🔒 fix(email): a schedule a mail-tainted request creates fires under the email approval gate (2026-12-17)

**Repo:** EDDI (`fix/email-schedule-gate`). Closes the "What's next" of the email approval gate (#1519): a schedule
created through the schedule REST API or MCP `create_schedule` from a mail-tainted turn was stamped
`metadata.turnOrigin: email` but carried no `emailApprovalGate`, so its fires started ungated — a mail could book work
that later ran without approval.

### What changed and why

- **Create (`RestScheduleStore.createSchedule`, both datastores, REST and MCP).** `EmailApprovalGate.gateCreatedSchedule`
  drops any gate the body names (only EDDI writes one) and, when the resulting metadata is tainted, stores the gate of
  the creating turn. That gate cannot be resolved here: only the origin taint crosses the HTTP hop into the schedule
  API (as the sender-role tool ceiling does not), so the schedule gets the **fail-closed** gate (`actions`, no
  `readOnlyTools`, `EmailApprovalGate.failClosedCarried`). Decided on the resulting metadata, not on the request alone,
  so an imported archive whose schedule says `turnOrigin: email` is gated too and its own gate is not trusted.
- **Edit (`updateSchedule`).** `keepStoredGate` still keeps a stored gate; in addition `gateEditedSchedule` gates a
  schedule that a tainted request edits while it has no armed gate (none, or `policy: none`): the edit can rewrite the
  message. A stored armed gate is kept as it is. An edit whose body brings a taint the stored row did not have (a ZIP
  import over an existing schedule id) is gated the same way, as the same body created anew would be.
- **Fire (`ScheduleFireExecutor`).** A `new` conversation already started under the stored gate
  (`startContextValue`). A `persistent` schedule continued its existing conversation, whose recorded gate could be none
  (started before the schedule was gated) — and the turn input carries no gate, so the message ran ungated.
  `recordsScheduleGate` now detects a conversation that does not record the schedule's armed gate
  (`EmailApprovalGate.records`, compared in the sticky form) and starts a new conversation under it, like an ended one
  (no properties carried). A check-back that continues its booker's conversation is exempt: that conversation's own,
  latest mail's gate governs, by design.
- Docs: `docs/email-integration.md` (approval gate section and the taint table), `docs/scheduling.md`.
- Platform Operator: no change. Its prompt already sends email approval-policy questions to the `email-integration`
  page, which now covers this; prompt and allow-list unchanged, so no revision bump. `integrations/claude-plugin/`
  skills do not describe the gate or the taint; unchanged.

### Design decisions

- **Fail closed rather than carry the gate across the hop.** Carrying it by value would need a new engine-owned header
  on every outbound path (httpcalls, `OutboundHttp`, the MCP client's `_meta`, the loopback filter, A2A), bound on the
  resume path where an approved `create_schedule` actually runs, and sent only to this deployment (the value holds
  `readOnlyTools` and `rejectedReply`). Without it the gate is stricter than the mail's target for schedules created
  over the API (an `approvalPolicy: none` target included) — a restriction, never a widening.
  `RestScheduleStore.requestEmailGate` is the single place a carrier would plug in.
- **No fire-side backstop for "tainted, no gate".** `schedule_followup` writes no gate key when its turn has none, and
  `fireNow` / dead-letter retry / enable taint a schedule a mail merely triggered; a backstop would gate those for good.

### Tests

`EmailApprovalGateTest` (`ApiSchedules`), `RestScheduleStoreTurnOriginTest` (create: fail-closed exact value, forged
body gate replaced, tainted body gated, untainted body gate dropped; update: ungated and `none` gated, armed kept),
`ScheduleFireExecutorTest` (API-created schedule starts under the fail-closed gate; persistent conversation without
or with a `none` recorded gate is replaced, with the schedule's gate it is continued; `recordsScheduleGate` cases
incl. the check-back exemption; an untainted edit whose body newly taints the row is gated), `EmailApprovalGatePersistenceTest` (the stored gate through the real MongoDB and
PostgreSQL schedule stores, `readOnlyTools` back as a list, and the conversation a fire records matches it).
Each security assertion was mutation-checked (fix reverted, test fails).

### What's next

- Team cadences and lesson-consolidation schedules (`RestGroupWorkspace`, `RestGroupLessons`) are written straight to
  the schedule store with the taint and no gate, and group members have no email gate of their own, so a cadence a
  mail-tainted turn adds runs its members' tool calls ungated. Needs a gate on the discussion, not on a conversation
  start (found in review; outside this change's paths).
- `fireNow`, dead-letter retry and enable taint a stored row without gating it, and `SchedulePollerService` adopts the
  taint of a claimed row but not its gate; the message is the untainted author's, so the impact is small.

- Carry the turn's actual gate to this deployment's schedule API (see the design decision) so a target's
  `readOnlyTools` and `none` apply to API-created schedules instead of the fail-closed gate.
- A persistent check-back edited by a tainted request runs in its booker's conversation under that conversation's
  recorded gate; the stamped gate does not apply there.
- Legacy rows: a schedule a tainted request created over the API before this fix has the taint and no gate and still
  fires ungated until a tainted edit gates it or it is re-created.

### Review follow-up (2026-12-19)

- Both datastores' `updateSchedule` now keep a stored `metadata.emailApprovalGate` inside the one atomic write
  (PostgreSQL `CASE`, MongoDB `$cond`/`$mergeObjects`), as they already did for `turnOrigin`, so a PUT whose copy was
  read before the gate was armed cannot write it away.
- A retry (attempt 2 or later) of an occurrence no longer swaps a persistent conversation that does not record the
  schedule's gate: an earlier attempt that timed out can still commit there, and the occurrence key is scoped to one
  conversation, so a new one would run the input twice. The attempt fails; the next occurrence starts the replacement.
- Fixed the `#approval-gate` anchor (now `#the-approval-gate-of-a-target`).
