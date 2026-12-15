## ✨ feat(teams): Microsoft Teams channel, tier 1 (2026-11-21)

**Repo:** EDDI · **Branch:** `feat/teams-integration` (stacked on `feat/channel-type-registry`; PR it after that one merges)

Plan phase T1 of the Discord / Teams / Outlook / OneDrive umbrella plan: a Teams bot that answers in personal chats,
group chats and channel threads, built on the Phase 0 channel-type core. No Bot Framework SDK.

### What changed and why

- **`TeamsChannelType`** (`channelType: "teams"`), connection-backed. Keys `appId`, `tenantId`, `connection`,
  `allowedTenantIds`, `conversationId`, `hitlApprovalConversationId`, `hitlApproverAadObjectIds`, all ids validated as
  GUIDs or `19:` conversation ids. Routed by `conversationId` when set, otherwise by `@app:<appId>`. Observe mode is
  off. Accepted connection auth: `OAUTH2_CLIENT_CREDENTIALS` only (with a secret or a certificate via
  `private_key_jwt`); `OAUTH2_JWT_BEARER` is the RFC 7523 §2.1 grant Entra issues no app token for.
- **Who may declare an app id** (the decision Phase 0 left open; the user chose "client id match plus token proof").
  The core's review rounds (merged into this branch) already require the connection's `oauth.clientId` to equal the
  app id (`applicationIdIsConnectionClientId`, which Teams sets; the comparison now ignores case, the ids being GUIDs),
  use access to the connection, and edit access for a channel-less integration. On top of that, the new descriptor hook
  `requiredConnectionIdentity` with `ConnectionResolver.requireServiceIdentity` / `proveServiceIdentity` requires a
  `tokenUrl` of exactly `https://login.microsoftonline.com/<tenantId>/oauth2/v2.0/token` (a discovered or substituted
  endpoint could "mint" for any client id) and the scope `https://api.botframework.com/.default`, and the save obtains
  one token: proof that the saver's connection holds the app's secret or certificate (reason `identity_not_proven` on
  `eddi_channel_config_rejected_total`). The cheap part is re-checked on every inbound activity
  (`ChannelConnectionCredentials.holdsRequiredIdentity`, reason `identity_mismatch` on
  `eddi_channel_credential_refused_total`), because imports and direct writes skip save validation.
- **`TeamsTokenVerifier` / `TeamsSigningKeys`**: full Bot Connector JWT validation, hand-written on the JDK: RS256
  only (checked from the header before any key lookup), `kid` required, RSA keys of 2048 bits or more from the
  OpenID metadata, `jwks_uri` pinned to `https://login.botframework.com`, 24-hour refresh, one single-flight refetch a
  minute for an unknown `kid` (global, as it is reachable before authentication), old keys kept on a failed refresh,
  `iss`, `aud` (a configured app id), `exp` required, `nbf`, 5 minutes of skew, `serviceurl` equal to the activity's,
  key endorsed for `msteams`. No switch disables a check.
- **`RestTeamsWebhook`** (`POST /integrations/teams/messages`): 256 KB body cap, verify, de-duplicate by app id +
  conversation + activity id in the new shared cache `teams-activity-dedup` (`CacheFactory.TEAMS_ACTIVITY_DEDUP`,
  bucket `DEDUP`; `SHARED_BUCKETS` became `Map.ofEntries`, having reached 11 entries), 200 at once, async dispatch.
  **`TeamsWebhookAuthMechanism`**: the Bot Connector sends `Authorization: Bearer`, which proactive OIDC would reject
  before the `permit` policy is consulted; for exactly that path and method it yields the anonymous identity, like
  `OpenAiPermitModeAuthMechanism`.
