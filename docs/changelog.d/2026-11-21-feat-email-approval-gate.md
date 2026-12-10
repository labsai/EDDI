## 🔒 feat(email): the per-target email approval gate — approval before acting (2026-11-21)

**Repo:** EDDI (`feat/email-approval-gate`, on top of `fix/email-guard-start-paths`) — phase C4 part 1 (§8.1 and §8.3)
of the email channel v3 control plan. Reply review (§8.2) and everything under `emailControl` come later.

### What changed and why

An approved sender can still ask for something that should not happen on their word alone. Each AGENT target of an
email integration now takes `approvalPolicy` (`none` < `actions` < `firstContact` < `everyTurn`), `readOnlyTools`
(tool-approval patterns) and `rejectedReply`, on `ChannelTarget`. A turn tainted `origin=email` whose target has a
policy carries it in the reserved context key `emailApproval` (`EmailApprovalGate.CONTEXT_KEY`, removed from client
context by `ClientContextGuard`, read exactly from the current step), so a HITL resume next week reads what the mail's
turn carried.

- **Its own gate, never a merge into `toolApprovals`.** `ToolLoopRunner` applies `EmailApprovalGate.overlay` right
  after the agent gate's `classify`: every call the agent's gate let through and `readOnlyTools` does not name moves to
  the gated side (reason `email-gate:not-read-only`), whatever `exempt`, `task-approvals.mode=replace` or the agent's
  timeout say. `readOnlyTools` never un-gates. With no agent config at all (or the tool-HITL kill switch) the loop
  gets an empty config while the gate is armed, so the pause machinery works. Live path and resume both pass through
  this point, so the execution journal and the repeat check apply unchanged: a reissue of an executed approval is
  gated again (by `REPEAT_REASON`, or by the email gate where the agent gate is inert). The built-in loop helpers
  `discover_tools` and `fetch_tool_response_page` are never held; an answer tool's reply is extracted before any gate.
- **Armed by the taint.** The gate needs `origin=email` from the memory, the thread, or the step's own
  `context:turnOrigin` — the last because a new conversation's `CONVERSATION_START` turn runs before
  `ConversationService` records the taint on the memory, and a cascade step may run on a pool thread.
- **Timeout.** `ConversationHitlService.populateHitlTimeoutBookmark` makes a pause the email gate caused (a
  pre-run pause, or a tool batch holding an email-gated call) `AUTO_REJECT` after `eddi.email.approval-gate.expiry`
  (default `PT72H`); any other pause of a mail turn keeps the agent's policy but never auto-approves.
- **Rule-driven calls refused.** `ApiCallsTask`, `McpCallsTask` and `LlmTask`'s `httpCallRag` refuse a tainted turn's
  call unless `readOnlyTools` names it (httpcalls as `http.<method>:<path>`, `http:<name>`, name; mcpcalls as
  `mcp:<tool>`, tool, call name). They have no loop to pause in.
- **Waiting before the agent runs** (`firstContact`, `everyTurn`). `Conversation.executeWorkflows` throws a RULE pause
  on the first workflow at task index `-1` once the turn's data is on the step and before its first task — for a new
  conversation inside `init`, i.e. before `CONVERSATION_START`, so no model is called; `resume` then continues at
  index 0 and runs the whole turn. The step datum `emailGate:preRun` marks it: a rejection ends the turn with
  `rejectedReply` (conversation output `emailGate: rejected`, read by `EmailReplySender` instead of its generic text),
  an edited answer is ignored on approval. A new conversation's mail cannot be submitted into a paused conversation,
  so `EmailInboundProcessor` closes its row `DONE` as `email_gate:awaiting_start` (the start context carries the mail
  so the pause notice and the approver see it); on approval `EmailReplySender.onResumeCompleted` puts the row back to
  `RECEIVED` as `email_gate:start_approved` and the next poll resubmits the mail by Message-ID without a second wait.
  First contact: no earlier answered `DONE` row from that sender on the integration whose conversation belongs to the
  target's agent (`EmailApprovalNotes.NOT_A_CONTACT` excludes rejected, waiting, skipped and failed rows);
  unauthenticated senders are always first contact.
- **Validation.** `RestChannelIntegrationStore.validateEmailApprovalFields`: email integrations only, refused on GROUP
  targets, `readOnlyTools` validated by `ToolApprovalPatterns` (≤ 100), `rejectedReply` ≤ 2000 characters. Save
  warnings `email.approval-policy-none` and `email.rule-calls-refused` (`EmailAgentToolsInspector`); the MCP channel
  tools explain both.
