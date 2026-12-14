## Client turn context: no forged replies, no `inputFiles`, a size limit (2026-11-30)

**Repo:** EDDI · **Branch:** `fix/client-turn-context-safety`

A review of `main` at `5d84eafb60` reproduced three defects on running instances, all in
the `context` a chat client sends with a turn or a start (`POST /agents/{conversationId}`,
start, streaming, managed conversations — role `eddi-user`, or anyone with auth off).

- **`inputFiles` reached the model with no URL check.** `ConversationLogGenerator` turned
  the legacy key's URLs into content parts and `ConversationHistoryBuilder` into
  langchain4j image/PDF/audio/video parts; with Ollama the EDDI JVM fetched a client-chosen
  `http://127.0.0.1:…` URL (closed ports, `file:` URLs and missing ones each failed
  differently). An empty `inputFiles` array made `GET /agents/{id}/log` answer 500.
  Now: `RestAgentEngine.requireTypedContext` refuses the key with `400 INVALID_CONTEXT`
  naming `attachment_<n>`; `ConversationLogGenerator.legacyInputFiles` reads stored ones
  without trusting their shape (empty list, null/unknown type, non-string values, non-http(s)
  URLs are skipped, never thrown on); the model-facing build leaves them out entirely
  (`generate(…, includeInputFiles=false)`), and `ConversationHistoryBuilder.convertMessage`
  passes only text contents on. `inputFileCount` is gone (nothing is ahead of the text any
  more). The attachment pipeline's image-URL fast path, which handed the URL to the model
  client unchecked, now runs `validateUrl` like the download path (`AttachmentForwarder`,
  with an injectable resolver so its tests need no DNS).
- **A client could write the agent's reply.** An `output*` context entry of type `object` is
  stored by `OutputGenerationTask` as the agent's output, so the log showed the client's text
  as the agent's message. `ClientContextGuard` now drops that shape at the same entry points
  as the reserved keys; `OutputGenerationTask` decides with the same predicate,
  `ClientContextGuard.isContextReply`. String-typed `output*` entries stay (template
  variables). The only engine writer is an httpcall's `postResponse` (`PrePostUtils`, straight
  into the step), which never passes the guard; no group, HITL, schedule or integration path
  sends `output*` context. Operators can permit it again with
  `permitted-reserved-keys=output`.
- **Context had no size limit.** `ClientContextGuard.requireWithinLimits` caps an entry at
  `eddi.conversation.client-context.max-entry-chars` (200,000) and all entries at
  `max-total-chars` (500,000), counted iteratively with an early stop; refused with the
  `InputTooLargeException` → `413 input_too_large` a long input gets, on start, turn and
  streaming turn (before the stream opens). The inline base64 `data` of `attachment_*`
  entries is not counted. Internal callers (group transcripts, mail, webhooks) are not
  limited: the check is at the REST boundary, not in `ConversationService`.
- **Stored three times → twice.** The copies were the step datum's `result`, its one-element
  `possibleResults` from the two-argument `Data` constructor (read by nothing for context),
  and the turn output's `context` map (the copy clients read and the log uses).
  `Conversation.createContextData` no longer writes `possibleResults`. Stored documents with
  the old shape load unchanged.

Tests: `ClientContextGuardTurnContextTest`, `RestAgentEngineTurnContextTest`,
`ConversationContextStorageTest` (new), plus `ConversationLogGeneratorTest`,
`ConversationHistoryBuilderTest` and `AttachmentForwarderTest`. Each fix was mutation-checked
(reverting it fails its tests).

