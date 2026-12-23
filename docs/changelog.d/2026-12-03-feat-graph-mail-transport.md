## ✨ feat(email): Microsoft Graph mail transport and a shared GraphClient (2026-12-03)

**Repo:** EDDI (`feat/graph-mail-transport`) — row 4 of the Discord / Teams / Microsoft 365 integrations plan (§7.1, §10),
the email plan's Phase 4.

### What changed and why

The shared `GraphClient` it builds on is its own commit, with its own entry ("a shared Microsoft Graph client").

**`GraphMailTransport`** (`transport: graph`, [`integrations/email/transport`](../../src/main/java/ai/labs/eddi/integrations/email/transport/GraphMailTransport.java)):

- **Inbound** is message delta on the folder with `changeType=created`; `startCursor` begins at
  `receivedDateTime ge <now>` because message delta has no "latest" token. `@removed` entries are dropped; an item
  listed again is deduplicated by the ledger. **Every request** sends `Prefer: IdType="ImmutableId"`.
- **Cursor** (`GraphCursor`, `g1|mailbox|folderId|floor|settled|link`): bound to the mailbox and folder id, so a
  cursor of another mailbox, folder or transport is never continued (`cursorReset`). Delta gives one link per page;
  entries inside a page settle at *that page's* link plus short keys (12-byte SHA-256 prefixes) of every message of
  the page settled so far, the last entry of a page at the next link. A poll stopped inside a page (the 50-per-poll
  cap, a budget) lists the page again and skips exactly the settled messages — not a position, so a page Graph returns
  in another order or with another message loses nothing (the local review caught that an "after this id" position
  could drop mail) — instead of replaying the page — replaying a whole page instead could stall a mailbox whose page holds more mail than one poll
  processes, since ledger duplicates count toward the cap (reasoned from the poller, not tested end to end). `410` / `resyncRequired` restarts the chain from the floor with `cursorReset`.
- **Raw MIME** from `GET /messages/{id}/$value`, capped by `maxMessageBytes`.
- **Processed marker:** `move:<folder>` only (save-time rule; the folder is resolved by well-known name or display-name
  path and created if missing). Never delete, never mark read, never flag.
- **`findByMessageId`:** `$filter=internetMessageId eq '…'` (quotes doubled) in the polled and the move folder, then an
  exact comparison.
- **Outbound:** MIME `sendMail`, base64 as `text/plain`, at most 4 MB. Because Graph delivers to the MIME headers, the
  rendered reply must name exactly its one recipient in To/Cc/Bcc, or it is refused permanently before sending.
- **`MailTransports`** routes the poller and the reply sender by `settings.transport()` (missing = `imap`); their
  `@Inject` constructors take it instead of `ImapMailTransport`, test constructors unchanged.

**Settings and save time** ([`EmailChannelSettings`](../../src/main/java/ai/labs/eddi/configs/channels/model/EmailChannelSettings.java),
[`EmailChannelSupport`](../../src/main/java/ai/labs/eddi/integrations/email/EmailChannelSupport.java)): `transport` is `imap` or
`graph`; Graph refuses `host`, `port`, `smtpHost`, `smtpPort` and requires `move:`; new Graph-only keys `mailbox` (UPN or
object id, default `address`) and `canaryMailbox`. Saving a Graph integration checks the connection with
`requireServiceTarget` against the Graph origin and reads the configured folder (refused with the reason). After the
save, the canary is read: `403` is the good outcome; success warns `email.graph-canary-readable`, a `404` or failure
`email.graph-canary-unchecked`, no canary `email.graph-no-canary`.