- **`TeamsActivityHandler`**: integration = the one bound to the channel and declaring the verified `aud`, else the
  app's channel-less one; tenant must be `tenantId` or in `allowedTenantIds` (fail closed, a missing tenant included);
  connection identity re-checked; own messages ignored; `<at>` mentions of the bot only are stripped; routing through
  `resolveTarget` / `resolveDefaultForOrigin(InboundOrigin.application("teams", aud))` / `threadCredentialsForDm`, and
  every route must belong to that same integration. Welcome on `conversationUpdate`; the bot in `membersRemoved`
  deletes the conversation reference. When `channelData.tenant.id` and `conversation.tenantId` are both present and
  disagree, the activity has no tenant and is refused. A targeted (private) activity (`recipient.isTargeted`) is
  ignored rather than answered for the whole channel. Group targets and HITL cards answer with a notice for now.
- **`TeamsMetrics`**: `eddi_teams_requests_refused_total{reason}` (the failed token check) and
  `eddi_teams_activities_total{outcome}` (`handled`, `duplicate`, `no_integration`, `tenant_refused`,
  `identity_mismatch`, `targeted_ignored`, `bot_removed`, `busy`), both with fixed tag values, charted in the Full Metrics dashboard ("Teams requests and activities", both copies). `eddi.teams.max-body-bytes` and `eddi.teams.request-timeout-seconds` are in the configuration reference.
- **`TeamsConnectorClient`** over `OutboundHttp` (STRICT SSRF, no redirects): token from
  `ChannelConnectionCredentials.resolve(integration, activityUri)` per attempt, pacing per conversation (7/1 s, 8/2 s,
  60/30 s, 1800/h; waits up to 30 s, refuses beyond), backoff on 429/412/502/504 (2–20 s, ±20 % jitter, three
  retries, `Retry-After` honoured), 20 000 UTF-16-unit chunks (under 80 KB), `textFormat: extendedmarkdown`. Limits and
  format verified against Microsoft's rate-limit and formatting pages on 2026-11-21.
- **`TeamsConversationReferences`**: `ITeamsConversationReferenceStore` with Mongo and Postgres twins (producer in
  `DataStoreProducers`), and `TeamsReferenceGdprParticipant` (a personal chat's row names its user).
- **`TeamsUserIdentity`**: `teams:<tenantId>:<aadObjectId>`, both GUID-validated before joining. The brief asked for
  "provenance CHANNEL"; no such provenance exists (`ResolutionPrincipal.Provenance` is VERIFIED / SELF_ASSERTED), so
  these conversations are not verified principals, like Slack's.
- **`ChatThreadConversations`** (plan item 0.6): the thread → conversation mapping with ended-conversation replacement
  and the create race, extracted for Teams. Slack keeps its own copy (it adds legacy id adoption); moving it is a
  follow-up.
- **`RestTeamsAppPackage`** (`GET /channelstore/teams/{id}/app-package`, admin/editor, read through the channel store
  so workspace access applies): manifest 1.29 (newest GA; 1.30 is published), bot scopes personal/team/groupChat,
  generated colour and outline icons.
- `ChannelTargetRouter.declaresApplication` (an app id any integration declares, so a token for an unknown audience is
  refused early). `ChannelTypeRegistry.builtIns()` includes Teams.
- **[`microsoft-365.md`](../microsoft-365.md)** (plan §7.3): the one Entra setup page — app registration with a
  certificate (`private_key_jwt`) by default and a client secret as the last resort, one app per feature, each feature
  row least privilege first with a negative test, the Exchange RBAC-for-Applications steps for Graph mail
  (`New-ServicePrincipal`, `New-ManagementScope`, `New-ManagementRoleAssignment`, `Test-ServicePrincipalAuthorization`),
  national clouds, and the Keycloak mappers for Entra `oid`. The Teams and Email pages link to it.
- Docs: new [`teams-integration.md`](../teams-integration.md) and SUMMARY entries. MCP `create_channel_integration`
  describes the type. Manager: `teams` in the Channels create dialog and detail page (fields, messaging endpoint,
  app-package download), 13 `teamsChannel.*` keys in all 11 locales. Platform Operator prompt learns the type; revision
  bumped.

### Fixes from the local review

- **The proof of possession never uses a stored grant.** A grant is keyed by the connection's name, not its client
  id or endpoint, and survives an edit of either, so a connection re-pointed at another app's client id would have
  "proven" that app with its own cached token. New `AccessTokenSupplier.freshServiceToken` (implemented by
  `OAuthTokenService`, refusing by default) mints once without touching the grant store.
- **The per-activity check now needs a proof too**, not only matching strings: `requireProvenServiceIdentity`
  remembers a proof for 6 hours under a SHA-256 fingerprint of the connection's identity fields (client id, token URL,
  scopes, auth method, secret/key/thumbprint references), proves again after any edit, and remembers a failure for
  5 minutes. So an imported integration plus connection naming another app's client id with an invented secret no
  longer receives that app's messages. A Teams integration too incomplete to name its identity holds none.
