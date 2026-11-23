## Discord D1 — slash commands over HTTP interactions (2026-11-23)

**Repo:** EDDI · **Branch:** `feat/discord-integration` (cut from `feat/channel-type-registry`, PR
labsai/EDDI#1516; retarget to `main` once that merges) · plan:
`planning/discord-teams-m365-integrations-plan.md` §3.2, §9, §12–§14 (branch
`docs/discord-teams-m365-integrations-plan`).

### What changed

A new connection-backed channel type, `discord` (`integrations/discord/`):

- **`DiscordChannelType`** — a pure descriptor (it injects nothing: the registry builds descriptors
  in its own constructor). Keys `applicationId`, `publicKey`, `connection`, `allowedGuildIds`
  (required, fails closed), `channelId` (required in D1), `commandName`, `hitlApproverUserIds`
  (reserved), `mode` (`interactions` only). STATIC auth, origin `https://discord.com`, no observe
  mode. Routed by `channelId` only — never an `@app:` key, so no channel-less Discord integration and
  no DM route in D1.
- **`DiscordApplicationProof`** (new hook `ChannelApplicationProof`, run by
  `ChannelConnectionCredentials.validateForSave` after the use check, on create, update and
  duplicate): with the connection's bot token, `GET /applications/@me` must return the declared id
  and `verify_key == publicKey`, and `GET /channels/{channelId}` must be a text channel in an allowed
  guild. This is how a Discord integration proves it owns its application — Discord's application id
  is not an OAuth client id, so `applicationIdIsConnectionClientId` stays false. Unreachable Discord
  refuses the save.
- **`DiscordSignatureVerifier`** — JDK Ed25519 over timestamp + raw bytes with the raw 32-byte key
  wrapped in its RFC 8410 SPKI; a timestamp more than 5 minutes off is refused; every malformed input
  is a failed verification, never an exception.
- **`RestDiscordWebhook`** — `POST /integrations/discord/interactions/{applicationId}` and
  `/events/{applicationId}` (permit path `quarkus.http.auth.permission.discord`, body cap
  `eddi.discord.max-body-bytes`). Verification before JSON parsing, 401 for everything that does not
  verify (Discord's invalid-signature probe included), `application_id` must match the path, PING →
  PONG, interaction-id de-duplication (`CacheFactory.DISCORD_INTERACTION_DEDUP`, shared bucket
  `DEDUP`), refusals answered inline as ephemeral type 4, everything else deferred (type 5) and
  dispatched to a virtual thread.
- **`DiscordInteractionHandler`** — triage (guild install for an allowed guild, text channel or
  public thread, bound integration that declares the path's application *and* holds the verifying
  key, command name), then a thread (from the deferred response, else from an own message), the
  pointer edit, the turn through `ChatThreadConversations`, and delivery: bot-token posts into the
  thread; interaction edit/follow-ups only inside 14 minutes for in-thread commands or when no thread
  exists. Archived thread → unarchive and retry → parent channel with a link.
- **`DiscordRestTransport`** — the only HTTP path, through `OutboundHttp` (fixed host, no SSRF lookup,
  no redirects, capped body, 10 s timeout): per-route `X-RateLimit-*` buckets (LRU-bounded to 2,000),
  one retry on a short 429, a global-429 pause, and **`DiscordCircuitBreaker`** — five consecutive
  401/403 answers pause one integration's calls for ten minutes, so a revoked token cannot spend the
  per-IP invalid-request budget every integration shares. Interaction tokens never reach a log or a
  metric tag.
- **`DiscordApiClient`** — follow-ups, edit/get original, create message, start thread, unarchive,
  single guild-command upsert; `allowed_mentions: {"parse": []}` on every message. Bot token resolved
  per call through `ChannelConnectionCredentials.resolve`.
- **`DiscordMessageChunker`** — 2,000 UTF-16 units, split at line breaks, then spaces, never inside a
  surrogate pair; code fences closed and reopened with their language.
- **`DiscordUserIdentity`** — `discord:<userId>`, snowflake-checked.
- **`DiscordCommandRegistrar`** + `IRestDiscordCommands` (`POST /channelstore/discord/{id}/commands`,
  edit access on the integration) + MCP tool **`register_discord_commands`**: one
  `POST /applications/{app}/guilds/{guild}/commands` per allowed guild (Discord's create is an upsert
  by name), never the replace-all `PUT`; `integration_types`/`contexts` are not sent because Discord
  documents them as global-command fields.
- **`DiscordAppEventHandler`** — `APPLICATION_AUTHORIZED` for a guild outside every integration's
  allow-list, or a user install: WARN + `eddi_discord_app_events_total`. `APPLICATION_DEAUTHORIZED`
  → GDPR erasure of `discord:<userId>` **only with `eddi.discord.erase-on-deauthorize=true`**.
- **`DiscordMetrics`** — seven counters (see `docs/metrics.md` → Discord Channel Metrics), two panels in
  the Full Metrics Reference dashboard's Integrations row, synced to
  `k8s/overlays/monitoring/dashboards/` by `scripts/sync-monitoring-assets.py`.

Shared code touched: `ChannelTargetRouter` gains `declaresApplication` (byte-identical to the Teams
branch's) and `integrationsDeclaringApplication`; `ChannelConnectionCredentials` gains the
`ChannelApplicationProof` hook (the old 4-argument constructor stays); `CacheFactory.SHARED_BUCKETS`
becomes `Map.ofEntries` (11 entries). `integrations/channels/ChatThreadConversations.java` is a
byte-identical copy of the Teams branch's (blob `3d350c39af`), so the two branches merge as an
identical add.

Manager: `discord` in `CHANNEL_TYPES`, `DiscordPlatformFields` in the create dialog and on the channel
page, a Discord setup section (both endpoint URLs, the install link with permissions `309237713920`,
**Register slash command** with per-server results), `lib/discord-channel.ts` (form checks, install
URL), `discordChannel.*` in all 11 locales. Operator: a Discord paragraph and a docs-map line in
`system-prompt.ts`, revision bumped. MCP: 120 → 121 tools (`McpToolFilter`, the contract, filter and
role-parity tests, `docs/mcp-server.md`, README, AGENTS.md, the eddi-admin skill). Docs:
`docs/discord.md`, `docs/SUMMARY.md`, `docs/metrics.md`.

### Design decisions

- **The D1 spike was not run live.** No Discord application or test server was available. The docs
  (receiving-and-responding, application-commands, channel, threads, webhook-events) do not say
  whether a thread can start from a deferred interaction response. D1 therefore tries it (reading
  `@original` up to three times, since the deferral is our own HTTP answer and may not be stored
  yet), treats 160004 as success, and falls back to an own message.
  `eddi_discord_thread_created_total{source}` answers the question on the first live run.
- **`APPLICATION_DEAUTHORIZED` carries only a user**, so guild removal is not observable over HTTP
  (Gateway `GUILD_DELETE`, D3). Erasing on it is off by default because `discord:<userId>` spans
  every Discord application of the deployment — a deviation from the plan's "on removal, run GDPR
  erasure" that needs a product decision.
- **Several keys per application, bounded.** The plan says "one public key per application". An
  import can bypass the save-time proof, and one bad document would otherwise make every request 401
  and get the application's endpoint URL removed by Discord's probe. Requests are verified against the
  three most common distinct keys and answered only by integrations holding the verifying key;
  `eddi_discord_key_disagreement_total` counts it. Webhook events act for the whole application, so
  they are ignored unless every integration carries the verifying key, and the one irreversible
  effect (erasure) additionally needs Discord to confirm the key through `GET /applications/@me`.
- **Local review fixes.** The breaker counts and blocks bot-token calls only and only a 2xx closes it
  (before, an interleaved 200 from a webhook call reset it, so it never opened); transport exceptions
  carry no cause (OutboundHttp names the URI, which holds the interaction token); notices outside the
  turn's try go through `trySend`; breaker and "same integration" are keyed by application + channel,
  not display name; the proof breaker by connection, not claimed application; a node-wide cap,
  `eddi.discord.max-concurrent-turns` (32), refuses further commands with a private busy answer.
- **Channel-bound only.** A channel-less integration would claim the application's DMs, which D1 has
  no path for (a DM needs a global `BOT_DM` command or the Gateway). Refusing it keeps the type out of
  the `@app:` namespace entirely.
- **Permissions read from the signed payload** (`app_permissions` bits 35 and 38) instead of learned
  from a 403, which would spend the shared invalid-request budget.
- **Text channels only** (save time and per interaction): forum/media channels cannot start a thread
  from a message, announcement channels make announcement threads.

### Verification

- Backend: 142 new tests (Discord adapter, the proof hook) pass; the targeted channel/MCP tests plus
  every repo-wide guard of `.claude/skills/ship-pr/SKILL.md` ran as one set — 1,227 tests in 57
  classes, 0 failures (`ConfigurationReferenceCoverageTest`, `McpRoleTierParityTest` and a registrar
  test failed on the first run and were fixed). Not run: the full unit suite and any `*IT`.
- Mutation check: 45 behavioural mutants of the main code (verifier, endpoint, triage, breaker,
  transport, proof, hook, events, type, chunker, registrar, identity), each applied alone, compiled
  over `target/classes` and run against its tests: all killed after two test gaps were closed (a
  surrogate-pair test whose cut never landed mid-pair; no direct `DiscordUserIdentity` test). A
  comment-only control survived. Manager: 5 mutants, all killed, control survived.
- Manager: `npm run i18n:check`, `npm run typecheck`, ESLint on the touched files, and 807 vitest tests
  (channels, channel pages, operator, i18n quality) pass; 9 of them are the new Discord tests.
- A critical local review (subagent) found 11 issues; the fixes are listed above.

### Not done / next

- The live spike against a test guild, and the WireMock `*IT` through the real permit path
  (plan §14); both before D1 is called verified.
- D2 (buttons, modals, approvals, group discussions in a thread) and D3 (Gateway).
- Lands after #1516 and serially with Teams T1 (both bump `operator-revision.json`; expect conflicts
  in `CacheFactory`, `ChannelTargetRouter`, `CHANNEL_TYPES`, the create dialog, channel page, locale
  tails and the operator prompt — all additive).

```decision-log
| 2026-11-23 | Discord D1 erases user data on APPLICATION_DEAUTHORIZED only with eddi.discord.erase-on-deauthorize=true (default false) | The event carries only a user, and discord:<userId> spans every Discord application of a deployment | Erasing on every deauthorization, as the plan sketched |
```
