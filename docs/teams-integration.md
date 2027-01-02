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
| `hitlApprovalConversationId`, `hitlApproverAadObjectIds` | no | Reserved for approval cards; validated, not used yet. |
| `files` | no | `true` to accept files users send the bot in a personal chat ([Files](#files)). Default `false`. |
| `fileHost`, `fileConnection` | no | The tenant's OneDrive host (`contoso-my.sharepoint.com`) and the certificate connection that obtains download tokens for it ([Files](#files)). Set both or neither, and only with `files` on. |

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

A paused conversation (HITL) answers with a notice; approval cards in Teams are not available yet, so a reviewer
decides in the Manager, over REST or MCP. The outcome is then posted in the same chat or channel thread, followed by the
agent's answer when it was approved. It is sent only while the bot is still in the conversation, an integration still
serves the app and accepts the tenants of the user and of the conversation, and its connection is the app's own;
otherwise the reason is logged and the answer stays in the conversation's history. The delivery is best effort: a send
that still fails after its retries, or whose outcome is unknown, is logged and not repeated later, so the chat can show
nothing, or only the first part of a long answer. When the agent is no longer a target
of the integration, the outcome is posted without the answer. When the resumed turn stops for another approval, nothing
is posted: the user sees the waiting notice again with their next message.

Group-discussion targets are not supported in Teams yet. Being added to a conversation posts a short welcome.

The last verified `serviceUrl` and ids of each conversation are stored (`teams_conversation_references`), for messages
sent later, such as the outcome of an approval. A personal chat's record names its user and is removed with that user's data on a GDPR erasure.

## Files

With `files` set to `true`, a file a user sends the bot **in a personal chat** is downloaded, stored in the
conversation's attachments, and passed to the turn the way the email channel passes attachments: one
`attachment_<n>` context entry (`storageRef`, `fileName`) per stored file, and `teamsFiles`, every file with its
`attachmentId` or why it was `skipped`. A message that is only a file becomes the input `Attached: <names>`. The user
is told which files could not be read. In channels and group chats Teams sends links instead, which are not fetched.

What is fetched, and how:

- Only the attachment's `downloadUrl`, exactly as Teams sent it, from an `https` host directly under
  `sharepoint.com`. No redirects; a body over `eddi.teams.max-file-bytes` is refused, not cut. At most five files per
  message, one at a time, and at most eight downloads at once per node (which bounds the memory files can take).
- Downloads share the message's `eddi.teams.request-timeout-seconds` budget with the agent's turn: a file that cannot
  start with two seconds to spare is skipped (`timeout`), so a slow download never pushes the answer past the
  deadline.
- Executables (by name and by content) are refused; the attachment store then applies its own type and quota checks.
- A file's type comes from its name where the content agrees with it. As in every channel, an agent reads text files and
  PDFs, and sees images if its model does. Office files are stored with their type, but their text is not read.
- The URL carries a temporary credential (`tempauth`), so it is never logged or stored; only its host is.

**Microsoft is changing how bots download these files.** Until **2027-03-01** the link works on its own. From then on
every download needs an app-only token for the file's SharePoint host, obtained with a **certificate** (a token a
client secret obtained is refused), and from **2027-01-15** the app must declare the permission
`File.ReadSelected.User` ([Microsoft: Send and receive files using a bot](https://learn.microsoft.com/en-us/microsoftteams/platform/bots/how-to/bots-filesv4)).
To be ready:

1. Give the bot's app registration a certificate credential, and create a second connection for it:
   `OAUTH2_CLIENT_CREDENTIALS`, `SERVICE`-bound, `oauth.clientId` the bot's app id, `oauth.clientAuthMethod`
   `private_key_jwt` with the certificate's private key and thumbprint, `oauth.tokenUrl`
   `https://login.microsoftonline.com/<tenantId>/oauth2/v2.0/token`, scope `https://<fileHost>/.default`, and
   `baseUrlAllowlist` `https://<fileHost>`.
2. Set `fileHost` to the tenant's OneDrive host and `fileConnection` to that connection. Saving checks all of the above
   and obtains one token.
3. On or after 2027-01-15, download the app package again with a higher `packageVersion` and update the app in Teams.
   Packages built earlier leave the permission out, because Teams refuses to install an app that declares it sooner.

A token is sent only to `fileHost`, only for files of the integration's own tenant and only for
paths under `/personal/` (where a file sent in a chat lives). Give the app registration no SharePoint or Graph
application permissions beyond the file RSC permission: the token is then good for nothing but the shared file. While
no token can be obtained, or SharePoint refuses it, a link that still carries `tempauth` is fetched without one.
After 2027-03-01, files from users of other tenants (`allowedTenantIds`) and from other OneDrive hosts are skipped
with the reason `no token`, and the user is told so. One host per integration: OneDrive in other geographies of
a multi-geo tenant, and sovereign clouds (GCC High, DoD, 21Vianet, where Teams offers no bot files), are not supported.

## Settings

| Property | Default | Meaning |
| --- | --- | --- |
| `eddi.teams.max-body-bytes` | `262144` | Largest activity accepted (413 above). |
| `eddi.teams.request-timeout-seconds` | `60` | How long a message waits for the agent before a "still working" notice. One budget per message: when its conversation turns out to have ended, the replacement conversation answers within what is left of it. An answer that finishes later is not posted, and a turn still queued at that moment does not run. |
| `eddi.teams.max-file-bytes` | `10485760` | Largest file, in bytes, downloaded from a personal chat ([Files](#files)); a larger one is skipped. |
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