- Thread-lock keys carry the app id, so two bots in one conversation keep separate locks.
- Chunks are 20,000 UTF-16 units, under 80 KB however Teams counts bytes; a failed delivery posts a short notice
  instead of failing silently.
- An absurd signed `exp` / `nbf` is clamped instead of becoming a 500; empty app-package parameters fall back to their
  defaults and a missing `version` is a 400.
- Docs: the Keycloak user-profile step (unmanaged attributes are dropped since Keycloak 24), the `oid` mapping
  described as groundwork, sources for the 2027 file-token rule and the archived Emulator, GCC's different service
  URL, and per-deployment uniqueness of `conversationId`.

### Fixes from the pre-PR review (after merging `main`)

- **An unreachable token endpoint is no longer an identity mismatch.** The per-activity identity check reuses a
  proof for six hours, so a check with no remembered proof (after a restart, on another node) asks Entra for a token,
  and a failure was cached and logged as "not app X's own" and counted as `identity_mismatch`.
  `ConnectionResolver` now remembers why a proof failed. `ChannelConnectionCredentials.checkRequiredIdentity` answers
  `HELD`, `MISMATCH` or `UNVERIFIED` (`TOKEN_ENDPOINT_UNAVAILABLE`). The handler still drops the activity (fail
  closed), but logs the outage as such and counts it as `identity_unverified`. The docs and Javadoc that said "without a
  network call" now say when the call is made.
- **The GDPR link of a personal chat survives updates without a user.** An activity without an Entra object id
  overwrote the stored `userId` with null, and erasure and export then missed the reference. Mongo now `$set`s the
  fields and never clears the user; Postgres keeps it with `COALESCE`.
- **A removed target stops answering at once.** On the channel-bound path, a thread lock was used without checking
  that the integration still has the locked target, so a removed agent answered for the life of the lock (24 hours).
- **Dashboard panel id.** `main` added "Org context fallbacks" as panel 460, the id the Teams panel had, so the Teams
  panel is now 469 (`MetricsDashboardCoverageTest` caught it).
- **Teams activity dedup is sized by rate.** Since `main` now sizes the Slack and webhook dedup caches from their TTL, the
  Teams cache, the only replay control within a token's lifetime, joins them: 100 activities a second, 120,000 keys
  for the 10-minute window, instead of a fixed 10,000 that started evicting at about 17 a second.
- Tests for each fix, mutation-checked.

### Fixes from the PR review (#1588, after merging `main` again)

- **CI.** `teams:` joined `ReservedPrincipals.PREFIXES` (`ReservedPrincipalsTest`): a Teams user id is a synthetic
  principal no signed-in user may carry. `main` had moved the operator to revision 93 meanwhile, so Teams takes 94
  (fingerprint `98a370868a48659a`); merging `main` also brought DOMPurify 3.5.1 (the Trivy finding). The Teams dashboard panel moved
  to id 480, since `main`'s streaming panel had taken 469 (`MetricsDashboardCoverageTest.panelIdsAreUnique`).
