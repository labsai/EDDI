## ✨ feat(email): approved send-out to third parties — only listed recipients, every external send approved (2026-11-23)

**Repo:** EDDI (`feat/email-send-out`) — phase C6 of the email channel v3 control plan (§2.2, §4, §5.3, §10, §12).

**Base.** Branched from `feat/email-sender-roles` (C5) with one merge: `origin/feat/email-approval-gate` (#1519, C4
part 1: `approvalPolicy`, `readOnlyTools`, `rejectedReply`). Both sides kept: the ledger row carries the thread key
and the approval hold in both stores, the conversation keeps the tool ceiling and the recorded email gate. The reply
review (local `feat/email-reply-review`, C4 part 2, stacked on S/MIME and held mail) was **not** merged: `git
merge-tree` counts 39 conflicts, and send-out does not need it once the recipient's answer is not mailed back (below).

### Review follow-up (2026-12-19)

- `EmailSendOutService.parse` caps the body **as the approver is shown it** too: a bidi character is 3 bytes as sent and
  8 once written out (`<U+202E>`), so a body inside the cap as sent could be clipped in the preview while the fingerprint
  still covered all of it. Such a call is now refused before anyone is asked, for every approval client.
- A recipient's answer conversation (`email-sendout:<integrationId>:<hash>`) is reached by the address's export and
  erasure through the ledger row of the answer mail (`EmailThreadConversations`), and the ledger step keeps the rows
  while it still exists. Not covered: an answer whose mail row was never linked to its conversation, and
  `replyWindow` beyond `eddi.email.ledger-retention` (answers after the row is gone are ordinary mail).
- A released-without-an-aligned-pass mail (anonymous release) never takes the send-out answer path; a recorded
  conversation is reused for an answer only when it runs as exactly the answer's identity, and an ordinary mail never
  reuses an answer's conversation. An answer needs its agent to still be a target of the channel.
- `EmailControl.copy()`/`withSendOut()` copy the recipient list; the Manager treats `sendOut` and `internalDomains` as
  store-owned when it adopts a newer version; `update_email_roles` refuses a `sendOut` key; the operator prompt lineage
  is again the union of main's hashes and this branch's.

### What changed and why

**C5 restrictions kept.** A role policy's `approvalPolicy` stays `none`-only (the replay onto main keeps main's rule; the loosened C6 rule was dropped); `sendOut: true` is accepted, never for `anonymous` (refused at save, ignored at runtime).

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
until retention), a live run against the test mailbox, a
resume of an approved send through `ToolLoopResumer` end to end (the executor's binding is tested directly).
`update_email_send_out` without `internalDomains` keeps them; an empty list clears them. The OpenAPI snapshot was edited by hand.

### Review round

- `sendMail` is granted only to the send-out target's own agent: a mail that continues another agent's conversation
  carries no grant, the grant names the agent, and the provider and every check refuse any other agent's turn. At every
  check the agent must still be a send-out target and the requester's role must still allow send-out.
- The `default` role can never send out: refused at save, ignored at runtime (like `anonymous`).
- A body is at most the approver's preview (8 KB in UTF-8), so nothing is approved unseen; the Manager also refuses to
  approve a `sendMail` whose preview was cut. Bidirectional overrides leave the subject and are written out in the
  preview body; `%` and `!` local parts are refused; the preview's Cc follows `copyRequester`.
- `PUT .../email-send-out` and `update_email_send_out` are merge patches (omitted fields keep their value, `[]`
  clears), so a partial update no longer falls back to looser defaults.
- The daily cap is reserved after the insert (recount, overflow row `SUPPRESSED` with `sendout:daily_cap`): never more
  than `maxPerDay` sends, also under a race. The review asked for a Mongo counter document and a Postgres transaction;
  the recount gives the same bound with the existing count query on both stores, at the cost of possibly refusing both
  of two sends racing for the last slot.
- Call ids are normalised whenever the email gate or an approval-bound tool is active (this also covers the C4 gate,
  whose empty `requireApproval` skipped it), and a send-out pause is recognised by tool name and source as well as by
  gate reason, so its expiry always rejects. The source decides, not the name: an agent's own
  tool called `sendMail` keeps the agent's approval timeout.
- An approver's amendment never changes the recipient, whatever the send's own approval need; the `SENDOUT` row's
  source is `sendout:<agentId>` (no conversation id); GDPR erasure of an address resets its "known"
  status, documented as the stricter side. The Manager validates `maxPerDay`.

- `PUT /channelstore/channels/{id}/email-send-out` answers a save that another node landed after its version check with the documented 409 and the current send-out settings, as `email-roles` does, instead of a generic error.

**Review follow-up (the recipient's answer).** An answer that arrives while the send-out row is still `PENDING`
is deferred (`sendout_pending`) for the row's five-minute send lease instead of being refused for good. A target's
`allowedSenders` deliberately do not apply to the answer (the recipient is a third party); the guide now says so.
The Manager's send-out editor is read-only while Apply is pending.

**Review follow-up (erasure against a send).** A GDPR erasure that deleted a send-out row after the final cap check freed
its slot while the mail was still being submitted, and the outcome was lost; deleting a finished row also forgot that its
call had been handled, so a resubmitted turn under a repeated call id could send it again. Send-out rows are now stripped
instead of deleted, on MongoDB and PostgreSQL: recipient, requester and server reply are cleared, the error is cut to its
category, the claim becomes `IEmailMessageLedger.ERASED_CLAIM` and the idempotency key is reduced to the digest of the
call, so it holds nothing derived from the address or the content. The row keeps counting until retention. The sender
records a late outcome under the erased claim, answers a repeated call `ALREADY_HANDLED`, and logs a reservation that is
gone instead of rewriting it. A repeated call that finds a `PENDING` row answers `UNKNOWN` ("may have been sent") instead
of `NOT_SENT`. Tests:
`EmailSendOutErasureContract` on both stores and the in-memory fake.

**Review follow-up (2026-12-22).** MongoDB erasure cuts a send-out row's error to its category from the value stored
at the moment of the write (a pipeline update, as PostgreSQL does), so a completion that lands after the erasure's read
is not overwritten. The lost-reservation test now empties the ledger the service holds. The guide states the
crash-resubmission limit (#1758), what a rollback does with `SENDOUT` rows, all six background indexes and that the
approval does not pin `copyRequester`.