- **Manager.** The email target card has an approval section (policy, read-only tool chips, rejected reply); new email
  targets start on `actions`; switching a target to GROUP drops the fields; both warnings have toasts; 11 locales.
  Operator prompt section added (revision bump).
- **Docs:** "Keeping an email agent in bounds" in `docs/email-integration.md`.

### Design decisions

- The policy travels in a reserved context key rather than a new memory field: it is per turn, survives a resume on
  the step, and needs no store migration in either datastore. `ChannelTarget` is serialised with the integration
  document, so both stores keep the new fields as they keep the rest.
- The pre-run pause is a RULE pause at index `-1`, so approvals page, MCP, notifications and the in-thread notice work
  unchanged.
- The pause reason names target and authentication, never the address or the subject: a pause reason reaches the
  write-once audit ledger.
- `emailControl.review.expiry` is not in scope; the expiry is a deployment property until that object lands.

### What's next

- §8.2 reply review on top of `emailControl`; read the expiry from `emailControl.review.expiry` then.
- Delegated conversations of a mail turn carry the taint but no target policy; the delegating call itself is gated.
  The same holds for a scheduled check-back with `conversationStrategy: new`: booking it is a gated tool call.
- (The items about a lost `start_approved`, the missing reconciliation sweep and the `READY` conversation left by a
  rejected start are fixed by the entry below.)
- `AgentOpsToolsProvider.budgetProposalIsGated` still asks only the agent gate (stricter: the budget tools are then
  not offered).

## 🔒 fix(email): the approval gate holds beyond the mail's own turn (2026-11-22)

**Repo:** EDDI (`feat/email-approval-gate`) — findings of an independent review of the entry above.

### What changed and why

- **Later turns are gated too (HIGH).** The gate reached a turn only in the mail turn's context, so a
  `CONTINUE_CONVERSATION` turn or a scheduled check-back of a mail conversation ran tainted but ungated. The gate a
  mail turn carries is now recorded on the conversation — `IConversationMemory.getEmailApprovalGate`, snapshot field
  `emailApprovalGate` next to `origin`, sticky, written by `Conversation.executeWorkflows` through
  `EmailApprovalGate.record` — without the per-turn `preRun` flag or the held mail. `EmailApprovalGate.of` reads the
  step's gate, else the recorded one; `preRunRequested` lets a new turn without a gate of its own inherit
  `everyTurn`'s wait (not a rerun, not the start). `policy: "none"` is written explicitly now, so "no gate" differs
  from "unknown": a tainted conversation the email channel started (a step carries `context:emailIntegration`) with
  no recorded gate fails closed (`actions`, nothing read-only). Delegations and group members never carry that marker.
- **The approval binds the mail, not its Message-ID.** The ledger row gets two columns, `approvalState` and
  `contentHash` (SHA-256 of the raw mail), in both stores (`ADD COLUMN IF NOT EXISTS` on PostgreSQL), changed only by
  the new conditional `IEmailMessageLedger.transitionApproval`. `transition()` leaves them alone, so a deferral, a
  retry or a claim no longer erases an approval (it lived in `lastError` before). On re-fetch the poll asks
  `MailboxSession.findByMessageId` for the candidate with that hash, then the one at the row's `sourceRef`; the IMAP
  session reads every exact hit in the polled and the move folder. A mail that does not hash as the held one waits for
  approval again.
- **Held starts are always settled.** `EmailReplySender.settleHeldStart` decides a held start from its conversation
  (the mail step's `hitlDecision`, then the state): approved → `START_APPROVED`, back to `RECEIVED`; rejected →
  `REJECTED` and `rejectedReply`; approved but ERROR → `email_gate:start_failed`; no verdict →
  `email_gate:start_cancelled`; gone → `email_gate:conversation_gone`. The resume observer calls it in either mode —
  trigger mode never located a row before, so an approved start there was stranded. `EmailInboundSweeper` reconciles
  `AWAITING_START` rows the observer missed (`findByApprovalState`), looking again every `stranded-after` while the
  pause is pending.
- **The approver sees the mail.** The held start's context carried the mail without its text or attachments, and the
  simple snapshot does not show context. The gate's context value now carries a view of the held mail (sender,
  authentication, subject, attachment names, the first 2,000 characters) and
  `ConversationHitlService.addHeldMailContext` puts it, redacted, first into the pause's approval context — what the
  Manager's Approvals page and banner, `get_approval_status` and Slack show. Never into the pause reason, which reaches
  the audit ledger; `HitlEmailNotifier`'s approver mail still carries only the reason.