**Manager:** a transport select, Mailbox and Canary fields for Graph, the flag option and SMTP fields hidden for
Graph, the new problems and warning codes, in all 11 locales. **Operator:** the prompt describes `transport: graph`
(it said `"imap" (fixed)`), revision bumped. **Docs:** [`email-providers.md` → Microsoft 365 over Graph](../email-providers.md#microsoft-365-over-graph)
(RBAC for Applications setup, the canary, behaviour, the unverified list), the key table in
[`email-integration.md`](../email-integration.md#every-key), [`configuration-reference.md`](../configuration-reference.md) and
[`metrics.md`](../metrics.md). [`microsoft-365.md`](../microsoft-365.md) lists the mailbox over Graph as available.

### Local review

A subagent review of the commits found and this branch fixed: mailbox uniqueness compared `address` only, so two Graph
integrations with one `mailbox` (or a Graph `mailbox` equal to an IMAP integration's `address`) would both poll it —
now every polled mailbox of both transports is compared; the "after this id" page position (above); a folder path
starting at a well-known folder (`Inbox/Support`) now resolves on a non-English mailbox; `$value` is requested with
`Accept: */*` instead of `application/json`. Documented rather than changed: a `mailbox` that is not the `address`
needs send-as or every reply fails with 403; a timed-out `sendMail` can deliver twice; `THROTTLED` maps to a poll
failure with the poller's own back-off, not Graph's `Retry-After`.

### Docs re-check and second review (2026-12-07)

The code was checked against the Microsoft Learn pages current on 2026-12-07 (dates and URLs in
[`email-providers.md` → Sources](../email-providers.md#sources), M9-M19): everything is Graph v1.0; message delta,
`changeType`, the `receivedDateTime` filter, `$select`, `odata.maxpagesize` and `Prefer: IdType="ImmutableId"` are as
used; client credentials with `https://graph.microsoft.com/.default`; RBAC for Applications still replaces
Application Access Policies, still forms a union with Entra consent and still takes 30 minutes to 2 hours. Newly
documented since the first check: a delta reset is `410 Gone`, an expired token "a 40X-series error" with a code such
as `syncStateNotFound` — both handled. Not confirmed by the pages: a 4 MB limit on MIME `sendMail` (EDDI keeps its cap;
replies are plain text). Docs now name the national-cloud hosts, the end-December-2026 default-off of Basic SMTP AUTH
and the EWS shutdown (1 April 2027), which EDDI does not use. Outside this branch: the certificate-credentials page now
shows `alg: PS256` (and `x5t#S256`, which EDDI sends); EDDI's connections sign client assertions RS256, which another
Microsoft page's sample still uses — reported to the coordinator, not changed here.

A second, independent subagent review found no lost mail, wrong recipient or token leak. Fixed: a policy refusal on
`sendMail` (also how `OutboundHttp` reports a host that does not resolve) is retried, not permanent; a listed message
deleted before its `$value` fetch is a new `MailboxException.Category.GONE`, settled by the processor as `gone`
(`eddi_email_inbound_total{outcome="gone"}`) instead of deferred, which could hold the delta page forever; a cursor of
another mailbox no longer passes its floor on; a `400` counts as a stale link only on the listing's first request (the
stored link), not on a link Graph returned moments before; a delta link too long to store fails with a reason; a test
name that did not match its body; GraphClient's Javadoc on throttling. Refuted: "save needs Graph to answer" — the
live read is the plan's save-time check (an IMAP save resolves its hosts the same way), and it is what turns a wrong
RBAC scope into a refusal the author sees.

### Merged with `main` (2026-12-07)

`main` had moved 81 commits, among them the email channel v2/v3 work: S/MIME signing (`sendMail` reporting whether it
signed, `sendSelfTest`), addressing (`actWhen`, `aliases`), per-target senders, `MAILBOX`-bound Google Workspace
connections, and a condensed operator prompt with a cost budget. Resolved so that both stand: `MailTransports` forwards
`sendMail` and `sendSelfTest` (their defaults would call `send` and lose the signed flag); `GraphMailTransport.sendMail`
signs as the IMAP transport does and is held under `sign: required` without a signer; because a signing connection is
bound to an SMTP relay's origin, a Graph integration that names one is refused at save with that reason (not told to
set `smtpHost`), and the self-test, which sends through a relay, refuses a Graph integration the same way;
`validateSmtp` takes the transport, so a Graph conversation needs no relay while `fromName` still applies. The operator
prompt keeps `main`'s condensed text plus a short Graph paragraph (symptoms, causes, the docs page); revision 94. The
Full Metrics dashboard's Graph panels were renumbered (485, 486: `main` had taken 469 and 470) and placed below
`main`'s new A2A panel; the split copies follow `main`'s new `indent=0` format.

### Merged with `main` again (2026-12-18)

`main` had moved 89 commits, among them the email channel's thread audience (`replyAudience: thread`: a reply goes
to its envelope — the sender, then allowed `Cc` recipients), an `INCOMPLETE` mailbox category, password-login
uniqueness, a three-part Kubernetes dashboard split and a Teams prompt paragraph. Resolved so that both stand: the
router now forwards the envelope (list) forms of `send` and `sendMail` too — their defaults allow one recipient and
cannot sign, so every thread reply, IMAP's included, would have been refused through the router; the Graph transport
sends to an envelope and checks that the MIME's `To`, `Cc` and `Bcc` name exactly its addresses, each once (Graph
delivers to the MIME headers); `GONE` sits beside `INCOMPLETE`; mailbox uniqueness keeps both the Graph mailbox set and
`main`'s same-login check; the Manager's Sending section hides the relay and S/MIME for Graph. Mail uses
app-only calls, which resolve as the channel integration (outside agent grants, #1179).

### Merged with `main` a third time (2026-12-23)

`main` had moved 47 commits and brought its own copy of the Graph client with the SharePoint source (#1716), the
send-out service (#1710), connection USE checks for email integrations, and per-PR operator revision notes.

- **Graph client**: `main`'s version is kept whole; this branch no longer changes it, and its Graph metrics,
  dashboard panels and settings are already on `main`.
- **Send-out works over Graph.** `EmailSendOutService` held the IMAP transport directly, so every approved send of a
  Graph integration would have failed for want of an `smtpHost`. It now goes through `MailTransports`. Graph delivers to
  the addresses the headers name, so the mail and the requester's `Cc` copy are **one** submission there (both go out or
  neither does); over SMTP they stay two envelopes, and a failed copy does not undo the send.
- **Held-mail preview over Graph.** `EmailHeldMailReview` held the IMAP transport directly too, so every preview of a Graph
  integration answered 503; it now goes through `MailTransports`.
- **USE on the connection covers the mailbox.** An edit that keeps a stored connection needs no USE on it. "Keeps" was
  decided by the IMAP and SMTP origins, which are the same for any two Graph integrations, so an editor without USE could
  have pointed the connection's app at another mailbox. For Graph it now means the same mailbox and `address`, no new
  `canaryMailbox`, and replies not switched on (that starts sending as the mailbox); a refused connection is reported before anything is read with it.
- **Manager**: switching to Graph drops the S/MIME settings, which the Graph form hides and the backend refuses. Left over,
  they blocked the save with "set an SMTP host", a field that form does not have. The SMTP self-test panel is hidden for
  a Graph integration.
- **Held group replies** are bound to the transport they were composed for; for Graph that now includes the mailbox, not
  only the address.
- **Operator**: `main` used up the prompt's size budget, so the Graph paragraph is now a pointer to `email-providers`,
  which already explains the symptoms; two repeats of `main`'s "email-integration" pointer were
  shortened and one dropped to fit (about 7 characters of the budget are left). The change is a revision note and a prompt-lineage fragment instead of a number.

### Held mail over Graph (2026-12-18)

`main`'s held-mail review first reached a Graph session only through the `MailboxSession` defaults: held mail went to
the processed folder, and the release lookup ignored the approved hash when choosing among mails with one Message-ID
(fail-closed — the release compares the hash itself — but a release could be refused). `GraphMailTransport` now
overrides both. `markHeld` moves held mail to `EmailChannelSettings.heldFolder()` (`move:EDDI Processed` → `EDDI/Held`),
created if missing and cached per session like the processed folder. `findByMessageId` (both forms) reads the mail by
its immutable Graph id when the ledger's `graph:<id>` source ref names one: it reads the message's
`internetMessageId` and `receivedDateTime` first (the property the search compares, and the time the authenticator
reads) and fetches the MIME only when that is the Message-ID asked for; a hashed source ref is never fetched as an id,
and an id Graph refuses (`404`, `400`) falls back to the search, any other failure fails the lookup. An oversized copy
never hides an in-limit one and is reported only when nothing else matched. The search covers the polled, processed and Held folder, stops once the copy
asked for is in hand, fetches at most 8 exact matches (as IMAP) and reports `INCOMPLETE` rather than "absent" when that
budget ran out; among copies it takes the one hashing as the held mail (`FoundMessage.choose`), so two mails with one
Message-ID are not confused. Tests in `GraphMailTransportTest.HeldMail`, mutation-checked.
`docs/email-providers.md` describes it and adds G6 (whether `$value` returns the same bytes after the move — if not,
every release is refused on the hash); its reply bullet now names the exact envelope instead of one recipient.

### Known flaky test (not this branch's)

`ui/manager/src/components/channels/__tests__/email-self-test.test.tsx` › "keeps asking after the expiry time passed,
so the server's last word ends the wait" (`main`'s test, unchanged here) fails when the machine is loaded — during
parallel Maven or mutation runs, in every multi-file vitest run of that session — and passed alone 5 of 5 times on an
idle machine. Left as it is.

### Not verified (no Exchange Online tenant was available)

Designed defensively and covered by unit tests over response shapes written from the Microsoft Learn pages, **not**
recordings of a real tenant:

1. **DKIM over `$value`.** Exchange generates MIME on request; whether the bytes still verify is unknown. If they do
   not, every sender is `unauthenticated` and the channel processes nothing in conversation mode.
2. **Delta ordering and completeness** with `changeType=created` and a `receivedDateTime` filter (order is not
   guaranteed; a filtered delta returns at most 5,000 messages). The floor never advances, so if that cap applies to the
   whole delta chain rather than one sync round, a mailbox would go silent after 5,000 mails. A live run must settle
   it; the fix would be to restart the chain from a later floor.
3. **The expired-token signal.** No status or code is documented; 410, the resync codes and a `400` on a stored link
   (never on the initial request) restart the chain, so a link Graph stopped accepting cannot fail every poll forever.
4. **`findByMessageId`** on a moved message (`internetMessageId` filter).
5. **Message-ID / In-Reply-To / References preservation and recipient semantics** of MIME `sendMail`. A send-out
   recipient's answer is matched by the Message-ID EDDI sent, so it too depends on this.
6. Whether the `$select` on a delta request is honoured together with `changeType` and `$filter`.
7. **Whether `$value` is stable across a move** to the Held folder: a release compares its hash with the one taken when
   the mail was held.

### Next

A live run against a Microsoft 365 test mailbox settles 1–7 before the transport is called verified. Graph change
notifications and the Outlook-3 send tools stay out of scope (plan §16).
