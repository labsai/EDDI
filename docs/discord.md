# Discord

EDDI answers in Discord through a **slash command** over Discord's HTTP interactions: a user types
`/eddi message:<question>` in a text channel, EDDI starts a thread, and the agent answers in that
thread. Running the command again inside the thread continues the same conversation. No socket and
no privileged intent are needed — EDDI only needs a public HTTPS endpoint Discord can reach.

> **What this covers.** Slash commands in text channels and their threads, agent targets (D1),
> group discussions in a thread and approval cards with buttons and a review modal (D2). Not yet:
> approval cards for a paused group discussion, and listening to ordinary messages, `@mention`s and
> direct messages, which need Discord's Gateway (D3).

## How a conversation works

1. A user runs `/eddi message:What is EDDI?` in the integration's channel.
2. EDDI verifies the request (Ed25519, see [Security](#security)) and answers within Discord's
   three seconds with a **deferred** response — Discord shows "EDDI is thinking…".
3. EDDI starts a public thread from that deferred message, named after the question, and edits the
   message into a one-line pointer: *Answering in the thread #…*. If Discord does not let a thread
   start from the deferred message, EDDI posts a short message of its own and starts the thread
   from that instead.
4. The agent's answer is posted into the thread with the **bot token** (a turn may run longer than
   the 15 minutes an interaction token lives), split into messages of at most 2,000 characters at
   line breaks; a code block cut in two is closed and reopened.
5. To continue, the user runs `/eddi message:…` **inside the thread**. That reply replaces the
   deferred message itself while the interaction is fresh, and is posted with the bot token after
   that.

The thread is the conversation key: one EDDI conversation per thread and user
(`channel:discord:<applicationId>:<channelId>:<threadId>:<agentId>`, where `<channelId>` is the channel the thread belongs to), and the target chosen in the first turn
stays locked for the thread. Users are named `discord:<userId>` inside EDDI.

Edge cases:

| Situation | What happens |
| --- | --- |
| The bot lacks **Create Public Threads** or **Send Messages in Threads** in the channel (read from the signed interaction, so no call is wasted) | The answer is given in the channel, through the interaction, with a line naming the missing permissions |
| The thread was archived | EDDI unarchives it and retries; if it stays closed (locked), the answer goes to the parent channel with a link to the thread. The same fallback applies whenever Discord refuses a post into the thread (for example a 403 for a missing thread permission) and still lets the bot post to the parent: the answer text is then visible to everyone who can read that channel, not only to the thread's members |
| A forum, media, announcement or voice channel | A private (ephemeral) refusal: D1 answers in text channels only |
| A server not in `allowedGuildIds` | A private refusal |
| The command from a **user install** | A private refusal (see [Security](#security)) |
| A direct message | A private refusal: DMs need the Gateway or a global command, neither of which D1 registers |
| `/eddi` with no text, or `help` | A private help line |
| A paused turn (HITL) | The output so far, a notice that the conversation waits for a reviewer, and an [approval card](#approvals-hitl) in the thread |

## Group discussions

A target of type `GROUP` runs a [group discussion](group-conversations.md) in the conversation's
thread, over the same REST calls as an agent answer — no Gateway:

- The thread first says which style and how many members; then each phase name, each member's
  contribution under the member's name in bold (a reply to a peer shows `Name → Peer`), and the
  moderator's **Synthesis** at the end. Members that time out or are skipped are named in one line.
- Agent output stays plain message `content`, chunked at 2,000 characters like every answer.
  Display names, phase and style names come from the group configuration and are written flattened:
  one line, no mention, heading or emphasis syntax.
- The discussion is started as the Discord user (`discord:<userId>`). A later `/eddi` **by the same
  user in the same thread** continues that discussion with the new question (another round). Someone
  else's command there is refused — a round runs the members' conversations as the discussion's
  owner, and REST checks ownership before a continue too — and they are told to start their own in
  the channel. While the discussion is still running, paused for a reviewer, or waiting for a human
  member, the thread says so instead of starting a second one; one that failed, was cancelled,
  rejected or closed is replaced by a new discussion, as is one of another group once it has
  stopped (changing the thread's target does not abandon a discussion that is still going). The
  thread is claimed before a discussion starts and while a round continues, so two commands — on
  any nodes — normally never start, continue or replace its discussion at once; the second is told to
  wait. The claim expires, and it is checked once more just before the engine call, not held across
  it: a start that stalls past its claim can still reach the engine after another command took the
  thread over. It then cancels the discussion it started (a best effort) and what that discussion had
  already said is not posted, so two discussions can briefly exist, but only one is linked to the thread. A continuation whose claim was
  taken over before it began does not run. The thread → discussion link is kept for seven days (`discord-group-threads`, its own
  cluster bucket; up to 100,000 links on a single node); after that a command starts a new
  discussion. While the cluster's shared state cannot be reached the command is refused with a
  notice, rather than decided on one node's copy; this holds under either value of
  `eddi.cluster.degraded.nonces`.
- A group discussion needs its own thread. When the bot cannot open one (missing thread
  permissions), the command is answered with a line naming them and no discussion starts. When the
  bot has both permissions but the channel has reached Discord's limit of active threads (error
  160006), the answer says so instead: free thread capacity rather than changing permissions.
- A pause for approval or for a human member's turn posts a notice (the member is not named: an
  escalation to a person carries an internal id there) and stops streaming. It is
  resolved where group pauses are resolved today — the Manager, Workforce, REST, MCP, or a Slack card
  when Slack pause cards are set up (`hitlConfig.notify.slack` or the deployment default) — and the rest
  of that run is not posted back into the thread yet. The [approval card](#approvals-hitl) is for
  agent conversations; a group discussion's pause gets none yet.
- A failure posts a generic notice once (the error is logged, not shown); a cancellation says so. A
  discussion — a first run or a continued round — that runs longer than
  `eddi.discord.group-completion-timeout-seconds` keeps running, the thread is told, and the result
  stays in EDDI.

A discussion holds one of the node's `eddi.discord.max-concurrent-turns` slots until it stops or
`eddi.discord.group-completion-timeout-seconds` pass, whichever comes first; one that runs on past the
timeout holds no slot.

## Approvals (HITL)

When an agent turn pauses for a human decision ([HITL](hitl.md)), the thread gets the pause notice
and then an **approval card**: the reason for the pause, the names of the pending tools (never their
arguments), the timeout, and three buttons — **Approve**, **Reject** and **Review…**. Review opens a
modal with approve/reject, a reason and, when the paused answer may be edited, the edited answer, in
one form. The card follows the same rules as Slack's and Teams':

- Only the Discord users in `platformConfig.hitlApproverUserIds` can decide, and with workspaces enforced
  only when the integration's owner may **edit** the agent
  ([Channel approver lists](hitl.md#channel-approver-lists)); this is checked again at the click. Without
  that list, or that right, the card has no buttons; decide in the Manager, Workforce, Slack, REST or MCP. Someone else's click is
  answered privately and changes nothing.
- One card per pause. It is recorded for its pause before it is posted (in the approval-record store
  Slack uses, under `discord|<integration name>`), so a retried turn does not post a second one; a
  card Discord refused is forgotten so the next command can post it.
- A click is checked against the card and the **current** pause: the card id must be one this
  integration posted for the conversation, the conversation must still be paused, by the pause the
  card was posted for. A card of an earlier pause, or of a pause already decided elsewhere, is
  shown as resolved. The integration is the one serving the channel, for the application and key
  that verified the click — never read from the button.
- The decision carries the pause id and the plan hash the card was posted with (kept in the signed
  message), so a plan that changed since is refused rather than approved blind; the thread is told,
  and the conversation owner's next slash command in the thread (an ordinary message does not reach
  EDDI) posts a card for the current request. An edited answer is validated before
  the click is acknowledged.
- The card is updated in place with who decided; the conversation resumes in the background, and
  the outcome and, after an approval, the continuation are posted into the thread — that message is
  the record of what happened. The decision is audited as `discord:<userId>`, channel `DISCORD`.
- A second click while a decision is being applied is refused privately. When the resume is refused
  after all, the card is corrected in place: the plan changed (the next command posts a card for the
  current request), the pause was already decided elsewhere (the outcome is in the thread), or the
  decision could not be applied while the conversation is still paused — the agent is not deployed,
  say — in which case the next command posts a new card. Only this card's record is cleared, never
  a newer card's for the same pause. A correction Discord refuses is sent to the reviewer as a
  private follow-up instead (`eddi_discord_hitl_total{outcome="correction_failed"}`).

Every message EDDI sends carries `allowed_mentions: {"parse": []}`: an `@everyone` or a role mention
in an agent's output does not ping anyone.

## Setup

### 1. Create the Discord application

In the [Developer Portal](https://discord.com/developers/applications):

- **General Information** — note the **Application ID** and **Public Key**.
- **Installation** — keep **Guild Install** and switch **User Install** off. EDDI refuses
  user-installed commands anyway (their follow-ups are limited and the bot cannot post where it is
  not installed), but switching it off keeps them from appearing.
- **Bot** — reset and copy the **bot token**. No privileged intent is needed.

### 2. Store the bot token in a connection

Put the token in the vault and create a **STATIC** connection with **SERVICE** binding that sends
it:

```http
POST /connectionstore/connections
{
  "name": "discord-bot",
  "authType": "STATIC",
  "binding": "SERVICE",
  "staticAuth": {
    "headerName": "Authorization",
    "valueTemplate": "Bot ${vault:discord-bot-token}"
  },
  "baseUrlAllowlist": ["https://discord.com"]
}
```

The integration itself holds no secret: Discord's public key is public, and everything else is an
id. See [Connections](connections.md) for the connection fields.

### 3. Install the bot

Install it before creating the integration: saving checks that the bot can see the channel (step 4).
Build the link from the application id (for an integration that already exists, the channel page
shows it too):

```
https://discord.com/oauth2/authorize?client_id=<applicationId>&scope=bot%20applications.commands&permissions=309237713920&integration_type=0
```

`309237713920` is View Channel, Send Messages, Read Message History, Create Public Threads and Send
Messages in Threads. Both scopes are needed: `applications.commands` for the command, `bot` because
EDDI posts its answers with the bot token.

### 4. Create the integration

On the Manager's **Channels** page choose **Discord**, or `POST /channelstore/channels`:

```json
{
  "name": "Dev community",
  "channelType": "discord",
  "platformConfig": {
    "applicationId": "111222333444555666",
    "publicKey": "<the 64-hex Public Key>",
    "connection": "discord-bot",
    "allowedGuildIds": "123456789012345678",
    "channelId": "987654321098765432",
    "commandName": "eddi"
  },
  "defaultTargetName": "assistant",
  "targets": [{ "name": "assistant", "type": "AGENT", "targetId": "<agentId>" }]
}
```

| Key | Required | Meaning |
| --- | --- | --- |
| `applicationId` | yes | The Discord application id (a snowflake) |
| `publicKey` | yes | The application's Ed25519 public key, 64 hex characters |
| `connection` | yes | The EDDI connection holding the bot token (step 2); `tenant/name` for a workspace's connection |
| `allowedGuildIds` | yes | The servers whose commands are answered, comma-separated. **Fails closed**: every other server is refused, so a stranger who adds your bot cannot spend your agent's budget |
| `channelId` | yes | The text channel this integration answers in (and the threads it starts there). One integration per channel; several integrations may share one application |
| `commandName` | no | The slash command, lower-case, 1–32 characters. Default `eddi` |
| `hitlApproverUserIds` | no | The Discord user ids (comma-separated) who may decide on [approval cards](#approvals-hitl). Without it, or when the integration's owner may not edit the agent, a card has no buttons |
| `mode` | no | `interactions` (the default). `gateway` is refused until D3 exists |

Observe-mode targets are refused for Discord: watching unaddressed messages needs the Gateway.

**What saving checks.** Beyond the shape of every id, saving asks Discord with the connection's bot
token:

- `GET /applications/@me` — the token must belong to `applicationId`, and its `verify_key` must be
  `publicKey`. Only someone who may use a connection holding that application's token can declare
  the application, and every integration of one application therefore carries Discord's real key.
- `GET /channels/{channelId}` — the bot must see the channel, it must be a text channel, and its
  server must be in `allowedGuildIds`.

A save that cannot reach Discord is refused rather than stored unproven. Duplicating a Discord
integration produces a copy without `channelId`, which is refused: create the new one directly.

### 5. Point Discord at EDDI

The channel page shows both URLs:

- **Interactions Endpoint URL** (General Information):
  `https://<eddi-host>/integrations/discord/interactions/<applicationId>`. Discord saves it only
  after a signed PING is answered, and keeps probing it with invalid signatures, which must get 401.
- If EDDI serves under a path prefix (`quarkus.http.root-path=/eddi`) and nothing in front of it
  rewrites that prefix, both URLs carry it (`https://<eddi-host>/eddi/integrations/discord/...`):
  the Manager builds them from the page's origin, so add the prefix by hand when you paste them.
- **Webhook Events URL** (Webhooks), optional unless you enable
  `eddi.discord.erase-on-deauthorize`: `https://<eddi-host>/integrations/discord/events/<applicationId>`.
  Subscribe to **Application Authorized** to be warned when the bot is added to a server outside the
  allowed list. With `eddi.discord.erase-on-deauthorize=true` this URL and the **Application
  Deauthorized** subscription are **required**: EDDI learns of a deauthorization only from that event,
  so without it nothing is ever erased.

Both paths are public at the HTTP layer (`quarkus.http.auth.permission.discord`, a relative path so it
also matches under a configured `quarkus.http.root-path`); every request is authenticated by its
signature.

### 6. Register the slash command

After saving, press **Register slash command** on the channel page, call the MCP tool
`register_discord_commands`, or:

```
POST /channelstore/discord/<integrationId>/commands
```

It creates or updates **that one command** in each allowed server with
`POST /applications/{applicationId}/guilds/{guildId}/commands` — an upsert by name — and never uses
the bulk `PUT`, which would replace every other command the server has for the application. It needs
edit access to the integration and answers one result per server (`guildId`, HTTP `status`,
`commandId`, `error`). It registers the integration's current version; `?version=<n>` registers only
while `n` is still the current version and answers 409 otherwise — the channel page sends the version
it shows, so a version saved by someone else meanwhile is not registered from an older page. Run it
again when `commandName` or `allowedGuildIds` change. Registering never removes anything: after a
rename from `/eddi` to `/ask` the old `/eddi` stays visible in the server (EDDI refuses it), and
removing a server from `allowedGuildIds` leaves its command registered. Delete obsolete commands
yourself, with `DELETE /applications/{applicationId}/guilds/{guildId}/commands/{commandId}` and the
bot token or from Discord's developer tools, after checking that no other integration for the same
application and server still uses that command name. Discord allows 200 command creates per server
per day.

The command is a guild command with one required string option, `message` (up to 4,000 characters).
`integration_types` and `contexts` are not sent: Discord applies them to global commands only.

## Security

| Risk | Control |
| --- | --- |
| Forged request | `X-Signature-Ed25519` over `X-Signature-Timestamp` + the raw body, checked with the application's public key **before the body is parsed**. Anything that does not verify — a missing header, a non-hex value, an unknown application — is a 401 |
| Thread targets | The target a thread's first command chose (`discord-thread-targets`, kept seven days like the discussion link) is shared the same way, and it fails closed whatever `eddi.cluster.degraded.nonces` says: while NATS is unreachable a command in a thread is answered with a notice and runs no turn, because one node's copy could give another node's command a different target in the same thread |
| Replay | The timestamp must be within five minutes of the clock; each interaction id is processed once (a shared de-duplication cache, `discord-interaction-dedup`). Clustered, it fails closed: while NATS is unreachable (and `eddi.cluster.degraded.nonces` is `reject`, the default) interactions and events are refused with 503 rather than checked against one node's copy |
| Cross-integration spoofing | The application comes from the endpoint path and is verified with its own key; the body's `application_id` must match; the integration is the one bound to the channel (or the thread's parent) **and** holding the key that verified the request |
| Another server using your bot | `allowedGuildIds` is required and fails closed; an `APPLICATION_AUTHORIZED` event for a server outside it is logged and counted |
| User installs | An interaction whose `authorizing_integration_owners` does not name the server under the guild-install key is refused |
| Token sent to an attacker | The bot token goes only to `https://discord.com` — the connection's `baseUrlAllowlist`, re-checked per call — with no redirects followed |
| Spending the shared invalid-request budget | Discord temporarily bans an IP after 10,000 401/403/429 answers in ten minutes, shared by every integration behind that IP. Five 401/403 answers in a row to an integration's bot-token calls pause those calls for ten minutes (logged, `eddi_discord_circuit_opened_total`); only a success closes the breaker, and interaction follow-ups, which carry their own token, are not paused. Rate-limit headers are honoured per route, and a 429 is retried once only when its wait is short |
| Command flooding | At most `eddi.discord.max-concurrent-turns` commands are waited on at once; further commands get a private "try again" answer. The cap bounds Discord's waits, not engine turns: an agent turn that runs past `eddi.discord.request-timeout-seconds` (or a group discussion past `eddi.discord.group-completion-timeout-seconds`) runs on without a slot, so a run of slow turns can leave more of them working than the cap. Each conversation still runs one turn at a time |
| Mass mentions | `allowed_mentions` parses nothing on every message |
| Approving someone else's pause | Only `hitlApproverUserIds` decide; the card id, the conversation and the current pause are checked against the record the integration wrote when it posted the card; the integration is the channel's, never named by the button |
| Prompt injection | Discord text is untrusted user input, as with every channel |

A save runs the application proof and stores a `keyProof` on the integration (a digest of the
proven configuration and a timestamp, written by the server and never taken from the request). Intake
accepts a binding whose stored proof still digests its current configuration, with no call to Discord,
so a saved binding answers straight after a restart; changing the key, application, connection,
channel or allowed servers invalidates the proof until the next save. An integration with no stored
proof (restored from a backup, migrated, or written straight to the store) is refused at once, and a
background proof starts for it (one per binding, a few at a time; a failure is remembered for thirty
seconds): its next interaction after the proof passes is answered, and an administrator's save makes
it permanent. A binding whose key is not proven verifies nothing: signed interactions, approval clicks
and events for it get 401 (`eddi_discord_requests_refused_total{reason="key_not_proven"}`). An
unreachable Discord API or connection counts as not proven. The proof also checks the channel and
servers, so a binding the bot cannot see stops answering after its next save or background proof.

If imported integrations carry different public keys for
the same application, requests are verified against the distinct keys — the three most common, so a
few odd documents cannot push the real key out — and only integrations holding the key that verified
a request answer it. Webhook events act for the whole application, so they are ignored until every
integration of it carries the same key. `eddi_discord_key_disagreement_total` counts such requests;
copy the correct public key from the Discord Developer Portal into the odd integration before re-saving it: saving the same wrong key fails the save-time proof again and leaves the mismatch in place.

### Data and erasure

Conversations are ordinary EDDI conversations owned by `discord:<userId>`, so the GDPR erasure and
export of that user id cover them (and the agent thread mappings). The thread → group discussion
links (`discord-group-threads`) hold two ids each and are neither exported nor erased; they expire
after seven days. Discord sends `APPLICATION_DEAUTHORIZED`
"when the app is deauthorized by a user", with only that user — there is no HTTP event for the bot
being removed from a server (that is the Gateway's `GUILD_DELETE`, D3). With
`eddi.discord.erase-on-deauthorize=true` a deauthorization erases that user's EDDI data — after
Discord itself confirms, asked with an integration's bot token, that the key which signed the event
is the application's. A deauthorization does **not always** erase: if Discord does not confirm the
key, the event is refused (`eddi_discord_app_events_total{outcome="erasure_unproven"}`, with a
warning in the log), and if a deletion step fails or the GDPR service is unavailable, erasure is
incomplete (`outcome="erasure_failed"`): an unavailable GDPR service logs the user id as a warning
and runs no step, so there is no failed-step list; an incomplete cascade logs the user id and its
failed steps as an error. Neither is retried — Discord
does not resend the event — so a non-zero count of either means the user's data may remain: run the
erasure yourself with `DELETE /admin/gdpr/discord:<userId>`; the user id is in the log line EDDI writes for each of these two outcomes (a warning when the GDPR service is unavailable, an error for an incomplete cascade) (see the
[GDPR guide](gdpr-compliance.md)) and check its `failedSteps` when the cascade ran. The same holds
for a deauthorization dropped by a key disagreement (`eddi_discord_key_disagreement_total`, above):
the warning for that ignored event names the user too, and the event is not resent.

**Do not erase from that log line alone.** The user id comes from the event payload, which for
`erasure_unproven` Discord did not confirm and for a key disagreement EDDI did not check against
Discord at all, so it is unauthenticated: whoever can add an integration with a key of their own
can sign an event that names any user. A genuine deauthorization can also produce these warnings
(for example when Discord could not be reached), so the log does not tell the two apart. The erasure
cannot be undone. Before running it, confirm that the user really deauthorized the application,
from a source other than the event (the user's own request, or the application's authorization
list in Discord). The `204`
acknowledgement is sent when the erasure is queued, not when it has run: if the node stops before the
background erasure runs, the user's data stays and no metric records it. Where you need certainty,
check the user's data after a restart or run `DELETE /admin/gdpr/discord:<userId>` yourself. It is
**off** by default: `discord:<userId>` is shared by every Discord application on the deployment,
so one application's deauthorization would erase what the user keeps with another. The erasure also takes whatever `discord:<userId>` owns when the queued task runs, not only what existed at the deauthorization event: a conversation the user starts after reconnecting in that window is erased too.

### Identity-provider usernames starting with `discord:`

`discord:` is a reserved principal namespace, like `slack:` and `teams:`: a login whose principal
starts with it is refused with 401, because it could otherwise sign in as a Discord user and read
that user's conversations. On an upgraded deployment, check your identity provider for usernames
that start with `discord:` (case-insensitive) **before upgrading**: the refusal applies to every authenticated request from the upgrade on, whether or not
a Discord integration is ever enabled. EDDI
does not rename them or move their data: a conversation or memory entry belongs to the exact
principal string, so renaming the account makes it a new owner and what the old name owned stays
under the old name (the GDPR export of the old id lists it). Such an account is rare, since `:` is
unusual in a username; if you have one, rename it in the provider before the upgrade and decide
per account whether its history is worth moving.

## Configuration

| Property | Default | Meaning |
| --- | --- | --- |
| `eddi.discord.max-body-bytes` | `262144` | Largest request body accepted (413 above), checked before verification |
| `eddi.discord.request-timeout-seconds` | `300` | How long one turn may run before EDDI stops waiting and says so |
| `eddi.discord.group-completion-timeout-seconds` | `900` | How long a group discussion's thread waits for it to stop before saying it is still running |
| `eddi.discord.max-concurrent-turns` | `32` | Commands waited on at once across all Discord integrations of the node; more get a private busy answer. A turn that outlives its wait keeps running without a slot |
| `eddi.discord.erase-on-deauthorize` | `false` | Erase `discord:<userId>` on `APPLICATION_DEAUTHORIZED` (see above) |

## Metrics

`eddi_discord_requests_refused_total{reason}`, `eddi_discord_interactions_total{outcome}`,
`eddi_discord_thread_created_total{source}`, `eddi_discord_api_requests_total{route,outcome}`,
`eddi_discord_circuit_opened_total`, `eddi_discord_app_events_total{event,outcome}`,
`eddi_discord_group_runs_total{outcome}`, `eddi_discord_hitl_total{outcome}` and
`eddi_discord_key_disagreement_total`; [Metrics](metrics.md#discord-channel-metrics) explains each,
and the Full Metrics Reference dashboard charts them in the Integrations row.

`eddi_discord_thread_created_total{source}` also settles an open question: whether Discord lets a
thread start from a deferred interaction response is not documented. `deferred_response` means it
does, `own_message` that EDDI fell back to its own message.

## Troubleshooting

- **Discord says the interactions endpoint could not be verified** — the URL's `applicationId` has
  no saved integration yet, the `publicKey` is wrong, or the host is not reachable over HTTPS. Save
  the integration first.
- **"This channel is not connected to an agent."** — the command ran in a channel no integration of
  this application is bound to.
- **The command does not appear** — register it (step 6), and check the app is installed in the
  server with `applications.commands`.
- **Answers stop** — check the logs for a paused integration (repeated 401/403): a revoked token or
  a bot that lost access to the channel.
