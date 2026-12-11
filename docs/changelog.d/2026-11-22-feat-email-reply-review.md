## 🔒 feat(email): reply review — a person approves, edits or rejects a reply before it leaves (2026-11-22)

**Repo:** EDDI (`feat/email-reply-review`, on top of `feat/email-approval-gate` merged with `feat/email-smime-backend`)
— phase C4 part 2 (§8.2) of the email channel v3 control plan.

### What changed and why

An email agent answers people outside the organisation, and some answers should not leave on the model's word alone.
A conversation-mode email integration now takes `emailControl.replyReview` — `never` (the default, so upgrading
changes nothing), `always`, `firstContact` (the reply to a sender's first mail to the target, the same first-contact
test as `approvalPolicy`) or `external` (a reply whose recipient, as `EmailReplyRecipients` chooses it, is outside
`emailControl.internalDomains`: `contoso.com` is that domain, `*.contoso.com` its subdomains; none listed means every
reply).

- **Config** (`EmailControl`, `EmailChannelSettings`). Both fields live in the typed `emailControl` object, so both
  stores persist them with the integration. `copy()`, `equals` and `hashCode` know them — the targeted sender-list
  update copies `emailControl`, and a copy that dropped `replyReview` would have switched the review off. A stored
  mode EDDI does not know reads as `always`; a REST or MCP write with one is a 400. Refused in trigger mode (it never
  replies) and with a GROUP target (`RestChannelIntegrationStore`: a group's answer has no turn that could wait).
  Save warning `email.reply-review-no-internal-domains`.
- **Armed per mail** (`EmailInboundProcessor.replyReviewOf`). Only the mail's own turn carries the new reserved
  context key `emailReplyReview` (`EmailReplyReview.CONTEXT_KEY`, added to `ClientContextGuard.RESERVED_KEYS`), and it
  counts only on a turn tainted `origin=email`. A value of the wrong shape still arms the review.
- **The pause** (`Conversation.pauseForReplyReviewIfAsked`). After the turn's whole pipeline — on the say path, after
  a resume that ran the rest of the turn (an approved tool call, an approved pre-run hold), and after a revision — an
  armed turn with something to send pauses as a RULE pause after the last workflow. The step keeps the draft
  (`emailGate:replyReview`: the whole text the reply would carry, `CONVERSATION_START`'s output included for a first
  mail) and the conversation output `emailReplyReview: pending`. A turn that ends its conversation
  (`CONVERSATION_END`, `STOP_CONVERSATION`) waits for its review first; the decision ends the conversation —
  `checkActionsForConversationEnd` skips while a review is pending, which would otherwise have left an undecidable
  pause and dropped the reply. MCP `get_approval_status` reports `replyReview: true`.
- **The decision** (`Conversation.decideReplyReview`) runs no task again: `approved`, `edited` (the approver's text in
  the conversation output `emailReplyText`; the step's `emailGate:replyReviewDecision` keeps digests and sizes) or
  `rejected`. It goes through the usual resume — REST `POST /agents/{conversationId}/resume`, MCP
  `resume_conversation`, the Manager — so no new endpoint or tool; a mail-started turn is refused both by
  `EscalationGuard` as before.
- **HITL side.** `HitlReviewDetails` serves the whole reply as `pauseDetails.editableAnswer` with
  `pauseDetails.replyReview: true`, on every agent; `HitlDecisionValidator` accepts the edit regardless of the
  agent's `allowAnswerEdits` (not blank, at most `max(maxEditChars, draft + 2000)`, no leftover redaction
  placeholder); `ruleDraftOf` gives the audit the reply as the draft; the approval context's first item `Reply` shows
  it redacted; `applyEmailGateTimeout` makes the review `AUTO_REJECT` after `eddi.email.approval-gate.expiry`, also
  under `approvalPolicy: none` and an agent `AUTO_APPROVE`.
- **Reply side** (`EmailReplySender`). `reviewedReplyText` is the one place that decides what a reply carries: an
  unarmed turn sends what it wrote; an armed one only after approval — the edited text when there is one — on the
  first attempt, every retry and after an S/MIME hold (the REPLY row re-reads the step). The approved reply is a
  `REPLY` keyed by the mail's step, so the resume observer, the turn callback and the stranded sweep send it once.
  While the review waits nothing goes out — the in-thread pause notice would have carried the draft; any other pause
  of an armed turn sends the notice without the agent's output; a rejection or expiry sends nothing and notes the
  mail's row `email_gate:reply_rejected` (not a contact for `firstContact`).
- **Manager.** Channel detail: a "Reply review" section (mode, internal domains). Approvals page and banner: a notice
  that the pause holds an email reply; the existing answer editor does the editing. 11 locales.
- **Operator.** Prompt learns reply review; revision 86.
- **Docs.** `email-integration.md` "Reply review", `hitl.md` "Email conversations", `hitl-review-and-audit.md`.

### Design decisions

- **The edit replaces the whole reply, not the LLM task's output in place.** The plan names
  `hitlConfig.review.allowAnswerEdits` / `editedAnswer`. The `editedAnswer` field, its validation and the
  `editableAnswer` view are reused, but the in-place LLM edit (`ReviewerEditStep`) is not: what is mailed is
  `replyText` — several outputs, for a first mail the start turn's too — so an in-place edit of one of them would have
  shown the approver a draft other than what is sent, worked only for agents that opted into `allowAnswerEdits`, and
  not at all for rule-only agents. The edited text becomes the mail step's `output` (what the model's history and
  `{memory.last.output}` read), so a later unreviewed reply cannot repeat what the reviewer removed; the draft stays
  in the step's decision record. Output guardrails do not screen the edit yet (noted in
  `planning/guardrails-architecture.md`).

