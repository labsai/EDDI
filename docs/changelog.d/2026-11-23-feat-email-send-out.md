## ✨ feat(email): approved send-out to third parties — only listed recipients, every external send approved (2026-11-23)

**Repo:** EDDI (`feat/email-send-out`) — phase C6 of the email channel v3 control plan (§2.2, §4, §5.3, §10, §12).

**Base.** Branched from `feat/email-sender-roles` (C5) with one merge: `origin/feat/email-approval-gate` (#1519, C4
part 1: `approvalPolicy`, `readOnlyTools`, `rejectedReply`). Both sides kept: the ledger row carries the thread key
and the approval hold in both stores, the conversation keeps the tool ceiling and the recorded email gate. The reply
review (local `feat/email-reply-review`, C4 part 2, stacked on S/MIME and held mail) was **not** merged: `git
merge-tree` counts 39 conflicts, and send-out does not need it once the recipient's answer is not mailed back (below).

### What changed and why

**C5 restrictions lifted.** A role policy's `approvalPolicy` now takes any gate value and the stricter of the role's
and the target's applies (`EmailSenderRoleResolver.Resolved#effectivePolicy`); a non-`none` role cannot reach a GROUP
target. `sendOut: true` is accepted, never for `anonymous` (refused at save, ignored at runtime).

**Settings (§10.2).** `emailControl.sendOut` (`enabled`, `outboundRecipients` ≤ 500, `approveExternal` fixed at
`every`, `approveInternal` `every|new|never`, `maxPerDay`, `copyRequester`, `allowReplies`, `replyWindow`) and
`emailControl.internalDomains` (validation copied from the reply-review branch; that branch's `EmailControl` has
another shape, so merging it later will conflict here), plus target `sendOutTarget`. `EmailSendOut` validates them; a roles edit keeps them and a
send-out edit keeps the roles (`EmailControl#withRolesOf`). Send-out needs conversation mode in this version (its SMTP
settings are conversation keys until C2).

**`sendMail` (§10.3).** `SendMailToolsProvider` contributes the tool only to a mail turn carrying the channel's
per-turn grant (`SendOutGrant`, reserved context key `emailSendOut`, never recorded on the conversation, never for an
`email-sendout:` or `email-anon:` identity). `EmailSendOutService` checks, in order: send-out on → one bare address →
`outboundRecipients` → suppression → the daily cap → the approval need. A refused call is refused before anyone is
asked (`ToolCallRefusedException` in the doomed-call screen). The approval is its own gate (`ApprovalBoundToolExecutor`
overlay, gate reason `email-sendout:approval`), pinned with a SHA-256 over recipient, subject and body; the executor
sends only as the approved call (`ApprovedCallScope#approvedCall`, set by `ToolLoopResumer`) whose pin matches, and an
amended call only with the approved recipient. An expired send-out pause is `AUTO_REJECT` after
`eddi.email.approval-gate.expiry`, also under `approvalPolicy: none`. The mail is a `SENDOUT` ledger row with a new
`requester` column (both stores, `ADD COLUMN IF NOT EXISTS`), no conversation id, and the requester in `Cc`. A send is
at most once per (conversation, call id, mail hash) — providers repeat call ids — and `sendMail` results are never
cached (source `email` joins `ToolCacheService.SIDE_EFFECTING_SOURCES`). A role with `tools` must name `sendMail`.

**The answer (§10.4).** A mail whose `In-Reply-To`/`References` names a sent `SENDOUT` row, from exactly its recipient,
authenticated, within `replyWindow`, skips only the allowlist and runs as `email-sendout:<integrationId>:<sha256>`
(reserved, memory-free) in its own conversation of the sending agent: no tools (empty ceiling), no grant, `everyTurn`.

**REST and MCP.** `GET`/`PUT /channelstore/channels/{id}/email-send-out` with `expectedVersion` (409), audit
`EMAIL_SEND_OUT_CHANGED` (field names and counts, never an address), MCP `list_email_send_out` /
`update_email_send_out` (126 tools). `update_email_send_out` and the path sit on the escalation guard's lists.

### Deviations

- The recipient's answer is **not mailed back** (no reply review without C4 part 2): `EmailReplyRecipients` refuses
  `email-sendout:` identities. It runs, held for approval, and shows in the conversation.
- The answer conversation gets **no tools** rather than the target's `readOnlyTools` (patterns, not names).
- Not signed (C2 not merged); conversation mode required.
- One `SENDOUT` row per send; no `sendoutRowId` column, since no later answer mail exists to chain.

### Commits

`c5161af37f` merge of the approval gate; `eeb936ec09` backend; `90c44662fc` Manager and operator (revision 88); a
follow-up with the review fixes (idempotency key, result cache, loop and store tests).

### Tests

Unit tests for the settings, the tool, the processor (grant, answer routing), the timeout, REST, MCP, the taint
guard; the loop (`AgentOrchestratorEmailGateTest`: pauses under gate `none` without `toolApprovals`, refuses an
unlisted recipient without a pause); the stores (`MongoEmailMessageLedgerIT`, `PostgresEmailMessageLedgerIT`, the
`emailControl` container round trips, `EmailApprovalGatePersistenceTest` for the paused send-out's grant and pin).
Mutation-checked one at a time: unlisted recipient, hash binding, role without `sendOut`, answer as requester / in
the requester's conversation / with memory / with `sendMail` / with tools, tainted edit, expiry auto-approving, loop
without the gate, at-most-once keyed by call id. Dropping the `answer == null` guard on the continuation lookup
survives: `continuedConversation` never follows a `SENDOUT` row (it has no conversation), so that guard is a second
layer behind the row's missing conversation id, which is itself mutation-checked. The Manager's
`no-eddi-brand-literal` vitest is red from strings merged in from C1 and C4, not from this change.

### Not done

`contactSource`, the "Mail clerk" starter config, digest counts, metrics, an audit entry per send, bounce handling
and a retry sweep for `SENDOUT` rows (only `REPLY` rows are swept and bounce-matched; a crashed `PENDING` send stays
until retention), the GDPR cascade over `email-sendout:` conversations, a live run against the test mailbox, a
resume of an approved send through `ToolLoopResumer` end to end (the executor's binding is tested directly).
`update_email_send_out` without `internalDomains` clears them. The OpenAPI snapshot was edited by hand.
