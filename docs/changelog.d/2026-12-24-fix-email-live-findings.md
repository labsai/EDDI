## fix(email): old mail-made team schedules are gated, edits need no USE they do not use, and uncertain sends say so (2026-12-24)

**Repo:** EDDI (`fix/email-live-findings`), findings of a live run of `main` on MongoDB and PostgreSQL

### What changed

- **Team cadences a mail added before cadences carried an approval gate** ran their members' tools without
  approval. This covers builds of `main` that recorded the mail; 6.7.1 and earlier do not, so the guide's manual steps
  still apply to their cadences. The next run now gets the fail-closed gate, and so does a discussion such a cadence started,
  when it is resumed or continued. An explicit `none` on the cadence stays `none`.
- **An editor without USE on the mail connection can edit the integration again.** The save asked for USE
  on every edit before the check that knows what changed. Only that check remains: a new connection,
  mailbox, address, host, folder, processed action, canary or mode, send-out switched on or widened, and
  another agent or role that may send out, still needs USE, with the same answer.
- **`firstContact` does not ask twice.** A second mail that arrives while the sender's approved first mail
  is still being answered waits for it, up to 15 minutes. After that, or when the first one is not
  approved, it is held as before.
- **Send-out reports an uncertain outcome.** After a broken or timed-out connection the agent was told the
  mail "was not sent". It is now `UNKNOWN`, also when the same call is asked about again.
- **Replies honour `Retry-After`** from Microsoft Graph when it is longer than the backoff, up to an hour.
- **A long-running Graph mailbox cannot go silent at Microsoft's 5,000-message cap.** The delta is renewed after
  2,500 listed messages, once 1,000 of them are new or a day has passed (an hour when 5,000 came at once): mail that could not be moved is listed again. The cap's exact meaning is undocumented and was not tested against a real tenant.
- **S/MIME:** a save warns `email.smime-no-certificate` only when `sign: true` was set explicitly.
- **Widening send-out by sender (review):** a new sender, domain or wildcard in a send-out role, a sender moved into
  one, an earlier role removed or reordered, and a sender list, `allowedSenders` or role `targets`/`tools` change that
  lets another sender ask for a send now need USE (`SendOutReach`). Where not-allowlisted mail is held for review, the
  allowlist counts for nothing here, since a reviewer can release anyone.
- **Graph cursor (review):** the new counters travel inside the `settled` field, so a worker from before them reads the
  cursor and continues its link instead of starting a new delta from a day back.
- **Old mail after a long pause (review):** a delta listed from its start reaches back only as far as the ledger
  remembers when its start is older than `eddi.email.ledger-retention`. Older mail is left in the folder, with a WARN, also when a
  delta that had caught up is renewed after such a pause.
- **A retry that would come after its ledger row expires is a failure now (review)**, recorded and reported to the owners.
  With a short `eddi.email.ledger-retention` a throttled reply could disappear without a word.
- **First contact (review):** one earlier mail whose conversation cannot be read no longer hides an approved one that runs.
- **Retry-After (review)** counts from the failure, not from the start of the attempt.
- **Known limit:** a build of `main` with send-out but without `UNKNOWN` reads such a send as not sent and drops the
  reply correlation. No release has send-out; the guide says to upgrade every node.
- **Log text:** a restarted Graph delta is no longer explained with IMAP's UIDVALIDITY.

### Design decisions

- The discussion rule is a 10→11 schema migration limited to discussions of a team cadence: mail to a GROUP
  target and delegations have no gate by design. No release has written such documents. One already saved
  again by a build in between cannot be recognised; the guide says to close it.
- With the lost-gate refusal (#1796), a discussion without a gate claims version 11 instead of 10: 10 now means that this
  migration is still due. A gated one still claims 12. Builds of `main` at version 10 therefore refuse to resume an
  ungated discussion this version saved. No release is at version 10; 6.3.0 to 6.7.1 refused these already.
- Builds of `main` with #1796 stored a mail cadence's discussion at version 10 also when it has no gate on purpose. It
  cannot be told from an older one and is gated when it goes on.
