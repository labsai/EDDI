## fix(slack): the bot answers only in threads it takes part in; one mention rule (2026-11-18)

**Repo:** EDDI (`fix/slack-thread-participation`)

### What changed and why

Findings G1, G3, G4, G5 of the November 2026 code review (live: SL1, SL2). With `message.channels`
subscribed, which the setup guide asks for, Slack sends every message of a channel, and the handler
answered a reply in a thread it had never joined: with no thread lock the reply fell through to the
integration's default target, so private team talk reached the model at the agent's cost, and the
bot then locked the thread and answered every later reply in it. A message that mentioned the bot
anywhere but at the start got two answers, one for the `message` event and one for `app_mention`,
and a reply that opened with another person's mention was dropped.

- **Participation rule.** An unmentioned thread reply is answered only when the bot already takes
  part in the thread: the thread has a target lock, it is under a group discussion's agent message,
  or the replying user has a conversation mapping for one of the channel's targets in that thread
  (`SlackEventHandler.participatesInThread`). The mapping is in the database, so it survives a
  restart, which the in-memory lock does not on a single node; a mapping that is found writes the
  lock back. Otherwise the reply is dropped before routing — no turn, no model call — and counted in
  `eddi.slack.thread.replies.ignored`. An unmentioned top-level channel message was already ignored
  (unless an observer is configured) and is pinned by a test; direct messages are unchanged.
- **One mention predicate.** The thread-reply branch uses `mentionsThisBot(text, botUserId)`, the
  observer path's test: the bot's own user id, anywhere in the text. A leading mention of another
  user is no longer taken for the bot's, and `stripBotMention(text, botUserId)` strips only the
  bot's own leading mention. A DM is exempt from the test (Slack sends no `app_mention` for it).
  As a net under it, a processed message is also marked by `channel + ts`, so the `message` and
  `app_mention` events of one Slack message yield one turn in either order even when the envelope
  names no bot id.
- **Metric and dashboard.** `eddi.slack.thread.replies.ignored` (documented in `docs/metrics.md`),
  one panel on the Full Metrics Reference dashboard and its Kubernetes copy.

- **Direct messages on the error, help and resume paths (G3).** A DM's channel id belongs to no
  integration, so `getBotToken` found nothing for it and the timeout/error notice, the help text and
  the continuation after an approval were never sent. The handler's two `postHelp` calls and the
  error notice now take the token of the app that signed the event
  (`ChannelTargetRouter.getBotTokenForSigner`, by integration name or legacy signing secret). The
  resume observer, which has no event, takes the token of the one app serving the thread's agent
  (`getBotTokenForTarget`, narrowed by the workspace in the user id); two apps with different
  tokens serving one agent is ambiguous and posts nothing, and a channel an integration owns but
  left tokenless never borrows another app's token.

- **Configurable Slack API base URL (G5).** `SlackWebApiClient` hard-coded `https://slack.com/api/`,
  so no test could run a successful Slack call. `eddi.slack.api-base-url` (default unchanged) is
  validated when `SlackConfig` is created at startup: `https`, or `http` to a literal loopback
  address, no credentials, query or fragment; a bad value stops the startup with a message that
  names the property and never echoes the value. No redirect is followed with the token.
  `FakeSlackApi` is an in-process `OutboundEngine` behind the real facade, so
  `SlackWithFakeSlackApiTest` is a plain unit test and needs no socket.