- **The Teams reference store follows the PostgreSQL storage boundary `main` introduced (#1477).**
  `PostgresTeamsConversationReferenceStore` wraps its data source with `PostgresSanitizingDataSource` (a NUL is bound as
  U+FFFD instead of failing the write) and creates its table through `PostgresSchema.runOnce` (once per JVM and database,
  under the advisory lock); a schema failure now throws instead of being logged and retried on every call.
- **A SERVICE connection that changes its OAuth identity drops its stored tokens.** Client credentials mint a token
  that is kept as a grant and reused until it expires. Grants were deleted only when the auth type or binding changed,
  so after a change of client id, token endpoint, scopes or audience, calls (Teams replies included) went out with the
  old app's token while the new identity had been proven. `RestConnectionStore.deleteGrantsOfAChangedServiceIdentity`
  deletes them; an edit that keeps the identity keeps a valid token.
- **The integration that runs the target must accept the activity.** The route comes from the router's current
  configuration, which may be newer than the snapshot the activity was checked against, and the two were compared by
  name only. The running configuration must now itself declare the app and accept the tenant, and only it is used for
  the turn and the reply.
- **No orphaned or unreachable thread conversations.** `ChatThreadConversations` ends the conversation it started when
  the mapping cannot be written or the competing mapping cannot be read, and fails instead of answering from a
  conversation that was never stored.
- **A refused hand-off releases its dedup key.** If nothing takes an activity (the node is shutting down), the webhook
  answers 503 and removes the key, so the Bot Connector's retry is handled rather than skipped as a duplicate.
- **Retries are paced** like first sends, and `Retry-After` is a floor (jitter only adds to it), honoured up to a
  minute; a newer configuration that routes the activity must also hold the app's connection itself.
- **App package version.** `packageVersion` (default `1.0.0`, validated, no leading zeros), since Teams refuses an update whose version
  did not increase.
- **A JWT-bearer service account's key is part of its identity**, so repointing `privateKey` drops the old tokens too.
- **Manager.** The download is offered only once the saved channel is a Teams integration, and a failed download is
  reported in the user's language with its status (two strings, eleven locales).
- **Docs.** `microsoft-365.md`: the client-secret alternative now switches `clientAuthMethod`, and conversation mode
  over IMAP/SMTP grants `SendAs`. A test fixture's app id now has hex letters, so the case-normalisation test can fail.

### Fixes from the second PR review round (#1588)

- **Under a `quarkus.http.root-path`, OIDC no longer rejects the Bot Connector.** `TeamsWebhookAuthMechanism` compared
  the request path with the unprefixed endpoint, while the security layer sees the root-prefixed one, so with OIDC on
  the bearer reached the OIDC mechanism and got 401. It now compares with `<root-path>/integrations/teams/messages`.
  (This round also claimed the `permit` rule needed no change; it did, see the third round.)
- **Accepted work is bounded.** `TeamsActivityHandler.handleAsync` takes one of `eddi.teams.max-in-flight` slots
  (default 200) from acceptance until the answer is posted. Without a free slot it refuses, the webhook answers 503 and
  releases the de-duplication key, so a redelivery by the Bot Connector is processed. New activity outcome `busy`, logged
  at DEBUG rather than one WARN per refused request. A turn dropped at its caller deadline ends the wait as the timeout
  (`onCallerGone`), not as a busy or ended conversation.
- **A queued turn no longer runs after the handler stopped waiting.** The turn's `InputData` carries
  `callerGivesUpAtEpochMs` equal to the end of the `eddi.teams.request-timeout-seconds` wait, so the engine drops a
  turn still queued then instead of running it unseen (and repeating an action when the user asks again).
- **A service-token mint is bound to the OAuth identity it started with** (`OAuthTokenService`). The single-flight key
  includes a digest of the identity (`OAuthConfig.identityFingerprint`), so a caller that already sees an edited client,
  endpoint, scope, audience or key never joins a mint for the previous one; a caller holding a copy from before an edit
  mints nothing; and after the grant is written the stored connection's identity is read again, and a grant minted
  for an identity that changed meanwhile is deleted (`deleteIfSealedWith`) instead of surviving the edit's cleanup.
  The comparison moved to `OAuthConfig.sameIdentity`, which `RestConnectionStore` now uses too.
- **The Manager's download chooses the package version** (`teamsChannel.packageVersion` and `packageVersionHint` in all
  11 locales); a value Teams would refuse disables the button.
