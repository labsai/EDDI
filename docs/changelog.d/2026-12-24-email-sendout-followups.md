## fix(email): follow-ups to send-out, pause narration and the origin taint (2026-12-24)

**Repo:** EDDI (`fix/email-sendout-followups`)

### A mail that runs twice no longer sends an internal mail twice (#1758)

A crash between an internal send that needs no approval and the storing of its turn made the sweeper submit the
inbound mail again. The model could then issue a new tool-call id, which the ledger did not recognise, and the same
person got a second mail.

Each submission of a mail is now one *run*, named in the turn's send-out grant and in the ledger row's `sourceRef`. A
send to a recipient that another run of the same mail already mailed needs approval, whatever `approveInternal` says,
and the preview says "Possible repeat". An approved repeat is sent exactly once, also when call id and text are those of
the first run. An approval given on a preview without that line, because the other run mailed the recipient while the
approval waited, does not send: the model has to ask again. The check is repeated after the row is reserved, so of two runs at the same time at most one sends,
unless a person approved the repeat: the run with the higher id gives up, the other waits up to two seconds for that, and if the wait is not enough
neither sends. Rows written by a release before this one name no run, so a crash that spans the upgrade is not
recognised as a repeat. The check is not keyed on the text, because a second run may word the mail differently. Several
mails to one recipient within one run stay possible.

### Send-out details (#1742)

- **No copy the approver was not shown.** `copyRequester` was read when the mail left, so switching it on while an
  approval waited sent a copy the approver had not seen. The copy now also needs the line in the preview stored with the
  paused call, and the setting must still be on when the mail is submitted. The approval's pin is unchanged (recipient, subject, body), so switching the setting never refuses the
  mail, and calls paused before the upgrade, or resumed after a rollback, still run. While old and new nodes run side by side, an old node
  that handles the approval still goes by the setting at that moment.
- **A send-out whose outcome was never recorded** stayed `PENDING` without notice, and the recipient's answer was
  treated as a stranger's mail. The owners now get a notice (at most one a day, one node reports each row; a row
  whose integration cannot be read waits for a later sweep, for up to a day), and the recipient's authenticated answer records the row as
  `SENT`. Without that answer the row is never marked `SENT`, and it is never sent again.
- **A `replyWindow` longer than `eddi.email.ledger-retention`** saves with the warning
  `email.reply-window-exceeds-retention`.
- **A ledger row of a kind this release does not know** is read as `UNKNOWN` instead of failing the page, lookup or
  export that contains it. `UNKNOWN` is not a value of the mail log's `kind` filter. This helps future rollbacks; releases before this one still fail on `SENDOUT` rows.

### The mail after an approval no longer names the gated tool (#1754)

The pause notice left out what the model said ahead of a gated call ("I'll call refund_order for order 4711"), but the
mail after the approval contained it. The pause now records which outputs of the step are such narration
(`hitl:narration` in the step's conversation output, a list of positions), and email replies leave them out. The text
itself stays in the conversation, so the Manager and the chat show it as before. EDDI cannot tell narration from an
answer the model writes ahead of the gated call, so such an answer is left out of the mail as well. In a
group discussion a mail started, the narration of a call the group rejected is left out of the member's contribution, since the
group's answer can be mailed; a member that wrote nothing else counts as failed for that turn. Other discussions are as before.
A rerun drops the
record together with the output. A conversation that paused before the
upgrade has no such record, and its mail is as before.

### Origin taint of a conversation EDDI starts through its own API (#1572)

No behaviour change. A new test shows that a conversation which an httpcall of a mail-started turn starts through
`/agents/{agentId}/start` inherits the email taint.

**Decision:** `ConversationMemorySnapshot.CURRENT_SCHEMA_VERSION` stays `1`. A conversation stored without `origin` has
nothing to migrate (an email conversation is recognised by its user id, and every mail turn states the taint again),
and a bump would make nodes of the previous release refuse to resume conversations during a rolling upgrade.