- **Late answers and rate limits (G5).** `sendAndWait` gave up after `eddi.slack.request-timeout-seconds`
  with "ask again" and nothing ever posted the turn's eventual answer. The timed-out wait now
  carries the turn's future (`TurnTimeoutException`); `SlackEventHandler.deferToLateAnswer` tells
  the thread the answer will follow and attaches one callback to that future, which posts the
  outcome through the same delivery code as an in-time answer (`deliverOutcome`, so a pause still
  gets its approval card; also the group follow-up path), a failure notice if the turn failed, or an
  "ask again" notice when the turn is still running after the new
  `eddi.slack.late-answer-window-seconds` (default 900; `0` restores the old behaviour). No thread
  or timer of EDDI's own per pending answer: the callback runs only on completion, a copy of the
  future is bounded by `orTimeout` (one entry in the JDK's shared delay scheduler), and at most 200
  are pending per node (past that the old notice is used). Outcomes are
  counted in `eddi.slack.late.answers{outcome=posted|failed|expired}`. `Retry-After` on an HTTP
  429 is read by `SlackWebApiClient` and carried in `SlackDeliveryException`; the message post
  waits for it instead of its own shorter backoff, capped at 30 s. The DM bypass of channel scoping
  and the missing per-target access control are product decisions and unchanged; the Slack page
  now describes them.

- **Review round (findings M1-M3, S1-S7, N1-N9 of the independent review).**
  - *One Slack API destination (M3, S1, N5).* `ChannelTargetRouter` judged a vaulted bot token's
    `allowedHosts` against a fixed `https://slack.com/api/` while the client sent to
    `eddi.slack.api-base-url`, so a secret allowed only at slack.com went as a Bearer token to another
    host. The router now takes `SlackConfig` and judges against `getApiBaseUrl()`, the value the client
    sends to. The client sends under `SsrfPolicy.METADATA_ONLY` (loopback and private hosts stay
    reachable, cloud metadata and link-local are refused at call time) instead of `NONE`. The loopback
    test of the base URL parses an IP literal with `InetAddress.ofLiteral` (the regex took
    `127.999.999.999`), the port is range-checked, and a URL without a path is warned about.
  - *Never guess a token (S5, S6).* A thread's conversation mapping records the app whose route started
    it (`UserConversation.channelSigner`: `integration:<name>` or `legacy:<channelId>`; absent in older
    documents on MongoDB and PostgreSQL alike, which read as unknown; a REST write cannot set it). The
    resume observer posts an approval outcome in a DM with exactly that app's token. For an older
    mapping it falls back to the one app serving the agent — tokenless apps now count as candidates, so
    the other app's token is no longer "unambiguous" — and otherwise posts nothing and logs once with
    ids. A legacy signing secret shared by connectors with different tokens (one app, several
    workspaces) no longer yields an arbitrary one of them.
  - *Observers (M1).* An observer's turn is never deferred: no "taking longer" line, no thread lock on
    the strength of one. Its virtual thread waits up to the late-answer window, posts the answer only
    if it comes, and its spend is read after the turn ended; a turn still running after the window is
    charged what it spent so far, and the rest when it ends (a callback on the turn's own future).
  - *Ended conversations on the late path (M2).* A deferred turn dropped because its conversation had
    ended now gets a fresh conversation and the message again — waited for within the rest of the
    window, never deferred twice — on the agent and the group follow-up path, instead of a failure
    notice.
  - *Scale (S2, S3, S4).* "This user has no part in this thread" is remembered for 5 minutes in the
    node-local `slack-thread-nonparticipants` cache (10,000 entries, in `CacheFactory.INVALIDATED`, so
    the removal on a new mapping reaches every node); a repeated ignored reply costs one lock read and a
    memory lookup. The lock read by the check is reused by routing. `slack-event-dedup` is rate-sized
    (100 keys/s, 120,000 entries for 10 minutes) and the message key is
    `msg:<workspace>:<channel>:<ts>`. A reply under a group discussion's agent message on another node,
    after two hours or after a restart is answered when the replying user has a follow-up mapping: that
    conversation is continued with the same agent.
  - *Smaller ones.* A huge `Retry-After` is clamped instead of read as 0 (S7) and the docs say which
    posts honour it; an event sent by the bot's own user without `bot_id` is dropped (N1); a pending
    late answer whose callback cannot run at shutdown releases its slot (N2); the turn's own future is
    no longer mutated by `orTimeout` (N3); `FakeSlackApi` refuses what Slack refuses, and a loopback
    test runs the client over a real socket (N6); the participation test proves the lock write-back by
    call order (N7).

- **Not changed here.** A null `event_id` (G6) is handled by open PR #1401, the signature-before-parse
  and body-limit work of the interactive endpoint by #1394; the approval-card `ok:false` handling
  (G2) is left to #1438.

**Files:** [`SlackEventHandler.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackEventHandler.java),
[`SlackConfig.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackConfig.java),
[`SlackWebApiClient.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackWebApiClient.java),
[`SlackHitlResumeObserver.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackHitlResumeObserver.java),
[`ChannelTargetRouter.java`](../../src/main/java/ai/labs/eddi/integrations/channels/ChannelTargetRouter.java),
[`SlackThreadParticipationTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackThreadParticipationTest.java),
[`SlackWithFakeSlackApiTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackWithFakeSlackApiTest.java),
[`slack-integration.md`](../slack-integration.md), [`metrics.md`](../metrics.md),
[`configuration-reference.md`](../configuration-reference.md)

### Behaviour changes an upgrader will notice

- Replies in threads between people no longer get an answer. A thread the bot was mentioned in or
  has spoken in keeps working.
- After a restart of a single node, a thread the bot was in answers again for those who had already
  talked to it there; someone new must mention the bot once.
- A reply that starts with another person's mention is now answered when the bot is in the thread
  (before, it was dropped).
- A turn that takes longer than 60 s no longer ends with "ask again": the thread is told the answer
  will follow and gets it (or a failure notice). Set `eddi.slack.late-answer-window-seconds=0` to
  keep the old behaviour. Pending late answers are lost on a restart.
- DMs get the error notice, the help text and the continuation after an approval.
- New properties: `eddi.slack.api-base-url`, `eddi.slack.late-answer-window-seconds`.
- With `eddi.slack.api-base-url` pointing elsewhere, a vaulted bot token whose `allowedHosts` lists only
  `slack.com` is no longer used (logged once, `[SECURITY]`): add the configured host to the secret.
- The outcome of an approval in a DM started before this release is posted only when exactly one app
  serves the agent, counting apps without a usable token.
- An observer that takes longer than the request timeout is waited for silently; it no longer posts
  "taking longer".
- A legacy connector DM whose signing secret is shared by connectors with different tokens gets no
  error or help notice.

### Review follow-ups (CodeRabbit, 2026-11-26 review)

- **Observer charge after a re-send**: `TurnTimeoutException` now carries the conversation the timed-out
  turn ran in. An observer whose conversation had ended and whose re-sent turn outlived the window is
  charged on the fresh conversation, measured from zero, instead of reading the ended one's spend twice.
- **Late re-send keeps to the window**: the re-send of a deferred turn whose conversation had ended waits
  at most what is left of the late-answer window (`LateWait.within`), the first wait included; with
  nothing left, no fresh conversation is opened and the answer is counted `expired`. Before, the first
  wait was always the full request timeout, so a request timeout longer than the window posted answers
  after it.
- **`outcome=posted` means Slack accepted it**: the delivery result travels back from
  `postMessageChunked`; an answer Slack refused (`ok:false`), or only part of, is counted `failed`, and
  nothing is replayed.
- **Legacy raw-id mappings count as taking part**: the participation check also reads, for the exact
  per-target thread intent only, a mapping still keyed by the raw Slack id (written before namespacing),
  so such a thread revives and `openThreadConversation` re-keys it. A legacy-shaped id costs a second
  read per target on the miss path ([`slack-integration.md`](../slack-integration.md) cost table).
- **DM token fallback needs a DM**: `SlackHitlResumeObserver` borrows another app's token only for a
  route whose channel id is a DM (`D…`). An ordinary channel whose integration was removed while the
  approval was pending stays silent.
- **Legacy connector matches its effective target**: `getBotTokenForTarget` counts a legacy connector
  for its group when it has one, else its agent, as `toChannelTarget` routes it — a group connector no
  longer makes its agent's DMs ambiguous.
- Docs: the retry paragraph names the posts that retry (the event handler's text posts) and those that
  do not; the cluster affinity paragraph matches "When the bot answers".
- Tests: `FakeSlackApi.Call` records when each request arrived, so the Retry-After test measures the gap
  between the two requests; the fresh-ts test compares the two returned timestamps.

### Review follow-ups (CodeRabbit, 2026-11-28 review)

- **No bot id, no silent drop**: a thread reply steps aside for `app_mention` only when it mentions this
  bot's confirmed id. Without the id in the envelope, "thanks @alice" in a thread the bot takes part in
  is answered again (Slack sends no `app_mention` for it); a real mention of the bot is still one turn
  through the per-message de-duplication.
- **The late-answer window starts when the wait gives up**: the expiry is armed before the pending
  notice is posted, so a notice held up by rate-limit retries no longer stretches the window, and a turn
  that finished after it is counted `expired`. The answer is still handled only after the notice.
- **Legacy-only channels revive their threads**: `ChannelTargetRouter.legacyTargetFor` names the target a
  legacy `ChannelConnector` routes a channel to (when no new-style integration covers it), and the
  participation check reads the replying user's mapping for it, as it does for an integration's targets.
- Not changed, answered on the PR: registering a group discussion's agent messages for follow-ups while
  the discussion still runs, and telling an observer's silent (timed-out) turn apart from one that spoke
  when its mapping is found after the lock has gone.

### Review follow-ups (CodeRabbit, 2026-11-28, second round)

- **A refused observer post locks nothing**: `sendInThread` carries whether Slack accepted the outcome
  next to the conversation id. An observer whose only post Slack refused (`ok:false`) still has its spend
  charged, but writes no thread lock, so a later unmentioned reply is not routed to it on the strength of
  a post nobody saw.
- **A raw-id mapping counts only with a conversation**: the participation check's legacy (raw Slack id)
  clause now requires a `conversationId`, matching the adoption in `openThreadConversation`; a row without
  one (the Postgres store can persist it) no longer locks the thread.
- Tests: the re-sent turn's deadline test bounds the wait it measures from when `say()` got the turn, so a
  stalled test thread can fail it but never pass it; the refused late answer test checks that the refused
  request is the answer itself.

### Review follow-ups (CodeRabbit, 2026-11-29 review)

- **A failed stored follow-up read is an error, not "no follow-up"**: `continueStoredFollowUp` no longer
  swallows a failure to read the follow-up mapping. It used to return "not handled", so ordinary routing
  chose the channel's default target and locked the thread to it for 24 hours after one transient store
  error. The failure now reaches `handleEvent`'s error notice and nothing is locked. This read runs for
  every thread reply without a lock (a first mention in a plain thread, a DM thread reply), so a store
  failure there now gets the error notice instead of the default agent.
- **A failed re-send is charged on the fresh conversation**: when an observer's conversation had ended
  and the re-sent turn in the fresh conversation then failed, the spend was read from the ended one, so
  the fresh turn's tool spend was never charged. `sendInThread` now reports the fresh conversation as soon
  as it exists, and the observer charges it from zero on that path too.
- Not changed, answered on the PR: continuing stored follow-ups on legacy-only channels. `main` does not
  continue them either.

### Review follow-ups (CodeRabbit, 2026-12-01): a silent observer is no participant

- **An observer's mapping proves nothing until the bot has spoken.** An observer maps the thread to a
  conversation before its turn runs. If that turn timed out, failed, was refused by Slack — or was still
  running — the mapping alone used to make the original sender's next unmentioned reply count as thread
  participation: it wrote a 24-hour thread lock and sent the reply to the agent, although the bot had
  said nothing. (The previous round left this open; this replaces that answer.)
- `UserConversation.silentObserver` (nullable; absent on every mapping an earlier release stored, which
  therefore keep counting) marks a mapping an observer created. `participatesInThread` ignores a marked
  mapping, for the namespaced and the raw-id lookup alike. The marker is cleared by the new
  `IUserConversationStore.confirmThreadParticipation(intent, userId)` — one atomic update in both stores
  (MongoDB `$unset`, PostgreSQL `data - 'silentObserver'`), never delete-and-recreate, so a concurrent
  reader never finds the thread unmapped — once Slack accepted the observer's answer (next to the thread
  lock it already wrote), or when an addressed turn (a mention, or an unmentioned reply the lock admitted)
  opens the marked mapping, including when it loses the create race to the observer. The mapping, and
  with it the conversation, is kept either way, so recovery after a restart still works for a thread the
  observer did answer in.
- An observer that replaces the ended conversation of a thread the bot had already taken part in keeps
  the mapping unmarked; the participation is the thread's, not the ended conversation's.
- A mapping written over REST is never marked (the field is reset, like `channelSigner`).
- Tests: `SlackThreadParticipationTest` (a marked mapping is ignored and takes no lock; a mention that
  reuses one confirms it), `SlackWithFakeSlackApiTest` (the observer marks its mapping; a delivered
  answer confirms it; a refused, expired or failed turn never does; a replaced confirmed mapping stays
  unmarked), both store unit tests, the PostgreSQL Testcontainers test, `UserConversationTest`,
  `RestUserConversationStoreTest`.
- Review-body nitpick (2026-11-28): the legacy raw-id test now checks that the turn goes to `conv-1` and
  that the re-keyed mapping keeps `conv-1` under the namespaced id.