### Review round (same day)

- A retried neutral RESUME notice of a reviewed turn could be rebuilt from `lastText` — the draft. `resumeRequest`
  now passes no continuation for an armed step, and a retry whose rebuilt text differs from the row's digest is
  suppressed.
- GROUP target with `replyReview` on (a document written around the save check): no synthesis is sent, the row
  notes `email_gate:reply_review_unsupported`.
- A reply of an unarmed turn is held (`SUPPRESSED`, `REVIEW_REQUIRED: …`) when the current settings ask for a review
  (`always`, or `external` with a recipient outside the current `internalDomains`).
- `firstContact`: the `awaiting_human` note is cleared only once a reply row exists.
- The Manager's reply-review notice shows on every approval surface.
- **Rejection sends nothing**, like an expiry — the plan says so for expiry; a human rejection sending the generic
  "a reviewer declined" text would tell an outside sender that a reply was held.
- No new ledger state, no new REST or MCP surface.

### Second review round (2026-12-04)

A self-review of the branch, redone after its first fix commits were lost before they were pushed.

- **No unreviewed agent text in notices.** A turn that was not armed sent its pause notice (output so far) and its
  resume continuation even when the current settings ask for a review — the reply of such a turn was already held,
  its notices were not. `EmailReplySender.mayCarryAgentText` is now the one test for both: not armed and
  `reviewNowRequired` null, else the notice says only what happened.
