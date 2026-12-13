## Email thread replies: retry reuse, fallback-key participant check, first-send copies (2026-12-13)

**Repo:** EDDI · **Branch:** `feat/email-thread-replies` (PR #1524)

**What changed:**

- **A retried first thread mail reuses its conversation** (`EmailInboundProcessor.mayRunRecorded`): a RECEIVED row that names a conversation no other mail has run a turn in started it, so its sender may run there again; `CONVERSATION_START` no longer runs twice. A conversation that already ran another mail's turn still needs the participant check.
- **The sender-specific fallback key gets the participant check** too: a sender who was not sent every reply covering the conversation's turns does not run in it; the mail waits (`thread_participant_check`).
- **`anyAuthenticatedParticipant` with no reply sent yet** no longer admits the first sender without checking turn coverage: an unanswered first turn forks, as the docs already said.
- **The first reply send** stops when the sweep took over its claim, and leaves out every copy whose durable role is `BOUNCED`.
- Export test fixture inserts the mail the reply answers and injects the bounce at the parent-row lookup (with a no-bounce control); the docs name the exceptions to passive-Cc filtering.

**Open:** erasure (`EmailLedgerGdprParticipant.erase`) checks for thread conversations and then deletes by address in two separate store calls; a thread mail stored in between loses its ledger link. Closing it needs a conditional delete or an erasure fence shared with the inbound path in both ledger stores.
