## fix(email): old mail-made team schedules are gated, edits need no USE they do not use, and uncertain sends say so (2026-12-24)

**Repo:** EDDI (`fix/email-live-findings`), findings of a live run of `main` on MongoDB and PostgreSQL

### What changed

- **Team cadences a mail added before cadences carried an approval gate** ran their members' tools without
  approval. Their next run now gets the fail-closed gate, and so does a discussion such a cadence started,
  when it is resumed or continued. An explicit `none` stays `none`.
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
- **Log text:** a restarted Graph delta is no longer explained with IMAP's UIDVALIDITY.

### Design decisions

- The discussion rule is a 10→11 schema migration limited to discussions of a team cadence: mail to a GROUP
  target and delegations have no gate by design. No release has written such documents. One already saved
  again by a build in between cannot be recognised; the guide says to close it.