- **Smaller ones.** A gate value that cannot be read fails closed (`EmailApprovalGate.parse`). A rejected held start
  ends its conversation (marker `emailGate:preRun = "start"`), so the next mail starts a fresh one. Saving warns
  `email.read-only-everything` for a `readOnlyTools` pattern that matches every tool (Manager toast, 11 locales).
  `discover_tools` / `fetch_tool_response_page` are exempt only with source `builtin`. Rule-driven httpcall paths are
  normalised by `HttpCallToolsProvider.normalizeEndpointPath`. `eddi.email.approval-gate.expiry` is a
  `@ConfigProperty` on `ConversationService`. Operator prompt updated (revision bump).

### Design decisions

- The recorded gate is the latest mail's, not a merge: a target's policy can change between mails, and the newest
  is what the admin set last.
- On a content mismatch the mail is held again rather than refused: it is from the same (claimed) sender, and the
  approver now sees what it says.
- Legacy mail conversations (from before the gate was recorded) fail closed until their next mail records one.

### Tests

`EmailApprovalGateTest`, `ConversationEmailPreRunTest` (continuation and check-back), `EmailInboundProcessorApprovalGateTest`
(content binding, deferral), `EmailReplySenderApprovalGateTest`, `EmailInboundSweeperTest`,
`ConversationHitlServiceEmailGateTimeoutTest`, the ledger contract (`approvalHold`, MongoDB and PostgreSQL ITs), and
`EmailApprovalGatePersistenceTest` (step context and the recorded gate through both stores).

### CodeRabbit round 1 (2026-11-23)

- The inspector keeps an earlier `ungated` result when a later workflow or LLM config cannot be read.
- A `readOnlyTools` pattern is universal only when it is made of `*` alone, so `eddi*` no longer triggers the warning.
- `normalizeEndpointPath` keeps just the path of an absolute URL with a templated host.
- The IMAP `findByMessageId` rethrows a too-large fetch only when no other folder yields the message.
- A held start that fails mid-settle goes back on the held-start sweep instead of being stranded.
- Switching a channel away from email clears the per-target approval fields.

## Email approval gate: fixes from the review of #1519 (2026-12-02)

