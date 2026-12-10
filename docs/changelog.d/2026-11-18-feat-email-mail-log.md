## Email mail log, Message-ID lookup and daily owner digest (2026-11-18)

**Repo:** EDDI · **Branch:** `feat/email-mail-log`

Phase 2 of the email channel v2 plan: before EDDI starts ignoring mail it was not addressed in (Phase 3,
`actWhen: addressed`), an admin must be able to see why any mail was or was not acted on.

**What changed**

- `IEmailMessageLedger` gains `findByIntegration(integrationId, LedgerQuery)` — one integration's rows, newest first,
  keyset-paginated on `(createdAt desc, id desc)` with an opaque cursor — and `countInboundByOutcome(integrationId,
  since, until)`. Both twins: MongoDB (index `idx_email_ledger_integration_created`) and PostgreSQL (ids compared
  `COLLATE "C"` so ties order byte-wise as in MongoDB); the in-memory fake follows them. On PostgreSQL the new index
  is built **`CREATE INDEX CONCURRENTLY` in the background** (new `PostgresLateIndexes`, the procedure of
  `PostgresAuditStore`'s late indexes): a session advisory lock so replicas do not build it twice, an INVALID index
  from an interrupted build dropped and rebuilt, retries after 30 s, 2 min and 10 min, then a WARN and a retry on the
  next restart. Ledger writes never wait on it; until it exists the mail-log query scans. Schema initialisation runs
  only the DDL whose table or index is missing, so a second replica never queues a plain `CREATE INDEX IF NOT EXISTS`
  (which asks for a SHARE lock first) behind the concurrent build. New `EmailLedgerLogContract`, run by both ledger ITs and by
  `InMemoryEmailLedgerLogTest` (so the fake cannot drift), covers ordering, paging over equal timestamps, every
  filter, the literal reason prefix and the outcome counts.
- Signature marker rows (`lastError = signature_seen`, written by the replay guard of the open inbound hardening PR)
  are dedup records, not mails: the log hides them by default and the counts never include them.
- REST, beside the suppression endpoints and with the same check (edit access, 404 for a non-email channel):
  `GET /channelstore/channels/{id}/email-log` (filters `direction`, `kind`, `state`, `reason` prefix, `since`,
  `until`, `limit` (default 50, clamped to 1–200), `after` cursor; a bad value or cursor is a 400) and `POST …/email-log/lookup`
  (`{"messageId": …}` → the row(s) of that Message-ID, inbound first, or 404; POST keeps the id out of access logs).
- New common key `ownerDigest` (`off` default | `daily`): from 00:05 UTC the inbound sweep has
  `EmailOwnerNotifier.sendDigestIfDue` send the previous UTC day's inbound counts by outcome to `ownerNotifyAddresses`
  inside `eddi.mail.notify.allowed-recipient-domains`, once per day cluster-wide (`claimNotice`), counts only, nothing
  for a quiet day — and a day whose only inbound rows were refused as loops counts as quiet. The day is claimed before
  counting, so a count or relay failure after the claim loses that day's digest rather than risking two: a missing
  digest is not proof that no mail arrived. No new scheduler.
- `docs/email-integration.md`: "Troubleshooting: why didn't EDDI act on a mail?" with the reason table, both endpoints
  and the digest; `ownerDigest` in the keys table.
- Manager: a **Mail log** section on an email integration's page (`#mail-log`): filters by direction, state and
  reason category, "load more" on the cursor, and a "Look up Message-ID" box (`email-mail-log.tsx`,
  `use-email-log.ts`, `lib/api/email-log.ts`); a "Daily mail digest" select in the email settings. i18n in all 11
  locales, MSW handlers (`MOCK_EMAIL_LOG`), the two operations added to `openapi-operations.json` by hand in the
  generator's order (regenerating needs a backend built from this branch), tests in `email-mail-log.test.tsx`.
  A 403 from the log or the lookup (edit access withdrawn) is handled in the hooks: it records a per-channel denial
  in the query cache and drops every cached page of the log, also when the section is not mounted; rows and the
  lookup stay hidden until a successful read sent after the denial (Retry). The channel page opens a link without
  `?version` (the digest's) at the current version, with one lookup per visit and a retryable error instead of a
  silent fallback to version 1; the mail log follows the integration's current type (case-insensitive). While that
  lookup runs the form is not seeded: the placeholder version 1 query is disabled but still returns cached data, and
  seeding from it replaced an unsaved edit of the current version on a versionless link to the same channel.
- IMAP: a refused login names the host, the connection, the mechanisms EDDI offered (`PLAIN LOGIN` or `XOAUTH2`)
  and, when the server's reply carries one, its RFC 5530 response code (`[AUTHENTICATIONFAILED]`,
  `[AUTHORIZATIONFAILED]`, `[EXPIRED]`, `[PRIVACYREQUIRED]`, `[CONTACTADMIN]`, `[UNAVAILABLE]`) in the poll failure.
  The server's own text is not carried (review follow-up, CodeRabbit): the poller stores the message in the mailbox
  state and writes it to the warning log, truncation and log sanitizing do not remove a credential, and a reply to a
  failed login can echo what it was sent. Free text such as Gmail's "Application-specific password required" is
  therefore no longer shown; the server's reply stays only on the exception's cause, which neither sink reads.
  `ImapMailTransport.loginRefused` builds the message; `ImapMailTransportLoginTest` and `EmailMailboxPollerTest`
  check that a fake password in the reply reaches neither the state nor the log.
- Platform Operator: `GET /channelstore/channels/{id}/email-log` on the read allow-list and a "why didn't the
  platform answer my mail?" paragraph in the prompt (condensed to fit the prompt cost budget of #1481 when main was merged); revision 85. The `POST …/lookup` is deliberately not
  granted: it only reads, but the gate decides by method and `READ_ENDPOINTS` means GETs — the listing's filters
  find the same row.

- Review follow-up (CodeRabbit security review, retained concern): the mail log's `reason` is passed through
  `SecretRedactionFilter` in `RestChannelIntegrationStore.logView`. A send failure stores the provider's exception
  text, which can quote a credential (a token or key in a relay's answer), and the list and lookup show it to every editor of the
  channel rather than only to whoever reads the logs. `reasonCategory` is still read from the stored text.

**Design decisions**

- The Manager link is `/manage/channels/<id>#mail-log` (a section of the channel page, which has no tabs) rather than
  the plan's `?tab=mail-log`.
- Outcome keys: the state in lower case, `refused:<category>` for a refusal, `deferred:<category>` for a
  `RECEIVED` row that carries a reason.

### Merged with `main` after #1476, #1462/#1470 and #1514 (2026-12-03)

- `EmailChannelSettings` carries both this branch's `dailyOwnerDigest` and #1514's `emailControl`; `COMMON_KEYS`
  holds `ownerDigest` next to #1514's `smtpHost`/`smtpPort`/`fromName`. The owner-notice reasons keep #1514's S/MIME
  reasons and add `DIGEST` last. The channel REST interface, its implementation, `McpAdminTools`' description, the
  OpenAPI snapshot and `docs/email-integration.md` carry both the mail log and the S/MIME self-test.
- `PostgresEmailMessageLedger` creates only what is missing, as this branch already did for the table and its indexes:
  #1514's added `signed` column is added only when `pg_attribute` lacks it (`PostgresLateIndexes.hasColumn`), because
  `ALTER TABLE … ADD COLUMN IF NOT EXISTS` takes its lock before it reads `IF NOT EXISTS` and would queue behind
  another replica's late index build, with ledger writes queued behind it.
- The channel page opens a link without `?version` through `main`'s shared `useResolvedVersion` hook instead of this
  branch's own lookup (which rewrote the URL). The hook pins the version without navigating, so the owner digest's
  `#mail-log` hash stays. The mail-log section's lookup of the integration's latest version now waits until the page's
  own version is resolved, so a failed lookup reads no channel version. Two tests of the replaced lookup's visit rules
  (same-id bare link, Back during a pending lookup) were removed: `useResolvedVersion` defines those rules and has its
  own tests; the others now expect its `channel-version-error` state. The duplicate `getChannelCurrentVersion` both
  sides added is kept once.

### CodeRabbit round on ebdff9252d (2026-12-04)

- The mail log's `reason` filter takes a whole reason category only (`blocked`, `loop`, `SEND`: letters, digits and
  `_`), and a row matches when its reason is the category or starts with the category and `:`, the same rule as
  `reasonCategory`. Anything finer, `loop:own_address` included, is a 400. The rows show a reason redacted, but the
  old prefix filter selected on the stored text, so an editor could recover a credential quoted in a relay's error
  one guessed character at a time from whether a row came back. A category is shown unredacted in every row, so
  filtering by it reveals nothing the listing does not. `LedgerQuery.reasonPrefix` is now `reasonCategory`; MongoDB,
  PostgreSQL and the in-memory fake match the same way (`LedgerQuery.inCategory`). `EmailLedgerLogContract` shows that
  a probe into the hidden text matches nothing; the REST test shows that such a probe is refused before the ledger is
  read. The operator prompt says so (revision 86 kept, fingerprint and lineage refreshed).
- `EmailInboundProcessor` runs the loop guard before the temporary-authentication deferral. An automated mail that
  arrived during a DNS failure was recorded as `deferred:auth_temporary`, which the digest counts, so a digest that
  reached a polled mailbox could make the next day's digest send itself. It is now refused as `loop:*` at once; the
  guard reads only headers that can make it refuse, so it needs no final verdict. Ordinary mail with a temporary
  verdict is still deferred, and the delivery report of a bounce is still applied before the loop refusal.
- The inbound sweep reads the integration directory once and hands that list to both the poll-schedule check and the
  digest phase, which used to scan it a second time on every sweep; with no integration opted in, the digest phase
  reads nothing more. The digest is still sent synchronously, last in the tick, which the docs now say.
- `docs/email-integration.md` no longer says the PostgreSQL upgrade never blocks mail processing. A node of an earlier
  version runs `ALTER TABLE … ADD COLUMN IF NOT EXISTS` and `CREATE INDEX IF NOT EXISTS` unconditionally on first use;
  issued during the concurrent build, they wait for it and every ledger write queues behind them. The new rollout note
  says not to start earlier-version nodes while the build runs, to wait for a running build before a rollback, and how
  to tell that it has finished.
- The Message-ID lookup no longer returns signature marker rows. A lookup by a marker's own key
  (`dkim-signature:…`) returned the replay guard's dedup record, though the list hides those rows; it is now a 404.
  `docs/email-integration.md` and the sweeper's comment no longer say a slow digest run skips at most one sweep: the
  digests are mailed one integration and one owner after another, so the node skips every sweep that falls due while
  they are still going out, which can be several.
- The operator prompt's mail-log paragraph is down to the endpoint, the one failure mode an admin misreads (a
  `RECEIVED` row with a reason is deferred, not refused) and a pointer to the Troubleshooting section of
  `docs/email-integration.md`, which already holds the filters, the reason table and the no-row checks. With main's
  #1566 and #1567 the `read_write` prompt had grown past its 125,000-character budget (`operator-prompt-size.test.ts`).
