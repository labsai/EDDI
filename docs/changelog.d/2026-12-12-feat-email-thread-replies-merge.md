## Email thread replies: merged with the v3 mail features, review findings closed (2026-12-12)

**Repo:** EDDI · **Branch:** `feat/email-thread-replies` (PR #1524)

**What changed:**

- **Merged with main** (approval gate, held mail, reply review, S/MIME signing, late ledger indexes). The thread audience sits behind its own `replyAudience` setting; every path main added keeps its behaviour. `MailTransport.sendMail(..., List<String> envelopeRecipients)` is the one submission entry point, so a reply with copies is still S/MIME-signed (or held under `sign: required`); a transport that cannot sign still refuses more than one recipient. An unauthenticated mail released from review is anonymous and never a thread audience.
- **A copy needs every turn, not only every reply** (`EmailReplyAudience.readEveryReply(ledger, conversationId, currentMailId)`): a Cc is dropped when any other mail that ran a turn in the conversation was never sent to them, so a turn that produced no reply cannot leak into a later copied reply under the default `originalSenderOnly` mode.
- **The first attempt rechecks the audience** (`EmailReplySender.narrowedToCurrentAudience`): copies an administrator removed from `replyAllowedRecipients` between queueing and sending are dropped before the first submission, as a retry already did. Narrowing only; the row keeps its Message-ID.
- **Turn coverage counts only mails that ran a turn** (`turnMailIds` in all three stores: `TURN_SUBMITTED` or `DONE`): a mail refused after it named the conversation (input too large, restricted conversation) no longer makes every copied participant fail the continue-the-thread check.
- **GDPR:** the shared thread conversations are purged before the nested erasures (whose ledger step refuses while one exists), so one request is enough; a directory principal reaches the thread conversations of its verified directory address (`EmailLedgerGdprParticipant.ownedAddresses`); the export returns a reply text only when the output at the referenced step still carries the mail the reply answered, and keeps a delivered copy's reply after a permanent bounce of its To (`BOUNCED:` rows), never a row that was not sent.
- Operator revision 113 (the email section names `replyAudience: thread`).
- Tests: `EmailChannelPiecesTest` (purge order, directory principal, export), `EmailReplyAudienceTest` (`readEveryReplyCoversEveryTurn`), `EmailMessageLedgerContract` (`turnCoverageSkipsRefusedMail`), `EmailReplySenderTest`.