- Docs: group and channel messages must @mention the bot (the app requests no permission to read the others); the two
  delivery outcomes (503 leaves the activity unacknowledged, a failure after 200 is final); an answer finished after the timeout is
  not posted; the new setting in the configuration reference.

### Fixes from the third PR review round (#1588)

- **The `permit` rule now holds under a `quarkus.http.root-path` too.** Quarkus puts the root path in front of a
  permission path only when it has no leading slash (`ImmutablePathMatcher`), so
  `quarkus.http.auth.permission.teams.paths` is now `integrations/teams/messages`. Before, under `/eddi` the
  mechanism selected the endpoint but the catch-all `authenticated` rule refused the anonymous request.
  `RestTeamsAppPackageTest.permitAndMechanismAgreeUnderARootPath` reads the shipped property and runs it through the
  Quarkus matcher with and without a root path. The other `quarkus.http.auth.permission.*.paths` (Slack, webhook,
  `/v1`, MCP) have the same leading slash; that is a separate change. `A2aEndpointPermissionsTest`, which runs every
  shipped permission through the same matcher, now gives it the root path (`/`) Quarkus always sets, without which
  the builder refuses a relative path.
- **The answer wait ends at the stamped deadline.** `sendAndWait` waits only for the time left until
  `callerGivesUpAtEpochMs`, so time spent inside `say()` counts, and a turn finishing after the deadline is not posted.
- **A refused webhook request is logged at WARN at most once a minute** (DEBUG otherwise); every refusal is still
  counted in `eddi_teams_requests_refused_total`. Anyone can post to the endpoint, and WARNs are persisted.
- `StoreParameterChecks.EDDI_TABLES` lists `teams_conversation_references`, so a knowledge base cannot be pointed at it
  (`StoreParameterChecksTablesTest` failed in CI).
- Docs: the 503 release of the de-duplication key is best effort in cluster mode (an unreachable shared cache leaves
  it for its 10-minute lifetime); the MCP `create_channel_integration` description says a channel-less Teams
  integration also answers @mentions in group chats and channels no integration is bound to.
- Tests: the app-id fixture has hex letters, so the upper-cased input really tests normalization; the bot's own
  message is checked to write no conversation reference.

### Fixes from the fourth PR review round (#1588, after merging `main` with #1402 and #1623)

- **The Teams activity claim fails closed when NATS is unreachable.** `CacheFactory` now treats
  `teams-activity-dedup` like the webhook de-duplication: under `eddi.cluster.degraded.nonces=reject` (the default)
  a claim that cannot be checked cluster-wide throws, and `RestTeamsWebhook` refuses the activity with a retryable
  503, counted as `eddi_teams_activities_total{outcome="dedup_unavailable"}`. Before, the node fell back to its own
  cache, so a redelivery that another node had already accepted ran as a second agent turn. A claim that cannot be
  released after a refused hand-off stays until it expires, as documented.
- **One deadline per activity.** `converse` computes the deadline once; a conversation found ended is replaced
  within what is left of it and is not replaced at all once it is spent (the user gets the timeout notice). Before,
  the replacement got a fresh budget, so an answer could be posted after the timeout. The handler's clock is
  injectable (`clock`), and the deadline tests run on a controlled clock instead of `Thread.sleep`.
- **A blank answer gets a notice.** A text template that renders empty used to post nothing (the connector sends no
  activity for blank text); a non-paused turn now posts "The agent finished without a text reply." The approval
  notice of a paused turn is unchanged.