- Merging main's #1498 (email sender lists): the channel page renders its form only for the draft seeded from the
  current `id@version` (this PR's draft identity), but a sender-list change moves the URL to the version it wrote
  before that version is seeded. The one exception is now that version, for the same channel, while it loads: Save
  stays blocked until it is adopted, so the old lists cannot be written back, and a failed load keeps the form with
  Save disabled instead of replacing it with the error page (#1498's test for this case). The operator revision moves
  to 92 and the prompt lineage covers revision 91 of both sides.
- CodeRabbit's review of `2fcb02b`: a reply's recipient could mail a forged delivery report whose `Status` field became
  part of the reply row's reason (`BOUNCED: <status>`), text the mail log now shows to channel editors and to the
  Platform Operator. `EmailReplySender` keeps only the leading RFC 3463 code (`5.1.1`) or `?`, for the ledger reason,
  the audit entry and the suppression reason alike. The mail-log GET stays on the operator's allow-list: the remaining
  free text in a reason is a failed send's relay answer (capped, credential-redacted), far less sender text than the
  email conversations the operator already reads, and the prompt now says a reason can quote a remote mail server and
  is data (revision 94 kept, fingerprint refreshed). The MSW mock's mail log filters `reason` by the whole
  category and normalises a looked-up Message-ID as the backend does (trimmed, bracketed).
- CodeRabbit's architecture finding on `dd5bd62`: on MongoDB the new mail-log index was created synchronously in the
  ledger's constructor, so mail processing waited for it and a slow or failed build could delay or prevent the ledger's
  start on an upgrading node. `MongoEmailMessageLedger` now builds its late indexes (`idx_email_ledger_thread`,
  `idx_email_ledger_integration_created`, the same pair as `PostgresEmailMessageLedger.LATE_INDEXES`) on a virtual
  thread, retried after 30 s, 2 min and 10 min, then logged as a WARN; the ledger is usable at once and the queries
  scan the integration's rows until the indexes exist. No other Mongo store builds indexes off the constructor, so
  this follows the PostgreSQL ledger's launcher-and-retry shape. `MongoEmailMessageLedgerIndexTest` shows that a
  hanging, failing or unlaunchable build leaves the constructor alone and that both indexes are still requested;
  `MongoEmailMessageLedgerIT` now runs the ledger contracts without the late indexes (as on a node whose build has not
  finished) and checks against a real MongoDB that the build creates both;
  `docs/email-integration.md` gains an "Upgrading on MongoDB" note with the `mongosh` statements to build them ahead.
- Merging main (Quarkus 4, #1489's vector-space grant among others): `tool-scopes.ts` keeps both sides' read grants,
  the prompt lineage is the union of both sides' hashes (through revision 95), and the operator revision moves to 96.
- CodeRabbit's review of `78ffbdac`, architecture (minor): a digest that had already read the settings mailed every
  owner it had read, even one an editor removed (or a digest switched off) while the ledger was counted or earlier
  owners were mailed. `EmailOwnerNotifier.sendDigestIfDue` now takes a re-read of the current settings and checks it
  before each owner's send; the sweeper passes a fresh `EmailIntegrationDirectory.find`. An owner no longer listed or
  allowed, a digest switched off, a deleted integration or a failed re-read is not mailed (`EmailOwnerDigestTest`:
  `ownerRemovedDuringTheDigest`, `digestStoppedDuringTheDigest`, `sweepPassesAFreshReRead`).
- Same review, architecture (trivial): classifying loops before the temporary-verdict deferral also let an unsigned
  delivery report change a reply's state and suppress its recipient during the deferral window. A report about a reply
  this integration sent (`EmailReplySender.namesSentReply`, read-only) is deferred again under a temporary verdict, loop
  or not, as before this PR; any other automated mail, a digest's bounce included, is still refused as a loop at once,
  so a deferred row can never be a digest's own echo (`EmailConversationModeTest`: `temporaryVerdictDefersReports`,
  `temporaryVerdictRefusesUnrelatedReports`). A report whose application throws still settles its row, unchanged
  from main.
- CodeRabbit's architecture finding on `04c3ec8`: `IF NOT EXISTS` skips an index an interrupted concurrent build left
  invalid, so the PostgreSQL prebuild statements were no recovery procedure. `docs/email-integration.md` now has the
  operator check `indisvalid` for both indexes on the ledger table itself and, once no build is in
  progress, drop and re-run an invalid one.
- Merging main again (Microsoft Teams channel, #1588, and the email origin taint, #1499, among others): both sides' `en`..`zh`
  locale blocks (`emailLog`, `teamsChannel`) and `channel-detail.tsx` lines are kept, the prompt lineage is the union of both
  sides' hashes, and the operator revision moves to 99.