Docs: [security.md → Client turn context](../security.md#client-turn-context),
[passing-context-information.md](../passing-context-information.md#the-agents-reply-is-not-context),
[attachments-guide.md](../attachments-guide.md#inputfiles-is-not-accepted),
[configuration-reference.md](../configuration-reference.md), [rest-api-reference.md](../rest-api-reference.md).

**Follow-up after a live replay on MongoDB (2026-12-01).** The replay confirmed the three
defects fixed on turn, start, stream and the managed endpoint, and found:

- `POST /agents/managed/{intent}/{userId}` answered oversized context with an opaque
  text/plain `500` and an ERROR log: `RestAgentManagement.sayWithinContext` sent the
  engine's `InputTooLargeException` to its generic branch. It now answers the same
  `413 input_too_large` body as a direct turn, and passes an `INVALID_CONTEXT` `400` on
  with its JSON body instead of rewriting it as text.
- Many small entries still lost a turn within the character limits: 120,000 empty entries
  (432,012 characters, 4.3 MB body) answered `200` and the turn was never stored
  (`BsonMaximumSizeExceededException`), because every entry is a datum of its own.
  New `eddi.conversation.client-context.max-entries` (100). The per-entry limit now
  counts the value only, so a value of exactly 200,000 characters passes; keys count
  towards the total.
- Scope: these limits apply to one request. The size of a whole conversation is governed
  by the conversation-level limit of PR #1478. Steps stored before this change are not
  rewritten; the checks apply to context sent from now on.

**More untrusted-input findings of the 2026-11-30 review (2026-12-01).**

- **Client context no longer stands in for engine names.**
  `MemoryItemConverter` copied every context entry to the top level of the template data and
  then added `vars` / `snippets` only if absent, so a client entry named `vars` replaced the
  deployment's global variables for the turn (reproduced: `Call {vars.hotline}` answered 666
  instead of 111), and `properties` while a conversation had none. Now `vars`, `snippets`,
  `properties`, `memory`, `conversationLog` and `context` are never taken from context (one
  WARN per process names the ignored entry); the client's value stays readable as
  `{context.vars}`. A client `userInfo` / `conversationInfo` object is kept as a copy with the
  engine's ids written over it, and a non-object one is ignored instead of blanking them. This
  reverses the deliberate "context wins" rule (`MemoryItemConverterNamespacesTest` pinned it):
  a config that read client data as `{vars.x}` must read `{context.vars.x}`.

- **/v1 content parts cannot flood the log.** `OpenAiMessageMapper` counted only parts
  that produced an attachment against `eddi.attachments.max-per-turn`, and wrote one WARN for
  every unusable part (a `file` part without `file_data`, a `data:` URI without its payload):
  about a million per 25 MB request, enough to overwrite the admin log ring buffer. Every image,
  audio and file part now counts against the cap, usable or not, and a message logs one summary
  line for its unusable parts; client file names and ids are quoted sanitized and cut at 80
  characters.

- **Generated prompts stay literal.** EDDI stores a prompt it does not trust (the
  one a model writes through `create_sub_agent`, an OpenAPI operation summary) inside one Qute
  unparsed section. On every turn `LlmTask.escapeConfigReferenceMentions` wrapped each
  `{vars:..}` / `{vault:..}` / `{connection:..}` / `{caller:..}` mention in a section of its own,
  also inside that one; its `|}` closed the outer section, so the rest of the text ran as a live
  template with the turn's data (global variables, snippets, properties). The scan now copies an
  existing section through untouched. `CreateSubAgentToolPromptEscapingTest` renders the stored
  prompt after the rewrite, which the old test skipped.

- **An .xlsx cannot parse one sheet 500 times.** The Excel extractor
  keyed sheets by name, so a workbook index could point 500 names at one worksheet of empty rows,
  which never reaches the row or character caps and was parsed to its end each time, with no time
  limit (the upload probe's 10 s applied to PDFs only). Each worksheet part is now read once, and
  sheet and shared-string parsing checks the extraction deadline every 4,096 XML events. Word and
  PowerPoint still have no deadline of their own (bounded by the 64 MB decompression budget).

- **A MongoDB Atlas knowledge base cannot borrow the host's identity.** The
  factory checked only the hosts of `storeParameters.connectionString` and handed the rest to the
  driver, so `authMechanism=MONGODB-OIDC` (with `ENVIRONMENT:azure|gcp|k8s`), `MONGODB-AWS`,
  `GSSAPI` or `MONGODB-X509` would present the EDDI host's own workload identity to a server the
  editor named. Only password mechanisms (SCRAM-SHA-1, SCRAM-SHA-256, PLAIN) pass now, and
  `authMechanismProperties` is refused. Checked when the store is built (the saved string is
  usually a vault reference, so a save-time check could not see it).

- **An email integration may name only a connection its editor may use.** Email is not a
  connection-backed channel type, so the save-time USE check that type gets
  (`ChannelConnectionCredentials`) never ran for it: an editor could point an integration at an
  administrator's mail connection. `RestChannelIntegrationStore` now runs
  `requireUsableConnection` for email (same uniform "no usable connection" answer). The
  one-mailbox rule also compared only the free-text `address`; for a `BASIC` connection, which logs
  in as its own user name, the same connection on the same host is now the same mailbox too. OAuth
  connections keep the address rule (one app may serve several mailboxes).

- **A Slack integration's declared workspace must be its bot token's.**
  The workspace part of a Slack user's id (`slack:<team>:<user>`) came only from
  `platformConfig.teamId`, free text typed by whoever saved the integration, who also chose its
  signing secret, so an editor could declare another integration's workspace and run turns (and
  read long-term memory) as its users. `RestSlackWebhook` now honours a declared `teamId` only when
  `auth.test` with the integration's bot token returns that workspace (`SlackWorkspaceVerifier`;
  a match cached per token digest for an hour, a refusal for five minutes); otherwise the event is
  answered 403, and 503 when Slack cannot be asked, so Slack redelivers. A `teamId` must look like
  `T[A-Z0-9]+`. Checked per event rather than on save, so a save does not depend on reaching
  slack.com and a rotated token is re-checked.

- **A store error at pause time no longer loses the HITL emails.** `HitlEmailNotifier` read
  the paused conversation before it wrote any ledger row, and the sweep only retries rows, so a
  transient MongoDB/PostgreSQL error at that moment lost the approval email for good. It now
  writes one placeholder row (recipient `*`, never mailed) that the sweep expands into the
  per-recipient rows once the pause can be read (or closes as `PAUSE_RESOLVED`), with the
  usual backoff and attempt limit. The sender's in-thread pause notice had the same gap: the
  pause-committed event fires once and swallows errors, and the inbound row was then closed
  `DONE('awaiting_human')`, out of the stranded sweep's reach. The inbound completion callback
  now writes the notice itself (`EmailReplySender.ensureFor`, idempotent with the event), and
  leaves the row `TURN_SUBMITTED` for the stranded sweep when that fails.
  `EmailMessageLedgerContract` gains a placeholder round trip for both ledgers.
- **PostgreSQL and a NUL character: withdrawn (2026-12-08).** PostgreSQL cannot store U+0000 in
  text, so a turn whose input or context held one was answered `200 READY` and never stored,
  and its audit entries were dropped (found in the PostgreSQL replay). This branch refused such
  a turn with `400 INVALID_INPUT` / `INVALID_CONTEXT` on the REST turn, start, stream and
  managed endpoints. PR #1477 has since made most PostgreSQL stores, the conversation-memory,
  audit and resource stores among them, keep the turn, with U+FFFD in place of the character,
  for every source, so the refusal was taken out again (see below); the refusal of a NUL in a
  context *key* came back on 2026-12-12. The size of a whole conversation is governed by the
  conversation-level limit of PR #1478; the entry cap above bounds one request.

- **Quote stripping keeps a sender's own From / To / Date lines.** The plain-text Outlook
  detector took any unquoted `From:` line as the start of history when a Sent/Date label and a To
  *or* Subject label followed within six lines, so "From: Vienna / To: Berlin / Date: 12 December"
  (and its German and French forms) was deleted with everything after it, under the default
  `stripQuotedHistory: true`. `QuoteStripper.outlookHeaderStart` now requires Sent/Date, To and
  Subject, as every Outlook header block has them. (Open PRs #1394 and #1496 touch the file only to
  add constants.)

**Review of the branch before its push (2026-12-02).** A second review found
the fixes above partly open in four places and four smaller gaps:

- **Slack:** the workspace check trusted `auth.test` with the integration's bot token, but
  the token is a vault reference the editor writes, so naming another integration's reference
  made Slack vouch for its workspace. `RestChannelIntegrationStore` now refuses a Slack save
  that declares a `teamId`, or uses a `botToken` vault reference, that another Slack integration
  already declares or uses, unless the caller may edit that integration (an admin always may,
  and one team's channel integrations of one app are all editable by it). A workspace no
  integration has declared yet can still be claimed first; an administrator resolves that.
- **HITL email:** the placeholder insert is retried with a bounded backoff (2 s, 10 s,
  30 s) and an ERROR names a notification lost when all attempts fail; the sweep keeps the
  placeholder until every recipient has a row; a recipient row that fails on the first pass now
  leaves a placeholder too. An outage longer than about 40 seconds at pause time, or a crash
  before the async observer runs, can still lose the mail; the pause stays on the approvals page.
- **Growth:** a list element or map entry now counts 16 characters (`ELEMENT_WEIGHT`, about
  what storing one costs) instead of one, so a value of empty containers can no longer weigh
  far more stored than it counts. These limits bound one request; the size of a whole
  conversation is governed by the conversation-level limit of PR #1478, which should be merged
  with or before this branch and tested together on both databases.
- **NUL:** PR #1477 replaces U+0000 at the PostgreSQL conversation-memory, audit, log
  and resource stores (and most others) for every source; the 400 for a NUL in input or in a
  context value was only an early refusal, and was removed once #1477 had landed (see below).
  A NUL in a context key is refused again since 2026-12-12 (see the last section).
- **Atlas:** `eddi.rag.mongodb-atlas.allowed-auth-mechanisms` lets an administrator
  allow `MONGODB-AWS`, `MONGODB-X509` and the others again. **Upgrade note:** an existing
  `mongodb-atlas` knowledge base whose connection string uses any mechanism but SCRAM or PLAIN
  stops working until it uses a password or the mechanism is listed there.
- The BASIC same-mailbox rule now compares the folder too; two integrations polling
  different folders of one account are allowed again.
- The upload probes of one request share a 60-second budget; the files left when it is
  spent are refused unread, to be sent again.
- The HTML Outlook header pattern now needs From, Sent/Date, To and Subject as well.
- Documented (passing-context-information.md) that a trigger's `initialContext`
  follows the client rules; not changed, because the managed endpoint starts conversations
  through the client entry point on purpose.

Not size-capped by this change: the
OpenAI-compatible `/v1` system-message context (it has its own cap) and HITL resume context.

**Brought up to date with `main` (2026-12-08).** `main` at `415bc2abd0` was merged in; part
of the work above had landed there in other pull requests, and some of it met new code.

- **The NUL refusal is gone (for input and values).** PR #1477 wraps most PostgreSQL stores,
  the conversation-memory, audit and resource stores among them, with
  `PostgresSanitizingDataSource`, which stores U+0000 as U+FFFD, and PR #1478 no longer reports a
  turn done that was not stored. A `400` for the same input would contradict that choice (and
  only ever covered the REST entry points), so `RestAgentEngine.requireStorableInput`, the NUL
  branch of `requireTypedContext` and `ClientContextGuard.containsNul` were reverted. MongoDB
  stores the character in a value; for a key see the next section.
- **The image-URL check arrived twice.** PR #1393 added `validateUrl` to the attachment
  image-URL fast path as well. The merged line is this branch's, `validateUrl(url, hostResolver)`,
  so the tests still need no DNS.
- **Excel: the one-read-per-part rule and the time budget, with #1489's hidden content.** A
  hidden sheet is skipped before its part counts as listed, so the first *visible* name that
  points at a part lists it. #1489 reads a sheet past its row cap to the end (the autoFilter that
  decides which hidden rows stay follows the data), so the loop bound this branch relied on is
  gone on purpose; the deadline check now sits ahead of that skip, and is what stops such a
  sheet (`ExcelRepeatedSheetTest`: rows past the cap, and a hidden name on a shared part). The
  table and relationship parts #1489 reads have no deadline of their own: each is read once and
  they share the decompression budget.
- **Upload probe:** the request-wide budget and #1489's `visibleTextOnly` setting apply to the
  same limits.
- **Slack webhook:** `RestSlackWebhook` takes the workspace verifier and #1394's
  `eddi.slack.max-body-bytes`; there is no constructor without a verifier.
- **Channel integrations:** the borrowed-Slack-identity check runs before #1492/#1619's
  stored-configuration read on update. **Email:** the password-login and same-mailbox helpers
  sit next to #1514's S/MIME and self-test ones.
- **Reserved keys:** `permitted-reserved-keys` recognises `main`'s new keys and `output`.
- Not taken up: guarding `OutputGenerationTask` with `Context.isServerGenerated()` as well.
  The decision below still holds: a reply an operator lets clients send is not server-generated,
  and the flag is lost on a HITL tool-call resume.

**Brought up to date with `main` again (2026-12-12).** `main` at `1b143477c4` was merged in
(36 commits: organizations phase 1, Agent Health, the email approval gate, held mail, reply
review and sender roles, the Teams channel, Quarkus 4.0.1). None of them fixes a defect this
branch fixes, so nothing was dropped. Four files conflicted, and each keeps both sides:

- **A mail turn that pauses while it runs** still asks `EmailReplySender.ensureFor` for its
  pause notice from `EmailInboundProcessor.completed`, now inside #1531's structure: the row
  that was read is kept for the `answered` check that follows. `ensureFor` notes a reply that
  waits for review exactly as `onTurnCompleted` does and writes no notice for one, so reply
  review is not changed by it. On `main` such a turn still gets its notice from the
  pause-committed event alone, and the stranded sweep rebuilds a notice only for a row that is
  still `TURN_SUBMITTED` (beyond that it settles held starts and reply reviews).
- **Channel integrations:** every write goes through `saveChannel` (the targeted sender and
  role edits included), `createChannel` or `duplicateChannel`. The borrowed-Slack-identity
  check runs in all three; in `saveChannel` it sits ahead of the stored-version read, which
  now uses #1499's resolved `baseVersion`.
- **Email connection:** `requireUsableConnection` sits next to #1588's proof of a connection's
  identity (`checkRequiredIdentity`).
- **Attachments guide:** "`inputFiles` is not accepted" is followed by #1509's "Sending part
  of a file".
- **Reserved keys:** `emailApproval`, `emailToolCeiling` and `emailReplyReview` (#1519, #1542,
  #1531) are dropped from client context like the others; no entry point was added that
  filters reserved keys without the typed and size checks.

**Follow-ups from a review of the branch (2026-12-12).**

- **Slack identity check: a token reference is the secret it names.** The save-time check
  compared the written `botToken` strings. It now compares the secrets they name, as the
  vault looks them up: every vault reference anywhere in the value, as tenant and key. So
  `${vault:x}`, `${vault:default/x}`, `${eddivault:x}` and `${eddivault:default/x}` count as
  one secret, a reference inside a longer value counts too, and two integrations conflict when
  they share any one (`RestChannelIntegrationStore.vaultReferences`). The same key in another
  tenant is another secret. The tests now also cover the check on update and on duplicate.
- **`userInfo` / `conversationInfo` ids are the engine's only.** A client's object is copied
  without `userId`, `conversationId`, `agentId` and `agentVersion`; before, the engine wrote its
  id over the client's only when it had one, so with no engine user id `{userInfo.userId}`
  rendered the client's value (`MemoryItemConverter.ENGINE_IDS`).
- **A NUL character in a context key is refused again** (`400 INVALID_CONTEXT`, in
  `RestAgentEngine.requireTypedContext` via `ClientContextGuard.containsNulKey`). On MongoDB a
  key inside an object value is a BSON field name, which cannot hold U+0000, so the turn ran
  and its write then failed. Values keep passing; the REST start, turn, stream and managed
  endpoints are covered, as before.

Tests: `RestChannelIntegrationStoreSlackWorkspaceTest`, `MemoryItemConverterTest`,
`RestAgentEngineTurnContextTest`. The alias, `userInfo` / `conversationInfo` and NUL-key tests
fail on the code without their fix; the update and duplicate cases fail when the check's call
is removed from `saveChannel` / `duplicateChannel`. Docs: [security.md → Client turn context](../security.md#client-turn-context),
[passing-context-information.md](../passing-context-information.md),
[architecture.md](../architecture.md#differences-the-postgresql-boundary-hides).

```decision-log
| 2026-11-30 | Client `output*` object context is dropped at the client boundary (`ClientContextGuard`), not ignored in `OutputGenerationTask` by `Context.isServerGenerated()` | A client could store text as the agent's reply | Gating on the transient server-generated flag: it is lost on a HITL tool-call resume, so a postResponse reply built before the pause would vanish |
| 2026-11-30 | Legacy `inputFiles` is refused with 400 and never sent to a model, even from stored turns | Its URLs reached model clients unvalidated; Ollama's fetches inside the JVM | Validating and passing the URL on: the provider client's own fetch follows redirects and re-resolves outside every SSRF check |
```

## Review follow-ups: email, Slack, ingestion (2026-12-14)

Repo: EDDI, branch `fix/client-turn-context-safety`. Answers to the eight open review
threads:

- Email: a failed auth-type lookup in the duplicate-login check now refuses the save with a
  retryable 503 instead of counting the connection as non-BASIC; `INBOX` compares
  case-insensitively (other folder names stay case-sensitive); the Outlook header window grew
  from six to twelve lines so a header block with a blank line between fields is still removed.
- HITL email: a placeholder row is due at once instead of after the five-minute lease, so a
  short pause timeout cannot expire before its recipients are expanded.
- Slack: the uncached `auth.test` of the workspace check is bounded at two seconds, inside
  Slack's three-second acknowledgment window; past it the webhook answers 503 and Slack
  redelivers.
- Ingestion: the extraction deadline is checked between worksheets; an upload whose probe
  budget is spent refuses the remaining files before reading them.
- Atlas: `authMechanismProperties` is matched as an option name, not as text anywhere in the
  connection string.

Tests: `QuoteStripperTest`, `EmailMailboxUniquenessTest`, `HitlEmailNotifierTest`,
`SlackWebApiClientTest`, `ExcelRepeatedSheetTest`, `IngestedFileServiceTest`,
`EmbeddingStoreFactoryBranchTest`.