- Docs: `eddi.teams.max-in-flight` holds a slot until the handler is done (answer or timeout notice), so it does
  not cap agent turns that run on after a timeout; `eddi.conversation.max-in-flight-turns` is that ceiling. Same
  row in the configuration reference, plus the Teams claim under `eddi.cluster.degraded.nonces`.

### Merging `main` with #1616 (agent secret grants, part 1)

- `OAuthTokenService.freshServiceToken` now goes through #1616's `mintServiceToken` (vault-backed, checked against
  the token host, resolved outside agent grants, as every channel credential is: the adapter uses the connection, not
  an agent) and applies the same credential-binding check as a stored mint: a proof obtained while the client
  credential changed under it is refused with `SECRET_CHANGING`. The stored-mint path keeps the branch's
  `requireCurrentIdentity` check first, then #1616's binding check and bound `persistNew`.
- `ChannelConnectionCredentials.checkRequiredIdentity` reads `SECRET_CHANGING` as `UNVERIFIED` (counted as
  `identity_unverified`, the proof retried within minutes), not as a mismatch: a rotation during the proof says nothing about the connection being the wrong identity.
- Operator revision 96 (main shipped 95); the prompt lineage is the union of both sides' lines.
- Merging `main` again (#1499 took operator revision 96, #1633): operator revision 97. The Full Metrics dashboard's
  "Teams requests and activities" panel moved from id 480, which main's "Agent Health rollup backlog" also took,
  to 488; the Kubernetes copies were regenerated with `scripts/sync-monitoring-assets.py`.

### Design decisions

- **Routing keys follow the Phase 0 default** (`conversationId`, else the app key), not "both": indexing both would
  make the uniqueness guard refuse a second channel-bound integration of the same app.
- **Connection access comes from the core**: use access to name a connection, edit access to claim an app's direct
  messages. The token proof adds possession of the credential, which access checks cannot show.
- **The app package uses the bot's app id as the manifest id** and is served at `/channelstore/teams/{id}/app-package`,
  not a generated-and-stored manifest id at `/channelstore/channels/{id}/teams-app-package` as plan §8.2 sketches: a
  stored id needs a new `platformConfig` key, and a second resource under `/channelstore/channels` would share the
  channel store's root path. Prompt starters and RSC permissions come with observe mode (T2).
- **The app-package endpoint is not on the public path**: `/integrations/teams/*` is not permitted wholesale, only
  `POST /integrations/teams/messages`.

### What's next

- Test against a real Azure Bot through a tunnel (not done here).
- Review round two left cluster and concurrency races answered on the PR, not fixed here: a duplicate that
  arrives while the original's hand-off is still pending is acknowledged; two first messages in a new group chat can each
  choose a target. Each needs a pending/claimed state in a shared store.
- Teams HITL approval cards (`hitlApprovalConversationId`, `hitlApproverAadObjectIds`) and group-discussion targets.
- Move `SlackEventHandler` onto `ChatThreadConversations`; extract `ChatHitlNotices` (0.7); the Teams handler borrows
  `SlackHitlSupport.extractSlackResponseText` until then.

**Files:** [`TeamsChannelType.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsChannelType.java),
[`TeamsTokenVerifier.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsTokenVerifier.java),
[`TeamsSigningKeys.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsSigningKeys.java),
[`TeamsActivityHandler.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsActivityHandler.java),
[`TeamsConnectorClient.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsConnectorClient.java),
[`RestTeamsWebhook.java`](../../src/main/java/ai/labs/eddi/integrations/teams/rest/RestTeamsWebhook.java),
[`ConnectionResolver.java`](../../src/main/java/ai/labs/eddi/connections/ConnectionResolver.java),
[`ChatThreadConversations.java`](../../src/main/java/ai/labs/eddi/integrations/channels/ChatThreadConversations.java)
