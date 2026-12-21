## 🐛 fix(email): pause notices name no tool; mailbox-grant writes guarded; stale "not in this version" text (2026-12-19)

**Repo:** EDDI (`fix/email-release-findings`)

Findings of the pre-release live test of the email channel (rt681, area `email`: F1, F2, L1–L4).

### What changed and why

- **F1 — the in-thread pause notice named the gated tool.** A tool pause writes two texts that name it: the pending
  message ("I need your approval before I can run calculate…", stored as the paused step's output, so part of
  "the output so far") and the approver-facing pause reason ("Tool call requires approval: calculate"). The email
  notice copied both to the outside sender, although [hitl.md](../hitl.md#email-conversations) and
  [email-integration.md](../email-integration.md#approvals-in-the-thread) promise it never carries the tool. Since the
  email approval gate (`approvalPolicy: actions`, the Manager's preselection) puts every tool call of a mail turn on
  that path, every gated mail turn leaked the agent's tool names. The notice now drops the pending placeholder
  (default, a previous build's default, or a configured `pendingMessage`) and carries a tool pause's reason only when
  the agent designer wrote it without `{toolNames}`. The resume notice gets the same treatment: an approval whose continuation pauses again on another tool call used to mail that new pause's pending message (and so the next tool's name) as "the continuation". The placeholders are recognised from the **stored** batch (the conversation read's names-only projection drops its effective config), with the agent's own `toolApprovals` for a batch persisted without one; a placeholder that still cannot be recognised drops the paused step's text whole. The model's own narration in the gated message (`interimText`, e.g. "I'll call refund_order for order 4711") is left out too: a tool-pause notice holds only what the turn wrote before the gated message, the fixed sentence, and a designer reason without `{toolNames}`. New `EmailPauseNotice`; `Conversation.resolvePendingMessage` /
  `pendingPlaceholderCandidates` gained static forms over the batch so a stored conversation's placeholder is
  recognised exactly, not by pattern. Rule pauses and the email gate's own wait keep their reasons. Slack, Teams and
  the chat clients are unchanged: their notice goes to the conversation's own user, and their docs promise
  "pause-reason-only", not "no tool name".
- **F2 — `EscalationGuard` did not cover `/connections/{name}/mailbox-grants/**`.** A mail-tainted request with an
  admin credential could unlink a dedicated mailbox (204) or start a link flow (200). Added to `GUARDED_PATHS`
  (writes only; the GET list stays readable), so both answer 403 `EMAIL_ORIGIN` like `/authorize` and `/grant`.
- **L1** — the save refusal for `emailControl.onRefused.notAddressed: "review"` said addressing "needs email channel
  v2 phase 3, which this version does not have"; addressing ships (`actWhen: addressed`). The refusal stays (holding
  `not_addressed` mail is not implemented: nothing in the inbound processor reads the setting), with a true reason.
  Stale sentences in email-integration.md fixed: the `notAddressed` row, the held-mail "Not in this version" note (the
  mail log's `state=HELD` filter and the digest's `held` count exist), the "Keeping an email agent in bounds" item on
  sender roles, the role `approvalPolicy` row, and the troubleshooting row for `unsigned_message_id` /
  `replayed_signature` marked "coming".
- **L2** — an unknown `targets[].approvalPolicy` answered "The request body could not be read as JSON.": the enum's
  creator throws, which Jackson wraps in a `ValueInstantiationException` neither body describer handled. Both
  (`JsonBodyErrors`, `Jackson3BodyErrors`) now answer `Cannot read the request body at targets[0].approvalPolicy:
  expected one of ["none", "actions", "firstContact", "everyTurn"].` — for enums only, never echoing the creator's
  text. `StrictConfigurationParser.expected` renders an enum with a `@JsonValue` in that spelling, so
  `emailControl.smime.sign` now lists `[true, "required", false]` instead of `[FALSE, REQUIRED, TRUE]`. "…, but The
  signing certificate…" is lower-cased.
- **F1 follow-up — a failed read no longer suppresses a continuation.** On a RESUME retry that pauses again, `EmailReplySender.senderOutputs` fell back to text without the paused step when the stored conversation could not be read; the rebuilt text then differed from the queued row and the retry marked it `SUPPRESSED` for good. The retry now reads strictly: a failed read throws and the row stays retryable (test `resumeRetryStoreFailure`); the same holds for the agent-version read that recognises a custom pending message (`resumeRetryAgentStoreFailure`). The unrecognised-pending-message sentence in email-integration.md now says only the paused step's output is left out.
- **L3** — the self-test's rate-limit slot rows (`kind SELF_TEST`, `sourceRef slot`) showed in the mail log as if they
  were mail. They are now bookkeeping like the signature markers (`IEmailMessageLedger.isBookkeeping`): left out of the
  listing (both stores, in the query, so pages stay full) and of the Message-ID lookup. `SELF_TEST` is documented as a
  `kind` filter value (email-integration.md and the REST operation description).
- **L4** — the held-mail owner notice says "1 is waiting", not "1 are waiting".

### Design decisions

- A designer `pauseReason` containing `{toolNames}` is treated as approver-facing and not mailed: the docs' promise is
  "never the tool", and such a template exists to name it. A designer reason without the placeholder is sent as written.
- A legacy pending batch without its effective config sends no reason (fail closed).

**Files:** [`EmailPauseNotice.java`](../../src/main/java/ai/labs/eddi/integrations/email/reply/EmailPauseNotice.java),
[`EmailReplySender.java`](../../src/main/java/ai/labs/eddi/integrations/email/reply/EmailReplySender.java),
[`Conversation.java`](../../src/main/java/ai/labs/eddi/engine/runtime/internal/Conversation.java),
[`EscalationGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/EscalationGuard.java),
[`EmailChannelSettings.java`](../../src/main/java/ai/labs/eddi/configs/channels/model/EmailChannelSettings.java),
[`JsonBodyErrors.java`](../../src/main/java/ai/labs/eddi/engine/exception/JsonBodyErrors.java),
[`Jackson3BodyErrors.java`](../../src/main/java/ai/labs/eddi/engine/exception/Jackson3BodyErrors.java),
[`StrictConfigurationParser.java`](../../src/main/java/ai/labs/eddi/configs/rest/StrictConfigurationParser.java),
[`IEmailMessageLedger.java`](../../src/main/java/ai/labs/eddi/integrations/email/ledger/IEmailMessageLedger.java),
[`EmailOwnerNotifier.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailOwnerNotifier.java),
[`email-integration.md`](../email-integration.md), [`hitl.md`](../hitl.md).

- **A pause notice built across two reads fails closed.** When the stored conversation's current pause is not the one the conversation read shows (a reviewer approved it and the turn reached the next pause in between), the paused step's text is left out instead of being filtered with the other pause's batch. A test covers it.

## Email: pause notices after a second gated call, and contact classification (2026-12-21)

**Repo:** EDDI (`fix/email-release-findings`)

- A later tool pause of the same turn mails none of the paused step's text (`EmailPauseNotice.withoutPauseText`,
  `PendingToolCallBatch.pauseCountThisTurn`): an earlier gated call's narration stays on the step after its approval.
- An approved resume makes the mail an answered contact (`firstContact`) only when the notice that was queued carries
  the agent's text, not when a second read of the pause would have found some.
- A batch persisted without its effective config shows the agent version's own `toolApprovals.pauseReason` again, only
  when the stored reason is exactly that text.