- **A later pause's decision is mailed.** After a review was decided, a pause of a later turn of the conversation was
  routed back into the review's own path: an approved review re-asked its (existing) reply and a rejected one noted
  itself again, so the later decision never reached the sender, who had been told "you will get another message".
  `decidedAfter` (a `hitlDecision` on an output after the mail's step) sends such a resume down the general path,
  which for a reviewed mail mails a neutral notice. The approved reply is still asked first on every resume (once,
  by its step key).
- **A later pause's notice is no answer.** That general path cleared the mail's `awaiting_human` note once its notice
  was queued, which made a reviewed mail whose approved reply never went (throttled, say) an answered contact. It now
  clears it only when the notice carries the turn's own answer.
- **An approved reply is recovered.** The review's row was closed `DONE` / `awaiting_human`, outside every sweep, so an
  approval whose resume event was missed lost its reply. The row now carries `approvalState`
  `email_gate:awaiting_review` (set by the turn callback or the stranded sweep's rebuild); the observer settles it
  (`email_gate:review_settled`), and `EmailInboundSweeper.settleReviews` settles what the observer missed through
  `EmailReplySender.settleReview` — approved → the reply under the same key, rejected → `email_gate:reply_rejected`,
  still waiting → looked at again after `stranded-after`, the pause gone or the conversation gone → settled, nothing
  sent. New `approvalState` values only, read by the existing `findByApprovalState`: no schema change. A mail whose
  review waits is no contact for `firstContact`.
- **A silent turn is no contact.** A conversation-mode turn that ran to its end without a reply row (nothing to send,
  a held, refused or suppressed reply) closed its row with no note — an answered contact, so the sender's next mail
  skipped a `firstContact` review or approval. It is noted `no_reply` (`EmailApprovalNotes.NO_REPLY`, in
  `NOT_A_CONTACT`); `EmailReplySender.answered` asks for a pending or sent reply row.

### Third review round (2026-12-04)

CodeRabbit's review of the second round.

- **An approval is bound to the text approved.** A rerun of an approved step keeps its decision but renders the
  step's output again, and a delayed retry of the REPLY row re-read that output: text nobody reviewed could be sent.
  `Conversation.decideReplyReview` now records the approved text as `emailReplyText` for a plain approval too, and
  `EmailReplySender.reviewedReplyText` sends only that text; an approval without it sends nothing.
- **An edited first reply replaces what `CONVERSATION_START` said.** The draft joins every output since the previous
  mail (`EmailReplyThread.replyStart`, shared with `replyText`); the edit now clears the `output` of the earlier ones
  as well (`Conversation.replaceReplyOutputWithEdit`), so the model's history no longer keeps a commitment the
  approver removed. The resume's write is a full replace, so the rewritten step is persisted
  (`EmailReplyReviewPersistenceTest`). A worker of the base branch retrying such a reply rebuilds it from the outputs
  and so sends the edited text, not the removed one.
- **The review policy is read when the reply is queued.** `onTurnCompleted` used the settings the mail was polled
  under, so `always` saved while a turn ran under `never` let its reply go unreviewed. It reads the integration again
  and decides the policy and the recipient under that one read; a store that cannot be read throws, which leaves the
  row to the stranded sweep. A group synthesis is decided the same way; it has no sweep, so when the read fails its
  reply is not sent (metric outcome `settings_unreadable`, a WARN). A reply approved under the previous head of this
  branch has no recorded text and is not sent (its retry ends `SUPPRESSED`).
- **A second reply-review pause is recorded.** When an approved tool call led the turn to its review, nothing marked
  the row `email_gate:awaiting_review`, so a missed decision was never settled. `onPauseCommitted` and the resume of
  a turn whose review now waits record it, also over an earlier `email_gate:review_settled`.
- **Contact notes.** An approved reply whose row already exists still clears `awaiting_human` (a retry after a failed
  note update), reading the mail's row afresh; the turn callback writes no `awaiting_human` when the reply is already
  queued and looks again after its own write, so the order of the two writers does not matter
  (`EmailInboundProcessor.completionNote`). A GROUP target under reply review is noted
  `email_gate:reply_review_unsupported` by the processor itself, so a discussion that ends before the row closes keeps
  the note. The stranded sweep closes a conversation-mode turn with the notes its callback would have written
  (`turn_failed`, `awaiting_human`, `no_reply`; `recovered:done` only for a turn whose reply is pending or sent).
- `RestChannelIntegrationStore.validateReplyReviewTarget` is the GROUP check on its own, so its test proves `never`
  passes it.

### Not done

- No live run against the test mailbox yet (§13 asks for one before relying on it).
- Output guardrails do not screen an approver's edited reply.

**Rolling out:** older nodes do not know the review. Their reply sweep rebuilds a retryable reply from the conversation's ordinary
output, not the approved text, so upgrade every node before setting `emailControl.replyReview` to anything but `never`.

### After `main` took the approval gate (#1519)

- The branch now sits on `main`. A reply review is decided by the target whose gate the mail runs under (the conversation's
  own target on a continuation), the resume notice of a decision carries the decision's pause identity in its key (two
  independent pauses that read alike are two notices; one decision delivered twice is one), the stranded sweep clears the
  `awaiting_human` note of a mail whose approval landed while the sweep closed it, and a review row that fails on every
  attempt is postponed so it cannot fill the sweep batch. The operator prompt keeps a four-line pointer (revision 104).
- Review round: the operator prompt pointer is now one line (revision 107, after `main`'s 106), the reply-review hint
  names the product through `{{productName}}`, `EmailReplyReview.draftOf(IConversationMemory)` is `draftOfMemory`, and the
  stranded sweep's note no longer null-checks a field it has just dereferenced.
- Second review round: `internalDomains` entries with a numeric top-level label (an IP address no recipient matches) are
  refused (backend and Manager); `replyReview` reads every accepted spelling over REST (Jackson 3 creator); `firstContact`
  asks about the conversation's own agent target; a neutral resume notice no longer makes a mail an answered contact; a
  later pause's notice is mailed even when the same call recovers the earlier approved reply; a rejection is settled only
  once its note is on the row; a continuation is read only from the mail's own step when it is the last output; the sweep
  retires `REFUSED` review rows and postpones a review without restoring a note an approval cleared; the Manager commits a
  typed but not added domain on blur; the banner hint names the draft and the integration's recipient choice (11 locales).

- Reply review under `firstContact` fails closed: when the conversation's answering agent cannot be read, the mail is held for review. The skill asks for the full redacted draft (`pauseDetails.editableAnswer.draft`) before approving or editing past the 3,000-character preview, and the docs state the edit limit as max(`review.maxEditChars`, draft + 2,000), capped at 65,536.


## Reply review: review follow-ups (2026-12-11)

- `firstContact` review: a conversation whose agent has no target any more (removed after the thread began) is no longer judged by the routed agent's history; the mail is reviewed (`EmailInboundProcessor#agentTargetOf` returns null, the caller fails closed).
- A failed "was this mail answered" lookup after the reply was queued leaves the row submitted for the stranded sweep instead of closing it `no_reply`.
- Manager: `isInternalDomainPattern` enforces the backend's 253-character limit; Save is blocked while the internal-domain field holds an invalid pending domain.
