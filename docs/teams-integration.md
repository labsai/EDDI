# Microsoft Teams Integration

> **Since**: v6.8.0

A **Teams integration** connects an EDDI agent to Microsoft Teams through an Azure Bot. People chat with the bot in
personal chats, group chats and channel threads, and every message they send starts one agent turn; the answer is
posted back in the same conversation. In a group chat or a channel, Teams delivers only messages that @mention the bot
(replies in a thread included): the app does not request the permission to read the others. It is a channel integration with `channelType: "teams"`, so it reuses what
channels already have: the `targets` routing table with trigger keywords, `defaultTargetName`, the Manager's Channels
page and the MCP `create_channel_integration` tool.

EDDI talks to Teams over the Bot Connector REST API directly. No Bot Framework SDK is involved.

## What you need

1. **An Azure Bot resource.** It is mandatory: Teams only delivers to bots registered with the Bot Framework. Create a
   **single-tenant** bot (new multi-tenant bots are no longer offered). Note its **Microsoft App ID** and the tenant id
   of its app registration.
2. **A credential for the app registration.** A certificate is preferred: from 2027-03-01 Microsoft requires
   certificate-based tokens for file access, and a certificate has no secret to leak. A client secret works too.
   [Microsoft 365 Setup](microsoft-365.md#teams-bot) walks through the app registration, the certificate and the
   Azure Bot.
3. **A public HTTPS address for EDDI.** In the Azure Bot, set *Configuration → Messaging endpoint* to
   `https://<your-eddi>/integrations/teams/messages`. Every Teams integration of a deployment shares this one endpoint;
   the token of each request says which bot it is for. For local development use a tunnel (the Bot Framework Emulator
   is archived and does not support single-tenant bots, per Microsoft's
   [provision and publish a bot](https://learn.microsoft.com/en-us/azure/bot-service/provision-and-publish-a-bot) page).
4. **The Teams channel enabled** on the Azure Bot (*Channels → Microsoft Teams*).

## 1. Create the connection

The integration holds no secret. The credential lives in an EDDI [connection](connections.md), which must be:

| Field | Value |
| --- | --- |
| `authType` | `OAUTH2_CLIENT_CREDENTIALS` |
| `binding` | `SERVICE` |
| `oauth.clientId` | the bot's Microsoft App ID, exactly |
| `oauth.tokenUrl` | `https://login.microsoftonline.com/<tenantId>/oauth2/v2.0/token` |
| `oauth.scopes` | `["https://api.botframework.com/.default"]` |
| `oauth.clientAuthMethod` | `private_key_jwt` with the certificate's private key and thumbprint (preferred), or `client_secret_post` / `client_secret_basic` with a vaulted secret |
| `baseUrlAllowlist` | the Bot Connector origin of your cloud: `https://smba.trafficmanager.net` for the commercial cloud; other clouds use other origins ([Microsoft 365 Setup](microsoft-365.md#national-clouds)) |

The token endpoint must be listed in the deployment's credential endpoint allowlist
(`eddi.connections.credential-endpoint-allowlist`), as for any OAuth connection.

`OAUTH2_JWT_BEARER` is not accepted: it is the RFC 7523 §2.1 grant used by Google service accounts, and Entra issues no
app token for it. The certificate path is client credentials with `private_key_jwt`.

## 2. Create the integration

```json
{
  "name": "teams-helpdesk",
  "channelType": "teams",
  "platformConfig": {
    "appId": "11111111-2222-3333-4444-555555555555",
    "tenantId": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
    "connection": "teams-bot"
  },
  "targets": [{ "name": "default", "type": "AGENT", "targetId": "<agentId>", "triggers": [] }],
  "defaultTargetName": "default"
}
```

| Key | Required | Meaning |
| --- | --- | --- |
| `appId` | yes | The bot's Microsoft App ID (a GUID). |
| `tenantId` | yes | The Entra tenant (GUID) of the bot's single-tenant app registration. Its token endpoint is pinned from it. |
| `connection` | yes | The connection from step 1, by name. |
| `allowedTenantIds` | no | Further tenants whose users may talk to the bot, comma-separated GUIDs. Empty means `tenantId` only — never "every tenant". |
| `conversationId` | no | A channel or group chat (`19:…@thread…`, without `;messageid=`) this integration answers in. Without it, the integration serves the bot's personal chats and every conversation no other integration claims. |
| `hitlApprovalConversationId`, `hitlApproverAadObjectIds` | no | Where approval cards go and who may decide on them; see [Approvals in Teams](#approvals-in-teams). |

Any other key is refused, a pasted secret as much as a `${vault:…}` reference.

One bot can have one channel-less integration and any number of channel-bound ones. A `conversationId` can be bound
only once in the whole deployment, so two bots cannot each have an integration for the same channel. A
message in a channel goes to the integration bound to that channel **and** declaring the same app id; anything else
goes to the bot's channel-less integration.

### Who may declare an app id

Whoever owns an app id's integration receives that bot's messages, so the save proves the right to it. The connection
must carry `oauth.clientId` equal to `appId`, the tenant's Entra token endpoint and the Bot Connector scope, **and
saving obtains one access token from that endpoint** with the connection's own secret or certificate. A connection that
names somebody else's client id with an invented secret fails there, because Entra refuses it. A save therefore needs
Entra to be reachable.

The client id, token endpoint and scope are checked again on every inbound activity, because a ZIP import or a direct
store write skips save validation and the connection can be edited later. The proof of possession is reused for six hours
for the connection exactly as it is (any edit of its client id, endpoint, scopes or credential references needs a new
one); when none is remembered, after a restart, on another node or after the six hours, the check obtains one token from
Entra. An activity for an integration whose connection no longer matches is dropped with a WARN and counted as
`identity_mismatch`. When the token endpoint cannot be reached, the activity is dropped too (the check fails closed) but
logged as such and counted as `identity_unverified`, and the proof is retried after five minutes. Rotating a secret behind
the same vault reference keeps the remembered proof until it expires.

Who may name the connection is checked too: the saver needs **use** access to it, and a channel-less integration,
which takes the bot's personal chats, needs **edit** access. Sharing a connection for use therefore lets someone send
through it, but not take over the bot's direct messages.

## 3. Install the app in Teams

Download the app package from the channel's page in the Manager (*Download app package*), or call
`GET /channelstore/teams/<integrationId>/app-package?version=<n>` (roles `eddi-admin`, `eddi-editor`). The zip holds a
`manifest.json` (schema 1.29) for the bot with the personal, team and group-chat scopes, and the two icons Teams
requires. Optional query parameters: `developerName`, `websiteUrl`, `privacyUrl`, `termsOfUseUrl` (https only),
`accentColor` and `packageVersion`. Upload it in Teams (*Apps → Manage your apps → Upload an app*) or in the Teams admin
center. The Manager offers the download once the channel is saved as a Teams integration.

The app's version is `1.0.0`. Teams refuses an update of an installed app whose version did not increase, so download a
changed package (a new name, say) with a higher `packageVersion`, e.g. `&packageVersion=1.0.1`: three numbers of at
most three digits each, without leading zeros.

When an `AGENT` target of an integration bound to a conversation (`conversationId`) is an observer (`observeMode`),
the manifest also asks for the resource-specific
permissions `ChannelMessage.Read.Group` and `ChatMessage.Read.Chat` (type `Application`), names the app in
`webApplicationInfo`. Teams installs a changed package only as an upgrade with a higher version, and a team or chat
owner has to consent to new permissions. So turning observe on or off means downloading the package again with a
higher `packageVersion` and upgrading the app in every team and chat it is installed in.

## How a message is handled

1. **Authentication.** Every request carries a Bot Connector JWT, and it is validated as the Bot Connector
   authentication documentation requires: `RS256` only (`none` and `HS256` are refused before any key is looked up),
   a signature by a key from `https://login.botframework.com/v1/.well-known/openidconfiguration` (renewed in the
   background after 12 hours; past 24 hours the first message waits up to 5 seconds for the renewal; an unknown key id
   causes a fetch at most every five minutes, or every minute while the last fetch failed), `iss` `https://api.botframework.com`, `aud` the app id of a
   configured integration, `exp` / `nbf` with five minutes of skew, a `serviceurl` claim equal to the activity's
   `serviceUrl`, and the signing key endorsed for the activity's channel (`msteams`). There is no setting to switch
   any check off. A refused request gets 401 (403 for a missing endorsement). When the key is not known and the last
   fetch of the keys failed or is still running, the answer is 503 (`eddi_teams_requests_refused_total{reason="keys_unavailable"}`):
   the message was not judged, and whether Microsoft sends it again is up to Microsoft.
2. **Acknowledgement.** A verified activity is de-duplicated by app id, conversation and activity id (shared across
   nodes in cluster mode, cache `teams-activity-dedup`), answered 200 at once, and processed in the background. Two
   outcomes matter for whether Teams sends it again:
   - **503**: the node could not take the activity on (all `eddi.teams.max-in-flight` slots are busy, or it is shutting
     down). The activity is not acknowledged and its de-duplication key is released, so a redelivery by the Bot
     Connector is processed rather than dropped as a duplicate. Whether and when it redelivers is up to Microsoft.
     The release is best effort: in cluster mode, if the shared cache cannot be reached at that moment, the key stays
     until its entry expires (10 minutes), and a redelivery within that time is dropped as a duplicate, so the user has
     to send the message again.
   - **503**, too, in cluster mode when NATS cannot be reached and `eddi.cluster.degraded.nonces` is `reject` (the
     default): the de-duplication cannot be checked across nodes, and checking it on one node only would let a
     redelivery that another node already took run as a second agent turn. The activity is refused unacknowledged
     and counted as `eddi_teams_activities_total{outcome="dedup_unavailable"}`. With `local` the node checks its own
     cache only and accepts that risk.
   - **200**: the activity was accepted. If processing then fails, Teams does not redeliver it; the user gets an error
     notice where one can still be posted, and has to send the message again.
3. **Tenant.** The activity's tenant must be `tenantId` or one of `allowedTenantIds`. A single-tenant bot gets no
   tenant isolation from the platform for this, so the check is the boundary. Anything else is dropped.
4. **Routing.** The bot's own mention (`<at>…</at>`) is removed from the text; mentions of other people stay.
   Targets and trigger keywords work as for Slack, and a conversation keeps its target once chosen: a channel
   thread keeps it per thread, while a personal or group chat, which has no threads, keeps one target for the whole
   chat (24 hours from its last message), so a trigger keyword chooses it only on the first message. A target removed
   from the integration stops answering at once: the conversation is routed afresh.
5. **The turn.** Each (conversation, user, agent) has one EDDI conversation, replaced by a fresh one if it has ended.
   The user is `teams:<appId>:<tenantId>:<aadObjectId>`: the bot's application id, the tenant, and the user's Entra
   object id, stable across chats. The bot is part of the id because it is the one part Microsoft vouches for (the
   request's token is issued for that bot); the tenant and the object id are what the activity says. So one person
   who talks to two bots is two EDDI users, each with their own memories, and a bot can never be given another
   bot's users. An approver list that names Teams users uses this form. This is a channel
   identity, not an authenticated EDDI login, so a `PER_USER` connection is never resolved for it. Messages without an
   Entra object id (other bots, and any sender Teams delivers without one) are ignored.
6. **The answer** is posted in the same conversation if it arrives within `eddi.teams.request-timeout-seconds`. After
   that the user gets a "still working" notice instead, and the answer is **not** posted when the turn finishes later
   (it is in the conversation's history). A message still queued behind another turn at that moment is dropped without
   running. Otherwise the answer is posted as a reply to the message, with `textFormat: extendedmarkdown`. An answer
   whose text renders empty is replaced by a short "finished without a text reply" notice, so the user is not left
   waiting.
   Text longer than 20,000 characters is split, so each message stays under the 80 KB Teams guarantees to deliver. Sends are paced to Teams' per-conversation limits (7 a second, 8 in 2 seconds, 60 in
   30 seconds, 1800 an hour), and 429, 412, 502 and 504 are retried with backoff, as is a connection that could not be made.
   A connection lost after the request may have left is not retried, because Teams may have posted the message already;
   the user is told to ask again if the answer is not there. The token comes from the connection
   on every send, with the activity's `serviceUrl` as the target, so the connection's `baseUrlAllowlist` decides where
   it may go.

A paused conversation (HITL) posts a notice in its own thread and an approval card into the approval conversation
(see [Approvals in Teams](#approvals-in-teams)). Being added to a conversation posts a short welcome.

In a channel or group chat the bot answers only messages that @mention it (the `mention` entities decide, not the
text), with three exceptions: a reply in a group-discussion member's reply chain (see below), a reply in a reply chain
the bot already answered in (the conversation goes on with that agent, as in Slack), and an observer's answer. Teams
delivers messages without a mention only to an app holding the RSC permissions above; anything else unaddressed is
ignored without a word. A personal chat needs no mention.

## Group discussions

A `GROUP` target runs the group's discussion in a **team channel**. Every member's first contribution is a new post in
the channel with its name and a one-line preview, and the full answer is the first reply in that post's reply chain.
Peer feedback goes into the chain of the member it addresses, a revision into the member's own chain, and the
synthesis is a post of its own. The start notice, tasks, decisions, artifacts, cancellations and errors are replies in
the chain of the message that started the discussion. Every message is paced to the channel's limits: Teams counts 7
messages a second per conversation, and a channel is one conversation however many reply chains it has, so a fast
discussion waits rather than being refused. A message that still cannot be posted is logged and skipped.

Group chats and personal chats have no reply chains, so a discussion is refused there with a message.

**Follow-ups.** A reply in a member's reply chain, with or without a mention, goes to that member, with the
discussion's question, what it said and the feedback it received (each cut to 500 characters), and is answered in the
chain. The member posts are remembered for 24 hours on the node that ran the discussion; a reply that reaches another
node, or arrives after a restart, is routed as an ordinary message: unmentioned, it is ignored unless an observer's
gate lets it answer. A follow-up runs under the same limits as any message in a reply chain bound to an agent: the
request timeout, but no observer caps.

**Approvals.** A discussion that pauses for approval posts a notice in the user's chain. Teams shows no card for a
group pause yet: a reviewer decides in EDDI (Manager, REST or MCP), and the rest of the discussion is shown there, not in
the channel.

## Observe mode

An observer is a target with `observeMode: true` (and an optional `observeConfig`) that answers messages in a channel
or group chat that nobody addressed to the bot. It needs an integration bound to the conversation (`conversationId`) and the RSC
permissions in the app package (see [Install the app in Teams](#3-install-the-app-in-teams)). Only `AGENT` targets of
the integration itself observe.

Each unaddressed message passes the observer gate shared with Slack: a trigger keyword (case-insensitive), then the
cooldown, the daily response cap and the daily cost cap, all per observer and per conversation, and per node (see
[Observe Mode in the Slack guide](slack-integration.md#observe-mode-passive-watching), which documents the gate and the
`observeConfig` fields). Only keywords trigger in Teams: Teams attaches a `text/html`
copy of every formatted message, so attachment types say nothing about files and `triggerMimeTypes` is not used. An
observer with no keywords watches every message, within its caps.

An observer answers in the reply chain of the message, and only with the answer: a turn that fails, times out or
returns nothing posts nothing. Its tool spend is charged to its daily cost cap. In a channel, once it has answered,
the reply chain is bound to it, so replies there continue with that agent as an ordinary conversation: outside the
observer's caps, and with the usual error and timeout notices (Slack behaves the same). A group chat has no reply
chains, so an observer's answer there binds nothing.

## Approvals in Teams

When a conversation served by a Teams integration pauses for [human approval](hitl.md), EDDI posts the pause notice in
the conversation and an **Adaptive Card** (schema 1.5) into the integration's `hitlApprovalConversationId`: a channel
or group chat where the approvers are. The card shows the conversation and agent ids, the pause reason, what happens
on timeout and, for a tool pause, the names of the tools to be called — never the user's message or a tool's
arguments.

| Key | Meaning |
| --- | --- |
| `hitlApprovalConversationId` | The `19:…` channel or group chat that receives approval cards. Without it, no card is posted and reviewers decide in the Manager, over REST or MCP. |
| `hitlApproverAadObjectIds` | The Entra object ids (GUIDs, comma-separated) of the people who may decide on a card. Without the list the card has no buttons (fail closed). |

1. **Install the app in the approval conversation first.** The bot can post only where it has seen a conversation:
   adding it to the channel or chat is enough, whether or not an integration also answers messages there (the bot
   does not answer in an approval conversation that no integration serves). Until then the log says the approval
   conversation has never been seen, and no card is posted.
2. **Approve** or **Reject** on the card. A reason is optional and is recorded as the decision's note; depending on
   the agent it can reach the user (under `hitlConfig.onRejection: SKIP` the note is shown to them, under `REVISE` it
   is the feedback the model revises against). For an answer-review pause whose agent allows answer edits, the card
   also offers a replacement answer; the engine validates it before the pause is consumed and the card says why when
   it refuses one. The draft itself is never put on the card.
3. The card is replaced with the outcome ("Approved by …"), and the conversation's thread gets the decision and, after
   an approval, the agent's continuation. If the continuation pauses again, its card is posted when the user next
   writes in the thread.
4. If EDDI accepted the decision but could not carry it out, a message in the approval conversation says so. The request
   then still waits: decide it in the Manager, or have the user write in the thread again to get a new card.

The outcome in the thread is sent only while the bot is still in the conversation, an integration still serves the app
and accepts the tenants of the user and of the conversation, and its connection is the app's own; otherwise the reason is
logged and the answer stays in the conversation's history. The delivery is best effort: a send that still fails after its
retries, or whose outcome is unknown, is logged and not repeated later, so the chat can show nothing, or only the first
part of a long answer. When the agent is no longer a target of the integration, the outcome is posted without the answer.
This also holds for a decision made in the Manager, over REST or MCP.

A decision is accepted only when every check passes:

- the card belongs to an integration of the bot the request was signed for, and was clicked in that integration's
  approval conversation;
- the activity's tenant is accepted and the connection still holds the app's identity (as for every message);
- the clicking user's Entra object id is in `hitlApproverAadObjectIds`;
- the card is the one recorded for this conversation, and the conversation is still in the pause the card was posted
  for. An older card shows "already resolved" and approves nothing.

Each card is recorded before it is posted, keyed by the pause, so a pause gets exactly one card; a card that could
not be delivered is forgotten, so the user's next message in the thread posts it again. Decisions are attributed to
`teams:<appId>:<tenantId>:<objectId>` and appear in the approval audit with the channel `TEAMS`. Cards are recorded in the
same store as Slack's, and the Slack-named `eddi.slack.hitl.approval-record-retention` (30 days by default) sets how long
Teams cards are kept too. A card clicked after its record expired says it is no longer on record and decides nothing.

The buttons are `Action.Execute` (Adaptive Cards 1.4+), which every current Teams client runs. A client that cannot
run it shows the card without buttons; decide in the Manager there. A card whose request changed since it was posted
says so, runs nothing and leaves the request waiting; no new card follows, so the current request is decided in the
Manager. If the conversation still waits but cannot be resumed (its agent is not deployed, for one), the card asks to
try again instead of calling the approval resolved.

The last verified `serviceUrl` and ids of each conversation are stored (`teams_conversation_references`), for messages
sent later, such as the outcome of an approval. A personal chat's record names its user and is removed with that user's data on a GDPR erasure.

## Settings

| Property | Default | Meaning |
| --- | --- | --- |
| `eddi.teams.max-body-bytes` | `262144` | Largest activity accepted (413 above). |
| `eddi.teams.request-timeout-seconds` | `60` | How long a message waits for the agent before a "still working" notice. One budget per message: when its conversation turns out to have ended, the replacement conversation answers within what is left of it. An answer that finishes later is not posted, and a turn still queued at that moment does not run. |
| `eddi.teams.max-in-flight` | `200` | Most activities a node processes at once: a slot is held from acceptance until the handler is done, i.e. the answer or the timeout notice is posted. An agent turn that runs on after the timeout no longer holds one, so this does not cap the agent turns a node runs; `eddi.conversation.max-in-flight-turns` is that ceiling. Beyond it the endpoint answers 503 without acknowledging the activity, so a redelivery is processed (unless, in cluster mode, the shared cache could not be reached to release the key; see [How a message is handled](#how-a-message-is-handled)). |

The endpoint is public at the HTTP layer (`quarkus.http.auth.permission.teams`, POST only). Its bearer token is not an
OIDC token, so a dedicated authentication mechanism keeps the OIDC mechanism from rejecting it first; the endpoint then
validates the token itself. Under a `quarkus.http.root-path` both apply to the endpoint below the root path: the
permission's path is written without a leading slash, which is what makes Quarkus put the root path in front of it.

## Troubleshooting

| Symptom | Cause |
| --- | --- |
| Save fails with `invalid_client` or similar | Entra refused the connection's secret or certificate, or the client id, tenant or scope is wrong. |
| Save fails naming `oauth.tokenUrl` or the scope | The connection is not pinned to the tenant's endpoint, or lacks `https://api.botframework.com/.default`. |
| Teams shows the bot but nothing answers, logs say `Teams activity refused: AUDIENCE` | No integration declares that app id. |
| Logs say `…from tenant …, which it does not accept` | Add the tenant to `allowedTenantIds`. |
| Logs say the connection is not the app's own | The connection was edited or imported with another client id, token URL or scope. |
| Send fails with `may not be sent to https://…` | Add the `serviceUrl` origin to the connection's `baseUrlAllowlist`. |