**Repo:** EDDI. **Branch:** `feat/email-approval-gate` (#1519). Review findings 1519-1 to 1519-6.

### What changed

- **The gate is the conversation's, not the mail's routing (1519-1, high).** `EmailInboundProcessor` built the gate
  from the target the mail was routed to. Routing is the sender's (plus-tag, subject word, else the default), while a
  reply continues its thread's conversation whatever it routes to, so a reply to a thread of a gated target that fell
  to a target on `none` ran the gated target's agent with no gate, and `EmailApprovalGate.record` then stored `none`
  for the conversation's later turns. For a continued conversation the gate now comes from `gateTargetOf`: the routed
  target when every agent target carries the same gate (no read) or when it is the conversation's agent; otherwise the
  one target that names the conversation's agent; otherwise (agent unreadable, or no single target names it) the turn
  fails closed with `actions` and no `readOnlyTools`. `firstContact`, `rejectedReply` and the pause reason follow
  the same target. Two targets of the same agent are not told apart; that is the integration's own configuration.
- **A rejected mail no longer reaches the model as history (1519-2).** `Conversation.rejectBeforeRun` left the
  rejected input on the step, and `ConversationHistoryBuilder` sent it as a user message on the next turn. The step
  now carries `llm:input_withheld:emailGate`, the flag an input guardrail's block sets, so the LLM history, the
  rolling summary and the recall tool replace it. Not covered: a rule-based agent's `memory.last.input` template and
  the attachments already stored for that mail.
- **Call ids are normalised whenever the email gate is armed (1519-3).** `normalizeToolCallIds` acted only with a
  non-empty `requireApproval`, so on an agent without tool approvals a call without an id got no email-gate reason
  (and with it no `AUTO_REJECT` expiry), and calls sharing an id shared one decision. The loop passes
  `alwaysGated` while the gate is armed.
- **A held start is settled from its own decision (1519-4).** `settleHeldStart` read the step's `hitlDecision`, which
  every later resume of the step overwrites, so rejecting a tool call of the approved `CONVERSATION_START` turn
  dropped the approved mail as rejected. The pre-run approval is now recorded as conversation output
  `emailGate: approved` (next to the existing `emailGate: rejected`) and read first.
- **The held row names its conversation before the hold is recorded (1519-5).** A node stopping between the two
  writes left a submitted row with a hold and no conversation, which the stranded sweep refused as lost while the
  paused conversation stayed approvable. The conversation id is written first. A stop before the hold leaves a row
  whose mail is only on the conversation's start step: the stranded sweep now hands that back (`resubmit`) instead of
  closing it as answered, and its turn waits for approval in its own right.
- **Templated URLs: `/`, `?` and `#` inside `{...}` are not URL syntax (1519-6).** The authority scan of
  `HttpCallToolsProvider.normalizeEndpointPath` stopped at such a character inside a template expression in the host
  (`https://{context.tenant ?: 'default'}.api.example.com/v1/orders` became `/`), so the endpoint key no longer
  matched the agent's own `requireApproval` pattern. Both scans skip expressions; an expression that never closes
  keeps the configured string as the key, as before this branch. Note for existing configurations: since this branch
  an absolute URL with a templated host is keyed by its path (`http.post:/v1/orders`), not by the whole string.

### Tests

- `EmailInboundProcessorApprovalGateTest`: `continuedConversationKeepsItsOwnTargetsGate`,
  `unknownConversationTargetFailsClosed`, `sameGateEverywhereNeedsNoLookup`.
- `ConversationEmailPreRunTest`: `rejectedMailIsWithheldFromTheModel`, `approvedMailIsRecordedAndNotWithheld`.
- `AgentOrchestratorEmailGateTest.idlessCallsAreAddressable`,
  `EmailReplySenderApprovalGateTest.laterToolRejectionIsNotAMailRejection`,
  `EmailInboundSweeperTest.unrecordedHeldStartIsHandedBack`,
  `AgentOrchestratorTest.normalizeEndpointPath_templateExpressionsAreNotUrlSyntax`.

### Not covered

- The recorded gate is still replaced by the gate of the latest mail's target; with the change above that is always a
  target of the conversation's own agent, but it can be the weaker of two targets of that agent.
- The MongoDB and PostgreSQL ledger ITs were not run for this change (it uses existing ledger operations only).

## Email approval gate: merged with the updated base (2026-12-05)

- Merged `fix/email-guard-start-paths` (mandatory tool approvals, S/MIME, MAILBOX connections). The ledger now carries the
  approval hold and the `signed` flag together; PostgreSQL adds all three columns in one migration list.
- `EmailApprovalGate.overlay` keeps the mandatory-approval markers when it rebuilds a split; without this the merge
  dropped them for every batch the email gate added calls to.
- `eddi.email.approval-gate.expiry` is listed in the configuration reference.
- Pre-push review: when a continued conversation's target is unknown, the strictest policy of the agent targets now
  applies. The earlier fallback to `actions` ran the agent on a mail that an `everyTurn` target would have held. This
  replaces the "fails closed with `actions`" statement above.

## Email approval gate: merged with main after #1499 landed (2026-12-08)

- Retargeted to `main` and merged `origin/main` (the squash of #1499 plus the email sender rules, `threadKey`, and the
  attachment-share depth key). `LedgerEntry` now carries `threadKey`, `approvalState`, `contentHash` and `signed`
  (MongoDB and PostgreSQL both store the four; PostgreSQL adds `approval_state` and `content_hash` beside `thread_key`).
- In `EmailInboundProcessor` the approval gate is decided after the target sender rules and the budgets (steps 12 and
  12a), and before the claim.
- `ClientContextGuard.RESERVED_KEYS` holds 14 keys (`emailApproval` added to main's 13).
- The operator revision is main's plus one; the prompt lineage is the union of both sides.

## Email approval gate: a check-back that opens a new conversation carries the gate (2026-12-09)

**Repo:** EDDI. **Branch:** `feat/email-approval-gate` (#1519). Closes the known limit of "CodeRabbit round 1".

### What changed
- `FollowUpTools` copies the gate its booking turn runs under (`EmailApprovalGate.carriedBy`: the sticky form, so no
  `preRun`, no held mail) into the schedule metadata under `emailApprovalGate`, next to `turnOrigin`, and only when the
  turn is tainted. `AgentOpsToolsProvider` passes it in through `FollowUpTools.Booker`.
- `ScheduleFireExecutor.createNewConversation` puts it into the start context
  (`EmailApprovalGate.startContextValue`), so the tool overlay and the rule-call refusal apply from `CONVERSATION_START`
  on, and the new conversation records the gate. A value that is not a map, or whose policy is unknown, fails closed
  (`actions`, nothing read-only). No tainted origin, no gate.
- **Design: the scheduled message waits, the start does not.** The carried gate has no `preRun`. A paused start would
  have lost the message: the fire sends it to a conversation that is already awaiting approval, which skips the fire and,
  for a one-shot, dead-letters it. Instead the new conversation's recorded `everyTurn` gate makes the message turn pause
  before the agent runs (`preRunRequested`, inherited) with the message on the held step, so it runs once after the
  approval and a rejection answers `rejectedReply`. The start turn holds nothing a mail wrote. The turn input of the fire
  carries no gate: a persistent check-back inherits the conversation's latest recorded gate, which a stale copy must not
  overwrite.
- `RestScheduleStore.updateSchedule` keeps the stored gate (`EmailApprovalGate.keepStoredGate`): an edit of a check-back
  cannot drop it or set one.
- Tests: `FollowUpToolsTest`, `ScheduleFireExecutorTest`, `ConversationEmailPreRunTest` (new conversation: start not
  held, message held, delivered after approval, rejected), `EmailApprovalGateTest`, `RestScheduleStoreTurnOriginTest`.

### What's next
- A schedule a tainted turn creates through the schedule REST API or MCP (not `schedule_followup`) is stamped with the
  origin but carries no gate; it still starts ungated.

## Email approval gate: review follow-ups (2026-12-09)

Repo: EDDI, branch `feat/email-approval-gate`.

- **Expiry survives the no-progress guard.** When the guard demotes a repeated email-gated pause to
  `WAIT_INDEFINITELY`, the email gate's `AUTO_REJECT` and expiry are applied again afterwards
  (`ConversationHitlService.persistResumeOutcome`); a pause the email gate did not cause stays demoted.
- **A rejected mail's step cannot be re-run.** `Conversation.rerun` refuses a step carrying the email gate's
  withheld-input flag: a rerun would rebuild the model request from that step without a new approval.
- **A reply that names a GROUP target keeps the thread's gate.** The GROUP exemption (no gate) applies only to a mail
  that starts a discussion (`existingConversation == null`); in an existing conversation the conversation's own agent
  target decides.
- **An approved held start can no longer be stranded.** Settlement records the approval as
  `email_gate:start_reopening` first, then moves the row `DONE` to `RECEIVED`, then records `start_approved`
  (`EmailReplySender.completeApprovedStart`). The stranded sweep completes any approval left at `start_reopening`, and
  the processor does so right after closing a held row an approver decided in the window between hold and close. A row
  that already ran is not reopened twice; `start_reopening` counts as approved to the processor.
- **Held-start sweep batch.** A held row the stranded sweep refused (`REFUSED`) is settled as `conversation_gone` so it
  cannot occupy the bounded batch for ever.
- **firstContact:** rows closed as `recovered:failed` or `recovered:awaiting_human` are no earlier contact.
- **PostgreSQL:** the held-mail approval index is built `CONCURRENTLY` in the background with the other late indexes.
- **Order of gated tool calls:** `EmailApprovalGate.overlay` gets the order the model requested, so gated calls
  (delete, then create) are approved and run in that order.
- **UI:** the read-only tools hint uses `{{productName}}` (brand-literal test); `ImportStyleTest` FQN fixed; the
  conversation-mode IT fixture's step now carries an input like a real mail step.
- **Claim finishes the approval.** The poll's claim of a row still at `start_reopening` records `start_approved` before
  anything runs, so a mail that ran is never reopened by the sweep.
- **Upgrade note (templated absolute URLs).** An httpcall whose configured URL is templated and absolute now keys its
  approval address by its path (`http.post:/orders`), as the rule-driven path does, instead of by the raw configured
  string. An agent `requireApproval` pattern written against that raw string no longer matches such a call: rewrite it
  as a path pattern. Email-gated turns are unaffected (the email gate holds every call that is not read-only).

- **Review round (main merged in).** A GROUP-only configuration no longer lets the routed GROUP target's policy
  (possibly `none`) govern a reply on an earlier AGENT thread: with no agent target left the lookup runs and fails
  closed. An approved held start whose own tool approval is then cancelled settles as `start_cancelled` instead of
  reopening the mail for another run. A successful approved resume also clears the sweeper's `recovered:awaiting_human`
  note, so the answered mail counts as a contact for `firstContact`. A one-shot check-back that carries the booking
  mail's gate and is skipped because its own startup waits for an approval is re-armed 30 s later without counting a
  failure (it no longer dead-letters during the wait; the retry reuses the occurrence's conversation). Operator
  revision follows main's plus one.
