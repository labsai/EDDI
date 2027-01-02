# Slack Integration

> **Status**: Production-ready · **Since**: v6.0.0

EDDI's Slack integration enables conversational AI agents — including multi-agent group discussions — to operate natively in Slack channels and direct messages. It supports 1:1 agent conversations, live-streamed panel discussions with multiple agents, trigger-keyword routing, and context-aware threaded follow-ups.

## Quick Setup

### 1. Create a Slack App

1. Go to [api.slack.com/apps](https://api.slack.com/apps) → **Create New App**
2. Choose **From a manifest** or **From scratch**

### 2. Configure OAuth & Permissions

Add these **Bot Token Scopes**:

| Scope | Purpose |
|-------|---------|
| `chat:write` | Post messages to channels and DMs |
| `app_mentions:read` | Respond to @mentions in channels |
| `channels:read` | Read channel metadata |
| `channels:history` | Read message events in channels |
| `im:read` | Read direct message metadata |
| `im:history` | Receive DM events |
| `im:write` | Send DM responses |

### 3. Install to Workspace

1. Go to **Install App** → **Install to Workspace**
2. Copy the **Bot User OAuth Token** (starts with `xoxb-`)
3. Copy the **Signing Secret** from **Basic Information**

### 4. Store Credentials in Vault

Store your Slack credentials in EDDI's Secrets Vault:

```bash
curl -X PUT http://localhost:7070/secretstore/secrets/default/slack-bot-token \
  -H "Content-Type: application/json" \
  -d '{"value":"xoxb-your-token-here","description":"Slack bot token"}'

curl -X PUT http://localhost:7070/secretstore/secrets/default/slack-signing-secret \
  -H "Content-Type: application/json" \
  -d '{"value":"your-signing-secret","description":"Slack signing secret"}'
```

With [workspaces](workspaces.md#secrets-and-variables-that-belong-to-a-space) enforced, a team can
keep these in its own space instead (`${vault:<tenant>/slack-bot-token}`). Only a member of that
space may then save a channel integration that names them; anyone else gets a `403` that names the
space.

### 5. Configure Channel Integration

There are two configuration methods. The **recommended** approach uses `ChannelIntegrationConfiguration` (new-style); the legacy `ChannelConnector` on agents is **deprecated** (since 6.1.0, marked for removal) and is converted into a standalone `ChannelIntegrationConfiguration` automatically at startup. Do not author new ones.

#### Recommended: ChannelIntegrationConfiguration

Create a channel integration with trigger-keyword routing:

```bash
curl -X POST http://localhost:7070/channelstore/channels \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Main Slack Channel",
    "channelType": "slack",
    "platformConfig": {
      "channelId": "C0123ABCDEF",
      "botToken": "${vault:slack-bot-token}",
      "signingSecret": "${vault:slack-signing-secret}"
    },
    "defaultTargetName": "default",
    "targets": [
      {
        "name": "default",
        "type": "AGENT",
        "targetId": "your-agent-id",
        "triggers": []
      },
      {
        "name": "panel",
        "type": "GROUP",
        "targetId": "your-group-id",
        "triggers": ["panel", "group", "discuss"]
      },
      {
        "name": "debate",
        "type": "GROUP",
        "targetId": "your-debate-group-id",
        "triggers": ["debate"]
      }
    ]
  }'
```

With this configuration:
- `@EDDI hello` → routes to the default agent
- `@EDDI panel: Should we use microservices?` → triggers the group discussion
- `@EDDI debate: REST vs GraphQL` → triggers the debate group

#### Legacy: ChannelConnector on Agent (deprecated)

> Deprecated since 6.1.0 and auto-migrated at startup into standalone integrations; shown only so you can recognise old configs.

Add a `ChannelConnector` to your agent configuration:

```json
{
  "channels": [
    {
      "type": "slack",
      "config": {
        "channelId": "C0123ABCDEF",
        "botToken": "${vault:slack-bot-token}",
        "signingSecret": "${vault:slack-signing-secret}",
        "groupId": "optional-group-id-for-discussions"
      }
    }
  ]
}
```

> **Note**: When both a `ChannelIntegrationConfiguration` and a legacy `ChannelConnector` cover the same `channelId`, the new-style config always wins.

> **Note**: With `authorization.enabled=true` only an `eddi-admin` may add, change or remove a connector; see [below](#rules-for-legacy-connectors).

> **Note**: A `groupId` makes the channel a standing route into that group, so deploying the agent requires USE on the group, the same rule the channel API applies to a group target (403 otherwise).

### 6. Enable Direct Messages (App Home)

For the bot to accept DMs, you must enable the Messages Tab:

1. Go to **App Home** → **Show Tabs**
2. Enable **Messages Tab** (toggle on)
3. ✅ Check **"Allow users to send Slash commands and messages from the messages tab"**

> ⚠️ If this checkbox is unchecked, users will see "Sending messages to this app has been turned off" and cannot DM the bot.

### 7. Enable Event Subscriptions in Slack

> ⚠️ **This step must come last.** When you set the Request URL, Slack immediately sends a signed `url_verification` challenge. EDDI verifies this using the signing secrets from step 4. If no agent is configured yet, verification fails and Slack rejects the URL.

1. Go to **Event Subscriptions** → Enable
2. Set the **Request URL** to: `https://<your-eddi-host>/integrations/slack/events`
3. Slack will verify the URL (you should see a green checkmark)
4. Subscribe to **Bot Events**:
   - `app_mention` — triggers when the bot is @mentioned in a channel
   - `message.im` — triggers on direct messages to the bot
   - `message.channels` — enables thread-reply continuity without @mention. The bot answers an unmentioned reply **only in a thread it already takes part in** (see [When the bot answers](#when-the-bot-answers)); replies in threads between people are ignored
5. Click **Save Changes**

---

### 8. Approval buttons (optional, HITL)

To use Slack buttons for human-in-the-loop approvals, enable **Interactivity & Shortcuts** in the Slack app and set the **Request URL** to `https://<your-eddi-host>/integrations/slack/interactive`. Set `hitlApprovalChannel` and `hitlApproverUserIds` (the approvers' Slack user ids; without it EDDI renders no buttons and the approval is notification-only) in the integration's `platformConfig`. See [HITL → Slack Integration](hitl.md#slack-integration) for the keys and scopes. Pauses that no Slack thread started — scheduled runs, team cadences, webhook-triggered agents, REST and MCP conversations — get the same card when the agent or group names this integration in `hitlConfig.notify.slack.integration` (or the operator sets `eddi.slack.hitl.notify.default-integration`): see [Slack cards for pauses started anywhere](hitl.md#slack-cards-for-pauses-started-anywhere).

A change to the integration — a new `hitlApprovalChannel`, approvers, targets, a deleted integration — is signalled to the router of the replica that saved it when the stored integration is written, so that replica re-reads the integrations on its next lookup instead of waiting for the refresh. That is best effort, not a guarantee that the very next pause sees it: the router discovers integrations through their descriptors, which are written just after, so a lookup that lands between the two writes can still serve the previous settings until the next refresh (at most 60 seconds). Other replicas of a cluster read it at their next refresh of the integration cache, within 60 seconds; until then a pause handled there still uses the previous settings (a card may go to the old channel, or is not posted with a `no_channel` warning if the channel was only just added).

The Slack timeouts and retry counts above are configurable through `eddi.slack.*`; see the [Configuration Reference](configuration-reference.md).

## Architecture

```
Slack Workspace(s)                       EDDI Cluster
─────────────────                        ─────────────────────────
┌─────────────┐   Events API (HTTPS)    ┌─────────────────────────┐
│ Slack App    │ ───────────────────────→│ RestSlackWebhook        │
│ (per wksp)   │                         │   ├─ Try all secrets    │
└─────────────┘                         │   └─ Dedup events       │
                                        └───────────┬─────────────┘
                                                    │ async
                                        ┌───────────▼─────────────┐
                                        │ SlackEventHandler        │
                                        │   ├─ Route via triggers  │
                                        │   ├─ DM fallback         │
                                        │   └─ Per-channel token   │
                                        └───────────┬─────────────┘
                                                    │
                              ┌──────────────────────┼───────────────────┐
                              ▼                      ▼                   ▼
                    ┌─────────────────┐   ┌──────────────────┐  ┌───────────────┐
                    │ ConversationSvc │   │ GroupConvSvc     │  │ SlackWebAPI   │
                    │ (1:1 agent)     │   │ (multi-agent)    │  │ (post msgs)   │
                    └─────────────────┘   └──────────────────┘  └───────────────┘
```

### Key Components

| Component | Responsibility |
|-----------|---------------|
| `RestSlackWebhook` | JAX-RS endpoint, multi-secret signature verification, URL challenge, event dispatching |
| `SlackSignatureVerifier` | HMAC-SHA256 verification with multi-secret support and 5-minute replay protection |
| `SlackEventHandler` | Core event logic: DM/channel routing, trigger keywords, group triggers, follow-up detection |
| `ChannelTargetRouter` | Maps Slack channels → agents/groups with trigger-keyword matching and credential resolution |
| `SlackGroupDiscussionListener` | Streams multi-agent discussions into Slack with header+thread UX |
| `SlackWebApiClient` | HTTP client for `chat.postMessage` with Markdown→mrkdwn conversion |

### Credential Flow

```
ChannelIntegrationConfiguration
  ├─ platformConfig.botToken: "${vault:slack-bot-token}"
  └─ platformConfig.signingSecret: "${vault:slack-signing-secret}"
        │
        ▼
ChannelTargetRouter (60s cache refresh; a save on this replica refreshes it at once;
  │                   a failed read keeps the last one for up to 15 minutes)
  ├─ SecretResolver resolves vault references
  ├─ channelType:channelId → resolved config + targets
  └─ allSigningSecrets set (for webhook verification)
        │
        ├──→ RestSlackWebhook: verify(signature, allSigningSecrets)
        │      then verify(signature, secret of the integration that owns event.channel)
        └──→ SlackEventHandler: postMessage(resolvedBotToken, ...)
```

Only `botToken` and `signingSecret` are resolved; a `${vault:...}` reference in any
other `platformConfig` value stays literal text. A credential whose reference does
not resolve (vault disabled, key missing) is **dropped**, never used as its own
text: an integration without a usable signing secret answers every request with
403, and the verifier refuses an unresolved reference as a key in any case. A bot
token whose secret has `allowedHosts` that do not include `slack.com` is dropped
the same way. The HITL approval card and resume messages are posted only with the
originating integration's own bot token — never with the token of whatever
integration serves the approval channel — and resume messages go only to
conversations Slack itself started (owned by a `slack:` user).

**Signatures are bound to the channel's owner.** The pooled check only proves that
*some* configured Slack app signed the request. Once the body is parsed, an event
for a configured channel must also verify against the signing secret of the
integration (or legacy connector) that owns that channel, otherwise it is rejected
with HTTP 403 — so the holder of one integration's secret cannot drive another
integration's agents. An owned channel whose owner has no signing secret is
rejected rather than re-admitted through the pool. An event in a channel nobody
owns (a DM) is attributed to the integration whose secret actually signed it.
Every route the event then takes must belong to an integration (or legacy
connector) holding the verifying secret, including the two that are found by a
timestamp the sender chooses: a **thread lock** in a DM takes its credentials
only from the app that signed the reply *and* serves the locked target, and a
**group-discussion follow-up** must be posted in the discussion's own channel by
the app that started it. Anything else is dropped and logged.

**Nothing is parsed before a signature is known to be genuine, and bodies are
small.** Both endpoints read at most `eddi.slack.max-body-bytes` (1 MB; Slack's
payloads are a few KB) and answer 413 above it — a declared `Content-Length` over
the limit is refused before the body is read at all. The interactivity endpoint
refuses a request without `X-Slack-Signature`/`X-Slack-Request-Timestamp`, with a
stale timestamp, or when no Slack signing secret is configured, before it decodes
anything; it then verifies the raw body against the pool of configured secrets,
and only then reads the payload to find the integration that owns the decision,
whose secret alone must verify it again.

---

## Features

### 1:1 Agent Conversations

@mention the bot in a channel:

```
@EDDI What's our Q4 revenue forecast?
```

The bot responds in a thread under the user's message.

Each thread keeps one EDDI conversation. When that conversation has **ended** — the idle sweep
ends inactive conversations, and so does undeploying its agent version with
`endAllActiveConversations` — or no longer exists, the next message in the thread starts a fresh
conversation instead of being refused, and is answered there. If the old conversation ended because
its agent version was retired, the bot first says so in the thread ("I've been updated, so I'm
starting a fresh conversation in this thread"); any other end is replaced silently, since the
thread's history is still on screen. What the agent remembers about the user (long-term memory)
carries over; only the conversation's own state starts again. Two messages arriving at once on an
ended thread end up in the same new conversation. See
[Running conversations and new agent versions](deployment-management-of-agents.md#running-conversations-and-new-agent-versions).

### When the bot answers

With `message.channels` subscribed, Slack sends EDDI **every** message of the channel, so the bot decides what is addressed to it:

| Message | Answered? |
|---|---|
| A message that mentions the bot (`@EDDI`, at the start or anywhere in the text) | Yes — through the `app_mention` event |
| An unmentioned top-level channel message | **No** (unless an [observer](#observe-mode-passive-watching) is configured for the channel) |
| An unmentioned reply in a thread the bot **takes part in** | Yes — in a group discussion's thread only for the person who started the discussion (below) |
| An unmentioned reply in a thread the bot does not take part in (a thread between people) | **No** — nothing is sent to the model; counted in `eddi_slack_thread_replies_ignored_total` |
| A direct message | Yes |

The bot **takes part in a thread** when it was mentioned in it, or has answered in it (including an observer's answer). EDDI knows this from the thread's target lock (24 hours, shared across nodes in a cluster) and from the replying user's own conversation mapping for the thread, which is stored in the database. A restart of a single node clears the locks, so afterwards a thread revives for the people who had already talked to the bot in it (their mapping is found and the lock is restored); someone who had not must mention the bot once. An observer's turn counts only once the bot has actually spoken: the observer records the thread's conversation before its turn runs, so until Slack accepts its answer (or somebody mentions the bot in the thread) that record is marked as a silent observer's and makes nobody's reply count. An observer turn that times out, fails or is refused by Slack therefore leaves the thread to its people.

An unmentioned reply in a thread whose target is a **group** continues the discussion that was started in that thread (with the reply as the next round's question) instead of starting a new one — **when the person who started the discussion writes it**. Every further round runs the member agents under that person's identity, with their long-term memory and at their cost, so a reply by anyone else is ignored: it is not added to the discussion, starts none and gets no answer in Slack (a notice would answer every comment two colleagues make to each other in the thread); the log has a line for it. To ask the group something themselves, a colleague mentions the bot in the thread. That starts their own discussion, which is the thread's discussion from then on: they continue it without a mention, and the first person mentions the bot again to start another. The starter is recognised by their EDDI user id, so if the integration's `teamId` is added or changed while a thread is alive, its starter also has to mention the bot once.

A thread keeps the agent or group it started with only while the channel still offers it. When an admin removes that target from the integration (or replaces the legacy connector's agent), the next message in the thread is routed like a new one — to the target its trigger word names, else to the channel's default target — and the thread stays with that one. Renaming a target or changing its triggers does not affect running threads: a target is recognised by its type and id. In a thread of a **direct message**, whose lock is matched with the targets of the app that signed the message, a reply is ignored instead (the log says so); a new message in the DM gets that app's default target. A follow-up under a group discussion's agent message (below) is not affected: its agent is a member of the group, not a target of the channel. When a turn that waits for an approval is decided after its agent was removed from the channel, the channel gets the outcome without the agent's answer (Discord and Teams do the same); a direct message still gets both.

The thread's discussion is remembered for 24 hours, like the thread lock, and shared across nodes in a cluster (in the `CHANNEL` bucket, with the locks). Both periods start again with every reply that continues the discussion; an ignored reply extends neither. A discussion that cannot take a follow-up at that moment — still running, waiting for an approval, closed, deleted or held by its team budget — gets a short notice in the thread and nothing else; mention the bot to start a new discussion. A mention in the thread always starts a new one, and a thread whose discussion is no longer remembered starts a new one as before.

A reply under a **group discussion's agent message** (expanded mode) is a follow-up to that agent. The node that ran the discussion holds its context for **two hours**, in memory. On that node, within that time, anyone's reply there is answered as a follow-up, in a conversation of their own with that agent — it runs as the person who writes, not as the one who started the discussion. Elsewhere — another node of a cluster, after the two hours, after a restart — only a person who has already followed up in that thread is answered: their follow-up conversation is stored in the database and is continued with the same agent. Anyone else's unmentioned reply there is ignored, like any reply in a thread the bot takes no part in.

What an unmentioned thread reply costs EDDI, per reply:

| Reply | Work |
|---|---|
| In a thread the bot takes part in | One thread-lock read (a KV read in a cluster), then the turn |
| In a group discussion's thread, by someone who did not start it | One thread-lock read, one read of the thread's discussion and one database read of its record — no model call |
| Ignored, the first time for this person in this thread | One thread-lock read, a memory lookup, and one database read per target of the channel's integration (for a channel only a legacy connector serves, its one target) plus one for a group follow-up — up to three each, because a mapping written before user ids carried their workspace is looked up under the raw id and the id without a workspace too, so such a thread still revives |
| Ignored again, by the same person in the same thread within 5 minutes | One thread-lock read and a memory lookup — no database read |

"This person has no part in this thread" is remembered on the node for 5 minutes (at most 10,000 entries); it is checked only after the lock, so a mention in the thread — on any node — takes effect at once, and it is forgotten on every node as soon as a conversation for that person and thread is started.

A mention counts only when it names **this bot** (the bot's own user id from the event envelope). A message that mentions another person ("`@alice` look at this") is not a mention of the bot: in a thread the bot takes part in it is answered like any reply, in any other thread it is ignored. A message that mentions the bot is answered once, however Slack delivers it (as `message` and `app_mention`, in either order). If an event envelope carries no bot id, a thread reply that mentions someone is not set aside for `app_mention` (Slack sends none for a mention of another person): it is answered when the bot takes part in the thread, and a mention of the bot that also arrives as `app_mention` is still answered once.

### Direct Messages (DMs)

Send a message directly to the bot — no @mention needed:

```
Hello, what can you do?
```

DMs are automatically routed to the default agent of the Slack integration whose signing secret signed the event — i.e. the Slack app the user DMed. Since DM channel IDs are dynamic (unique per user-bot pair), they don't need explicit channel configuration. A DM signed by a legacy per-agent connector goes to the legacy connector holding that secret, never to a new-style integration. Replies in a DM thread keep the thread's agent and are answered with the credentials of the app that signed them, provided that app serves the agent.

A DM's channel id belongs to no integration, so there is no channel to read a bot token from. Every message the bot sends into a DM — the answer, an error or timeout notice, the help text — uses the bot token of the app that signed the DM. For a DM signed by a legacy per-agent connector, whose signing secret several connectors may share (one Slack app distributed to several workspaces has one secret and a token per workspace), a notice is sent only when all those connectors hold the same token.

The outcome of an approval is posted later, without an event to read the signer from. The app that signed the DM is therefore recorded with the thread's conversation mapping (`channelSigner`: the integration's name, or the legacy connector's channel), and the outcome is posted with exactly that app's token — if that app has no usable token any more, nothing is posted. A conversation started before this was recorded falls back to the one app that serves the conversation's agent in the user's workspace — counting apps whose token is not usable — and if there is not exactly one, nothing is posted rather than guessed; the log says so once, naming only ids.

> **Note**: DMs use `message.im` events (Slack does not fire `app_mention` in DMs). Make sure `message.im` is subscribed in your Slack app's event settings.

### Trigger Keywords

Use colon-delimited trigger keywords to route to specific targets:

```
@EDDI panel: Should we adopt microservices?     → routes to "panel" target
@EDDI debate: REST vs GraphQL                   → routes to "debate" target
@EDDI architect: Review this design              → routes to "architect" target
```

Triggers are case-insensitive. The text after the colon becomes the message sent to the target agent/group. Messages without a trigger keyword route to the default target. A trigger with nothing after it (`@EDDI architect:`) asks nothing: it is answered with the list of targets, and no agent or group runs.

Type `@EDDI help` to see available trigger keywords for the channel.

### Observe Mode (passive watching)

Everything above needs the bot to be addressed: a top-level channel message
with no `@EDDI` is ignored. An **observer** is the one exception. Set
`observeMode` on a target and it also sees plain channel traffic, and answers
in a thread under the message it reacted to.

```json
{
  "name": "incident-watch",
  "type": "AGENT",
  "targetId": "<agentId>",
  "observeMode": true,
  "observeConfig": {
    "triggerKeywords": ["incident", "outage", "sev1"],
    "triggerMimeTypes": ["application/pdf"],
    "cooldownSeconds": 60,
    "maxDailyResponses": 50,
    "maxCostPerDay": 5.0
  }
}
```

Every reply passes four gates, in this order:

1. **Trigger** — a keyword appears anywhere in the message (case-insensitive
   substring), or the message carries a file of a listed MIME type. Leave both
   lists empty and the observer watches *everything* in the channel, which is
   what the rest of this list exists to make survivable.
2. **Cooldown** — `cooldownSeconds` since this observer last replied in this
   channel. Not reset at midnight: it is a spam guard, not a daily allowance.
3. **Daily count** — `maxDailyResponses` per UTC day.
4. **Daily cost** — `maxCostPerDay` per UTC day.

The order matters when reading
`eddi_channel_observe_decisions_total{reason=...}`: an observer that did not
match is reported as `NO_TRIGGER`, never as throttled.

Notes and current limits:

- **An observer cannot also be the channel's `defaultTargetName`.** The default
  is what an unmatched *mention* falls back to; an observer answers traffic it
  was never addressed in. One target doing both would answer half its messages
  outside its own cooldown and caps, so the pairing is refused at save time.
- **`AGENT` targets only.** `maxCostPerDay` is measured against the per-turn
  cost the engine attributes to a 1:1 conversation; there is no equivalent for
  a group discussion, so a `GROUP` observer is rejected at save time rather
  than run with its primary control unenforceable.
- **Cost means tool spend.** `ToolCostTracker` is the engine's only cost
  tracker and it accumulates `@Tool` executions, so an observer that only talks
  to an LLM accrues `$0.00` and is bounded by `maxDailyResponses`. Same
  quantity, and the same caveat, as the cost a scheduled fire logs.
- **Every limit is per node.** The counters live in the engine's in-process
  Caffeine cache, which is not shared between replicas — in cluster mode
  (`eddi.messaging.type=nats`) too. Three replicas behind a
  load balancer therefore allow three times `maxDailyResponses`, three times
  `maxCostPerDay`, and three replies inside one cooldown — one per node. Size
  the numbers per node, or run observers on a single replica if the ceiling has
  to be exact for the deployment.
- **The allowance is spent on commit, not on success.** A turn that fails still
  used a reply, so a failing observer cannot retry all day. The reply is booked
  in the same compare-and-set that grants it, so two messages arriving together
  on one node cannot both be told there is room for one more.
- **System messages are not observed.** Joins, leaves, topic and name changes
  and pins arrive as ordinary `message` events with a human author. An observer
  acts only on a plain message or a `file_share`, so it does not answer "@someone
  has joined the channel".
- **A message that mentions the bot is not observed.** With both
  `message.channels` and `app_mention` subscribed, a channel mention arrives as
  two events, in no guaranteed order. `app_mention` is the one that routes — by
  event type, not by which lands first — so observing the `message` copy would
  answer the same sentence twice. The bot's own user id comes from the event
  envelope's `authorizations`, so a mention anywhere in the text is recognised
  and a mention of somebody else is not.

  An envelope carrying no bot authorization falls back to treating *any* `<@…>`
  anywhere in the text as possibly the bot's, because it cannot tell the bot
  from anyone else. That errs one way only: a message mentioning any user is
  left unobserved. It suppresses some observer replies rather than risking a
  duplicate one.
- **The dollar ceiling is approximate by nature.** A turn's cost exists only
  once it has run, so spend already in flight is not yet booked against the day,
  and the ceiling can be exceeded by the cost of the turns running when it is
  crossed. A turn that pauses for approval is priced when it pauses, so what the
  approved half spends is never charged. `maxDailyResponses` is the bound that is
  exact — per node.
- **Several observers in one channel**: the first one whose triggers match
  answers. If that one is throttled the message is dropped rather than passed
  to the next — otherwise a second watcher would answer precisely *because* the
  first was rate-limited.
- **Replying to an observer continues with that observer.** Its reply opens a
  thread, and that thread is locked to it — otherwise answering the watcher
  would reach the channel's default target instead. Messages in that thread are
  addressed to it, so they route as ordinary conversation and do not spend the
  observe allowance.
- Bot messages are filtered before any of this, so two observers in one channel
  cannot answer each other.
- Omitting `observeConfig` on an observer stores the defaults above rather than
  leaving it uncapped.

### Multi-Agent Group Discussions

When a trigger keyword routes to a GROUP target, a multi-agent panel discussion starts. All configured agents in the group participate in a live discussion streamed to Slack.

#### UX Pattern: Header + Thread

All discussion styles use the same UX pattern — **header at channel level, full content in thread**:

```
User: @EDDI panel: Should we rewrite in Rust?

🗣️ *round table discussion started* — 3 agents participating
> _Should we rewrite in Rust?_

🟢 *Backend Expert*
_Rust would give us memory safety and performance..._ (preview)
  └─ [full response in thread]
  └─ 💬 *Frontend Expert* → *Backend Expert*: I agree on safety, but... (peer feedback)

🟢 *Frontend Expert*
_From the frontend perspective, the tooling is still maturing..._
  └─ [full response in thread]
  └─ 🔄 *Frontend Expert (revised)*: After hearing feedback... (revision)

📋 *Panel Synthesis* (by Moderator)
_The panel recommends a hybrid approach..._ (preview)
  └─ [full synthesis in thread]
```

This pattern keeps the channel scannable while preserving full discussion detail in threads.

#### Discussion Styles in Slack

Each style produces a distinct phase flow, but all use the same header+thread UX:

| Style | Phases | Slack Behavior |
|-------|--------|---------------|
| **ROUND TABLE** | Initial Opinions → Discussion (×`maxRounds`-1, default 1) → Synthesis | Each agent posts a channel header; moderator synthesizes |
| **PEER REVIEW** | Opinion → Critique → Revision → Synthesis | Peer feedback threads under the target agent's header |
| **DEVIL'S ADVOCATE** | Opinion → Challenge → Defense → Synthesis | Challenger threads under the original agent's header |
| **DEBATE** | Pro Arguments → Con Arguments → Rebuttals → Judge | PRO and CON agents post separate headers; rebuttals thread under opponents |
| **DELPHI** | Anonymous Round 1 → Round 2 (convergence) → Synthesis | Each round's opinions post as headers; convergence visible across rounds |
| **TASK FORCE** | Plan → Execute → Verify → Synthesis | Moderator posts plan; agents post task results; verifiers thread under targets; synthesis |
| **NEGOTIATION** | Positions & Interests → Opening Proposals → Bargaining → Arbitration (skipped once agreement is reached) → Synthesis | Each agent posts its position and proposals as channel headers; moderator arbitrates and synthesizes |

#### TASK_FORCE Events in Slack

The `SlackGroupDiscussionListener` handles TASK_FORCE-specific events:

| Event | Slack Rendering |
|-------|----------------|
| `onTaskPlanCreated` | Posts "📝 *Task plan created*" (or "pre-configured") with numbered task list and assignments |
| `onSpeakerComplete` (EXECUTE phase) | Each agent's task result posts as a channel-level header + thread reply |
| `onTaskVerified` | Posts ✅/❌ with task subject, pass/fail status, and moderator feedback |
| `onGroupComplete` | Posts "📋 *Panel Synthesis*" with preview + full content in thread |

#### Peer Feedback Threading

In styles with agent-to-agent feedback (PEER_REVIEW, DEVIL_ADVOCATE, DEBATE), feedback is posted as a **thread reply under the target agent's channel header**. This creates a natural conversation flow:

```
🟢 *Alice*                         ← channel-level header
  └─ I believe we should...        ← full response (thread)
  └─ 💬 *Bob* → *Alice*: I disagree because...    ← peer feedback (thread)
  └─ 💬 *Carol* → *Alice*: I agree, and also...   ← peer feedback (thread)
  └─ 🔄 *Alice (revised)*: After hearing feedback...  ← revision (thread)
```

### Context-Aware Follow-ups

After a discussion, users can reply in an agent's thread to ask follow-up questions:

```
Alice's header: 🟢 *Alice*
  └─ [original contribution]
  └─ 💬 Bob → Alice: I disagree...
  └─ User: "Alice, can you address Bob's concerns?"
  └─ Alice: [responds with full context of the discussion + peer feedback]
```

The follow-up system:
1. Detects the thread reply is under an agent's message
2. Retrieves the agent's discussion context (contribution + feedback received)
3. Injects that context into the prompt
4. Routes to the correct agent for a contextual response

### Markdown Conversion

Agent responses often contain standard Markdown. The `SlackWebApiClient` automatically converts to Slack's `mrkdwn` format at the egress point:

| Markdown | Slack mrkdwn |
|----------|-------------|
| `**bold**` | `*bold*` |
| `# Heading` | `*Heading*` (bold) |
| `~~strike~~` | `~strike~` |
| `---` | `───────────` (Unicode line) |
| Tables (`\| col \|`) | Wrapped in `` ``` `` code blocks |
| Code blocks | Preserved unchanged |

---

## Enterprise & Clustering

### Multi-Workspace Support

Each `ChannelIntegrationConfiguration` can use different bot tokens and signing secrets, allowing a single EDDI instance to serve multiple Slack workspaces. The `ChannelTargetRouter` caches all credentials; the webhook first checks the signature against all known signing secrets, then against the secret of the integration that owns the event's channel.

### Slack User Identity

A Slack user is stored in EDDI as `slack:<team_id>:<user_id>` (for example
`slack:T024BE7LD:U0ALICE`) — the id that owns their conversations, long-term
memories and GDPR records. Earlier releases used the raw Slack user id
(`U0ALICE`), which shares a namespace with OIDC principals and REST callers: a
Keycloak user whose principal equalled a Slack id shared that Slack user's
memories and passed ownership checks on their conversations. Slack ids are also
only unique per workspace.

The `team_id` is the workspace **Slack vouches for**, never the one the event
payload claims: a signing secret proves which integration signed the event, not
which workspace it came from, so its holder could otherwise put any `team_id` in
the payload and reach another workspace's users. It is the integration's declared
`platformConfig.teamId` once Slack confirms it (next paragraph), and for an
integration that declares none it is the workspace Slack reports for the
integration's bot token. An event whose `team_id` (or `event.team`) disagrees
with that workspace is rejected with HTTP 403. An id is never built without a
workspace.

The declaration itself is checked too. EDDI asks Slack
(`auth.test` with the integration's bot token) which workspace the token belongs
to, and honours the declared `teamId` only when the two agree. Otherwise the event
is rejected with HTTP 403 (and a WARN naming the declared workspace). The answer is
cached per token for an hour, a refusal for five minutes. If Slack cannot be reached
the event is answered 503, and Slack delivers it again. `teamId` must look like a
Slack workspace id (`T` and upper-case letters or digits).

A save is refused (400) when it declares a `teamId`, or uses a `botToken` or
`signingSecret` vault reference, that another Slack integration already declares or
uses, unless the saver may edit that other integration. The same holds for a
`botToken` or `signingSecret` reference that the legacy `channels` connector of a
deployed agent uses, and for an integration that serves the workspace of such a
connector's bot token (a legacy connector declares no workspace, so its users are
named in its token's): it needs edit access to that agent, except in an
integration that is already stored with the reference and whose `teamId`,
`botToken` and `signingSecret` did not change. Every spelling of a reference counts as
the same one (`${vault:x}`, `${eddivault:x}`, `${vault:default/x}`). A team running several
channel integrations of one Slack app edits all of them and is not affected; an
administrator never is. What is compared is the `teamId` you declare with the
workspace the other integration serves: its own `teamId`, else the workspace of
its bot token. If the other integration's token cannot be read from the vault at the
moment, or Slack cannot be asked about it, the save answers 503 and nothing is
stored; retry. An edit that leaves `teamId`, `botToken` and `signingSecret` as they
are asks for no other integration's token. If it stays that way, an administrator checks that integration's bot
token. A token whose secret does not exist, or may not be sent to Slack
(`allowedHosts`), has no workspace and stops nobody's save.

**When `teamId` has to be entered.** If there is a Slack integration or legacy
connector you may not edit, a new integration needs a `teamId`: without one the
save answers 400 with `error: "SLACK_TEAM_ID_NEEDED"` and says so. The same goes for a
save that changes the `botToken` or the `signingSecret` or removes the `teamId`, and
for a copy (enter the `teamId` in the original first). An edit that leaves them as
they are, in whatever spelling, is saved as before. In the Manager it is the field
**Workspace ID** of the integration. To find the id, open Slack
in a browser: it is the part of the address after `app.slack.com/client/` that
starts with `T`. An administrator can save without it. A `teamId` the bot token
does not belong to is stored, but every event is rejected (previous paragraph).

**An integration without `teamId`.** Its users are named with the workspace Slack
reports for its bot token (`auth.test`, cached like the check above), in owned
channels and DMs alike, and for a legacy `channels` connector too. It therefore
needs a **valid bot token**: while Slack does not confirm a workspace for the
token, every event of that integration is rejected with HTTP 403 and a WARN that
says to set a valid `platformConfig.botToken`. A save of such an integration
still succeeds, so it can be completed later (unless the `teamId` is needed for a
comparison, see above). The answer has a code in `X-Eddi-Warnings` and a sentence
in the body's `warnings`:

- *An administrator saves:* EDDI asks Slack about the token. When the workspace
  could not be determined the code is `slack-workspace-unconfirmed`. It is the
  same whether the secret is missing or not readable, Slack refused the token, or
  Slack did not answer; the administrator can check the secret in the vault.
- *Anybody else saves:* the code is always `slack-workspace-from-token`, a hint
  that the workspace comes from the bot token and that messages arrive once Slack
  confirms it. The token is not looked at, so the hint says nothing about it. If
  no messages arrive, ask an administrator to check the token.

Declaring `teamId` remains
possible and changes nothing about the ids.

**Upgrading from 6.7.** Up to 6.7 an integration without `teamId` named its users
`slack:<user_id>`, one namespace shared by every such integration. Those ids are
no longer produced. At startup a `[SLACK]` warning lists the integrations
concerned. Legacy `channels` connectors come from deployed agents, which are
still being deployed while the list is made; the line says that they may be
missing from it, and they are held to the same rule. For their users:

- *Ongoing threads in a channel* keep their conversation: the thread's mapping is
  found under the old id and re-keyed, as for raw ids below. Direct messages are
  not adopted (in a DM the sender chooses every part of the thread's key).
- *Group discussions* that were running go on for the person who started them:
  their reply in the discussion's thread continues it, and a follow-up under a
  member agent's message continues that conversation. An old id names no
  workspace, so it counts only where the stored thread record names the same
  integration and the reply is signed by that integration's app, in a channel the
  integration owns. Where that cannot be told, the reply is not answered: in a
  channel only a legacy connector serves, and for a follow-up whose stored record
  does not say which app started it. **Mention the agent again** in the thread;
  that starts a new discussion or conversation under the current id.
- *New conversations* are owned by `slack:<team_id>:<user_id>` and do not read
  the memories stored under `slack:<user_id>`. An administrator copies a person's
  memories once, naming the workspace:

  ```bash
  curl -X POST "http://localhost:7070/usermemorystore/memories/slack/teamless-copy?slackUserId=U0ALICE&teamId=T024BE7LD"
  # → {"from":"slack:U0ALICE","to":"slack:T024BE7LD:U0ALICE","copied":7,"alreadyThere":0,…}
  ```

  It copies, never moves, and keeps an entry the new id already has. What was
  judged about an entry goes with it: a contested one stays contested, and a
  superseded one names the copy of its replacement. A superseded entry whose
  replacement is not among the new id's entries is left out and counted in
  `supersededNotCopied`, because alone it would read as the current value. Remove the
  old entries afterwards with `DELETE /usermemorystore/memories/slack:U0ALICE`.
  Nothing a Slack event carries ever triggers a copy: which workspace an old id
  belonged to is the administrator's knowledge, not the sender's claim.
- *GDPR erasure and export* of such a person address both `slack:<user_id>` and
  `slack:<team_id>:<user_id>`.

What is checked is the workspace of the integration's token and its signing
secret. Two Slack apps installed in the same workspace are told apart only when
each has an integration here, so give every workspace you use an integration of
its own.

Data stored under the raw id keeps working, without a migration step:

- **Ongoing threads** — the thread's conversation mapping is found under the raw
  id, re-keyed to the namespaced id, and the thread keeps its conversation. That
  conversation still carries the raw id as its owner (it is not rewritten), so it
  keeps loading the memories it always did. A mapping is taken over only in a
  channel an integration owns, and only when the same Slack app started it (or it
  was stored before the app was recorded); never in a direct message.
- **New conversations** — are owned by the namespaced id and do **not**
  inherit long-term memories stored under the raw id. Those entries are not
  moved: the raw id carries no workspace and shares a namespace with every other
  identity source, so a move keyed on an event's claims could relocate another
  user's memories. They stay under the raw id, where the legacy conversations
  that own them keep loading them.

For **GDPR erasure or export** of a Slack user, address the namespaced id; until
their legacy conversations have ended, also address the raw id. Group
discussions started from Slack are owned by the namespaced id. The audit label
`decidedBy` of a Slack HITL decision is the namespaced id too, when Slack confirms
the clicker's workspace for the integration's bot token; otherwise, and in
entries written up to 6.7, it is `slack:<userId>`. An erasure or export of the
namespaced id covers both forms.

Slack HITL approval buttons are bound to the card they were posted on: each
card's buttons carry a random card id that is recorded with the card, and a
click is accepted only from the card recorded for the conversation's (or
group's) current pause. An older card of the same conversation cannot approve a
newer pause, and a button without a card id — a card posted before this
binding — is refused. The button value is `<integration>|<subject>|<cardId>`, so an
integration name may not contain `|` (refused on save; an integration stored
earlier with one gets approval cards without buttons until it is renamed). A card
Slack does not accept — the bot was never invited to `hitlApprovalChannel`, for
example — is logged with the id of the waiting conversation and leaves no record,
so once that is fixed the next message its user writes in the paused thread posts
the card. A click whose decision could not be applied while the request still waits
says so instead of "already resolved" or "Approved". See
[HITL → Slack Integration](hitl.md#slack-integration).

### Retry Logic

The text messages the **event handler** posts — answers, notices, the help text — use **exponential backoff** (3 attempts by default, waiting 500 ms and then 1 s between them; `eddi.slack.api-max-retries` and `eddi.slack.api-retry-base-ms`). Apart from the approval cards, those two settings apply to nothing else: the other posts (listed below) make one attempt, so raising them does not recover, for example, the outcome of an approval that Slack refused. Failed messages are logged but don't crash the event handler.

When Slack rate-limits a message the event handler posts (an answer, a notice, the help text — HTTP 429), EDDI waits for the `Retry-After` Slack names before the next attempt instead of its own shorter backoff — at most 30 seconds, so a worker is never parked for long; a longer request is waited out for 30 seconds and tried again. A `Retry-After` that is not a number of seconds is ignored. The approval cards — of a pause in a Slack thread, of a group discussion, and of the [pause notifier](hitl.md#slack-cards-for-pauses-started-anywhere) — are retried in the same way, except after a connection that was lost once the request may have left: Slack may already have the card. The other messages of a group discussion and the outcome of a resumed approval are posted once and not retried after a 429.

### Slow answers

A turn that does not finish within `eddi.slack.request-timeout-seconds` (default 60) is not abandoned. The thread is told "That is taking longer than 60 seconds. I'll post the answer in this thread when it is ready.", and when the turn completes its answer is posted to the thread — **once**, with the same handling as an answer that came in time (a pause still gets its approval card). If the turn ended in an error the thread gets a failure notice instead, and a turn still running after `eddi.slack.late-answer-window-seconds` (default 900) — counted from the moment the first wait gave up, not from when the notice got through — is given up on with a notice asking the user to ask again. The outcomes are counted in `eddi_slack_late_answers_total{outcome=posted|failed|expired}` ([Metrics](metrics.md#slack-metrics)).

If the turn was dropped because its conversation had ended in the meantime (an undeploy, the idle sweep), the thread gets a fresh conversation and the message is sent to it again — as it would be in time — and that answer is waited for within what is left of the window, without a second "taking longer" line. A message sent while an earlier one of the same thread is still running waits behind it, so it usually gets its own "taking longer" line too.

Waiting costs a callback on the turn and an entry in the JVM's shared delay scheduler for the window — no thread or timer of EDDI's own — and at most 200 turns are waited for at once on a node; past that, or with `eddi.slack.late-answer-window-seconds=0`, the thread gets the former notice ("ask again in a moment, or raise `eddi.slack.request-timeout-seconds`") and a late answer is not posted. Pending late answers live in memory: a restart of the node drops them, and so does shutting it down.

An [observer](#observe-mode-passive-watching) is never announced as late — nobody addressed it. Its turn is waited for silently, up to the window on top of the request timeout; the answer is posted (and the thread locked to the observer) only if it comes. Its whole spend is charged to its daily budget: a turn still running after the window posts nothing, and what it spends after that is charged when it ends.

### Who can reach what

The Slack integration scopes by **channel**, not by person. A channel message reaches only the targets of the integration that owns the channel. A **direct message** is not tied to any channel: it is routed by the Slack app that signed it (the app the user DMed) to that integration's default target — or, with a trigger keyword, to any of that integration's targets. So every member of the workspace who can DM the app reaches every target of its integration, whatever channels the integration lists, and EDDI has no per-target or per-user access control of its own on this path; restrict who can install or message the app in Slack if that matters. This is current behaviour, documented here; it is not changed by the thread and mention rules above.

### Testing against a fake Slack

`eddi.slack.api-base-url` (default `https://slack.com/api/`) is where EDDI sends every Web API call, so a Slack-compatible test double can stand in for Slack: point it at `http://localhost:<port>/api/` (plain `http` is accepted for a loopback address only; anything else must be `https`). The value is checked at startup. **Every bot token of every Slack integration is sent to that URL** — setting it is a deployment-level trust decision, never something to point at a host you do not operate. A vaulted bot token whose `allowedHosts` names only `slack.com` is not used while the URL points elsewhere; add the test double's or proxy's host to the secret's `allowedHosts` if it should be. EDDI's own tests use an in-process fake of this API (`FakeSlackApi`) to run the client and the event handler through posted answers, `ok:false`, rate limits and late answers. See the [Configuration Reference](configuration-reference.md#slack).

### Event Deduplication

Slack retries webhook deliveries on timeout. EDDI uses an in-memory cache (`ICache`, shared through the `DEDUP` bucket in a cluster) to deduplicate events by `event_id`, preventing duplicate processing. A message that mentions the bot arrives as two events with different ids (`message` and `app_mention`); a second key, `msg:<workspace>:<channel>:<ts>`, makes them one turn. The cache keeps both for 10 minutes and is sized for about 100 keys per second (120,000 entries), so a key outlives Slack's retries under load.

### Follow-up Memory Management

Active group discussion contexts use EDDI's `ICache` infrastructure with **TTL-based expiration** (2 hours for group listeners, 10 minutes for event dedup). This prevents unbounded memory growth from long-lived discussions.

### Thread Safety

- `ChannelTargetRouter` uses volatile reference swaps with a compare-and-set refresh gate — one thread refreshes, the others are served from the previous read, so there is no thundering herd on cache expiry. Only before the first read has succeeded there is nothing to serve from: requests that arrive during that read wait for it, for at most 2 seconds
- Event processing runs on virtual threads — non-blocking, scales to thousands of concurrent events
- The `CountDownLatch` in `SlackGroupDiscussionListener` signals completion cleanly without polling

### When the Database Does Not Answer

The router reads the integrations and the legacy `ChannelConnector` entries separately, and every document on its own. What cannot be read **stays as it was last read**, for at most 15 minutes; what was read is applied, so a deleted integration disappears even while another document is unreadable. Only the current version is kept: when the listing names a newer version that cannot be read, or the integration was saved or deleted on this instance, the version read before is not used any more and the channel is unknown until the new one can be read. In the first case the log says that a newer version exists. A refresh that could not read everything is repeated after 5 seconds, then after 10, 20, 40 and 60, and logs one WARN naming the integrations (or agents) it could not read. After the 15 minutes (counted from the last successful read of that document) the channel is unknown until a read succeeds: Slack events are refused with `403`, as they are when an instance starts without its database. A vault change still takes effect during such an outage: the credentials of a kept integration are resolved again.

### Cluster Considerations

When running EDDI as a multi-instance cluster behind a load balancer:

Run several replicas in cluster mode (`eddi.messaging.type=nats`, see [Clustering](clustering.md)); with the default in-memory messaging EDDI is single-replica.

1. **Webhook Delivery**: Slack sends each event to ONE URL, and the load balancer routes it to any replica. Slack retries an event it considers undelivered, possibly to another replica, so event deduplication is cluster-wide: the event id is claimed with one atomic `putIfAbsent` on a NATS JetStream KV bucket, and only the replica that claims it processes the event. The per-channel thread locks are shared the same way.

2. **Conversation State**: Conversations are stored in the database and every turn takes the conversation's cluster-wide lease, so any replica handles a follow-up message, in order.

3. **Group Discussion Affinity**: A group discussion runs on the replica that received the trigger, and `SlackGroupDiscussionListener` streams from there directly to the Slack API. Follow-up context is cached on that replica, so an unmentioned reply under an agent's message that reaches a different replica is handled as described in [When the bot answers](#when-the-bot-answers): a person who has already followed up in that thread has a stored follow-up conversation, which is continued with the same agent; anyone else's first unmentioned reply there is ignored (that replica holds no group listener, no thread lock and no mapping for them) and they must mention the bot. Routing follow-ups to the discussion's replica is not implemented.

4. **Integration edits**: a channel integration saved on one replica is served there at once; the others pick it up within their 60-second integration-cache refresh (there is no cross-replica invalidation), so for up to a minute two replicas can route with different settings. That bound needs the other replica to read the database: while it cannot, it keeps serving what it last read, a removed target or a deleted integration included, for up to 15 minutes after that read (see [When the Database Does Not Answer](#when-the-database-does-not-answer)).

5. **When NATS is unreachable**: deduplication degrades to the replica's own cache, so a Slack retry that lands on another replica may be answered twice; the rest keeps working as described in [Clustering](clustering.md).

---

## Configuration Reference

### ChannelIntegrationConfiguration (Recommended)

```json
{
  "name": "Production Slack",
  "channelType": "slack",
  "platformConfig": {
    "channelId": "C0123ABCDEF",
    "botToken": "${vault:slack-bot-token}",
    "signingSecret": "${vault:slack-signing-secret}"
  },
  "defaultTargetName": "default",
  "targets": [
    {
      "name": "default",
      "type": "AGENT",
      "targetId": "agent-id",
      "triggers": []
    },
    {
      "name": "panel",
      "type": "GROUP",
      "targetId": "group-id",
      "triggers": ["panel", "group"]
    }
  ]
}
```

| Key | Required | Description |
|-----|----------|-------------|
| `channelType` | ✅ | Must be `"slack"` |
| `platformConfig.channelId` | ✅ | Slack channel ID (e.g., `C0123ABCDEF`). One integration per channel across the deployment: a second one is refused with 400, and a save whose check cannot read the stored integrations is refused with 503 — retry it |
| `platformConfig.botToken` | ✅ | Bot User OAuth Token. Use vault reference. |
| `platformConfig.signingSecret` | ✅ | Slack Signing Secret. Use vault reference. Sharing one with another integration needs edit access to that integration ([why](#slack-user-identity)). |
| `platformConfig.teamId` | ❌ | Slack workspace id (`T…`). Honoured only when the bot token belongs to it (checked with `auth.test`); events claiming another workspace are rejected. Without it, the workspace is the one Slack reports for the bot token, which then has to be valid — see [Slack User Identity](#slack-user-identity). |
| `defaultTargetName` | ✅ | Name of the target used when no trigger keyword matches |
| `targets[].name` | ✅ | Target name (must match `defaultTargetName` for the default) |
| `targets[].type` | ✅ | `AGENT` or `GROUP` |
| `targets[].targetId` | ✅ | Agent ID or Group Config ID |
| `targets[].triggers` | ❌ | List of trigger keywords (case-insensitive) |
| `targets[].observeMode` | ❌ | `true` makes an `AGENT` target answer plain channel traffic — see [Observe Mode](#observe-mode-passive-watching) |
| `targets[].observeConfig` | ❌ | `triggerKeywords`, `triggerMimeTypes`, `cooldownSeconds` (default `60`), `maxDailyResponses` (default `50`), `maxCostPerDay` (default `5.0`) |
| `platformConfig.hitlApprovalChannel`, `platformConfig.hitlApproverUserIds` | ❌ | Slack approval cards — see [HITL → Slack Integration](hitl.md#slack-integration) |

### Legacy ChannelConnector (on Agent, deprecated)

Deprecated since 6.1.0; EDDI converts these into `ChannelIntegrationConfiguration` documents at startup. Write new configs in the recommended form above.

```json
{
  "type": "slack",
  "config": {
    "channelId": "C0123ABCDEF",
    "botToken": "${vault:slack-bot-token}",
    "signingSecret": "${vault:slack-signing-secret}",
    "groupId": "optional-group-id"
  }
}
```

#### Rules for legacy connectors

Whoever holds a connector's signing secret can sign events that name any user of its workspace, so connectors follow the rules of channel integrations, and stricter ones where they have no equivalent:

- **Only an `eddi-admin` writes them** (with `authorization.enabled=true`). Anybody else who saves an agent whose `channels` differ from the stored version gets a `403`: REST create and update, a merge import, an upgrade or a sync. Unchanged connectors carry over, so an editor can still edit the rest of the agent; plaintext credentials they read as `<redacted: …>` are kept when `channels` comes back as it was read. A duplicate, and an import that creates an agent, comes out **without** the connectors (`X-Eddi-Warnings: LEGACY_CHANNELS_NOT_COPIED`, or a line in the import's `warnings`), unless an administrator makes it.
- **Only an `eddi-admin` puts one into service.** The router serves a connector only after an administrator has approved exactly this connector, by deploying a version that has it to production with `approveChannels=true`: `POST /administration/production/deploy/{agentId}?version=N&approveChannels=true`, or the `approveChannels` argument of the MCP tool `deploy_agent`. The Manager cannot send it. The approval is recorded once the deployment has succeeded (`X-Eddi-Warnings: LEGACY_CHANNEL_APPROVED`) and is for this agent and these settings; a changed channel, token, signing secret or group needs a new one. Every other deployment goes through, an administrator's and the redeployment after saving a prompt included, but an unapproved connector stays silent and the response says so (`LEGACY_CHANNEL_NOT_APPROVED`). With `authorization.enabled=false` every production deployment approves. It makes no difference how a version comes into service: an older one after an undeploy, or one brought back for an open conversation, serves nothing that was not approved. An approval is not withdrawn, also not by taking the connector out of the agent: an approved older version still has it and can come back when the newer one is undeployed. To end a connector for good, rotate the signing secret in Slack; when the connector names it by a vault reference, revoke the bot token instead, since the reference follows the vault to the new secret. The audit ledger records each approval (`CHANNEL-APPROVED`): administrator, agent, version and channel.
- **The bot token must not be movable.** Slack names an event's workspace by the bot token. So a connector whose signing secret its author may know **and** whose `botToken` is a reference they can rewrite (a space's secret, a `${vars:…}` variable, a key that agent setup or a conversation vaulted, a reference to nothing) is neither served nor converted, approved or not. Move the token to a secret an administrator stores in the shared vault, or create a channel integration with `platformConfig.teamId`, which is checked against the token at every event. A literal token is fine. Serving follows this rule whenever `authorization.enabled=true`, the startup migration only with workspaces enforced: without them it converts such a connector, while one approved later is refused.
- **An unapproved connector still reserves** its channel and its Slack identity: a channel integration that uses them is refused to everybody but an administrator.
- **The startup migration converts a connector whose author cannot forge events with it.** It looks at the highest version recorded as deployed to `production`. With workspaces enforced, what decides is who knows the **signing secret**:

  | Signing secret | Converted? |
  | --- | --- |
  | One reference to a secret an administrator stored in the shared vault (`${vault:<key>}`) | yes, also when several teams share the Slack app |
  | Anything else: a literal, a `${vars:…}` variable, a space's secret, a key that agent setup or a conversation vaulted, a reference to nothing | only if its bot token is a literal or an administrator's shared-vault secret, and it shares no Slack workspace, `botToken` or `signingSecret` reference or channel with an integration or agent its owner may not edit |

  A connector that names a secret the agent is not [granted](secrets-vault.md#on-whose-behalf-a-secret-is-resolved) is not converted either, with `eddi.vault.grant-enforcement=enforce`. When two owners' connectors still claim one channel, the one that was served before keeps it. What is not converted is **not served**; an `ERROR` names the agent, its owner, the channel, the reason and what settles it. Usually an administrator deploys that version of the agent once with `approveChannels=true`. If Slack or the vault does not answer, the migration tries again every ten minutes.
- **Only the version in service counts.** A connector is served from the agent's highest `READY` version in production. One on a version whose deployment failed or was refused is not. Its secrets are resolved with that agent's [vault grant](secrets-vault.md#on-whose-behalf-a-secret-is-resolved).
- **One channel, one agent.** When the connectors of two deployed agents name the same `channelId`, the one this instance served first keeps the channel, and an instance that sees both before it served either serves neither and refuses the channel's events. So nobody silently takes a channel over, but who has it is not fixed: after a restart it can be either agent or none, depending on which was deployed first when the router looked, and two instances can differ. Both cases log an `ERROR` naming the agents and the channel.

---

## Retry & Error Handling

### Retry Policy

All outgoing Slack API calls (`chat.postMessage`) use exponential backoff:

| Attempt | Backoff | Cumulative Wait |
|---------|---------|----------------|
| 1 | 0ms (immediate) | 0ms |
| 2 | 500ms | 500ms |
| 3 | 1000ms | 1500ms |

Only **retryable failures** trigger retry:
- HTTP 429 (Rate Limited)
- HTTP 500, 502, 503, 504 (Server Error)
- Network errors (connection refused, timeout, DNS failure)

**Non-retryable failures** (HTTP 200 + `ok:false`) are logged and skipped:
- `channel_not_found` — bot not in channel
- `invalid_auth` — bad token
- `not_in_channel` — bot not invited

### What Happens After Retry Exhaustion

After 3 failed attempts, the message is **permanently lost from the user's perspective**. The system:

1. Logs a structured error for operator alerting:
   ```
   SLACK_DELIVERY_FAILED | channel=C0123 | threadTs=12345.000 | textLength=450 | attempts=3 | error=...
   ```
2. The agent's response **still exists in conversation memory** (MongoDB). Operators can manually retrieve it via the conversation API.
3. The user sees no response in Slack — they can try sending the message again.

**Recommended monitoring**: Set up a log alert for `SLACK_DELIVERY_FAILED` in your observability stack (Grafana, Datadog, etc.) to catch delivery failures.

### Group Discussion Resilience

During a multi-agent group discussion, individual Slack post failures do **not** abort the discussion. The `SlackGroupDiscussionListener` uses a fire-and-forget wrapper (`postSafe`) that catches delivery exceptions and continues. Users may see a missing agent contribution, but the discussion completes and synthesis is delivered.

---

## Troubleshooting

### Bot doesn't respond to @mentions

| Check | Fix |
|-------|-----|
| Integration configured? | Create a `ChannelIntegrationConfiguration` with the channel's `channelId` |
| Bot token configured? | `platformConfig.botToken` should reference a vault key |
| Bot in channel? | Invite the bot to the channel in Slack |
| Event subscription active? | Check **Event Subscriptions** in Slack app settings |
| Request URL verified? | Slack must have verified `https://<host>/integrations/slack/events` |
| Signing secret set? | Without a signing secret, webhook verification fails (HTTP 403) |

### Bot doesn't respond to DMs

| Check | Fix |
|-------|-----|
| "Sending messages has been turned off"? | **App Home** → Messages Tab → ✅ check "Allow users to send Slash commands and messages" |
| `message.im` subscribed? | Add `message.im` to Bot Events in Slack app settings |
| `im:history` scope? | Add `im:history` to Bot Token Scopes and reinstall the app |
| `im:write` scope? | Add `im:write` to Bot Token Scopes and reinstall the app |
| Any Slack integration configured? | DMs route to the default target of the integration whose signing secret signed them |

### Signature verification fails (HTTP 403)

| Check | Fix |
|-------|-----|
| Signing secret correct? | Copy from **Basic Information** in Slack app settings, store in vault |
| Clock drift? | Timestamp validation uses 5-minute window — sync clocks |
| Reverse proxy stripping body? | The raw body must reach EDDI unchanged for HMAC verification |
| No agents configured? | At least one deployed agent must have a Slack integration with `signingSecret` |
| Event in a configured channel? | It must be signed with **that channel's** integration secret. Two integrations on the same channel id, or a channel configured under a different Slack app than the one sending the events, are rejected — the log reads "not signed by the integration that owns it" |

### Messages appear duplicated

Slack retries events up to 3 times if it doesn't receive HTTP 200 within 3 seconds. EDDI deduplicates by `event_id` using an in-memory cache (TTL: 10 minutes). If you see duplicates:
- Check EDDI response time — if pipeline processing blocks the webhook endpoint, Slack will retry
- The webhook endpoint responds immediately (async processing) — if you see slow responses, check network/proxy latency

### Group discussion times out

The Slack handler waits up to `eddi.slack.group-completion-timeout-seconds` (default 300 seconds) for the group discussion, and a single agent turn is bounded by `eddi.slack.request-timeout-seconds` (default 60 seconds; a common cause of "no answer" for slow agents). If the discussion takes longer:
- Check agent LLM response times
- Consider using fewer agents or simpler discussion styles

---

## Building Custom Channel Integrations

This section is a guide for developers building integrations for other platforms (Teams, Discord, Telegram, etc.) based on lessons learned from the Slack implementation.

### Architecture Pattern

Every channel integration follows the same layered pattern:

```
┌─────────────────────┐
│  REST Webhook        │  ← Platform-specific webhook endpoint
│  (RestSlackWebhook)  │     Verify signatures, respond fast, dispatch async
└──────────┬──────────┘
           │
┌──────────▼──────────┐
│  Event Handler       │  ← Core routing logic
│  (SlackEventHandler) │     Dedup, route to agent/group, manage conversations
└──────────┬──────────┘
           │
┌──────────▼──────────┐
│  Channel Router      │  ← Map platform IDs → EDDI agents + credentials
│  (ChannelTargetRouter)│     Trigger-keyword matching, vault-backed secrets
└──────────┬──────────┘
           │
┌──────────▼──────────┐
│  API Client          │  ← Platform's outgoing API (send messages)
│  (SlackWebApiClient) │     Retryable exceptions, Markdown→mrkdwn conversion
└──────────────────────┘
```

### Key Lessons from the Slack Implementation

| Lesson | Why |
|--------|-----|
| **Never catch-and-swallow in the API client** | The retry wrapper in the handler needs to see failures. Throw for retryable, return null for non-retryable. |
| **Always use TTL caches, not just size-based** | Size-based caches keep stale entries indefinitely in low-traffic systems. Use `ICacheFactory.getCache(name, Duration)`. |
| **Use Jackson, not string manipulation** | Manual JSON escaping misses control characters. Manual JSON parsing is fragile. Jackson handles both correctly. |
| **Gate cache refresh with compare-and-set** | Under load, many threads hit the refresh simultaneously. The CAS gate ensures only one thread refreshes. |
| **Use CountDownLatch, not polling** | Polling wastes CPU and has latency. CountDownLatch signals instantly. |
| **Fire-and-forget in listeners** | A failed Slack post should not crash the entire multi-agent discussion. Wrap in try/catch. |
| **Structured exhaustion logs** | After retry exhaustion, log enough context (channel, thread, text length, error) for operator recovery. |
| **Never leak internal IDs to users** | Error messages should be generic. Log the details server-side. |
| **All credentials in config** | Per-channel credentials via vault references. No server-level secrets. |
| **Convert formatting at the egress point** | Markdown→mrkdwn conversion in the API client ensures consistent rendering across all code paths. |
