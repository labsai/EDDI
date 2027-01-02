# Configuration Reference

Every `eddi.*` property EDDI reads, with its default and the environment
variable that sets it. This is the deployment/operator surface — **agent
behaviour is configured as JSON documents, not here**. If you are trying to
change what an agent *says or does*, you want
[Behavior Rules](behavior-rules.md), [LLM Integration](langchain.md) or
[Properties](properties.md) instead.

---

## How to set these

Three interchangeable mechanisms, in ascending order of precedence:

| Where | Form | Use it for |
|---|---|---|
| `src/main/resources/application.properties` | `eddi.schedule.poll-interval=15s` | Source builds and the shipped defaults |
| Environment variable | `EDDI_SCHEDULE_POLL_INTERVAL=15s` | Docker, Compose, Kubernetes — the normal path |
| JVM system property | `-Deddi.schedule.poll-interval=15s` | One-off local overrides |

**The environment-variable spelling is mechanical:** uppercase the property name
and replace **every character that is not a letter or a digit** with `_`. Both
`.` and `-` are replaced — neither is dropped.

```text
eddi.schedule.poll-interval         →  EDDI_SCHEDULE_POLL_INTERVAL
eddi.vault.master-key               →  EDDI_VAULT_MASTER_KEY
eddi.openai-compat.api-key          →  EDDI_OPENAI_COMPAT_API_KEY
eddi.tools.websearch.brave.api-key  →  EDDI_TOOLS_WEBSEARCH_BRAVE_API_KEY
```

> **Getting this wrong fails silently.** An unrecognised environment variable is
> not an error — the property simply keeps its default and the service starts
> normally. `EDDI_VAULT_MASTERKEY` (dash deleted rather than replaced) leaves
> `eddi.vault.master-key` empty, which means the vault is inactive, and a
> `scope: "secret"` property setter then fails the whole turn. Nothing in the
> startup log mentions the variable you set.
>
> To check what actually bound, read the value back from the Dev UI at `/q/dev-ui`,
> or compare against the spellings already used in `docker-compose.yml`,
> `.env.example` and `k8s/`.

Quarkus profiles prefix the key: `%dev.eddi.usermemories.deleteOlderThanDays=-1`
applies in dev mode only.

> **Empty is not the same as unset.** Several properties ship deliberately empty
> (`eddi.vault.master-key`, `eddi.openai-compat.api-key`). An empty value is a real
> value that disables or defaults the feature; it is not an error. One exception:
> with `authorization.enabled=true`, the OpenAI-compatible API enabled and an empty
> `eddi.openai-compat.api-key`, startup fails (`OpenAiStartupGuard`) unless
> `eddi.openai-compat.http-policy=authenticated` is set or the API is disabled.

---

## Settings operators set first

The settings a new deployment needs before anything else are mostly **not**
`eddi.*` properties: they belong to Quarkus or to EDDI's MongoDB client, so the
tables further down do not list them. The defaults below are the ones in
`src/main/resources/application.properties`; the environment-variable spelling
follows the same mechanical rule as above (`quarkus.http.cors.origins` →
`QUARKUS_HTTP_CORS_ORIGINS`).

### Datastore

EDDI uses **one** datastore per deployment: MongoDB (the default) or
PostgreSQL.

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `mongodb.connectionString` | `MONGODB_CONNECTIONSTRING` | `mongodb://mongodb:27017/eddi?retryWrites=true&w=majority&connectTimeoutMS=10000&socketTimeoutMS=30000` (`mongodb://localhost:27017/…` in dev mode) | MongoDB connection string, credentials included (`docker-compose.yml` passes one with `authSource=admin`). Read by `PersistenceModule` |
| `eddi.mongodb.max-wait-time-ms` | `EDDI_MONGODB_MAX_WAIT_TIME_MS` | `10000` | How long an operation waits for a pooled MongoDB connection before it fails. The driver's own default is 120 s, twice the turn timeout, so a saturated pool held turns long after their callers had given up. A `waitQueueTimeoutMS` in the connection string wins over this; `0` keeps the driver default |
| `mongodb.database` | `MONGODB_DATABASE` | `eddi` | The database EDDI uses. This, not the path in the connection string, selects the database |
| `quarkus.profile` | `QUARKUS_PROFILE` | *(none — MongoDB)* | `postgres` switches the deployment to PostgreSQL: the profile sets `eddi.datastore.type=postgres` and activates the JDBC datasource, which is inactive (`quarkus.datasource.active=false`) otherwise |
| `quarkus.datasource.jdbc.url` | `QUARKUS_DATASOURCE_JDBC_URL` | *(unset)* | PostgreSQL only, e.g. `jdbc:postgresql://postgres:5432/eddi`. Required whenever the `postgres` profile is active — there is no default, and datasource Dev Services are disabled (`quarkus.datasource.devservices.enabled=false`) |
| `quarkus.datasource.username` | `QUARKUS_DATASOURCE_USERNAME` | *(unset)* | PostgreSQL only. Required with the `postgres` profile |
| `quarkus.datasource.password` | `QUARKUS_DATASOURCE_PASSWORD` | *(unset)* | PostgreSQL only. Required with the `postgres` profile |

`docker-compose.postgres-only.yml` is a worked example of the PostgreSQL
settings.

### Authentication (OIDC)

Authentication is off until you turn it on. With it off, a production boot
fails unless you opt out explicitly (see the escape hatches below).

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `quarkus.oidc.tenant-enabled` | `QUARKUS_OIDC_TENANT_ENABLED` | `false` | The master switch. `true` turns on bearer-token validation, and `authorization.enabled` follows it, so `@RolesAllowed` is enforced exactly when this is on |
| `quarkus.oidc.auth-server-url` | `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8180/realms/eddi` | The issuer EDDI validates tokens against (for Keycloak, the realm URL) |
| `quarkus.oidc.client-id` | `QUARKUS_OIDC_CLIENT_ID` | `eddi-backend` | EDDI's own client in the identity provider |
| `quarkus.oidc.token.audience` | `QUARKUS_OIDC_TOKEN_AUDIENCE` | `eddi-backend` | Required `aud` of an access token. A token minted for another client is refused unless that client adds this audience (the shipped realm's clients do). The literal `any` disables the audience check |
| `quarkus.oidc.roles.role-claim-path` | `QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH` | `realm_access/roles` | Where EDDI reads roles from in the token. Leave it unless your provider puts roles elsewhere: the Quarkus default (the `groups` claim) replaces a grouped user's roles with group paths, and every role-protected endpoint then answers 403 |

The three opt-outs for running without authentication outside dev mode are all
`false` by default and are described under [Security &
authentication](#security--authentication):
`EDDI_SECURITY_ALLOW_UNAUTHENTICATED` (`eddi.security.allow-unauthenticated`,
checked by `AuthStartupGuard`), and, separately for the two surfaces
`HighValueSurfaceGuard` protects, `EDDI_MCP_ALLOW_UNAUTHENTICATED`
(`eddi.mcp.allow-unauthenticated`) and `EDDI_SECRETSTORE_ALLOW_UNAUTHENTICATED`
(`eddi.secretstore.allow-unauthenticated`). The first does not imply the other
two.

### HTTP

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `quarkus.http.port` | `QUARKUS_HTTP_PORT` | `7070` | HTTP port (`quarkus.http.ssl-port` is `7443`, opened only once a TLS certificate is configured — the compose stacks publish it, and it refuses connections until then) |
| `quarkus.http.host` | `QUARKUS_HTTP_HOST` | Quarkus default: `localhost` in dev and test, `0.0.0.0` otherwise | Bind address. The container image sets `-Dquarkus.http.host=0.0.0.0` in `JAVA_OPTS_APPEND`, and a system property outranks an environment variable, so in the image change it through `JAVA_OPTS_APPEND`, not `QUARKUS_HTTP_HOST` |
| `quarkus.http.cors.origins` | `QUARKUS_HTTP_CORS_ORIGINS` | `http://localhost:3000,http://localhost:7070,https://localhost:7443` | Origins allowed to call the API from a browser. Add the origin of every page that embeds the Chat UI or calls EDDI from another host. CORS itself is on (`quarkus.http.cors.enabled=true`); the allowed methods and headers are set next to it in `application.properties` (`quarkus.http.cors.headers`: `accept, origin, authorization, content-type, x-requested-with, x-eddi-space, idempotency-key, x-eddi-request-id` — the last two let a browser client send an idempotency key; a deployment that overrides the list must keep them, or the UIs and any cross-origin client that opt in cannot send one), and `Location`, `Mcp-Session-Id`, `Retry-After` and `X-Eddi-Warnings` (a channel save's warning codes) are exposed to browser clients. While authentication is off these origins are also the only foreign ones allowed to send state-changing requests (see `eddi.security.unauthenticated.allowed-hosts`) |
| `quarkus.http.limits.max-body-size` | `QUARKUS_HTTP_LIMITS_MAX_BODY_SIZE` | `60M` | The absolute ceiling on any request body, enforced before EDDI sees the request. Only a knowledge base's file upload may use all of it; every other endpoint is held to `eddi.http.limits.default-max-body-size` (below) |
| `eddi.rest.listing.max-limit` | `EDDI_REST_LISTING_MAX_LIMIT` | `1000` | Largest `limit` any paginated listing accepts — the descriptor listings of every config store and the cross-resource `/descriptors`, the conversation listing, `/usermemorystore/memories/{userId}/visible` and both `/administration/logs` listings. A request above it, or with a negative `index`/`skip`, is refused with **400** (`{"error": …}`) rather than silently clamped, so a client that asked for more than a page holds cannot mistake a truncated page for the whole; page through `index` instead. The Manager's largest page is 1000 (agent-name lookups, dashboard counts), so do not set it lower |

### Secrets and external configuration

| Setting | Default | Meaning |
|---|---|---|
| `EDDI_VAULT_MASTER_KEY` (`eddi.vault.master-key`) | *(empty — vault inactive)* | The master key the secrets vault derives its key-encryption key from. Set it before storing any secret, and keep it: secrets encrypted under a lost key cannot be recovered. A weak or known key fails a production boot. Details under [Secrets vault](#secrets-vault) and in [secrets-vault.md](secrets-vault.md) |
| `QUARKUS_CONFIG_LOCATIONS` (`quarkus.config.locations`) | *(unset)* | Comma-separated list of extra properties files to load, for keeping secrets in a mounted file instead of environment variables. The `k8s/` manifests mount `/etc/eddi/secrets/application-secrets.properties` this way. Set as an environment variable, the listed file is loaded at environment-variable priority and its value wins over an environment variable that sets the same key, so keep each key in one place |

---

## Data store & messaging

| Property | Default | Description |
|---|---|---|
| `eddi.datastore.type` | `mongodb` | `mongodb` or exactly `postgres`. `mongodb` is trimmed and not case-sensitive, and a blank value means the default. Other spellings of PostgreSQL (`Postgres`, `postgresql`, a padded value) are refused: every earlier release selected MongoDB for them, so a deployment configured that way has its data in MongoDB, and switching it to PostgreSQL on upgrade would let old and new instances write to different databases during a rolling update (a rollback does not move the writes back). Set `mongodb` to keep MongoDB, or `postgres` after migrating. **Any other value stops EDDI at startup** with a message naming the accepted ones (it used to select MongoDB silently, against the built-in default connection string), and so does the `postgres` profile combined with a MongoDB type, because an `EDDI_DATASTORE_TYPE` environment variable outranks the profile's own setting. The Helm chart is stricter and renders only the lower-case `mongodb` or `postgres`. Selects which store implementations EDDI uses, but not the connection: PostgreSQL also needs the `postgres` Quarkus profile (`QUARKUS_PROFILE=postgres`, which activates the datasource and sets this property for you) and `QUARKUS_DATASOURCE_JDBC_URL`, `QUARKUS_DATASOURCE_USERNAME` and `QUARKUS_DATASOURCE_PASSWORD`. Setting `EDDI_DATASTORE_TYPE=postgres` without the profile leaves the datasource inactive. A PostgreSQL deployment never opens a MongoDB connection, so no MongoDB is needed — see [Architecture → DB-agnostic design](architecture.md) |
| `eddi.datastore.postgres.startup-lock-timeout` | `180` | PostgreSQL only. Seconds a booting replica waits for the startup advisory lock, which runs the startup (table creation, migrations) of replicas sharing one database one after another — `CREATE TABLE IF NOT EXISTS` is not safe against a concurrent copy of itself. On expiry the node starts without the lock |
| `eddi.datastore.postgres.substring-search-index` | `true` | PostgreSQL only. Builds `pg_trgm` trigram indexes for the descriptor listings' search box, in the background after boot (`CREATE INDEX CONCURRENTLY`, so writes are not blocked). Needs `CREATE EXTENSION pg_trgm`, which is trusted since PostgreSQL 13; if the role is refused, a warning is logged and search runs unindexed. Costs about 0.1 ms more per descriptor write. `false` builds nothing |
| `eddi.messaging.type` | `in-memory` | Read at runtime; one image serves both. `in-memory`: a single node, no dependencies. `nats`: any number of replicas behind a plain round-robin load balancer, coordinated through NATS JetStream — see [Clustering](clustering.md). Any other value fails the boot |

### Clustering (only when `eddi.messaging.type=nats`)

Every property below is inert in `in-memory` mode. The model, the degraded-mode
contract and the operator runbook are in [Clustering](clustering.md).

| Property | Default | Description |
|---|---|---|
| `eddi.cluster.node-id` | host name | This replica's id. Must be unique per replica; falls back to `eddi.schedule.instance-id` (with a warning — it is often one value for every replica), then the host name. Helm and the Kustomize overlay set it from the pod name. A second live JVM with the same id is detected: it stops announcing itself and its readiness (`cluster-node-identity`) goes DOWN until the other one is gone |
| `eddi.nats.url` | `nats://localhost:4222` | NATS servers, comma-separated — list every member of the NATS cluster |
| `eddi.nats.prefix` | `EDDI` | Prefix of every KV bucket, stream and subject (`eddi.<prefix>.…`), so two deployments can share one NATS cluster |
| `eddi.nats.replicas` | `1` | JetStream replicas of every bucket and stream. `3` on a three-node NATS cluster — with `1`, leases, nonces, audit positions and dead letters live on one server and go with it; EDDI warns at connect when `1` meets three or more servers, or the value exceeds the servers it knows. The Helm chart sets it for the in-chart NATS and from `nats.externalReplicas` (default `3`) for an external one. A bucket created with another value keeps it (logged as a warning) |
| `eddi.nats.dead-letter-stream-name` | `EDDI_DEAD_LETTERS` | Stream holding the dead letters of failed turns, readable, discardable and replayable from every node. While left at the default it follows `eddi.nats.prefix` (`<prefix>_DEAD_LETTERS` for any prefix other than `EDDI`), so deployments with different prefixes on one NATS cluster never share it |
| `eddi.nats.username` / `eddi.nats.password` | — | NATS user credentials. Only one authentication method may be set (user/password, token, creds file or nkey seed file); two at once fail the boot |
| `eddi.nats.token` | — | NATS token authentication |
| `eddi.nats.creds-file` | — | Path of a NATS `.creds` file (JWT + nkey) |
| `eddi.nats.nkey-seed-file` | — | Path of an nkey seed file |
| `eddi.nats.tls.enabled` | `false` | TLS to every NATS server. TLS is also on for any `tls://` or `wss://` server in `eddi.nats.url`; either way EDDI verifies the certificate and its host name with its own context. `opentls://` (trust any certificate) fails the boot |
| `eddi.nats.tls.verify-hostname` | `true` | Verify that the NATS server certificate was issued for the host(s) in `eddi.nats.url` (a DNS SAN, with at most one leading wildcard label, or an IP SAN for an IP address). It is checked against the configured names, not the address dialled: jnats dials the resolved IP. `false` trusts any certificate the trust store accepts, for any host |
| `eddi.nats.tls.truststore-path` / `eddi.nats.tls.truststore-password` | — | Trust store for the NATS server certificate: PEM certificates (`.pem`/`.crt`/`.cer`, or any file starting with `-----BEGIN`, such as a cert-manager `ca.crt`; no password), `.p12`/`.pfx` as PKCS12, anything else as the JVM default type. Unset: the JVM's default CAs |
| `eddi.nats.tls.keystore-path` / `eddi.nats.tls.keystore-password` | — | Client key store, for mutual TLS |
| `eddi.nats.connection-timeout` | `2s` | Per-attempt connect timeout. The node never waits for NATS at boot: it connects in the background and serves in degraded mode until connected |
| `eddi.nats.request-timeout` | `2s` | Timeout of every KV, JetStream and RPC call. While disconnected, calls fail at once instead |
| `eddi.nats.reconnect-wait` | `1s` | Pause between reconnect attempts (plus jitter); reconnects never stop |
| `eddi.nats.ping-interval` | `5s` | How often the client pings the server. A server lost without a TCP reset is noticed only through missed pings, after about `ping-interval` × `max-pings-out` (the jnats default of 2 min × 2 kept a dead connection "up" for minutes) |
| `eddi.nats.max-pings-out` | `2` | Unanswered pings after which the connection is declared dead and the client reconnects |
| `eddi.nats.inbox-prefix` | `_INBOX` | Prefix of this node's reply subjects, one subject token. A deployment that shares a NATS account with another sets its own and names `<prefix>.>` in its user's permissions, so neither can read the other's replies (see [Clustering](clustering.md#runbook)) |
| `eddi.cluster.lease.ttl` | `20s` | A conversation lease that is not refreshed expires on the NATS server after this long — the longest a crashed node can keep a conversation. Its holder stops trusting it earlier: `ttl − 2 × heartbeat-interval` after the last renewal NATS acknowledged (10 s by default; when that is less than 1.5 heartbeats, halfway between one heartbeat and the TTL), the running turn is cancelled |
| `eddi.cluster.lease.heartbeat-interval` | `5s` | How often a node refreshes the leases of its running turns (each lease is renewed once 3/4 of an interval has passed since its last renewal; the check runs every quarter interval). At most half the TTL (checked at boot) |
| `eddi.cluster.lease.acquire-timeout` | `45s` | How long a turn waits for a lease another node holds before it is answered `409` with `Retry-After` (its input was not consumed). Keep it below `systemRuntime.agentTimeoutInSeconds` |
| `eddi.cluster.lease.handoff-grace` | `25ms` | A node that releases a lease another node is waiting for holds back its own next acquire this long, so a busy node cannot starve the others. The same knowledge stops it handing the lease straight to its own next queued turn |
| `eddi.cluster.erasure-marker-ttl` | `P7D` | How long the cluster-wide GDPR erasure marker of a conversation lives. A node that kept a dead letter of the conversation locally while NATS was down discards it instead of forwarding it for as long as the marker exists; past it, only the check that the conversation still exists applies (see [GDPR](gdpr-compliance.md)) |
| `eddi.cluster.presence.interval` | `10s` | How often a node writes its presence record (members expire after three intervals) |
| `eddi.cluster.degraded.grace` | `5s` | A NATS outage shorter than this is ridden out; longer, each area applies its degraded policy |
| `eddi.cluster.degraded.turns` | `local` | `local`: turns run with node-local ordering, unfenced (no loss — appends merge — but concurrent turns on different nodes may miss each other's context). `reject`: `409` with `Retry-After` — **recommended for production** (Helm: `cluster.degradedTurns` in the chart's `eddi:` block; the Kustomize `nats` component sets it) |
| `eddi.cluster.degraded.nonces` | `reject` | Replay protection when NATS is down — the webhook delivery de-duplication (the only replay protection of the `github` and `generic-hmac` schemes) and the Teams activity de-duplication; group-transcript signing does not use NATS: `reject` refuses with `503` (fail closed; a webhook sender retries); `local` checks node-locally only |
| `eddi.cluster.degraded.rate-limits` | `local-share` | `local-share`: each node enforces its share of a global tool limit (limit ÷ known members, never looser than configured); `reject`: rate-limited tools are refused |
| `eddi.cluster.readiness.require-nats` | `false` | `true` reports the node not-ready while degraded. Off by default: a NATS blip must never empty the load balancer |
| `eddi.cluster.readiness.require-first-connect` | `true` | Not ready until the node has connected to NATS once since boot: one that never connected cannot take a lease, so every turn it served ran unfenced. A later outage keeps it ready. `false` serves degraded from boot |
| `eddi.cluster.readiness.fail-on-misconfiguration` | `true` | Not ready while the NATS connection fails for a reason retrying cannot heal — an authentication or authorization error, a TLS failure, client options that could not be built. The cause is logged at ERROR and counted in `eddi_cluster_nats_errors_total{cause}`. `false` restores running degraded (and unfenced) on such a node — once it has connected before. A node that never connected stays not-ready through `require-first-connect` as well, so serving from boot needs **both** set to `false` |
| `eddi.cluster.events.max-age` | `1h` | Retention of the cluster event stream. A node disconnected for longer, or that sees a gap, flushes every invalidatable cache |
| `eddi.cluster.activity.max-age` | `24h` | Retention of the cluster activity timeline (`<prefix>_ACTIVITY` stream, at most 10,000 entries) the cluster console shows: nodes joining and getting lost, lease takeovers, fenced writes, degraded mode, deployments and admin actions |
| `eddi.cluster.events.outbox-size` | `10000` | Events kept for publishing while NATS is unreachable; on overflow the node asks every node to resync on reconnect |
| `eddi.cluster.events.resync-jitter` | `5s` | A cache resync every node runs for the same reason (a cluster-wide request, a gap after an outage, a recreated event stream) starts after a random delay up to this, so the nodes do not reload from the database in the same second. An administrator's resync runs at once on the node that asked. `0s` turns it off |
| `eddi.cluster.deployments.transient-ttl` | `10m` | Lifetime of the cluster record of a deployment made with `autoDeploy=false` (`<prefix>_DEPLOYMENTS` bucket). Nodes serving it rewrite it before it expires, so it lasts while the cluster runs, through rolling restarts, and is forgotten once no node has served it for this long |
| `eddi.cluster.gdpr-stop-timeout` | `10s` | How long a GDPR erasure waits for every other node to confirm that it stopped the user's in-flight work (the wait ends early once all of them answered). Each node also drains its asynchronous writers before it answers, so the erasure waits this plus `eddi.gdpr.drain-timeout`; a permanent conversation delete's `erasure-drain` scatter waits the same |
| `eddi.cluster.signing.key` | — | HMAC key that signs node RPCs, their replies and cluster events; at least 32 characters, the same on every node, kept outside NATS (a Kubernetes Secret, not the NATS credentials). Unset: messages are unsigned and a warning is logged at boot. Also seals the user-id hash a GDPR stop sends. See [Clustering](clustering.md#signed-control-plane) |
| `eddi.cluster.signing.previous-keys` | — | Comma-separated keys still accepted for verification while a key is rotated |
| `eddi.cluster.signing.required` | `false` | `true` refuses unsigned cluster messages, and a node without a key refuses to start. Leave `false` until every node signs — that is what lets a node of the previous version take part in a rolling upgrade ([order](clustering.md#rolling-upgrades)) |
| `eddi.cluster.signing.max-age` | `60s` | How old (or how far ahead of this node's clock) a signed RPC may be, and how long its nonce is remembered against a replay. Events use the event retention instead, since a reconnecting node legitimately receives events that old |
| `eddi.cluster.signing.max-remembered-nonces` | _(from `eddi.cluster.events.max-age`)_ | Unset: `500000` for an event retention of up to an hour, in proportion for a longer one, at most `2000000`. Most nonces a node remembers against a replay. Each is kept exactly until its message expires (an RPC after `max-age`, an event after the event retention plus `max-age`), never evicted earlier: a node already holding this many refuses further signed messages, counted as `eddi_cluster_signing_rejected_total{reason="nonce_capacity"}`, because forgetting a nonce early would let its message be replayed. Raise it, or shorten `eddi.cluster.events.max-age`, if that counter moves |
| `eddi.cluster.local-cache-ttl` | `60s` | Backstop expiry of node-local caches that events invalidate (agent triggers, user conversations), for an event that was lost anyway |
| `eddi.cluster.model-cache.max-age` | `15m` | A cached chat model is rebuilt at least this often even while busy, so a rotated key reaches it even if the rotation event was lost |
| `eddi.cluster.hitl-recovery.interval` | `60s` | Period of the leader-elected sweep that recovers conversations a crashed node left `IN_PROGRESS` |
| `eddi.cluster.hitl-recovery.min-age` | `3m` | A conversation must have been seen `IN_PROGRESS`, with no lease and an unchanged revision, for at least this long before the sweep recovers it |
| `eddi.a2a.task-ttl` | `24h` | How long an A2A task/context mapping is kept in the shared bucket, so a peer's follow-up reaches the conversation whichever node it lands on |
| `eddi.cluster.cost.ttl` | `30d` | How long a conversation's tool-cost total is kept in the shared bucket after its last update |
| `eddi.coordinator.dead-letter.max-age` | `7d` | Retention of the dead-letter stream |
| `eddi.coordinator.dead-letter.max-bytes` | `1073741824` | Size cap of the dead-letter stream in bytes (`<= 0`: none). When full, new dead letters are refused — the oldest are kept for the operator — and stay in the node-local ring (audit entries go to the JSONL file) until there is room |
| `eddi.cluster.archives.max-bytes` | `1073741824` | Size cap of the `<prefix>_ARCHIVES` object store, where exported agent archives are shared between nodes (`<= 0`: none). It shares JetStream storage with the lease bucket, so an unbounded one could block lease creates; an export that does not fit stays on the node that made it. An existing bucket is given the cap on first use |
| `eddi.coordinator.dead-letter.capture-input` | `true` | Record a failed turn's input and context in its dead letter, which is what makes it replayable. `false` keeps only the error. What is recorded passes through the secret redaction filter, and a turn flagged `secretInput` by the client — or addressed to an agent with any `scope: secret` property instruction — records neither input nor context |

---

## Conversation lifecycle & retention

| Property | Default | Description |
|---|---|---|
| `eddi.conversations.maximumLifeTimeOfIdleConversationsInDays` | `90` | Idle conversations are ended after this many days without a turn. A daily sweep does it, first run five minutes after boot; it only changes the state to `ENDED` and deletes nothing, and a conversation paused for human approval is never ended. **`-1` (or `0`) disables it**: no conversation is ended for idleness, and startup logs that it is off. The same sweep still undeploys an old agent version once no conversation on it is active, whatever this is set to; a version is old only when a newer version of the agent is deployed in the same environment, so the only deployed version stays deployed after a newer one is merely saved |
| `eddi.conversations.deleteEndedConversationsOnceOlderThanDays` | `365` | Ended conversations are permanently deleted after this many days since their last interaction. Soft-deleted conversations (deleted without `deletePermanently`) are ended and follow the same clock |
| `eddi.conversations.max-input-chars` | `200000` | Longest turn input, in characters, a caller may send to an existing conversation. Longer input is refused before anything reaches the model: **413** `input_too_large` on the REST and streaming conversation endpoints, **400** `input_too_large` on the OpenAI-compatible API, invalid params over A2A; other surfaces built on those entry points report the refusal as an error. `0` or negative disables the limit. Turns the engine drives itself for group members and sub-agents are exempt. The OpenAI-compatible API holds a client `system` message to the same ceiling (`400 input_too_large`) |
| `eddi.conversations.max-document-bytes` | `14680064` | Largest stored conversation document, in bytes (14 MiB, below MongoDB's 16 MB document limit), applied on both backends. Before a turn is written the engine estimates the document's size without serialising the whole document. The estimate is best effort: on the fixture documents it was calibrated against it runs at or somewhat above the stored size, but it can differ for other content (JSON escaping on PostgreSQL, individually serialised values), it is treated as over the limit when the document nests too deeply to walk, and it is skipped (no refusal) if estimation itself fails. Do not use it to compute guaranteed storage headroom. A turn that would cross the limit is not written and its caller is told so: **507** with `error.code` `TURN_NOT_STORED` and `errorType` `conversation_too_large` on the REST say endpoint, an `error` event with `code` `turn_not_stored` on a stream. The conversation keeps its earlier turns and is marked `ERROR`. A conversation already over the limit refuses every further say and rerun **before it runs** (507, `error.code` `CONVERSATION_TOO_LARGE`; stream `code` `conversation_too_large`), so no model or tool call is spent on it; undo, redo, end and resuming a pending approval still work. Start a new conversation. Counted as `eddi_turn_not_stored_total{reason="conversation_too_large"}`. On PostgreSQL this is a new limit and a policy one (the database has none at this size). `0` or negative leaves it to the database. See [Conversation memory](conversation-memory.md#when-a-turn-is-not-stored) |
| `eddi.conversations.last-modified-min-interval-seconds` | `0` | Shortest time between two updates of one conversation's `lastModifiedOn` (a field of the conversation descriptor) from the same instance. `0` stamps after every turn. Above `0`, a turn within that many seconds of this instance's last successful stamp of the conversation writes no descriptor update, which saves one database write per such turn. The interval is measured from the moment the earlier stamp was sent, not from its acknowledgment, so a slow database write does not stretch it. The stored value then trails the conversation's last turn by less than the interval (a failed stamp is retried on the next turn; the first turn an instance runs for a conversation always stamps; there is no trailing stamp), as long as nothing lowers the field: a full descriptor write (a read-modify-write path) can restore an older value, which the throttle does not see, and until a later turn stamps again (after the interval) the retention sweep and the rating window act on that older value. The per-turn stamp never moves the value backwards, whatever this is set to, so this bound also holds when a conversation's turns move between instances. Two caveats: an instance whose clock runs ahead writes a stamp that later, correct stamps no longer lower, so the retention sweep and the rating window are off by that skew until real time catches up; a node whose clock runs behind writes a stamp older than the turn by that skew (on top of the interval), so the retention sweep and the rating window can act early for that conversation; and "never backwards" is a property of the per-turn stamp, not of the field (see the full-write caveat above). Four readers see the lag: the conversation listings, which sort on it, can order a conversation slightly late; the retention sweep of `eddi.conversations.deleteEndedConversationsOnceOlderThanDays` can delete an ended conversation up to the interval earlier; a conversation's rating window (`ratingWindowHours`) closes up to the interval earlier; and the `lastInteraction` a conversation's status reports can lag by up to the interval. The idle sweep ages conversations by their own step timestamps and is not affected. Each instance remembers at most 20,000 conversations; one it forgot is simply stamped again |
| `eddi.conversations.title-max-length` | `80` | Longest default conversation title, in characters (clamped to 10–200). A conversation is titled with its first user message that was not secret (no `secretInput`, nothing vaulted by a `scope: "secret"` property, not withheld by a guardrail), whitespace collapsed and cut at a word. An owner's rename (`PATCH /conversationstore/conversations/{conversationId}`) and an agent's model-written title (`titleGeneration`, see [agent-config-authoring.md](agent-config-authoring.md#conversation-titles-titlegeneration)) are not bound by it |
| `eddi.expressions.max-length` | `32768` | Longest expression string, in characters, the expression parser accepts — a `context` entry of type `expressions`, a dictionary's `expressions`, a rule's `inputmatcher`/`contextmatcher` text. A client-sent context entry over it is refused with **413** `input_too_large` (the same refusal as a too-long input); one the engine meets inside a turn fails that task. `0` or negative disables the bound. See [security.md](security.md#parser-and-matcher-bounds) |
| `eddi.expressions.max-depth` | `32` | Deepest parenthesis nesting the expression parser accepts, counted the same way and refused the same way as `eddi.expressions.max-length`. Each level is one recursion; the shipped agent configs use three |
| `eddi.turns.idempotency.ttl-seconds` | `600` | How long a completed turn stays recognisable by its `Idempotency-Key` / `X-EDDI-Request-Id`, so a retried `say` returns the stored answer instead of running again. `0` disables idempotent turns. See [Conversations](conversations.md#idempotent-turns) |
| `eddi.usermemories.deleteOlderThanDays` | `-1` | Persistent user memories older than this are deleted. **`-1` disables the sweep** — memories are kept forever until you set a positive number. Relevant to [GDPR](gdpr-compliance.md) and [HIPAA](hipaa-compliance.md) |
| `eddi.conversation.client-context.permitted-reserved-keys` | *(empty)* | Comma-separated engine-reserved context keys that clients are allowed to set. Empty (the default) drops all of them from client-supplied context. Only `groupId`, `groupConversationId`, `groupDepth`, `groupTranscript`, `dynamicAgentConfig`, `dynamicCreatedAgentIds`, `delegationDepth`, `selfContinuation`, `scheduleFireId`, `scheduleMaxCostPerFire`, `attachmentShareDepth`, `emailIntegration` and `output` are recognized; anything else is ignored. `output` lets clients send an `output*` entry of type `object` again, which the output step stores as the agent's reply. Set this only where every caller is trusted — see [Passing Context Information](passing-context-information.md#reserved-context-keys) |
| `eddi.conversation.client-context.max-entry-chars` | `200000` | Longest single context value, in characters (strings, numbers and map keys at any depth, plus 16 for every list element and map entry, about what storing one costs; the entry's key counts towards `max-total-chars` only), a client may send with a turn or a conversation start. Longer context is refused with **413** `input_too_large` before the turn runs. The inline base64 `data` of an `attachment_*` entry does not count. `0` or negative disables it. Context EDDI itself sets (group members, schedules, integrations) is exempt. See [Passing Context Information](passing-context-information.md#size-limits) |
| `eddi.conversation.client-context.max-total-chars` | `500000` | Longest client context in all, counted like `max-entry-chars` over every entry, keys included; refused the same way. A context value is stored with the turn and returned with the conversation, so this bounds how much one request can add to a conversation document. `0` or negative disables it |
| `eddi.delegation.allowance-ttl` | `1h` | How long the stored allowance of a delegation counts against the delegating conversation's cost ceiling when the callee never finishes. Measured from the time the caller stopped waiting; a callee that waits for an approval is not affected. See [Group conversations](group-conversations.md#cost-ceilings-across-delegations) |
| `eddi.conversation.client-context.max-entries` | `100` | Most context entries a client may send with one turn or start; refused the same way. Every entry is stored as a datum of its own, so many tiny entries grow a turn's stored document far beyond their character count (120,000 empty entries made one turn too large for MongoDB). `0` or negative disables it |
| `eddi.coordinator.max-active-conversations` | `10000` | Ceiling on concurrently tracked conversations: how many conversations may hold a turn queue at once. Only a turn for a conversation that has none is refused; follow-up turns are always queued |
| `eddi.conversation.max-in-flight-turns` | `auto` | Turns this node runs at once, queued or executing. One more is refused with **503** `capacity_exceeded` and `Retry-After`, and counted as `eddi_turn_rejected_total{reason="in_flight_limit"}`. Turns run on virtual threads, so this limit, not the worker pool, is the node's turn ceiling, and heap is what bounds it. **`auto`** derives it from the maximum heap: (max heap − 256 MB) ÷ `eddi.conversation.in-flight-turn-memory-mb`, e.g. 128 at a 512 MB heap, ~1400 at 3 GB, ~2900 at 6 GB. The node logs the value it resolved at startup and exports it as `eddi_conversation_max_in_flight_turns`. A number sets it; `0` or negative disables it. **Leave headroom above the number of conversations you expect to be active at once (roughly 10–20 %).** A turn holds its place until it has been persisted and its follow-up work (its long-term memory writes, a continuation) is done, so a client that sends its next turn straight away can arrive before the previous turn released its place. In a load test with exactly as many clients as the limit (1000 against 1000), 5–12 % of turns were refused this way. Keep the database pool in step (MongoDB driver default 100 connections, `maxPoolSize` in the connection string; PostgreSQL `quarkus.datasource.jdbc.max-size`, Quarkus default 50) |
| `eddi.conversation.skip-turns-of-timed-out-callers` | `true` | A REST turn is answered `408` once `systemRuntime.agentTimeoutInSeconds` has passed since its request **arrived**, time spent waiting for a thread included. A turn still queued at that moment is dropped instead of run: its caller already has the `408`, and running it would spend a model call and database writes on an answer nobody reads. Under overload that is every queued turn, which is how goodput can fall to zero. The input is not consumed, so a retry runs normally. Counted as `eddi_turn_skipped_total{reason="caller_timed_out"}`. `false` runs such turns as before. Streams, schedules and group members carry no caller deadline and are unaffected |
| `eddi.conversation.in-flight-turn-memory-mb` | `2` | Heap budget per in-flight turn for `max-in-flight-turns=auto`. Load tests measured about 1 MB for short conversations; 2 leaves room for long histories and tool payloads. Raise it for agents with large RAG contexts or tool results |
| `eddi.conversation.max-queued-turns-per-conversation` | `20` | Turns one conversation may have waiting behind the one it is running; one more answers **503** `capacity_exceeded`, counted as `eddi_turn_rejected_total{reason="conversation_queue"}`. Turns of a conversation run one at a time, so a client that keeps sending without waiting for answers (a retry storm, a bot loop) only builds a queue that holds permits and loaded conversations. `0` or negative disables it |
| `eddi.conversation-upgrade.turn-wait-ms` | `30000` | How long `POST /administration/{environment}/upgradeconversations/{agentId}` waits, per page of 100 conversations, for each conversation's queued turns to finish before its generation write runs. A conversation still busy then is withdrawn and reported as `busy`; run the call again |
| `eddi.coordinator.max-dead-letters` | `1000` | Retained dead-letter entries. `-1` unbounded, `0` retain none |

### Graceful shutdown

Tuned for Kubernetes pod replacement (an upgrade, an eviction, a reschedule): EDDI reports itself
not-ready first, waits for the load balancer to notice, then drains in-flight conversations. The
HTTP server keeps answering during both, so a turn that is running when SIGTERM arrives still
delivers its reply.

| Property | Default | Description |
|---|---|---|
| `eddi.shutdown.readiness-grace-seconds` | `3` | Time between failing readiness and starting the drain. Must exceed your ingress's health-check interval, or requests keep arriving mid-drain |
| `eddi.shutdown.drain-timeout-seconds` | `20` | How long to wait for in-flight conversations before exiting anyway. Keep it below your orchestrator's `terminationGracePeriodSeconds` |
| `eddi.shutdown.drain-poll-millis` | `100` | How often the drain re-checks for completion |
| `quarkus.shutdown.timeout` | `1s` | After the drain, how long to wait for HTTP responses still being written. Counts against `terminationGracePeriodSeconds` as well |

### Streaming

| Property | Default | Description |
|---|---|---|
| `eddi.streaming.cancel-on-client-disconnect` | `true` | Abort the turn when a `/stream` SSE client goes away — and when a streamed `/v1/chat/completions` client disconnects or the stream hits `eddi.openai-compat.request-timeout-seconds`. Set `false` to let the turn finish and persist, so a reconnecting client can read the result. An agent overrides it for its own conversations with `streamingClientDisconnect` (`cancel` or `finish`). A client that leaves after the turn finished generating never cancels it |
| `eddi.streaming.resume-cancel-on-client-disconnect` | `false` | The same for `POST /agents/{id}/resume/stream` only. Off by default: a resume is a deliberate human decision whose approved tool calls may already have run, so a dropped connection must not discard the turn. `true` cancels (and discards) the resumed turn |
| `eddi.streaming.keepalive-interval-seconds` | `15` | Write an SSE comment line (`: keep-alive`) on a turn stream that has carried nothing for this many seconds, so a load balancer or proxy idle timeout does not cut a turn whose model is still working. The same tick ends a stream whose turn has written an event and then none for `systemRuntime.agentTimeoutInSeconds` plus this interval, with an `error` event of code `turn_timeout` and `retryable: false` (the stream cannot know whether the turn was stored; the client reads the conversation first). Group discussion streams get the keep-alive only. `0` turns both off |
| `eddi.streaming.max-concurrent-streams` | `5000` | Open SSE streams this node accepts — agent turns, resumes, group discussions, `/v1/chat/completions` with `stream: true` and A2A `message/stream` together (the `/me/events` and admin streams have their own limits). One more is refused with `503`, a `Retry-After` of 3 to 8 seconds and `{"code":"streams_at_capacity","retryable":true}` before its turn starts and before its access check reads the store, instead of slowing every stream down. `0` = unlimited |
| `eddi.streaming.max-pending-events` | `512` | Events one agent turn, resume or group discussion stream may have handed to the connection without the client having taken them. A client that falls this far behind (a stalled phone, a reader that stopped) is disconnected — the stream's disconnect policy applies — instead of the server buffering for it. `/v1` and A2A streams write through a blocking response body and are outside it |
| `eddi.streaming.max-pending-bytes` | `1048576` | The same bound in bytes on the wire, for the same streams (not `/v1` or A2A): each event counts its UTF-8 size plus its SSE framing (`event:`/`data:` fields and line breaks, an upper bound), and keep-alive comments count too. It bounds the backlog, not one event: a stream with nothing unsent admits the next event even when it is larger than this, up to `eddi.streaming.max-pending-bytes-total`. Such an event must fit the node budget as it stands: it never closes another stream to make room, and when the budget cannot take it, its own stream is closed (reason `backpressure`) without cancelling the turn. |
| `eddi.streaming.max-pending-bytes-total` | `268435456` | The same bound, in bytes on the wire, for all native streams of the node together, so thousands of slow clients cannot fill the heap even when each stays under its own bound. When it is spent, the stream holding the most unsent data is closed (reason `backpressure`) without cancelling its turn, and the write that hit the limit goes through; the bound is therefore soft by the writes in flight. `/v1` and A2A streams are outside it |
| `eddi.streaming.disconnect-concurrency` | `16` | Threads that do the store work of cancelling the turns of vanished stream clients (the turn's in-memory cancel flag is raised at once, before this queue). A proxy restart that drops thousands of streams at once queues their cancels behind these instead of hitting the datastore with all of them together |
| `eddi.streaming.disconnect-queue-capacity` | `10000` | How many of those cancels may wait for the threads above. A cancel that finds the queue full is dropped and counted (`eddi_streaming_disconnect_dropped_total`): the turn's cancel flag was already raised, so it still stops and settles its own state; what is lost is the withdrawal of self-continuations an earlier turn had queued |
| `eddi.user-events.enabled` | `true` | The per-user event stream `GET /me/events` ([User Events](user-events.md)). `false` answers it `404` and raises no events |
| `eddi.user-events.max-connections-per-user` | `8` | Open `/me/events` streams one principal may hold on one node (one per browser tab); the next is refused `429`, after the user's already-disconnected streams are dropped. With authorization off every caller shares one anonymous bucket, which this cap does not apply to; `max-connections` still does |
| `eddi.user-events.max-connections` | `10000` | Open `/me/events` streams on one node, all users together; the next is refused `429` |
| `eddi.user-events.buffer-size` | `64` | Frames a stream may have written but not yet acknowledged; a client further behind is closed as a slow consumer and reconnects |
| `eddi.user-events.dispatch-queue-size` | `10000` | Events waiting for fan-out on one node; an event that finds the queue full is dropped and counted (`eddi_user_events_dropped_total{reason="dispatch_queue_full"}`) |
| `eddi.user-events.heartbeat-interval` | `20s` | How often each stream gets a keep-alive comment line — also how soon a vanished client is noticed and its slot freed |
| `eddi.user-events.max-connection-age` | `1h` | A stream is closed after this long, and at its access token's expiry, so the roles captured when it opened are re-read on reconnect |
| `eddi.llm.tool-loop.streaming.enabled` | `true` | Stream tokens during tool-calling turns rather than falling back to a single chunk |
| `eddi.llm.streaming.require-finish-reason` | unset (per provider) | `true`: a streamed model call counts as complete only when the provider names a finish reason; a stream that just ends is a failure (retried while nothing reached the client). `false` accepts such a stream as a complete answer. Unset, the provider decides: strict for `openai`, `azure-openai`, `anthropic`, `bedrock`, `gemini`, `gemini-vertex`, `mistral` and `jlama` without a custom `baseUrl`, lenient for every other type and any task with its own `baseUrl` (a lenient endpoint is warned about once and counted in `eddi_llm_stream_no_finish_reason_accepted_total`). A task overrides it with `streaming.requireFinishReason`. See [The streaming contract](langchain.md#the-streaming-contract) |
| `eddi.llm.streaming.idle-timeout-seconds` | `30` (`300` for `gemini`, `gemini-vertex`, `mistral`, `ollama` and `jlama`) | Longest silence of a streamed model call after its first event before it is given up as a timeout; `0` turns it off. The time to the first token is not covered. Unset, the five providers named get 300 seconds: their stream carries nothing while the model writes a tool call's arguments, so a long argument looked like a dead stream. Set, it applies to every provider. A task overrides it with `streaming.idleTimeoutSeconds` |
| `eddi.llm.max-response-bytes` | `33554432` (32 MB) | Most bytes one LLM provider response may deliver to the OpenAI, Anthropic, Gemini, Mistral and Ollama clients (a streaming response counts over the whole stream), and one MCP server response to the MCP client. Past it the call fails instead of reading on |
| `eddi.llm.parameter-catalog.drop-rejected` | `true` | Remove an LLM task parameter the catalog says the configured model rejects before the model is built (with a WARN); `false` only warns and still sends it. See [LLM Parameters Reference](llm-parameters.md) |
| `eddi.llm.pricing.unpriced-policy-floor` | `ALLOW` | The loosest the price catalog's `unpricedPolicy` may be: `ALLOW`, `REFUSE_WHEN_BUDGETED` or `REFUSE`. The effective policy is the stricter of the two, so neither a catalog edit nor a store outage goes below it; an unparseable value reads as `REFUSE`. See [Model Pricing](model-pricing.md#strict-mode) |
| `eddi.llm.pricing.catalog-floor` | `false` | Makes the price catalog a floor: a task, cascade step or guardrail may price a model the catalog knows (base, cache and long-context prices) at or above the catalog's price, never below — except on a local or self-hosted provider (`ollama`, `jlama`, `openai-compatible`), which is never floored — so an explicit `inputPricePer1M: 0, outputPricePer1M: 0` cannot switch cost ceilings, tenant budgets and `unpricedPolicy` off for a hosted model. Off, an explicit price (a `0` included) beats the catalog, which a free local model needs. A zero on a hosted provider is warned about at save and at deploy and counted in the explicit-zero-calls pricing metric (see [Metrics](metrics.md)) either way. See [Model Pricing](model-pricing.md#explicit-zero-prices) |
| `eddi.llm.pricing.max-configured-price-per-1m` | `1000` | The highest price in USD per 1M tokens that an agent, group or knowledge base may set. A save above it is refused; a stored price above it is not used (the price catalog applies, else the call is unpriced). At most `10000`, the price catalog's own limit. See [The range of a configured price](model-pricing.md#the-range-of-a-configured-price) |
| `eddi.llm.pricing.max-configured-price-per-unit` | `10` | The highest price in USD per tool call (`toolPricing`), audio minute or ingested media item. A save above it is refused; a stored tool or media price above it is charged at this maximum. At most `100` |
| `eddi.llm.pricing.max-input-tokens-per-call` | `2000000` | The most input tokens one model call is charged for, whatever its provider reports. A lower cap applies to a text-only request. See [Reported token counts](model-pricing.md#reported-token-counts-are-checked) |
| `eddi.llm.pricing.max-output-tokens-per-call` | `200000` | The most output tokens one model call is charged for. A lower cap applies when the call sets a small output limit. Raise it if a model really writes more in one call. This and the three settings above are read at startup, so a change needs a restart. `0` or a negative value in any of them means its default, not "nothing allowed", and is logged |
| `eddi.llm.pricing.provider-normalization` | `true` | Normalize provider token usage before pricing (Anthropic/Bedrock cache tokens added to input, Gemini thinking to output). `false` restores the pre-catalog counts. See [Model Pricing](model-pricing.md#what-the-providers-report) |

---

## Scheduling

Full narrative and metrics: [scheduling.md → Deployment Configuration](scheduling.md#deployment-configuration).

| Property | Default | Description |
|---|---|---|
| `eddi.schedule.enabled` | `true` | Master switch for the poller |
| `eddi.schedule.poll-interval` | `15s` | How often due schedules are looked for — the floor on firing punctuality |
| `eddi.schedule.poll-batch-size` | `100` | Schedules looked at per cycle |
| `eddi.schedule.max-concurrent-fires` | `100` | Most fires one instance runs at once. A poll claims no more schedules than there are free slots and never waits for its fires, so a long fire does not delay claiming other due schedules |
| `eddi.schedule.lease-timeout` | `10m` | Claim lease before another instance may re-claim. Must outlast `fire-timeout` + 30 s, or a running fire becomes reclaimable and executes twice; a shorter value is raised at startup (to `fire-timeout + 30s + 1m`) with a warning |
| `eddi.schedule.max-retries` | `5` | Attempts before `DEAD_LETTERED` |
| `eddi.schedule.backoff-base-seconds` | `15` | Retry delay = `base × multiplier^(attempt-1)` |
| `eddi.schedule.backoff-multiplier` | `4` | Defaults give 15s, 60s, 4m, 16m, 64m |
| `eddi.schedule.min-interval-seconds` | `60` | Smallest cron interval a schedule may request |
| `eddi.schedule.instance-id` | *(hostname)* | Cluster claim identity. Set explicitly where hostnames are recycled |
| `eddi.schedule.default-timezone` | `UTC` | IANA zone for schedules that name none |
| `eddi.schedule.fire-timeout` | `5m` | How long one fire (conversation turn, Dream run, team cadence) may run before it is interrupted and recorded FAILED ("exceeded eddi.schedule.fire-timeout"). Raise it for long Dream runs; the lease follows. The Agent Health rollup pass has a deadline 30 s (at most a quarter of it) before it, and its daily-row drain keeps 45 s before that deadline (half of the pass under a timeout below `2m`); the self-heal runs after the drain and takes none of it (what it marks is drained right after it while that deadline leaves time). The deadline is checked between store calls, not a guaranteed end: a blocked daily-row store call can run past it. Nor is this timeout an end bound: its interrupt is a best-effort cancellation, and a store call that ignores interruption keeps running past the timeout and the lease. The outcome evaluation's own thread bounds only the wait for that evaluation |
| `eddi.schedule.hitl-timeout-retry-interval` | `2m` | When a HITL approval timeout's decision cannot be applied yet (store blip, node draining, a decision in flight), when it is tried again. HITL timeouts are re-armed, never dead-lettered |
| `eddi.schedule.persistent-conversation-max-steps` | `0` | Off by default. Steps after which a `conversationStrategy: persistent` schedule ends its (idle) conversation and starts a new one, carrying over its `conversation`-scoped properties but not the LLM history. Keeps the document clear of MongoDB's 16 MB limit; see [Scheduling](scheduling.md#long-running-persistent-schedules) |
| `eddi.schedule.max-per-owner` | `200` | Most enabled schedules one creator may have; create and enable are refused with `429` beyond it. `0` = no limit. See [Scheduling](scheduling.md#limits) |
| `eddi.schedule.max-total` | `10000` | Most enabled API-created schedules in the whole deployment; `0` = no limit |
| `eddi.schedule.fire-log-retention` | `90d` | Fire logs older than this are deleted by a periodic sweep. `0` keeps everything — a 60-second heartbeat alone writes ~525,600 rows a year |
| `eddi.continuation.recovery.enabled` | `true` | The self-continuation recovery sweep: arms a continuation a turn decided and committed but never armed because its node stopped in between. Off, the outbox records are still written and a sweep switched back on arms what is left — see [Long jobs](long-jobs.md#crash-recovery) |
| `eddi.continuation.recovery.interval` | `60s` | How often the sweep runs on each node (one node does the work, under the `leader.continuation-recovery` lease) |
| `eddi.continuation.recovery.grace-period` | `60s` | How old a decision must be before the sweep looks at it. The turn's own arm runs milliseconds after its commit; the grace period keeps the sweep off decisions still being armed |
| `eddi.continuation.recovery.batch-size` | `100` | Most decisions one pass handles, lowest `sweepAt` first (the decision time, or the retry time of a record a pass could not settle), from an index over the outbox records only |
| `eddi.schedule.fire-log-prune-interval` | `1h` | How often that sweep runs. The `DELETE` is by timestamp and therefore idempotent, so it needs no cluster claim |
| `eddi.ingestion.throttle.daily-cooldown` | `1h` | After a run stopped on an embedding provider's **daily** quota, how long the source's scheduled runs are held back when the provider's reset time is not known. Gemini's is (midnight Pacific time) and is used instead — see [rag.md](rag.md#when-the-embedding-provider-throttles) |
| `eddi.ingestion.throttle.cooldown` | `1m` | After a run stopped on a provider's **rate limit** that named no time to wait, how long from the run's end its scheduled runs are held back |
| `eddi.ingestion.throttle.unbound-max-wait` | `10s` | The longest one ingestion embedding call with no run deadline of its own waits on a provider's rate limit, in total, before it gives up as throttled (an HTTP request answers `429` with `Retry-After`). Source runs and direct ingestion bind their own deadline and are not limited by it |
| `eddi.rag.multimodal.require-paid-tier-ack` | `false` | When `true`, a source reads media only with `settings.media.acknowledgePaidTier: true` as well as `acknowledgeProviderProcessing` — that its provider keys are on a paid tier, whose terms do not use the content to improve the model. Checked on save and at run time — see [rag.md](rag.md#media-images) |
| `eddi.rag.retrieval.max-fetch` | `400` | The most matches one retrieval (an agent's, `/search`, `/evaluate`) asks the vector store for while grouping a media segment's two entries and the folder scope leave fewer than `maxResults`. Never fewer than `maxResults` — see [rag.md](rag.md#media-images) |
| `eddi.ingestion.embed-batch-size` | `100` | Most segments one ingestion embedding call sends to the provider. Each batch waits out a rate limit on its own, so a retry repeats only the refused batch, not the whole document |
| `eddi.rag.ingestion.work.max-attempts` | `5` | How often a queued document may fail (a 5xx, a timeout, a document that would not embed) before it is failed for good and left alone until its version changes or **Retry failed** re-queues it. A queued deletion is never given up: after this many attempts it is tried once a day. A throttle, a budget stop or lost ownership is not a failure and does not count — see [rag.md](rag.md#the-work-table) |
| `eddi.rag.ingestion.work.claim-batch` | `20` | How many queued documents a run's drain claims from the work table at a time |
| `eddi.rag.throttle.googleDrive.units-per-minute` | `250000` | Google Drive quota units each connection may spend per minute on each node (a listing or metadata read costs 100, a download or export 200); a call over it waits within the run's deadline. `0` turns the limit off. A throttle Drive answers is shared across nodes regardless |
| `eddi.rag.ingestion.schedule-repair.enabled` | `true` | At startup, gives a next fire time to any RAG ingestion schedule stored without one. Such a row reads back enabled and can never be selected by the poller, so it looks scheduled and never runs. The sweep only touches rows that have no fire time at all, so an already armed row is skipped and a boot with nothing left to repair does no writes. It is not guaranteed to finish in one pass: it stops at its own 20,000-row bound, and at a store failure, logging a warning that says which — a later boot picks up the rows it never examined — see [rag.md](rag.md#ingestion-sources) |
| `eddi.rag.ingestion.cleanup-sweep-interval` | `15m` | How often every node retries the vector-store cleanups owed by removed RAG ingestion sources (first run 10 minutes after boot; a pass is skipped while the previous one still runs). Each retry takes the source's maintenance claim, so a node that finds it taken skips the record — see [rag.md](rag.md#ingestion-sources) |

---

## Alerts

Full narrative: [alerts.md](alerts.md#operating-alerts).

| Property | Default | Description |
|---|---|---|
| `eddi.alerts.enabled` | `true` | Off: no alert work is queued and the `alerts-maintenance` schedule is not created |
| `eddi.alerts.queue-capacity` | `1000` | Work the alert worker may have waiting; past it work is dropped (`eddi_alerts_dropped_total`), never waited for |
| `eddi.alerts.maintenance-interval` | `60s` | Heartbeat of the `alerts-maintenance` system schedule (retries, digests, retention); at least 15 s. Read when the schedule is created |
| `eddi.alerts.max-attempts` | `5` | Delivery attempts per target before it is marked `FAILED` |
| `eddi.alerts.retry-base` | `30s` | Retry backoff: `base × 4^(attempt-1)`, at most six hours |
| `eddi.alerts.claim-lease` | `2m` | How long a node owns a delivery in progress before the maintenance job may retry it |
| `eddi.alerts.event-retention` | `90d` | Alert events older than this are deleted |
| `eddi.alerts.webhook-timeout` | `10s` | Whole-exchange deadline of one webhook delivery; kept between 1 s and 60 s. The send claim lease is the longer of 30 s and three times this |
| `eddi.alerts.manager-url` | *(unset)* | The Manager's base URL; when set, delivered alerts link to the inbox and the conversation |
| `eddi.alerts.test-max-per-minute` | `6` | Test sends (`POST /alerts/rules/test`) one caller may make per minute, per node; each posts to every target of the rule. Over it, `429 TEST_THROTTLED`. `0` or less turns the bound off |
| `eddi.alerts.max-rules-per-agent` | `50` | Most rules, enabled or not, that may list one agent, and most rules over every agent (at least 1). A save that would pass it is refused with 409 `RULE_LIMIT_REACHED`; only agents the save adds are counted, so rules already over a lowered limit stay editable |

---

## Agent Health

Full narrative: [agent-health.md](agent-health.md#configuration). Independent of `eddi.alerts.*`. Not to be confused with
`eddi.health.verbose` (further down this page): that one is the `/q/health` **readiness** output, unrelated to Agent Health.

| Property | Default | Description |
|---|---|---|
| `eddi.health.enabled` | `true` | Off: no turn row is recorded; the retention sweep still runs |
| `eddi.health.queue-capacity` | `10000` | Turn rows the health worker may have waiting; past it a row is dropped (`eddi_health_dropped_total`), never waited for |
| `eddi.health.facts-retention` | `90d` | How long turn rows are kept, in whole UTC days; swept daily. Also the oldest day the rollup can recompute, and the reach of people and session counts |
| `eddi.health.orphan-sweep-window` | `48h` | How far back the daily orphan sweep looks, by the time each health row was captured (not written): the conversations of those rows are checked against the conversation store, and the rows of those that no longer exist deleted |
| `eddi.health.orphan-sweep-max` | `50000` | The most conversations one orphan sweep checks; past it a WARN. The windowed sweep keeps no cursor, so the excess is not guaranteed a later check and its turn rows may stay until `eddi.health.facts-retention`. Also the page size of the daily full scan of the session outcomes, which keeps its position in the database and walks the whole table |
| `eddi.health.rollup-interval` | `5m` | How often the `health-rollup` system job turns dirty agent days into daily rows — the normal cadence at which today's numbers catch up, not a bound on their lag (failed or queued days wait for a later pass). At least 15 s; read when the schedule is created |
| `eddi.health.daily-retention` | `730d` | How long daily rows and change markers are kept; swept daily |
| `eddi.health.cache-ttl` | `60s` | How long the health views cache what they read from the stores (per query and agent, never per caller); `0` switches the cache off |
| `eddi.health.apdex-t` | `4s` | The Apdex threshold T: a turn of at most T satisfies, one of at most 4T is tolerated. Applies to days rolled up after a change |
| `eddi.health.session-window` | `24h` | The inactivity window after which a session closes, for every origin but e-mail — what splits a conversation into the sessions outcomes are judged on. An agent overrides it per origin with `healthConfig.inactivityWindowHours` |
| `eddi.health.email-session-window` | `72h` | The same for e-mail conversations |
| `eddi.health.outcome-feed-overlap` | `15m` | How far behind its watermark the outcome evaluation re-reads conversations every pass. Turn rows are ordered by their capture time, set before they wait on a node's health queue, so a row can land after the watermark passed it; the overlap catches one up to this late, at the cost of re-judging that many minutes of conversations each pass. A later row is judged with its conversation's next change or when its session is due. `0` turns off only this lookback: the feed still re-reads the conversations at its watermark's own timestamp, and failed conversations are still retried |
| `eddi.health.min-outcome-coverage` | `0.5` | The outcome coverage (closed sessions with an outcome other than `ENDED_QUIETLY`) below which the effectiveness rates are withheld — `value: null` with a hint |
| `eddi.health.event-match-window` | `72h` | How long a business event of a `health-outcomes` webhook target that matches no session yet is kept for a late match (its session may not be evaluated yet); then it is deleted and counted `eddi_health_events_total{outcome="expired"}` |
| `eddi.health.events.max-per-request` | `100` | The most business events one `health-outcomes` webhook request may carry; more is a 413 |
| `eddi.health.events.max-pending-per-agent` | `10000` | The most unmatched business events one agent may have waiting; past it further events are refused (`agent_backlog_full`, 429 when every event of a request was) |

Thresholds, critical measures, budgets, the SLO (including a per-agent Apdex T, which overrides `eddi.health.apdex-t` for that
agent) and overrides are **not** properties: they are each agent's [health profile](agent-health.md#health-profiles-and-presets),
stored per agent over `PUT /agents/{agentId}/health/profile` and not part of agent export or sync. `HEALTH` alerts follow
`eddi.alerts.enabled`. The unauthenticated owner report endpoint is opened by the permit rule
`quarkus.http.auth.permission.health-report.*` (`GET`/`HEAD` of `/health/reports/*` only) in `application.properties` —
see [security.md](security.md#agent-health-owner-reports).

Thresholds, critical measures, budgets, the SLO (including a per-agent Apdex T, which overrides `eddi.health.apdex-t` for that
agent) and overrides are **not** properties: they are each agent's [health profile](agent-health.md#health-profiles-and-presets),
stored per agent over `PUT /agents/{agentId}/health/profile` and not part of agent export or sync. `HEALTH` alerts follow
`eddi.alerts.enabled`. The unauthenticated owner report endpoint is opened by the permit rule
`quarkus.http.auth.permission.health-report.*` (`GET`/`HEAD` of `/health/reports/*` only) in `application.properties` —
see [security.md](security.md#agent-health-owner-reports).

---

## Knowledge bases (RAG)

| Property | Default | Description |
|---|---|---|
| `eddi.rag.in-memory.max-segments` | `50000` | Most segments all `in-memory` knowledge bases may hold together. In-memory stores are never evicted, so this is what bounds their heap use — at 1536 dimensions, 50,000 segments are roughly 300 MB of vectors plus their text. A write past it fails (an ingestion run reports `FAILED` naming this setting) and nothing is evicted to make room. `0` or negative disables the cap — see [rag.md](rag.md#vector-stores) |
| `eddi.rag.pgvector.pool.max-size` | `10` | Most connections one pgvector connection pool opens. EDDI keeps one pool per PostgreSQL server and login (host, port, database, user, password), shared by every knowledge base that uses it; each starts empty and closes idle connections after two minutes. Applies when a pool is created — see [rag.md](rag.md#pgvector-at-scale) |
| `eddi.rag.evaluation.max-queries` | `100` | Most golden queries one `POST /ragstore/rags/{id}/evaluate` request may run; more is refused with a 400 naming this setting. Each query costs one embedding call and the request is synchronous, so this bounds both the provider bill and how long one request holds a worker — see [rag.md](rag.md#evaluating-retrieval) |
| `eddi.rag.mongodb-atlas.allowed-auth-mechanisms` | *(empty)* | Comma-separated MongoDB credential mechanisms a `mongodb-atlas` knowledge base may use besides `SCRAM-SHA-1`, `SCRAM-SHA-256` and `PLAIN` (e.g. `MONGODB-AWS,MONGODB-X509`); listing one also allows `authMechanismProperties` with it. Empty refuses the others, because they make the driver present the EDDI host's own cloud, Kerberos or certificate identity to the server the knowledge base names; list one only where every knowledge-base editor is trusted — see [security.md](security.md#ssrf-protection--urlvalidationutils) |

**Ingestion budgets are set per source, not per deployment.** A source's `settings.maxCostPerRunUsd`
and `settings.maxCostPerDayUsd` cap the dollars its embedding may cost per run (its continuations included) and per UTC calendar day (reset at midnight UTC, not a rolling 24 hours), and a
Google Drive source's `googleDrive.maxQuotaUnitsPerDay` caps the Drive quota units it spends per UTC
day. All three are unset — no ceiling — by default. The daily ones are kept in the
`rag_ingestion_budgets` table or collection, shared by every node, so they hold across the cluster,
whereas `eddi.rag.throttle.googleDrive.units-per-minute` above is per node. A budget stop is never a
failure — see [rag.md](rag.md#budgets). Large sources are refused on stores that cannot hold or index
them — see [rag.md](rag.md#sizing-for-large-sources).

---

## Agent testing

Full narrative: [agent-testing.md](agent-testing.md).

| Property | Default | Description |
|---|---|---|
| `eddi.agent-tests.max-parallel-cases` | `4` | Case repetitions of one run that execute at the same time, each a real conversation in the `test` environment |
| `eddi.agent-tests.max-concurrent-runs` | `2` | Runs that may execute at once on one node; another start is answered 429 |
| `eddi.agent-tests.max-runs-per-agent` | `50` | Run records kept per agent; older ones are deleted when a run finishes |

---

## Security & authentication

> Authentication itself is Quarkus OIDC, not an `eddi.*` property:
> `quarkus.oidc.tenant-enabled` (default `false`) is the master switch, and
> `authorization.enabled` tracks it so `@RolesAllowed` is enforced exactly when
> OIDC is on. See [security.md](security.md).

| Property | Default | Description |
|---|---|---|
| `eddi.security.unauthenticated-reminder-interval` | `off` | Repeat the "OIDC is DISABLED" WARN at this interval (e.g. `1h`) when running unauthenticated in production; `off` logs only the startup ERROR. Values under `5m` are throttled to `5m` |
| `eddi.security.allow-unauthenticated` | `false` | Permits running with OIDC disabled outside dev. `AuthStartupGuard` refuses a production boot without it |
| `eddi.security.ssrf-protection.enabled` | `false` | **Opt-in.** Validates the fully resolved target of httpCalls, MCP and A2A calls and stops following redirects; also every configured LLM/embedding endpoint, vector-store host and OpenAPI spec location (exempt: `eddi.self.base-url` and the `allowed-hosts` below). Off by default because configured targets legitimately reach internal hosts — **turn it on if any outbound URL is influenced by conversation input.** The cloud instance-metadata service (and the link-local range it lives in) is refused regardless of this setting. See [security.md → SSRF Protection](security.md#ssrf-protection--urlvalidationutils) |
| `eddi.security.ssrf-protection.allowed-hosts` | *(unset)* | Internal hosts httpCalls, MCP servers, A2A peers, LLM/embedding endpoints, vector stores and OpenAPI spec locations may still reach with `eddi.security.ssrf-protection.enabled=true`: comma-separated exact `host` or `host:port` entries, case-insensitive, no wildcards (a bare host matches any port). Listed hosts skip the private-address check, never the cloud-metadata check. While protection is **off**, an httpCall whose host or port is a template is refused at deploy time, and production logs a `[SECURITY]` WARN at startup. See [security.md → SSRF Protection](security.md#ssrf-protection--urlvalidationutils) |
| `eddi.security.unauthenticated.allowed-hosts` | *(unset)* | Only while authentication is **off** (`authorization.enabled=false`): the host names, besides `localhost`, `*.localhost`, IP addresses and the container-host names `host.docker.internal`, `gateway.docker.internal` and `host.containers.internal`, that EDDI answers to — comma-separated `host` or `host:port`, case-insensitive, a bare host matching any port. A request addressed to any other `Host` gets **421**, which is what stops a DNS-rebinding page from reaching an unauthenticated EDDI through the browser; `*` turns the check off. The same filter refuses, with **403**, a `POST`/`PUT`/`PATCH`/`DELETE` that a browser marks cross-site (an `Origin` that is neither the request's own nor in `quarkus.http.cors.origins`, or `Sec-Fetch-Site: cross-site`/`same-site` without one). `/q/health` is exempt from both. The compose stacks default it to `eddi`, their service name. See [security.md → Running without authentication](security.md#running-without-authentication) |
| `eddi.security.hsts.enabled` | `false` | Sends `Strict-Transport-Security: max-age=<eddi.security.hsts.max-age>` on every response, so a browser that has seen the origin once refuses a plain-http connection to it afterwards. Off because EDDI usually serves plain http behind a TLS-terminating proxy; turn it on when the public origin is https only (the Helm chart does when `ingress.tls` is set). Sent whatever the request's own scheme, since behind the proxy every request EDDI sees is http. `includeSubDomains`/`preload` are not offered — set them at the proxy if the whole domain is https-only |
| `eddi.security.hsts.max-age` | `31536000` | The `max-age`, in seconds, of the header above. `0` tells browsers to forget the policy |
| `eddi.health.verbose` | `false` | (Readiness, not Agent Health.) Whether the public `/q/health` readiness output carries the cluster check's details — mode, NATS connection state, `degradedSince`, node id, member count, drain state. Off, the check reports its status only: that is all a kubelet or load balancer reads, and node ids and cluster size are reconnaissance for anyone who can reach the port. `GET /administration/cluster/overview` (authenticated) reports them regardless |
| `eddi.mcp.allow-unauthenticated` | `false` | Exposes the MCP server without auth. Needs its own opt-in on top of `eddi.security.allow-unauthenticated` — inheriting one flag must not be enough to open agent CRUD |
| `eddi.secretstore.allow-unauthenticated` | `false` | Same, for the secrets vault REST surface |
| `eddi.caller-identity.enabled` | `true` | Enables `${caller:token}` / `${caller:userId}` in httpCall headers. See [httpcalls.md](httpcalls.md) |
| `eddi.caller-identity.author-roles` | `eddi-admin` | Roles allowed to **save or import** a configuration containing `${caller:token}` (httpcalls, mcpcalls and LLM configs, through REST or an import or sync), and a workflow or agent that runs one; any one suffices. The token is released only from an agent version and workflow version saved by one of these roles. Others get **403**. A group member turn, and a turn one agent starts in another, run with the chatting user's token and connection credentials withheld unless these roles saved the group and every agent it seats (current and deployed versions), or the calling chain; such a turn's `CALLER_SUPPLIED` connections and tools calling EDDI back fail too. `${caller:userId}` is not affected. Applies only with `authorization.enabled=true`. Widen it (e.g. `eddi-admin,eddi-editor`) only if every editor is trusted with the privileges of everyone who chats with their agents. See [httpcalls.md](httpcalls.md#who-may-write-callertoken) |
| `eddi.caller-identity.grandfather-pre-upgrade-versions` | `false` | Counts an agent or workflow version saved **before 6.8** (it carries no `callerTokenAuthor` mark) as saved by an author, so its `${caller:token}` calls keep working without an administrator re-saving it. Versions saved since always carry the mark, so this never covers a later edit; a version that only re-points an unmarked one (the agent cascade, a signing-key rotation) stays unmarked and is covered like it. It reopens the confused-deputy gap for any chain an editor assembled before the upgrade — or while the deployment was rolled back to an older release, since those versions carry no mark either; leave it off unless you know none exists. See [httpcalls.md](httpcalls.md#who-may-assemble-around-it) |
| `eddi.llm.restricted-providers` | `bedrock,gemini-vertex,oracle-genai,jlama` | LLM provider types only an `eddi-admin` may **save or import** (this authoring check applies only with `authorization.enabled=true`) — in an LLM task, a cascade step, a judge, a guardrail's `provider`, a summary's `llmProvider`, an agent's Dream settings or a group's LLM settings. The cloud ones authenticate with the server's own identity (AWS default credential chain, Google application default credentials, an OCI config profile); Jlama downloads any Hugging Face model into the shared JVM. An editor may still edit other fields of a configuration an administrator stored, as long as the provider and its model, region, profile, deployment and credential parameters stay exactly as stored — except in an element without an `id` (a task or a cascade step) that runs on a restricted provider: it is identified by its whole content, so any edit to it, its temperature included, needs an administrator. Giving the task an `id` lifts that for the task's own fields only: a task's `id` does not name its cascade steps, and a cascade step has no `id` field of its own, so any edit to a step that runs on a restricted provider always needs an administrator. Stored documents keep running, except a `type` that reaches one of these providers only through `${vars:…}`, which is refused at build time whoever saved it and whether or not authorization is enabled — write the type literally. A restricted provider's model, region, endpoint, profile, deployment or credential parameter read from a `${vars:…}` an editor can write is refused at build time too; a `platform.*` variable and, with workspaces enforced, the `default` tenant stay allowed. A startup warning names the affected configurations. Set empty (`eddi.llm.restricted-providers=`), no provider type is restricted, at save time or at build time. That does not lift the separate save-time check on a provider field given as `${vars:…}` or a template: with authorization enabled, a non-administrator still gets a **403** saving a new LLM task whose `type` is one — name the provider literally, or have an administrator save it. See [Security](security.md#llm-provider-settings-only-an-administrator-may-author) |
| `eddi.llm.restricted-embedding-providers` | `bedrock,vertex` | The same, for a knowledge base's `embeddingProvider` |
| `eddi.llm.content-logging.editors-allowed` | `false` | Whether a non-administrator may turn on `logRequests`, `logResponses` or `logRequestsAndResponses`, which write prompts and responses — other users' conversations included — to the server log. Off, only an `eddi-admin` may (an unchanged stored value stays editable around) — except in an element without an `id` (an LLM task, a cascade step) that has logging on: it is identified by its whole content, so any edit to it, its temperature included, is refused with a **403** even though the logging value is unchanged. For a task, an administrator can give it an `id`, after which editors may edit it again; that `id` does not name the task's cascade steps, and a step has no `id` field of its own, so an edit to a cascade step with logging on must be made by an administrator. `setup_agent` is admin-only, so this never refuses it |
| `eddi.llm.jlama.model-dir` | *(unset)* | Base directory for Jlama model weights. When set, every `modelCachePath` / `workingDirectory` must resolve under it after normalisation — at save time for non-administrators, and at build time for every config (a path outside is replaced by the base, or dropped); an unset `modelCachePath` defaults to it. The containment is lexical: symbolic links are not resolved, so a link under the base that points elsewhere is accepted — it is not a filesystem boundary; keep links out of the directory, or confine the process by its file permissions. When unset, only an administrator may set those paths |
| `eddi.caller-identity.self-release.enabled` | `true` | Also releases `${caller:token}` to this deployment's own address (`eddi.self.base-url`), not only to the caller's origin — how the Platform Operator's tools call EDDI as the chatting user. The self address bypasses any reverse proxy in front of EDDI, so set `false` if that proxy enforces restrictions EDDI's own authorization does not. See [httpcalls.md](httpcalls.md) |
| `eddi.security.ssrf-protection.dns-timeout` | `5s` | Deadline of **one** DNS lookup made to check an httpCall target, at deploy and on every call. A lookup that exceeds it counts as "does not resolve" — never as allowed: with SSRF protection on the call is refused, and at deploy the host is logged and left to the check at execution. Lookups run on a small bounded pool, so a black-holed name server cannot hold a request or conversation thread for the OS resolver's default (tens of seconds per name server). See [security.md → SSRF Protection](security.md#ssrf-protection--urlvalidationutils) |
| `eddi.self.base-url` | *(derived: `http://${quarkus.http.host}:${quarkus.http.port}` when `quarkus.http.host` names one specific address, loopback ones such as `127.0.0.5` or `::1` included, an IPv6 literal bracketed as `http://[::1]:7070`; `http://127.0.0.1:${quarkus.http.port}` for a wildcard, empty or `localhost` bind)* | The address EDDI can reach **itself** at — what the Platform Operator's generated tools target. A bare `scheme://host[:port]`; a path, query, fragment or credentials make it ignored. Set it only when loopback is wrong (TLS terminated in-process, a mesh-required service name) or when SSRF protection is on — the value must then pass the full SSRF target policy, or, for httpcalls (which have no self exception), have its host on `eddi.security.ssrf-protection.allowed-hosts`. Required with `quarkus.http.port=0`, where nothing can be derived. Served at `GET /administration/operator/self-url` |
| `eddi.build.commit` | `unknown` | The git commit this build came from, reported by `GET /administration/version` and the `get_eddi_version` MCP tool so an operator can tell which build is running after an upgrade. The Docker image sets it at build time (environment variable `EDDI_BUILD_COMMIT`); set it yourself only for a jar run outside the image. A value that is not a hex commit is reported as `unknown` |
| `eddi.keycloak.public.url` | *(empty)* | Browser-facing Keycloak URL when it differs from the in-cluster one |
| `eddi.http.limits.default-max-body-size` | `25M` | Largest request body any endpoint accepts, **except** a knowledge base's file upload (`POST /ragstore/rags/{id}/sources/{sourceId}/files`, matched below `quarkus.http.root-path`), which keeps `quarkus.http.limits.max-body-size` (60 MB). Raised automatically to what an attachment at `eddi.attachments.max-size-bytes` takes base64-encoded in a JSON body (4/3 plus 1 MB — about 27.7 MB for the default 20 MB), so raising the attachment limit never leaves inline attachments refused here — up to `quarkus.http.limits.max-body-size`, which refuses a larger request before any endpoint sees it. An attachment limit above about 44 MB needs more than the 60 MB ceiling once base64-encoded: raise `quarkus.http.limits.max-body-size` with it (a 60 MiB attachment needs `82M`). EDDI logs a WARN at startup naming both settings and the ceiling needed when they disagree. A ZIP import is held to it too: raise it to import a larger archive. Judged on the declared `Content-Length` before the body is read; refusals close the connection. See [rag.md](rag.md#ingestion-sources) |
| `eddi.http.limits.refuse-unsized-bodies` | `true` | Refuses, with 411, a chunked HTTP/1.1 request body — one sent without a `Content-Length` — on every endpoint but the file upload. Such a body cannot be measured before it is read, and counting it as it arrives is not possible where the limit is enforced. JSON clients and browsers send the length; set `false` only for a client that cannot, which leaves those bodies bounded by the global 60 MB alone. An HTTP/2 request without a `content-length` is always left to that global ceiling: at the point the limit is enforced it cannot be told apart from a request with no body |
| `eddi.metrics.http-policy` | `eddi-metrics-reader` | Quarkus HTTP policy for `/q/metrics`. The default admits a token carrying one of `eddi.metrics.roles-allowed`; with OIDC on, an anonymous scrape gets 401 and a token without the role 403. `authenticated` admits any token (the 6.5 default); `permit` opens this one path — only where it cannot be reached from outside. See [monitoring-guide.md → Scraping with authentication on](monitoring/monitoring-guide.md#scraping-with-authentication-on) |
| `eddi.metrics.dedicated-scrape-threads` | `true` | Serves `GET`/`HEAD /q/metrics` on two threads of its own instead of the worker pool the blocking REST endpoints share, so the scrape still answers when that pool is saturated (in a load test, conversation starts held it for 106 s and the scrape timed out throughout). The permission above still applies. `false` hands the endpoint back to Quarkus' own handler |
| `eddi.metrics.roles-allowed` | `eddi-admin,eddi-metrics` | The realm roles the default metrics policy admits. `eddi-metrics` is not in the shipped realm: create it and give it to the scrape's service account |
| `eddi.api-docs.http-policy` | `eddi-api-docs-reader` | Quarkus HTTP policy for the API description — `/openapi`, `/q/openapi` (and their `.json`/`.yaml`/`.yml` forms), `/q/swagger-ui`. The default admits a token carrying one of `eddi.api-docs.roles-allowed`; `authenticated` admits any token, `permit` anyone. See [security.md → Deny by default](security.md#deny-by-default-and-what-a-role-less-token-reaches) |
| `eddi.api-docs.roles-allowed` | `eddi-admin,eddi-editor,eddi-user,eddi-approver,eddi-viewer` | The realm roles the default API-description policy admits — any EDDI role. The Manager reads `/openapi` for the backend version, and the Platform Operator for its tool list |
| `eddi.chat.frame-ancestors` | `'none'` | CSP `frame-ancestors` for the Chat UI at `/chat` — the origins allowed to embed it in an `<iframe>`, space-separated (`https://www.example.com https://*.example.org`). The default refuses every embedder; the rest of EDDI always sends `frame-ancestors 'none'` and `X-Frame-Options: DENY` |
| `eddi.chat.url-token.enabled` | `false` | Whether the Chat UI honours a bearer token passed as `?token=` in its URL. Off, the widget ignores the parameter (and says so in the browser console, naming this property) and takes a token only from the `postMessage` hand-off (`?tokenOrigin=`) or `ChatConfig.authToken`. A token in the URL lets a crafted link sign the widget in as whoever minted it (login CSRF), and the first request logs it before the widget strips it from the address bar — turn this on only for an embedding that cannot use the hand-off. See [the Chat UI embedding contract](chat-ui-embedding.md) |
| `eddi.chat.img-sources` | `https:` | Sources appended to the Chat UI's CSP `img-src` (after `'self' data: blob:`), so the image output items an agent designer configures can be shown from wherever they are hosted. Markdown images in model-written text are never rendered as `<img>`, whatever this says. `https:` allows any https host, which also lets markup injected by some other flaw send data to any host through an `<img>`; list your image hosts (`https://cdn.example.com`) to keep that narrow, or set `'self'` to allow none beyond EDDI (an empty value falls back to the default). See [the Chat UI embedding contract](chat-ui-embedding.md) |
| `eddi.csp.extra-connect-sources` | *(empty)* | Sources appended to the Manager's CSP `connect-src`. Needed only for the agent wizard's "fetch the OpenAPI spec from a URL", the one browser request to a host nobody chose in advance — list the spec hosts you use. `https:` allows any host, and with it lets any injected script send data anywhere |

### Workspaces & resource sharing

Full guide: [workspaces.md](workspaces.md).

> Enforcement and ownership are deliberately separate switches. Ownership is
> stamped on every new resource whenever `authorization.enabled` is on,
> regardless of `eddi.workspaces.enabled`, so a deployment can run a release with
> attribution recorded and nothing filtered, confirm the data looks right, and
> only then enforce. Enforcing before ownership has been stamped and backfilled
> is what would hide people's own work from them.

| Property | Default | Description |
|---|---|---|
| `eddi.workspaces.enabled` | `false` | Whether workspace access is actually enforced: listings filtered, and reads, writes, deletes and re-sharing each checked against the level the caller holds (`VIEW` / `USE` / `EDIT` / `OWN`). No effect while `authorization.enabled=false` — with no authenticated principal there is nothing to scope to, and startup warns rather than denying everyone everything |
| `eddi.workspaces.groups-claim` | `groups` | The JWT claim listing the caller's teams. Needs a group-membership protocol mapper on the `eddi-backend` client; without one every user simply gets a personal space and no teams, which is a correct answer rather than a failure |
| `eddi.workspaces.legacy-visibility` | *(unset → `shared`)* | Who may see resources with no recorded owner: `shared` (everyone may read, use and edit them, so an upgrade hides nothing; deleting, sharing, publishing or moving one needs an administrator until it has an owner) or `admin-only` (only `eddi-admin`, so an operator migrates deliberately and then closes the door). **Changeable at runtime** in the Manager or with `PUT /workspaces/settings`; setting the property *pins* it, and the API then refuses to change it. A pinned value other than the two fails startup rather than picking a policy by guessing |
| `eddi.workspaces.default-space` | *(empty)* | Where new resources are filed when a request names no space. Empty means the creator's personal space; a Keycloak group name gives a team-first deployment — for that group's members, while everyone else keeps their personal space. **Changeable at runtime** like `legacy-visibility`, and pinned the same way. A request's `X-EDDI-Space` header — the Manager's "Create in" choice — wins over it for that request |
| `eddi.workspaces.directory.enabled` | *(unset → follows `eddi.workspaces.enabled`)* | Records every signed-in user (principal, name, username, email and whether the identity provider verified it, teams) so a share can be addressed by name or **verified** email and resolves to a real account, with autocomplete. Off: shares are taken exactly as typed, as before the directory existed. Unset, it is on exactly when workspaces are enforced. Suggestions start at three characters, and a non-admin is offered only their own teams and their members. Covered by GDPR erasure and export |
| `eddi.workspaces.directory.expose-email` | `true` | Whether share-box suggestions show people's email addresses. Off shows the username instead. Even on, an address is shown only to `eddi-admin` or to somebody who shares a team with that person |
| `eddi.workspaces.directory.stale-after` | *(unset → never)* | A duration (`90d`, `P90D`). A person whose last recorded sign-in is older than this counts as a member of no team in the user directory: they are no longer suggested to former teammates and their email is no longer shown to them. The entry is hidden, not deleted — the next sign-in restores it — and it still resolves a share typed by exact username or verified email. Grants are unaffected: they are checked against the live token. `eddi-admin`'s search still shows everybody. Positive values under `1h` are raised to `1h` and values over 100 years lowered to 100 years; zero or negative means never. See [stale entries](workspaces.md#stale-entries-stale-after) |

### Secrets vault

Full guide: [secrets-vault.md](secrets-vault.md).

| Property | Default | Description |
|---|---|---|
| `eddi.vault.master-key` | *(empty)* | KEK source. **Empty means the vault is inactive.** A `scope: "secret"` property setter then scrubs the plaintext, logs an ERROR and **fails the turn** with a `LifecycleException` naming `EDDI_VAULT_MASTER_KEY` — it never persists the value. (`AgentSetupService`'s own `vaultApiKey` path is the exception and still degrades; see [secrets-vault.md](secrets-vault.md).) |
| `eddi.vault.grant-enforcement` | `enforce` | `off`, `warn` or `enforce`. An unrecognised value fails startup rather than silently disabling the check |
| `eddi.vault.all-nodes-enforce-grants` | `false` | Under `enforce`, a secret *created* with an `allowedAgents` list that leaves out an agent already deployed with a reference to it is refused (**409**). `true` stores it instead and answers with a warning naming the agents — set it only when every node sharing this vault runs `enforce` on a version that checks grants at resolution, and you will not roll back to an earlier one while such secrets exist. On a cluster, a live member that does not advertise `enforce` keeps the refusal. See [secrets-vault.md](secrets-vault.md#agent-grants-allowedagents) |
| `eddi.vault.allow-plaintext-remote-hosts` | `false` | A secret with an `allowedHosts` list is refused for `http://` or `ws://` to any host but loopback, even a listed one. `true` admits plaintext to a **listed** host, for an internal service reached over plain http; never to an unlisted one. See [secrets-vault.md](secrets-vault.md#destination-allow-list-allowedhosts) |
| `eddi.vault.allow-weak-master-key` | `false` | Opt-out for the startup master-key strength gate, mirroring `eddi.security.allow-unauthenticated`. A weak or publicly-known master key (too short, too low-entropy, or a known demo/placeholder) normally **fails startup in production**; setting this `true` downgrades that to a WARN so a deployment already on a weak key can boot, rotate to a strong key via `POST /secretstore/secrets/admin/rotate-kek`, then remove the flag. Dev/test always warn regardless |
| `eddi.vault.accept-unbound-legacy-data` | *(unset)* | Values sealed before ciphertexts were bound to their rows (no AAD). Unset, the vault decides: every start re-seals what it finds, and once a start has found none left, and the last pass at the end of `eddi.vault.binding-settle-period` has found none either, it stops opening such values. `true` always opens them (use it to bring in a copy restored from before the binding, then remove it); `false` never does, whatever the database says. See [secrets-vault.md](secrets-vault.md#envelope-encryption) |
| `eddi.vault.grant-binding` | `auto` | Whether a secret's `allowedAgents` and `allowedHosts` are checked against their keyed tags. `auto` checks, and accepts and tags a list without a valid tag for `eddi.vault.binding-settle-period` after the first start with the check and until the last pass at the end of that period has finished (at most one more period); `enforce` checks and never opens that window; `off` writes tags and checks nothing. Blank is `auto`; any other value stops the start. A secret whose list fails the check is not handed out until an administrator confirms it. See [secrets-vault.md](secrets-vault.md#grant-lists-are-tagged) |
| `eddi.vault.binding-settle-period` | `PT24H` | How long after the two vault bindings were introduced on a deployment a row from before them, or one written by a node still running the previous version, is accepted. When it ends, one last pass tags and re-seals what is left, and refusals start once that pass has finished; a deployment that was off for the whole period and the one after it refuses grant lists without a valid tag from then on. Must be longer than a rolling upgrade takes |
| `eddi.vault.cache-ttl-minutes` | `5` | Resolved-secret cache lifetime |
| `eddi.vault.cache-max-size` | `1000` | Resolved-secret cache entries |
| `eddi.setup.vault-key-reuse` | `checksum` | `checksum` reuses an existing vault entry when the value matches; `never` always writes a new one. A typo fails startup |
| `eddi.setup.llm.log-conversation-content` | `false` | Log conversation content during agent setup. Leave off outside debugging |

### Compliance gates

| Property | Default | Description |
|---|---|---|
| `eddi.compliance.audit-signing-required` | `false` | Refuse to start unless audit HMAC signing is active |
| `eddi.compliance.database-encryption-acknowledged` | `false` | Operator attestation that encryption-at-rest is configured — see [hipaa-compliance.md](hipaa-compliance.md) |

---

## Audit ledger

Full guide: [audit-ledger.md](audit-ledger.md). Note there is **no retention
property** — the ledger is append-only by design; see
[gdpr-compliance.md](gdpr-compliance.md). A GDPR erasure keeps the user's rows
but redacts their content (`eddi.audit.erasure-mode`).

| Property | Default | Description |
|---|---|---|
| `eddi.audit.enabled` | `true` | Master switch |
| `eddi.audit.flush-interval-seconds` | `3` | Batch flush cadence |
| `eddi.audit.max-queue-size` | `100000` | In-memory queue. When full, entries are **dropped** and counted by `eddi_audit_entries_dropped_total` — alert on it, because a non-zero value means the trail has holes |
| `eddi.audit.dead-letter-path` | `/opt/eddi/data/eddi-audit-deadletter.jsonl` | Where undeliverable entries are written. **Must be on a persistent volume**, or dropped entries vanish with the container |
| `eddi.audit.agent-signing-enabled` | `true` | Let agents sign their own audit entries. An entry is signed with the agent's newest key (`agentSignature` = `v<keyVersion>:<signature>`; the key's algorithm, Ed25519, ML-DSA-65 or ML-DSA-87, decides how it is made and checked) only when all of these hold: the ledger has an HMAC key; the agent version that produced it has `security.signInterAgentMessages` on and declares a newest key that is usable at the entry's timestamp (not revoked, inside its validity window); and the vault holds that key's private half, matching the declared public key. Otherwise the entry is written unsigned; `/auditstore/verify` checks it either way. See [audit-ledger.md](audit-ledger.md#agent-signatures). Each node keeps the vault's answer for 60 s — the key, or that there is none — so a key added, replaced or removed in the vault is picked up within a minute |
| `eddi.agents.signing.minimum-algorithm` | `none` | Deployment-wide minimum signature algorithm for agent signing keys: `Ed25519`, `ML-DSA-65`, `ML-DSA-87` or `none`. The minimum in force for an agent is the stricter of this and its own `security.minimumSignatureAlgorithm`. A signature made with a weaker key is refused by group members that have `security.requirePeerVerification` on (a member without it receives the transcript as stored) and reported as `AGENT_KEY_LEGACY` by audit verification; a weaker key cannot be generated; and **a save of a signing agent whose newest key is weaker is refused**, so set it only once every signing agent has a strong enough key. A value that names no algorithm fails startup. See [Agent Signing Keys](agent-signing.md#minimum-signature-algorithm) |
| `eddi.agents.signing.retired-key-grace` | `PT2M` | How long group conversations still accept an agent signing key after it was superseded, measured on the verifying node's clock, and how far ahead the `validUntilMs` of a replaced or superseded key is set. Superseding keeps a `validUntilMs` the key already has, even one that ends before the grace period. Covers turns in flight and clock differences between nodes; see [Agent Signing Keys](agent-signing.md#superseding-a-key) |
| `eddi.audit.verify.recover-legacy` | `true` | Accept pre-HMAC rows during chain verification |
| `eddi.audit.verify.recover-legacy-max-rows` | `500` | Cap on how many such rows are tolerated |
| `eddi.audit.hmac-key` | *(empty)* | Independent signing secret for the ledger (`EDDI_AUDIT_HMAC_KEY`). Empty: the ledger signs with the key it pinned in the vault on first start, which a KEK rotation does not change. See [audit-ledger.md](audit-ledger.md#signing-keys-and-rotation) |
| `eddi.audit.erasure-mode` | `redact` | What `DELETE /admin/gdpr/{userId}` does to the user's ledger rows. `redact`: the user id is pseudonymized **and** the recorded content (`input`, `output`, `llmDetail`, `toolCalls`) is replaced by a redaction marker; rows that verified are re-signed, so they still verify, and the chain stays intact. `pseudonymize`: the user id only — prompts, responses and tool calls are **kept**; for a legal hold that requires the content, and logged as a WARN at startup. Any other value means `redact`. See [audit-ledger.md](audit-ledger.md#gdpr-erasure-redaction-not-deletion) |
| `eddi.config-changes.note.mode` | `optional` | Whether a REST write to a configuration must carry a reason in `X-EDDI-Change-Note`: `off` (notes are dropped), `optional`, or `required` (a write without one answers `400`). Imports, syncs, agents and EDDI's own writes are never asked; the Manager sends no note yet, so `required` refuses its saves. See [config-change-history.md](config-change-history.md#requiring-a-reason) |
| `eddi.config-changes.note.max-length` | `280` | Longest change note, in characters. A longer one is refused with `400`, never cut |
| `eddi.audit.admin-actions.enabled` | `true` | Record every mutating REST request outside the chat APIs — caller, method, path, endpoint, status; never the body — in the ledger. See [audit-ledger.md](audit-ledger.md#administrative-actions) |
| `eddi.audit.hmac-previous-keys` | *(empty)* | Comma-separated retired `eddi.audit.hmac-key` values (or retired vault master keys) that old entries were signed with. Verification only. An entry naming a key the deployment recorded as having signed, but that nobody lists, reports `UNKNOWN_KEY`; an id that was never recorded reports `INVALID` |
| `eddi.audit.checkpoints.enabled` | `false` | Write [audit checkpoints](audit-ledger.md#checkpoints): a scheduled job signs a Merkle root over the ledger's new entries with a post-quantum (ML-DSA-87) key held in the secrets vault, so the entries and the agent signatures on them can be proven to have existed at that time (the checkpoint's own date is the signing node's clock, so that proof holds only together with an independently dated copy of the root). Needs the vault (`EDDI_VAULT_MASTER_KEY`) |
| `eddi.audit.checkpoints.interval` | `PT1H` | Period of the checkpoint job (ISO-8601 duration, at least one minute). A change takes effect at the next restart |
| `eddi.audit.checkpoints.settle-delay` | `PT5M` | How far behind the clock a checkpoint's window ends, so entries still on their way to the database are not cut off |
| `eddi.audit.checkpoints.lookback` | `PT6H` | How far before the previous window's end each run looks for entries that arrived after their window had closed; a later arrival is reported as uncovered by `GET /auditstore/checkpoints/verify` |
| `eddi.audit.checkpoints.max-entries` | `10000` | Target number of entries per checkpoint (1 to 100000); a backlog is cut into several checkpoints |
| `eddi.audit.checkpoints.key-version` | `1` | Version of the checkpoint key new checkpoints are signed with. Raise it by one, on every node, to sign with a new key pair; earlier versions keep verifying. See [audit-ledger.md](audit-ledger.md#checkpoint-key) |
| `eddi.audit.checkpoints.publish.log.enabled` | `false` | [Publish](audit-ledger.md#publishing-checkpoints) each checkpoint as one INFO line (number, statement hash, root, key id, window; no signature) on a logger category of its own (named in audit-ledger.md), for a log pipeline that ships it out of the deployment. Not written to `database_logs` |
| `eddi.audit.checkpoints.publish.webhook.enabled` | `false` | POST each checkpoint (signed statement, hash, signature, key id) to `webhook.url`. At least once, in number order, only checkpoints that verify |
| `eddi.audit.checkpoints.publish.webhook.url` | *(empty)* | The receiver: an `https` URL, called with the strict SSRF policy and no redirects |
| `eddi.audit.checkpoints.publish.webhook.auth-header` | `Authorization` | Header that carries the value of `auth-secret` |
| `eddi.audit.checkpoints.publish.webhook.auth-secret` | *(empty)* | The **name** of a vault secret whose value is sent in `auth-header` (for example `Bearer …`), read from the vault at send time; nothing is sent when it does not resolve. Write the name, not `${vault:name}`: in `application.properties` or an environment variable, SmallRye Config reads an unescaped `${vault:name}` as an expression whose default is `name`, so it arrives as the bare name and works by accident; an escaped `$${vault:name}` arrives as a reference and is refused (a name contains no `$`, `{` or `}`). The secret's `allowedHosts` is not consulted |
| `eddi.audit.checkpoints.publish.webhook.timeout` | `PT10S` | Timeout of one webhook call (1 to 60 seconds) |
| `eddi.audit.checkpoints.publish.max-per-run` | `100` | Checkpoints delivered per sink and checkpoint run at most (1 to 1000) |

---

## GDPR / CCPA

Full guide: [gdpr-compliance.md](gdpr-compliance.md).

| Property | Default | Description |
|---|---|---|
| `eddi.gdpr.restriction-cache-ttl-seconds` | `0` | How long an Art. 18 restriction verdict may be reused without re-reading the store. **`0` — the default — switches the cache off**, so every check reads the store. The cache is node-local with no cross-node invalidation, so a cached "not restricted" on one node keeps a restricted user being processed for the length of the TTL after another node applies the restriction, and keeps answering from cache through a store outage instead of failing closed. Raise it only on a single-node deployment or one with conversation affinity |
| `eddi.gdpr.tombstone-retention` | `400d` | How long the durable erasure tombstones (a keyed hash of an erased user, the id of an erased or permanently deleted conversation) are kept. While one exists, an asynchronous writer (alerts) refuses or removes a row of that user or conversation that was queued before the erasure. Keep it longer than any guarded data can still arrive — at least the longest retention of a guarded store (alert events: `eddi.alerts.event-retention`, 90 days). A value shorter than one day plus twice `eddi.gdpr.drain-timeout` plus `eddi.gdpr.tombstone-clock-skew` fails the start: a tombstone must outlive the erasure that wrote it. See [GDPR](gdpr-compliance.md#the-erasure-guarantee-for-asynchronously-written-data) |
| `eddi.gdpr.drain-timeout` | `30s` | How long each node waits in total (for all its writers together), during an erasure's stop step and a permanent conversation delete, for its asynchronous writers to finish writing the work queued before the tombstones (alert deliveries are not waited for). A writer that does not drain in time fails the erasure (`asyncWriteDrain`, or `clusterStop` for another node) or the delete — never a silent pass. The cluster stop's wait is `eddi.cluster.gdpr-stop-timeout` plus this |
| `eddi.gdpr.tombstone-clock-skew` | `5m` | How far after an erasure content of the erased user still counts as captured before it, to absorb clock differences between nodes. The erasure time is the later of the erasing node's clock and the database's write time. **Assumes every node and the database run NTP** and stay within this skew. Content captured later is new activity of a reused id and is stored. Conversation tombstones have no such window: a deleted conversation's rows are refused whenever they were captured |

---

## Human-in-the-Loop

Full guide: [hitl.md](hitl.md).

| Property | Default | Description |
|---|---|---|
| `eddi.hitl.tool.enabled` | `true` | Per-tool-call approval gating |
| `eddi.hitl.plan-hash.strict` | `false` | Strict plan binding for every agent and group: a human HITL decision on a pause that has a `planHash` must carry it, or it is refused with `400` (the pause is not consumed). Off, a decision without it is accepted and logged; an agent or group can still require it with `hitlConfig.requirePlanHash`. Timeouts and other `system:*` decisions are exempt — see [Plan Binding](hitl.md#plan-binding-planhash) |
| `eddi.hitl.tool.task-approvals.mode` | `strict` | `strict` unions `requireApproval` patterns, ignores task-level `exempt`, and demotes task-level `AUTO_APPROVE` — a task cannot loosen its agent's gate. `replace` restores pre-6.3.0 behaviour where a task config fully replaces the agent gate |
| `eddi.hitl.require-pause-id` | `false` | When `true`, a human decision (REST `/resume`, MCP `resume_conversation`, group approve) that does not name the `pauseId` it was made for is refused with 400 — on tool-call pauses of 1:1 conversations and on every group approval. Engine decisions (`system:*` timeouts, no-progress, group member auto-reject) are exempt. Per agent: `hitlConfig.toolApprovals.requirePauseId`. See [HITL → Who May Decide](hitl.md#who-may-decide) |
| `eddi.hitl.tool.journal-retention` | `30d` | How long completed tool-approval journal entries are kept, counted from the stored resume that settled their pause; entries of a pause that no stored resume settled are kept until the conversation is deleted. A claim left `EXECUTING` by a crash inside the tool is kept until its conversation is deleted, so a later approval of the same pause cannot run the call again |
| `eddi.hitl.tool.journal-reconcile-interval` | `15m` | How often the MongoDB journal's retention index is checked for a stale unfiltered TTL index (recreated by an old pod during a rolling update) and repaired |
| `eddi.hitl.tool.transcript-max-bytes` | `2000000` | Cap on a stored approval transcript |
| `eddi.hitl.revision.transcript-max-bytes` | `262144` | Cap on the request an answer keeps for a reviewer's revision (`hitlConfig.onRejection: REVISE`); it is stored in the paused step. An answer over the cap has nothing to revise, and a rejection skips |
| `eddi.hitl.approval-context.max-total-chars` | `8000` | Cap on the text of all `approvalContext` blocks of one pause, summed; further blocks are dropped and the context is marked truncated. See [hitl-approval-context.md](hitl-approval-context.md) |
| `eddi.hitl.approval-context.render-timeout-ms` | `500` | Wall-clock limit for rendering one `approvalContext` block. A block that exceeds it shows as `render_failed`; the pause is committed regardless |
| `eddi.hitl.pending.max-age` | *(empty)* | Auto-cancel pending approvals older than this ISO-8601 duration. Empty = never auto-cancel, so approvals wait indefinitely |
| `eddi.hitl.pending.sweep-interval` | `6h` | How often the auto-cancel sweep runs |
| `eddi.hitl.metrics.refresh-interval` | `60s` | How often `eddi_hitl_pending` and `eddi_hitl_pending_oldest_age_seconds` re-read the approval backlog from the conversation store (a bounded, projected read of at most 1000 rows, off the scrape thread). `off` disables it; both gauges then read `NaN` |
| `eddi.hitl.crash-recovery.enabled` | `true` | Restore paused conversations after a restart |
| `eddi.hitl.crash-recovery.recover-in-progress` | `true` | Also recover turns that were mid-execution, and cancel group discussions a restart interrupted (single-node startup pass; set `false` if a new JVM can start while the old one still runs against the same database — see [hitl.md](hitl.md#crash-recovery)) |
| `eddi.hitl.analytics.retention` | `P400D` | How long approval-decision facts (the analytics projection of `hitl.approval` ledger entries) are kept. The ledger itself keeps the evidence. See [hitl-oversight.md](hitl-oversight.md) |
| `eddi.hitl.analytics.initial-backfill` | `P90D` | How far back the one-time first-start rebuild reads the ledger into approval analytics. `P0D` disables it; `POST /hitl/analytics/rebuild` runs one by hand |
| `eddi.hitl.samples.enabled` | `true` | Cluster-wide switch for the sampled audit of ungated tool calls (`hitlConfig.oversight.sampledAudit`) |
| `eddi.hitl.samples.retention` | `P180D` | How long audit samples are kept |
| `eddi.hitl.autonomy.maintenance-interval` | `PT1H` | How often the `hitl-autonomy-maintenance` system schedule runs (sample expiry, earned-autonomy evaluation, retention); at least 60 s |
| `eddi.hitl.autonomy.suspension-cache-ttl` | `PT15S` | How long a node trusts its cached list of an agent's suspended categories — the longest a suspension takes to reach every pod |
| `eddi.hitl.autonomy.max-agents-per-run` | `500` | Deployed agents one maintenance run evaluates (round-robin) |
| `eddi.hitl.oversight.self-hosts` | *(empty)* | Extra names this deployment is reached by (`host` or `host:port`, comma-separated; a bare host matches any port). An httpcall to one of them, to `eddi.self.base-url`'s origin or to a loopback address carries `X-EDDI-Agent-Call`, so the oversight API can refuse an agent's own write. No other host ever sees the header |
| `eddi.mcp.hitl.mutations.enabled` | `true` | Allow approve/reject decisions through the MCP surface |
| `eddi.mcp.role-aware-tool-list` | `true` | With authorization on, `tools/list` shows a caller only the tools of their own roles. It narrows the list only; every call is still checked by the tool's role gate. `false` lists every tool to every caller. See [mcp-server.md](mcp-server.md#authentication--authorization) |
| `eddi.mcp.bind-sessions-to-caller` | `true` | With authorization on, an MCP session answers only the account that opened it; another account naming its `Mcp-Session-Id` gets `404`. A renewed token of the same account keeps the session. `false` turns the check off |

---

## Tools & outbound calls

| Property | Default | Description |
|---|---|---|
| `eddi.tools.budget.enforce-by-default` | `true` | Whether a per-conversation tool cost ceiling (`maxBudgetPerConversation`) refuses calls when the task does not set `enforceBudget` itself. `false` makes such ceilings advisory (tracked, never refused) and names each one in a WARN. See [langchain.md](langchain.md#budgets) |
| `eddi.tools.ratelimit.global.enabled` | `false` | Deployment-wide tool rate limit, on top of per-tool limits. Both must admit a call; a task with `enableRateLimiting: false` skips only its own limit, never this one |
| `eddi.tools.ratelimit.global.limit` | `1000` | Calls per minute when the above is on |
| `eddi.tools.cache.max-total-chars` | `67108864` | Characters the tool-result cache (`enableToolCaching`) holds in all, keys included; past it the least valuable entries are evicted. Every entry is charged at least this divided by 10,000, so the cache still holds at most 10,000 small results as before, and fewer large ones. Per node |
| `eddi.tools.cache.max-entry-chars` | `262144` | A tool result longer than this is not cached at all (the next identical call runs the tool again), so one large result — a web-scraper page is up to 5 MB — cannot push out hundreds of small ones. Counted in `eddi.tool.cache.skipped.oversized{tool}` |
| `eddi.tools.web-scraper.max-response-bytes` | `5242880` (5 MB) | Cap on the response body the web-scraper tool reads from an LLM-chosen URL, bounded as it streams |
| `eddi.tools.web-scraper.parse-threads` | `2` | Platform threads that may parse pages / evaluate CSS selectors at the same time; a call that finds all busy is refused at once. Bounds the CPU a runaway selector can hold — see [Web Scraper Tool](langchain.md#web-scraper-tool) |
| `eddi.tools.web-scraper.parse-timeout-ms` | `10000` | Deadline for parsing one page and evaluating one selector; past it the call is reported to the model as a failure |
| `eddi.tools.pdf-reader.max-download-bytes` | `26214400` (25 MB) | Cap on the PDF the PDF-reader tool downloads from an LLM-chosen URL, bounded as it streams |
| `eddi.tools.websearch.provider` | `duckduckgo` | `duckduckgo` (no key), `brave` (Brave Search API, $5 per 1,000 requests) or `google` (deprecated — Google shuts the Custom Search JSON API down on 2027-01-01; a startup WARN says so). A paid provider without its key falls back to `duckduckgo`. See [langchain.md → Web Search Tool](langchain.md#web-search-tool) |
| `eddi.tools.websearch.brave.api-key` | *(empty)* | Required for the `brave` provider. A plain key or a `${vault:...}` reference; sent in the `X-Subscription-Token` header |
| `eddi.tools.websearch.price-per-call` | *(empty)* | Dollars one `websearch` call costs in cost tracking, replacing the provider default (`0.005` for `brave` and `google`, `0.001` for `duckduckgo`). Empty uses the provider default; a negative or non-numeric value is ignored with a startup WARN. A per-agent `toolPricing` still wins |
| `eddi.tools.websearch.google.api-key` | *(empty)* | Required for the deprecated `google` provider |
| `eddi.tools.websearch.google.cx` | *(empty)* | Google Programmable Search engine ID, for the deprecated `google` provider |
| `eddi.tools.weather.openweathermap.api-key` | *(empty)* | Required by the weather tool |
| `eddi.httpcalls.default-timeout-millis` | `30000` | Per-call timeout when the httpCall does not set one. Without it a call can occupy the conversation thread indefinitely |
| `eddi.httpcalls.batch.default-max-size` | `100` | Most requests a fire-and-forget `batchRequests` may expand into when the call sets no `maxBatchSize`. A larger target array refuses the whole call. See [httpcalls.md](httpcalls.md) |
| `eddi.httpcalls.batch.max-size-ceiling` | `1000` | Highest `maxBatchSize` an http call may set. Saving a config above it is refused (`400`); one stored before the ceiling was lowered runs at the ceiling, with a WARN, and a failed merge import still restores it unchanged |
| `eddi.httpcalls.default-max-response-size-bytes` | `2000000` | Response-body ceiling. Deliberately above the memory cap, so an over-long body is truncated into memory rather than failing the turn |
| `eddi.mcpcalls.default-rate-limit` | `100` | Default per-minute limit for MCP tool calls |
| `eddi.mcpcalls.result-screening.enabled` | `true` | Redacts directive-shaped text (instruction overrides, chat-format markers) in a rule-triggered MCP call's result before it is stored in memory, as the LLM path does for tool results. The stored shape is kept: a JSON result still parses |
| `eddi.ollama.default-base-url` | `http://localhost:11434` | Used when an Ollama LLM config omits `baseUrl` |
| `eddi.templating.max-output-chars` | `2000000` | Upper bound for what one template render may produce, and for any single string an expression evaluates to while rendering. `0` disables it. See [security.md](security.md#runtime-template-engine) |
| `eddi.templating.max-iterations` | `100000` | Upper bound for loop iterations per template render, summed over nested loops. `0` disables it |

### Outbound HTTP client

EDDI's own outbound requests — the built-in tools, the RAG crawler, OAuth token requests, attachment downloads, A2A peers, Slack and remote agent sync — go through one facade, `OutboundHttp`, which applies the SSRF checks, redirect rules, cross-origin credential stripping, deadlines and body caps. `httpcalls.json` and the LLM providers still use their own clients, and these settings do not reach them yet. Remote sync uses its own `internal-peer` pool but, having no settings of its own yet, the `default` profile's values below.

| Property | Default | Description |
|---|---|---|
| `eddi.http.outbound.engine` | `jdk` | The default HTTP engine for every profile: `jdk` (`java.net.http`) or `vertx` (the Vert.x core client of the Quarkus Vert.x instance). Any other value fails startup. Set explicitly, it also applies to `apicalls` |
| `eddi.http.outbound.default.engine` | value of `eddi.http.outbound.engine` | Engine of the `default` profile (tools, crawler, OAuth, attachments) |
| `eddi.http.outbound.llm-provider.engine` | value of `eddi.http.outbound.engine` | Engine of the `llm-provider` profile |
| `eddi.http.outbound.apicalls.engine` | `vertx`, unless `eddi.http.outbound.engine` is set | Engine of the `apicalls` profile. `httpcalls.json` does not send through the facade yet, so this has no effect until it does |
| `eddi.http.outbound.internal-peer.engine` | value of `eddi.http.outbound.engine` | Engine of the `internal-peer` profile (remote agent sync) |
| `eddi.http.outbound.default.max-connections-per-host` | `50` on `vertx` | Pooled HTTP/1 connections per host and port; a request beyond it waits for one within its deadline. Only for a profile on the `vertx` engine — set on a `jdk` profile, it fails startup, because the JDK client has no such limit |
| `eddi.http.outbound.llm-provider.max-connections-per-host` | `50` on `vertx` | As above, for `llm-provider` |
| `eddi.http.outbound.apicalls.max-connections-per-host` | value of `httpClient.maxConnectionPerRoute` (200) | As above, for `apicalls` |
| `eddi.http.outbound.internal-peer.max-connections-per-host` | `50` on `vertx` | As above, for `internal-peer` |
| `eddi.http.outbound.default.connect-timeout` | value of `httpClient.connectTimeoutInMillis` (10 s) | TCP + TLS connect timeout per hop, as a duration (`10s`, `500ms`) |
| `eddi.http.outbound.default.total-timeout` | 3 × connect timeout | Least wall-clock budget for reaching the final response, every redirect hop included. A request whose own timeout is longer gets that instead. The final response body is bounded separately, by 4 × the request's per-hop timeout |
| `eddi.http.outbound.default.protocol` | `auto` | `auto` (HTTP/2 via ALPN, else HTTP/1.1), `http1` or `http2`. On the `vertx` engine `auto` speaks plain HTTP/1.1 in cleartext (no `h2c` upgrade) |
| `eddi.http.outbound.default.tls.configuration-name` | *(empty)* | A named Quarkus TLS configuration (`quarkus.tls.<name>.*`) for trust and client certificates. Empty uses the JVM's default trust store. An unknown name fails the first request |
| `eddi.http.outbound.proxy.host` | *(empty)* | Forward proxy for all of the above. Empty means no proxy |
| `eddi.http.outbound.proxy.port` | *(none)* | Required when `eddi.http.outbound.proxy.host` is set |
| `eddi.http.outbound.proxy.non-proxy-hosts` | *(empty)* | `\|`-separated hosts that bypass the proxy; `*` is a wildcard at either end, e.g. `localhost\|*.internal` |
| `eddi.http.outbound.proxy.credentials` | *(empty)* | `user:password` for the proxy, ideally a `${vault:...}` reference. Answered only to the proxy's challenges, never a target server's. An unresolvable vault reference fails closed. The JDK does not send Basic credentials when tunnelling HTTPS through a proxy unless `jdk.http.auth.tunneling.disabledSchemes` allows it; the `vertx` engine does |

On the `vertx` engine, the address each connection actually reached is checked before the request is written ([security.md → DNS rebinding](security.md#dns-rebinding)), and nothing is decompressed: a response comes back as sent, and body caps count the bytes on the wire. The outbound request counter and duration timer carry an `engine` tag ([metrics.md](metrics.md#outbound-http-metrics)).

---

## Attachments

Full guide: [attachments-guide.md](attachments-guide.md).

| Property | Default | Description |
|---|---|---|
| `eddi.attachments.max-size-bytes` | `20971520` (20 MB) | Largest single upload. Sent inline, an attachment travels base64-encoded (4/3 of its size, plus the message), so above about 44 MB raise `quarkus.http.limits.max-body-size` (60 MB) too, or the request is refused with a bare 413 — a WARN at startup names the ceiling needed |
| `eddi.attachments.max-per-turn` | `5` | Attachments per turn — **per member turn** in a group conversation |
| `eddi.attachments.max-per-conversation` | `50` | Attachments per conversation |
| `eddi.attachments.max-total-bytes-per-conversation` | `104857600` (100 MB) | Aggregate bytes per conversation |
| `eddi.attachments.max-per-user` | `500` | Attachments per user across all of their conversations, counted against the conversation's owner. `0` disables the quota — it used to be the default, which let one user fill the attachment store alone. Quotas are checked and the blob stored under a lock per scope, so concurrent uploads cannot overshoot any of them |
| `eddi.attachments.max-total-bytes-per-user` | `1073741824` (1 GiB) | Aggregate bytes per user across all of their conversations; `0` disables |
| `eddi.attachments.blob.pg-chunks.chunk-bytes` | `4194304` (4 MiB) | Chunk size of the `pg-chunks` blob backend on PostgreSQL: a large object is stored as rows of this size in `attachment_chunks`, each committed on its own and read back one row per query, so a transfer's heap is bounded by the chunk, not the file. A changed value applies to new objects only; each object keeps the chunk size it was written with. 1 byte to 256 MiB |
| `eddi.attachments.blob.backend` | `auto` | Where the bytes of a file larger than `eddi.attachments.max-size-bytes` go: `auto` (`gridfs` on MongoDB, `pg-chunks` on PostgreSQL), `gridfs` or `pg-chunks`. Smaller files stay where they always were. A backend that cannot run on `eddi.datastore.type` fails startup with the reason; `s3` and `pg-largeobject` are refused as not available in this version. Every file records its backend, so a change affects new files only. Large files arrive only once large uploads are on (`eddi.attachments.large.max-size-bytes` below). See [attachments-guide.md → Storage backends](attachments-guide.md#storage-backends) |
| `eddi.attachments.blob.upload-ttl-seconds` | `3600` (1 h) | The longest a streamed upload may take: the quota reservation the store takes for it lasts this long (at most 24 h), and an upload that takes longer is refused. The bytes of an upload whose writer died are eligible for the tombstone sweep a minute after that; the sweep has no scheduler, so a later large upload or delete removes them |
| `eddi.attachments.max-forward-bytes` | `10485760` (10 MB) | Per-file ceiling on what is forwarded to the LLM, across every source |
| `eddi.attachments.max-forward-aggregate-bytes` | `20971520` (20 MB) | Aggregate ceiling for one message |
| `eddi.attachments.extraction.max-chars` | `50000` | Cap on text extracted from a document |
| `eddi.attachments.extraction.max-pages` | `500` | Cap on PDF pages extracted before truncation, bounding a many-page document — for a page range (`readAttachment`, `PdfReaderTool`) too, counted from its first page. Every PDF read for an attachment or a tool also runs under the ingestion path's decode budgets: one compressed stream may expand to at most 64 MB and the whole document to 128 MB |

Per-source caps on **derived files** — the views EDDI stores of an uploaded file (structure, page text, images, slices). Only images, tables, audio and embedded files count toward the owner's byte quotas above; text views and slices never do. `0` or a negative value disables a cap. See [attachments-guide.md → Derived files](attachments-guide.md#derived-files).

| Property | Default | Description |
|---|---|---|
| `eddi.attachments.derived.max-per-source` | `200` | Images, tables, audio and embedded files of one uploaded file together; the next one is refused |
| `eddi.attachments.derived.max-total-bytes-per-source` | `52428800` (50 MB) | The same four kinds, in bytes |
| `eddi.attachments.derived.max-text-bytes-per-source` | `209715200` (200 MB) | Text views of one uploaded file (structure, page text, summaries, descriptions) |
| `eddi.attachments.derived.max-slices-per-source` | `20` | Page-range PDF slices of one uploaded file. A rebuildable cache: at the cap the least recently used slice is deleted to make room |
| `eddi.attachments.derived.max-slice-bytes-per-source` | `52428800` (50 MB) | The same slices in bytes, evicted the same way; a single slice larger than this is refused |

**Large uploads** — files above `eddi.attachments.max-size-bytes`, by multipart or by URL, streamed into the blob backend and counted against their user's byte quota. Off by default. See [attachments-guide.md → Large uploads](attachments-guide.md#large-uploads), which lists the settings to raise together.

| Property | Default | Description |
|---|---|---|
| `eddi.attachments.large.max-size-bytes` | `0` (off) | The switch, and the largest file a large upload may be. A positive value must be above `eddi.attachments.max-size-bytes`, or the application does not start. With it on, `RequestBodyLimitGuard` lets a `POST /conversations/{id}/attachments` body up to this plus 1 MB (still never above `quarkus.http.limits.max-body-size`, and a chunked body is still refused with 411); a WARN at startup names both settings when the HTTP ceiling is too small. Off, `POST …/attachments/from-url` answers 404 |
| `eddi.attachments.large.mime-types` | `application/pdf` | The types a large or fetched file may have, judged by its first bytes |
| `eddi.attachments.large.max-concurrent-url-fetches-per-user` | `1` | Uploads by URL one user may have running at once on one instance; another answers 429. Nothing limits these fetches across instances: the file is downloaded before the store reserves its quota, so the user's quota bounds what is stored, not what is being fetched. Each instance bounds its own work directory (`eddi.attachments.large.work-dir-max-bytes`), and where that equals the large limit one fetch can hold all of it |
| `eddi.attachments.large.url-fetch-timeout-seconds` | `150` | Per-hop timeout of an upload by URL; the body may take four times as long |

Reading **large PDFs** from disk, a window of pages at a time, and the work directory uploads by URL are downloaded into. See [attachments-guide.md → Large documents: how they are read](attachments-guide.md#large-documents-how-they-are-read).

| Property | Default | Description |
|---|---|---|
| `eddi.attachments.large.work-dir` | *(a subdirectory `eddi-documents` of `java.io.tmpdir`)* | Where a large file is copied while it is read. Each instance works only in its own subdirectory `node-<eddi.cluster.node-id>` and holds a lock on it, so instances may share the volume; at startup an instance empties its own subdirectory and nobody else's. Directories and copied files are owner-only (`0700`, `0600`) where the file system supports it, and a subdirectory that is a link, belongs to another user or is writable by others is refused rather than used |
| `eddi.attachments.large.work-dir-max-bytes` | `4294967296` (4 GiB) | The most the instance's work directory may hold at once — what reads reserve there: the copied file, plus the scratch a caller reserves for the PDF reader. A read waits for space; one that could never fit is refused with this limit named. Size the volume (and in Kubernetes the pod's ephemeral storage) for at least this much. Must be positive: unlike the caps around it, 0 does not mean "off", and the application does not start with 0 or a negative value |
| `eddi.documents.structure.window-pages` | `50` | Pages per window: a large PDF is opened afresh for every window, so neither its object graph nor its fonts accumulate on the heap. Every window walks the page tree, so a document may have at most 10,000 pages, and it may declare at most 500,000 cross-reference entries (counted as PDFBox stores them) |
| `eddi.documents.structure.window-deadline-seconds` | `90` | How long one window may take; the decode budget (128 MB) also applies per window. A window that runs past either is refused with a message |
| `eddi.documents.structure.read-deadline-seconds` | `600` | How long one whole read of a large PDF may take: the raw-byte scan, every window and the outline pass together. Each window runs to the earlier of its own deadline and this one, so a file of a hundred windows cannot take a hundred window deadlines. Past it the read is refused with a message asking for fewer pages. It is also the most one pass over a smaller PDF may take (finding its structure, counting its images, listing its files, reading a part): such a pass has 60 seconds, or as long as the running turn still has when `systemRuntime.agentTimeoutInSeconds` gives it longer, and never more than this value. A value below 60 therefore shortens it. A background job sets its own, longer deadline. Not a positive number means the default |

> The upload cap and the forward cap are different numbers on purpose: a 20 MB
> PDF may be stored and read on demand via the `readAttachment` tool without
> being inlined into every prompt.

Limits of the **personal document library**, enforced by the attachment store. A file put into a user's library leaves the conversation's and the user's upload quotas above and counts against these instead, with its image, table, audio and embedded-file views; text views never count. The library tools put files into a library ([Document Handover → The personal library](document-handover.md#the-personal-library)); REST serves the same library ([Document Handover → The library over REST](document-handover.md#the-library-over-rest)). `0` or a negative value disables a limit.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.library.max-per-user` | `50` | Documents in one user's library, soft-removed ones included until they are purged. A full library refuses the next document with both numbers; nothing is evicted |
| `eddi.documents.library.max-total-bytes-per-user` | `2147483648` (2 GiB) | Bytes in one user's library: the documents and their media views |
| `eddi.documents.library.retention-days` | `365` | Days after its last opening that a library document saved without a retention of its own expires. `0` keeps such documents until they are removed. The hourly `document-library-reaper` system schedule deletes expired documents ([scheduling.md](scheduling.md#document-library-reaper)) |
| `eddi.documents.library.retention-days.max` | `730` | Bound on an agent's `documents.library.retentionDays`: a higher value is refused at save and clamped at deploy. A designer value can only shorten the retention above — a value at or above it keeps the deployment's |
| `eddi.documents.library.retention.allow-unlimited` | `false` | Whether an agent may set `documents.library.retentionDays` to `0` (keep its documents until they are removed). Off, such an agent is refused at save, and one stored earlier gets the deployment's retention with a warning at deploy |
| `eddi.documents.library.removal-grace-days` | `30` | Days a soft-removed library document stays restorable before the reaper deletes it for good. A removed document is never deleted by retention during this time. A negative or unreadable value is the default |
| `eddi.documents.library.max-grants-per-document` | `1000` | Conversations that may hold a library document open at once. Past it the conversation that was given access first loses it (opening again does not move a conversation's place) and simply opens the document again when it needs it; the conversation opening it now is never the one evicted. `0` disables the cap |
| `eddi.documents.library.allow-self-asserted` | `false` | Whether a **self-asserted** user id may have a library. Off, only a conversation whose user id an authenticated identity produced gets the library tools; a user id taken from a client header (the `/v1` adapter's `X-OpenWebUI-User-Id` behind one shared key), an anonymous session or a conversation older than provenance gets none. Over REST, with authorization disabled, every `/documentlibrary` path answers 404 unless this is on and the request names a principal. Turn on only for a trusted single-tenant gateway |
| `eddi.documents.library.allowed-scopes` | `self,global,team` | The library scopes this deployment offers. An agent's `documents.library.scopes` are narrowed to them; an agent left with none gets no `saveToLibrary`. `team` lets an agent add to a [team library](document-handover.md#team-libraries-in-a-conversation) |
| `eddi.documents.library.tools.max-changes-per-turn` | `3` | Most `saveToLibrary` and `removeFromLibrary` calls, together, in one turn of a conversation, across its LLM tasks. Not a positive number: the default |
| `eddi.documents.library.tools.max-opens-per-turn` | `5` | Most `openLibraryDocument` calls in one turn of a conversation. Not a positive number: the default |
| `eddi.documents.library.max-cards-recalled` | `5` | Bound on `documents.library.maxCardsRecalled`: most document memory cards loaded into `{properties.document_library}` when a conversation starts. A higher designer value is refused at save and clamped at deploy ([Document Handover → Memory cards](document-handover.md#memory-cards)) |

Limits of the **team library** ([Workspaces → Team document libraries](workspaces.md#team-document-libraries)). They count against the team, not the contributor. An administrator may lower each one per team with `PUT /documentlibrary/teams/{spaceId}/settings`, never raise it; a team value above the bound is refused naming the property, and a bound an operator lowers later clamps the stored value. A team's active documents are deleted after `eddi.documents.library.retention-days` without being opened, or the team's own shorter `retentionDays`; removed ones are purged after the grace period. They share the personal library's `max-grants-per-document`, and their jobs `eddi.documents.processing.max-concurrent-per-team` (a team may lower it).

| Property | Default | Description |
|---|---|---|
| `eddi.documents.team-library.enabled` | `false` | Whether team libraries exist. Needs enforced workspaces too (`eddi.workspaces.enabled=true` with authorization); otherwise every team path answers 404 |
| `eddi.documents.team-library.max-per-team` | `500` | Documents in one team library, soft-removed ones included until they are purged. `0` or negative disables the limit |
| `eddi.documents.team-library.max-total-bytes-per-team` | `21474836480` (20 GiB) | Bytes in one team library: the documents and their media views. `0` or negative disables the limit |
| `eddi.documents.team-library.allow-external-share` | `false` | Whether any team's files may leave the deployment (A2A file egress). A team's files leave only if this and the team's own `allowExternalShare` are `true` |
| `eddi.documents.team-library.on-contributor-erasure` | — | **Required with the team library on; startup fails without it.** What a GDPR erasure does with the documents the person added to teams' libraries: `keep` (recommended) leaves them with the team, pseudonymizes the contributor and lists each one in the result's `reviewItems`; `delete` deletes them. No default, because neither can be undone for the other. See [GDPR → Documents added to a team's library](gdpr-compliance.md#documents-added-to-a-teams-library) |
| `eddi.documents.team-library.orphan-grace-days` | `90` | Days the documents of a team that no longer exists are kept, for administrators only, before they are deleted ([Workspaces → Team document libraries](workspaces.md#team-document-libraries)). Not a positive number: the default |

### Documents

Deployment defaults for an LLM task's `documents` block ([langchain.md](langchain.md#documents-documents)) follow one convention: the prefix `eddi.documents.defaults.` plus a path, `eddi.documents.defaults.<path>`, where `<path>` is the key's dotted path inside the block, for example `eddi.documents.defaults.split.maxUnitTokens=8000`. A default applies where the agent leaves the key unset, and only to a key that is available in this version; a default for a key of the block that is not available yet, or one that cannot be parsed, is ignored with a WARN for each LLM task when the agent is deployed, whether or not the task has a `documents` block. Only the block's own key paths are read: a misspelled path (`split.maxUnitToken` instead of `split.maxUnitTokens`) is never looked up, so it is ignored **without** a warning. Lists are comma-separated. The keys available in this version are the delegation-sharing keys `sharing.delegation`, `sharing.maxFilesPerShare`, `sharing.maxSharesPerTurn` and `sharing.maxDepth` ([langchain.md](langchain.md#handing-files-to-a-delegated-agent)), `sharing.handoff` ([team-handoff.md](team-handoff.md#files-with-a-handoff)), the image keys `images.mode`, `images.maxPerUnit`, `images.maxEdgePx` and `images.minEdgePx` ([langchain.md](langchain.md#images-in-a-documents-parts)) (`eddi.documents.defaults.images.mode=EMBEDDED` takes the images of every agent that leaves the key unset), `unitForm` (`AUTO`, `BLOCKS`), and `structure` (`OFF`, `ON_DEMAND`) with `split.strategy`, `split.pagesPerUnit`, `split.maxUnitTokens`, `split.minUnitTokens` and `split.maxUnits` ([document-handover.md](document-handover.md)), the audio keys `audio.extract`, `audio.maxFiles`, `audio.maxPerUnit` and `audio.maxDurationSeconds` ([document-handover.md](document-handover.md)), the table keys `tables.format` (`MARKDOWN`, `CSV`, `JSON`) and `tables.maxInlineRows` ([document-handover.md](document-handover.md)), and the modality bridge's `bridge.maxCostPerTurn` ([document-handover.md](document-handover.md#the-modality-bridge); a default never names a bridge model — only an agent designer switches the bridge on); a default for any other key has no effect yet. The `split.*` defaults are also the split a turn's intake resolves a client's unit-only attachment with.

Bounds on designer values: a value above its bound is refused when the configuration is saved, naming the property; a stored value above it (a bound tightened later) is clamped with a WARN when the agent is deployed. Each has a built-in bound that applies when the property is unset.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.sharing.max-files-per-share` | `5` | Bound on `documents.sharing.maxFilesPerShare`: most files one `converseWithAgent` call may hand on. A call shares at most this or `eddi.attachments.max-per-turn`, whichever is lower (a non-positive `max-per-turn` means no cap, so then this alone) |
| `eddi.documents.sharing.max-shares-per-turn` | `10` | Bound on `documents.sharing.maxSharesPerTurn`: most files a conversation may hand on in one turn, across every call |
| `eddi.documents.sharing.max-depth` | `3` | Bound on `documents.sharing.maxDepth`: how many hops a file may travel from the conversation it was uploaded to (A→B→C→D is three) |
| `eddi.documents.sharing.max-shared-per-discussion` | `20` | Bound on a group's `attachmentConfig.maxSharedPerDiscussion`: most files members may share with one discussion through `shareWithGroup` ([group-conversations.md](group-conversations.md#members-sharing-files-attachmentconfig)). A higher value is refused at save; a stored one is clamped with a WARN when a discussion runs |

The document tools ([document-handover.md](document-handover.md)):

| Property | Default | Description |
|---|---|---|
| `eddi.documents.tools.max-reads-per-turn` | `10` | Most `readDocumentUnit` calls one LLM task may make per turn. Not a positive number means the default |
| `eddi.documents.tools.max-image-extractions-per-turn` | `3` | Most `extractDocumentImages` calls one LLM task may make per turn, counted before the work. The tool exists only with `documents.images.mode` set. Not a positive number means the default |
| `eddi.documents.tools.max-searches-per-turn` | `5` | Most `searchDocument` calls one LLM task may make per turn, counted before the text is read. Not a positive number means the default |
| `eddi.documents.search.max-scan-bytes` | `67108864` | The most stored text one `searchDocument` call reads, in bytes (64 MiB). A search stops before the text part that would pass it and reports the pages it searched; a document no background job has read is searched within the extraction limits and at most this many characters. Not a positive number means the default |

How a part of a PDF reaches a model as text and figures, and `AUTO_EXPAND` ([document-handover.md](document-handover.md#how-a-part-reaches-the-model)):

| Property | Default | Description |
|---|---|---|
| `eddi.documents.max-images-per-request.<provider>` | unset | Most figures one request to `<provider>` — an LLM task's `type`, e.g. `eddi.documents.max-images-per-request.anthropic=20` — may carry from documents, across every part of the request; past it the rest are captioned placeholders. Unset, or not a positive number: no such cap, and `documents.images.maxPerUnit` and the forward byte limits alone apply. The lever for a provider whose own request limits are tighter than EDDI's |
| `eddi.documents.estimate.tokens-per-image` | `1600` | What one figure counts for, in tokens, when `AUTO_EXPAND` fits a document's units into one message (only for a model that sees images, with `images.mode` set). A negative value or one that is not a number means the default |
| `eddi.documents.estimate.tokens-per-audio-second` | `32` | What one second of embedded audio counts for, in tokens, when `AUTO_EXPAND` fits a document's units into one message (only for a model that hears audio, with `audio.extract` on; an audio file whose length is unknown counts as `audio.maxDurationSeconds`). 32 is the figure Google publishes for Gemini; no other provider publishes one. A negative value or one that is not a number means the default |
| `eddi.documents.bridge.max-cost-per-turn.max` | `1.00` | Highest `documents.bridge.maxCostPerTurn` (dollars per conversation turn) an agent designer may set for the modality bridge; above it a save is refused naming this property, and a stored value above it is clamped with a warning. The per-turn default itself is the deployment default for the path `bridge.maxCostPerTurn` (built-in `0.25`, see the `documents` defaults convention above). Not a non-negative number means the built-in bound. See [document-handover.md → The modality bridge](document-handover.md#the-modality-bridge) |
| `eddi.documents.bridge.audio.default-model-name` | `whisper-1` | The transcription model of an `openai` `documents.bridge.audio` whose `parameters` name no `modelName`. May be a `${vars:…}` reference, or use `${PROPERTY}` expressions (an environment variable, say), but not both: a value that contains `${vars:` is not expanded otherwise. Transcripts made with another model stay cached under that model |
| `eddi.documents.embedded-files.max-enumerated` | `50` | Most files a PDF embeds — `EmbeddedFiles` name-tree entries and file-attachment annotations together — that one read looks at and that the document's manifest lists. Only read for an agent with `documents.audio.extract` on. Not a positive number means the default |

| Property | Default | Description |
| --- | --- | --- |
| `eddi.documents.index.default-rag` | unset | The deployment's default **document index**: a RAG configuration flagged `"documentIndex": true`, given by id or as `eddi://ai.labs.rag/ragstore/rags/<id>` (`?version=<n>` optional; without it, the current version). Validated when EDDI starts: a missing configuration, an ordinary knowledge base or one that cannot be a document index ([rag.md](rag.md#document-index)) fails startup with the reason. Used by every LLM task with document tools that names no `documents.index.rag`: its documents are indexed there and `searchDocument` becomes semantic ([rag.md](rag.md#indexing-and-semantic-search)). Unset, such tasks search lexically |

**Daily document spend.** Cumulative ceilings on model spend for document work outside a conversation turn (the background summary of a large document, the modality bridge), per UTC day. Admission checks the tenant's monthly budget, then the user's ceiling, then the team's; the refusal names the ceiling, the spend so far and the estimate. See [langchain.md → Daily document spend ceilings](langchain.md#daily-document-spend-ceilings). The modality bridge and the background summary (`summarizeDocument`) charge them; the same buckets count the summary jobs started per document and day.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.spend.max-per-user-per-day-usd` | (unset) | Dollars one user's document work may spend per UTC day. Unset or negative: no cumulative ceiling; `0` refuses all such work |
| `eddi.documents.spend.max-per-team-per-day-usd` | (unset) | Dollars one team library's document work may spend per UTC day, on top of the user's ceiling. Unset or negative: no ceiling |
| `eddi.documents.spend.retention-days` | `35` | UTC days of spend buckets kept, today included; older buckets are deleted by the store when it writes (MongoDB also has a TTL index). At least `1`. A user's buckets are erased with the user |

**Background summary** (`summarizeDocument`, for an LLM task with `documents.large.summary.llm` set — [document-handover.md](document-handover.md#summarizedocumentfile-instruction-units)). The first five bound the designer's `large.summary.*` values and are also what a task that sets none gets: a designer may only lower them.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.summary.max-cost-per-document.max` | `5.00` | Dollars one summary of one document may cost, estimated before it starts (`large.summary.maxCostPerDocument`). Above it the summary is not started and no model call is made |
| `eddi.documents.summary.leaf-output-tokens` | `300` | The most tokens one summary call is asked to write (`large.summary.leafOutputTokens`) |
| `eddi.documents.summary.reduce-fan-in` | `12` | The most summaries one combining call takes (`large.summary.reduceFanIn`) |
| `eddi.documents.summary.max-levels` | `4` | The most levels of combining (`large.summary.maxLevels`) |
| `eddi.documents.summary.max-parallel-units` | `4` | Summary calls one job makes at once (`large.summary.maxParallelUnits`) |
| `eddi.documents.summary.max-calls-per-turn` | `1` | Most `summarizeDocument` calls one LLM task may make per turn. Not a positive number means the default |
| `eddi.documents.summary.max-calls-per-document-per-day` | `3` | Most summary jobs started for one document per UTC day, counted in the daily spend buckets; a job already running is not counted again. Not a positive number means the default |
| `eddi.documents.estimate.tokens-per-page` | `500` | What one page counts for, in tokens, in the rough summary estimate made before a document has been read. Not a positive number means the default |

Bounds on reading the images a PDF embeds ([security.md](security.md#pdf-image-bounds)), and on how many are taken from one document ([langchain.md](langchain.md#images-in-a-documents-parts)). Images are extracted when an agent with `documents.images.mode` set reads a part as text and figures, or calls `extractDocumentImages`.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.images.max-pixels` | `40000000` (40 MP) | Most pixels one embedded image may declare, and also each of its masks, the masked image PDFBox builds from them, and a CCITT image's decode buffer. A larger one is refused before PDFBox builds a raster or decode buffer for it. So is one whose decoding would take more than the document's decode budget has left. Not a positive number means the default |
| `eddi.documents.images.max-per-document` | `300` | Most images stored from one PDF, across all its parts and all the agents that read it. Past it, a further image becomes a placeholder and an `attachments:errors` note. Also caps an agent's `documents.images.maxPerUnit`. Not a positive number means the default |

#### Documents: page and region rendering

Bounds on rendering pages, vector figures and ruled tables as images ([document-handover.md → Rendered pages, figures and tables](document-handover.md#rendered-pages-figures-and-tables), [security.md](security.md#pdf-page-rendering)). Rendering happens only for an agent with `documents.images.pageRender` or `documents.tables.image` other than `NEVER`. For each property, a value that is not a positive number means the default.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.render.max-pages-per-window` | `30` | Most renderings one read (one part) produces; past it, placeholders |
| `eddi.documents.render.max-pages-per-document` | `300` | Most renderings stored for one PDF, across all its reads and agents |
| `eddi.documents.render.max-dpi` | `200` | Highest `documents.images.renderDpi`: a higher value is refused at save and clamped at deploy |
| `eddi.documents.render.deadline-seconds` | `30` | How long one read's renders may take, opening the document included, counted from when a render thread takes them (a read waits at most as long again for a thread). A page that had at least nine tenths of that to itself and was not finished is not drawn again for that document (and split); the other pages are, unless four such pages were found and nothing of the document was ever drawn, or more than 20. Raising this value by more than a quarter has such pages and documents tried again. A read that runs out of time keeps what it rendered, and the rest are placeholders until a later read. In a conversation turn all reads of one message together, their waits included, must end within half of the time the turn had left; a page whose drawing had less than nine tenths of this value (the time to open the document not counted) is never given up for good. **Rolling upgrades:** a node of an earlier build records a drawing that took too long as a stop for the whole document, which holds under every value of this setting; finish the rollout before relying on page-level stops. No setting clears such a stop. It is stored with the document, per split settings, so uploading the file again starts fresh. |

#### Documents: tables

Structural table detection in parts read as text and figures, and the `exportTable` tool ([document-handover.md → Tables](document-handover.md#tables), [security.md](security.md#table-detection)).

| Property | Default | Description |
|---|---|---|
| `eddi.documents.tables.enabled` | `true` | `false` turns table detection off for every agent: table text flows as text (as before 6.8.0) and `exportTable` is not assembled. Anything but `false` is on |
| `eddi.documents.tables.min-confidence` | `0.7` | The confidence, 0 to 1, a detected table needs to become a table. Below it the table's text stays text, and its region is rendered beside it when `documents.tables.image` asks. A value outside 0..1 or not a number means the default |
| `eddi.documents.tools.max-table-exports-per-turn` | `3` | Most `exportTable` calls one LLM task may make in one turn. Not a positive number means the default |

#### Documents: background jobs

Background processing of large documents runs as **document jobs**, swept every minute by the `document-job-sweeper` system schedule ([scheduling.md](scheduling.md#document-job-sweeper)). A job is requested by a large document's card (with `documents.large.processOnUpload`) or by the document tools on first use ([document-handover.md → Large documents](document-handover.md#large-documents-cards-and-status)). The limits are read at every sweep, so a change applies without a restart. They are capacities: a value below `1` reads as `1`.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.processing.max-concurrent` | `2` | Jobs running at once on one instance. Further jobs stay queued |
| `eddi.documents.processing.max-concurrent-per-user` | `1` | Jobs running at once for one user, across the cluster, however many instances start jobs at the same moment ([the exceptions](scheduling.md#document-job-sweeper)). Further jobs of that user stay queued; other users' jobs go first |
| `eddi.documents.processing.max-concurrent-per-team` | `2` | Jobs running at once on one team library's documents, across the cluster in the same way |
| `eddi.documents.processing.max-queued-per-user` | `3` | Documents one user may have waiting to be read or indexed (a document counts once, however many such jobs it has); each waiting summary counts as one too. A further request is refused, naming this property; the document stays readable page by page |
| `eddi.documents.processing.max-queued` | `50` | Jobs the deployment may have waiting. A further request is refused, naming this property |
| `eddi.documents.processing.max-attempts` | `3` | How many times a job may be claimed. A running job whose heartbeat goes stale, or that could not reach the vector store, the embedding provider or the attachment store, or could not find or read its file there, is put back in the queue until it has used them up, then ends `FAILED`. A damaged file, and one the store refuses, ends it at once. Attempts after an outage start at least 45 seconds apart, and a job an outage ended [can run again](document-handover.md#background-jobs-for-large-documents) 15 minutes later, a wait that doubles each time up to a day. A job whose heartbeat went stale too often can run again too, but only until it was run again twice |
| `eddi.documents.processing.heartbeat-stale-seconds` | `300` | How old a running job's heartbeat may get before the sweeper puts it back in the queue (its node crashed or stalled). At least `30` |

#### Documents: background job runner

What one running job may do ([document-handover.md → Background jobs](document-handover.md#background-jobs-for-large-documents)). Read at every sweep and at the start of every run.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.processing.max-pages` | `5000` | Pages one document may have for background processing. A longer one is refused after its page count is read: the job ends `FAILED`, naming this property, before any window is read |
| `eddi.documents.processing.max-pages-per-user-per-day` | `20000` | Pages the jobs of one user may read per day (UTC). A job that reaches it goes back to the queue, without using up an attempt, and continues the next day after the windows it stored. Counted per window, so the count can end one window above it. The daily counts are kept 7 days and erased with the user |
| `eddi.documents.processing.max-job-minutes` | `120` | How long one run of a job may take. A longer run ends `FAILED`, naming this property; the windows it stored stay, and when there is a new one among them, a search or document tool call 15 minutes or more later continues after them. A run that stored none, such as an index job that spent its time writing the index, is not repeated. Also the whole-read deadline of each read the job makes (instead of `eddi.documents.structure.read-deadline-seconds`, a turn's). At least `1` |

#### Documents: large documents

When a PDF counts as a large document, which reaches the model as a card instead of whole ([document-handover.md → Large documents](document-handover.md#large-documents-cards-and-status)). Each property is both the value an agent that sets no threshold gets and the most an agent may set (`documents.large.thresholdPages`, `.thresholdBytes`); a higher designer value is refused at save and clamped with a warning at deploy. They apply only to agents with the document tools (`documents.structure` not `OFF`). Independently, a blob above `eddi.attachments.max-size-bytes` is a card for every agent.

| Property | Default | Description |
|---|---|---|
| `eddi.documents.large.threshold-pages` | `80` | A PDF with more pages than this (when its page count is recorded) is a large document |
| `eddi.documents.large.threshold-bytes` | `10485760` | A PDF with more bytes than this is a large document |

---

## Backup, export & import

Full guide: [import-export-an-agent.md](import-export-an-agent.md).

| Property | Default | Description |
|---|---|---|
| `eddi.backup.export.retention-minutes` | `60` | How long a finished export archive stays downloadable |
| `eddi.backup.export.sweep-interval` | `15m` | How often the retention sweep runs on its own, independently of exports |
| `eddi.backup.import.max-entries` | `10000` | Most entries (files and directories) an imported or synced agent archive may hold. A larger archive is refused with `413` |
| `eddi.backup.import.max-entry-bytes` | `33554432` (32 MiB) | Most bytes one archive entry may inflate to, counted from what is actually decompressed rather than from the entry header. The importer reads each entry whole into memory, so this also bounds the heap one import can take per file |
| `eddi.backup.import.max-uncompressed-bytes` | `268435456` (256 MiB) | Most bytes a whole archive may inflate to. Together with the two above this stops a small upload that decompresses to gigabytes from filling the disk under `tmp/import`. It also bounds the archive's own (compressed) size: this value plus 1 KiB per allowed entry (`max-entries`) — anything larger is refused with `413` while it streams, whoever supplies the stream |
| `eddi.backup.sync.require-https` | `true` | Whether live sync refuses a plain `http://` source. The caller's `X-Source-Authorization` bearer travels to that host, so HTTP hands it to anyone on the path — turn this off only between instances on a network you trust |
| `eddi.backup.sync.allow-private-targets` | `false` | Whether live sync accepts a loopback, RFC 1918, ULA, CGNAT or link-local source. Off by default because a caller who can reach the sync endpoint could otherwise use this deployment to probe hosts behind it; on for a single-tenant deployment whose other instances are internal |
| `eddi.backup.sync.allowed-sources` | *(empty)* | Comma-separated exact origins (`scheme://host[:port]`) that live sync accepts whatever the two settings above say. The narrow way to reach one internal staging instance without opening the endpoint to every internal address — **prefer this** |
| `eddi.backup.sync.max-requests` | `10000` | Most requests one sync preview or sync sends to the source instance. Each document is fetched once per sync (a failed one is not retried), but how many distinct documents there are is the source's to decide; past the budget the sync fails with `502` instead of reading on. A real agent needs a few hundred |
| `eddi.backup.sync.max-response-bytes` | `16777216` (16 MiB) | Most bytes live sync accepts in one JSON response from the source instance (descriptor listings, configs). A larger declared `Content-Length` is refused before reading, an undeclared body is cut off at the cap, and the sync fails with `502`. Bounds how much heap a compromised or misbehaving source can make one sync take. The archive a first-time sync downloads has its own fixed 256 MiB cap |
| `eddi.backup.sync.max-total-response-bytes` | the lower of `268435456` (256 MiB) and 1/32 of the JVM's maximum heap, never below 16 MiB | Most UTF-8 response-body bytes one sync preview, batch sync preview or sync reads from the source instance, all requests together, error bodies included; it also caps the archive a first-time sync downloads. Every document read is kept until the sync ends, so this, not the per-response cap times `max-requests`, is what bounds the heap one sync takes. Past it the sync fails with `502`. The default follows the heap because a node admits several such operations at once (`eddi.backup.max-concurrent-operations`) and holds the documents decoded and parsed: 256 MiB applies from an 8 GiB heap up, a 2 GiB heap gets 64 MiB. A value set here is used as it is |
| `eddi.backup.sync.max-duration` | `PT10M` | How long one sync preview, batch sync preview or sync may go on reading the source instance, counted from when it starts. Past it no further request is sent, a request in flight is cut off at the deadline, and the sync fails with `502` naming this property. Without it a source that answered every read just under the 30-second request timeout kept the sync, and the import slot it holds (`eddi.backup.max-concurrent-operations`), for as long as `max-requests` lasted |
| `eddi.backup.max-concurrent-operations` | `4` | How many agent imports, import previews, live syncs and sync previews (and remote-agent listings) this node runs at once. Each holds memory while it runs; a request past the limit is refused at once with `429` and a `Retry-After` header rather than queued. A call made from inside one that was admitted runs on its slot. Per node |

> `require-https`, `allow-private-targets` and `allowed-sources` decide what `POST /backup/import/sync*` will read an agent **from**.
> The strict default is why two instances on one private network — staging and
> production as neighbouring services — could not sync at all before 6.4.1.
> Dev and test mode accept `http://` whatever `require-https` says, so a
> `quarkus:dev` instance needs none of this. A refused URL answers `400` with a
> message naming the setting that would allow it.
> See [agent-sync-guide.md → Reaching the source instance](agent-sync-guide.md#reaching-the-source-instance).

> `POST /backup/export/{agentId}` writes a ZIP under `tmp/archives/` and answers
> with a `Location` header the client then GETs, so the file has to outlive the
> request. Nothing else deletes it: the sweep runs before every export *and* on
> the interval above, so an instance that stops exporting still reclaims what it
> already wrote. It also removes the loose `tmp/*.zip` archives earlier releases
> left behind, which are no longer downloadable. Raise the retention if a client
> may take longer than that between the POST and the GET; lower it to bound disk
> use on an instance that exports on a cron.

---

## Protocols & integrations

### MCP

| Property | Default | Description |
|---|---|---|
| `eddi.mcp.tool-cache.ttl-ms` | `300000` (5 min) | How long a remote server's tool list is cached. Lower it while developing against a changing MCP server |
| `eddi.mcp.client-cache.max-size` | `256` | Most MCP clients kept open at once — one per distinct server URL, credential and timeout. Past it the cache evicts a client and closes its connection; the next call to that server reconnects. Also bounds the tool-list and circuit-breaker entries keyed the same way. Zero/negative falls back to `256` |
| `eddi.mcp.client-cache.expire-after-access-ms` | `1800000` (30 min) | How long an MCP client may go unused before it is closed and dropped. A tool-cache hit counts as use. Zero/negative falls back to `1800000` |
| `eddi.mcp.tool-description.max-chars` | `1024` | Truncation cap on imported tool descriptions, bounding prompt cost. Also the cap on every description, title and enum value inside a tool's parameter schema |
| `eddi.mcp.tool-schema.max-bytes` | `32768` | Cap on one remote tool's serialised parameter schema. Over it, the schema's descriptions are stripped first; a schema still over it is dropped with its tool (`eddi_mcp_tool_schema_governed_total{outcome=dropped}`) |
| `eddi.mcp.tool-schema.max-bytes-per-server` | `524288` (512 KB) | Cap on the bytes one MCP server may put into the prompt across all its tools per discovery — each tool's name, description and parameter schema are charged to it; tools past it are dropped (`outcome=dropped_server_cap`) |
| `eddi.mcp.tools.max-per-server` | `128` | Most tools one MCP server contributes to one agent, counted after that agent's `toolsWhitelist`/`toolsBlacklist` (a whitelisted tool past position 128 on a large server is still offered); the rest are dropped with a WARN naming the server. A tool whose name is not 1–64 characters of `[A-Za-z0-9_.-]` is always dropped (`outcome=dropped_invalid_name`) |
| `eddi.mcp.list.max-pages` | `20` | Most pages one paginated `tools/list`, `resources/list` or `resources/templates/list` may request. A server that keeps returning a cursor is stopped here, the discovery fails, and its client is dropped |
| `eddi.mcp.list.max-items` | `2000` | Most entries one such listing may return across its pages |
| `eddi.mcp.list.deadline-ms` | `30000` | Longest one such listing may take from its first page |

### A2A

| Property | Default | Description |
|---|---|---|
| `eddi.a2a.enabled` | `true` | Serve the A2A endpoints |
| `eddi.a2a.base-url` | `http://localhost:7070` | The URL advertised in Agent Cards. **Wrong here means peers cannot reach you** |
| `eddi.a2a.public-token-endpoint` | *(derived)* | The token endpoint advertised in Agent Cards, for peers that cannot resolve the address EDDI uses. Empty derives `<issuer>/protocol/openid-connect/token` from `eddi.keycloak.public.url`, falling back to `quarkus.oidc.auth-server-url` — **which assumes Keycloak**. Set it on any other IdP |
| `eddi.a2a.capabilities.public` | `false` | Serve `/.well-known/capabilities` and `/.well-known/capabilities/skills` unauthenticated, provided `eddi.a2a.enabled` is on too. With either off, both answer 404 to authenticated and anonymous callers alike; no separate authentication gate applies. Exposes agent **ids** (not names), their matching skill, a confidence and any registry attributes; `/skills` exposes the registered skill names |
| `eddi.a2a.tool-description.max-chars` | `1024` | Truncation cap on peer tool descriptions, and on every text inside a peer tool's parameter schema |
| `eddi.a2a.tool-schema.max-bytes` | `32768` | As `eddi.mcp.tool-schema.max-bytes`, for A2A peer tools |
| `eddi.a2a.tool-schema.max-bytes-per-agent` | `524288` (512 KB) | As `eddi.mcp.tool-schema.max-bytes-per-server`, per A2A peer |
| `eddi.a2a.signing.nonce.max-age-ms` | `300000` (5 min) | Unused: nothing registers signed-envelope nonces any more. Group-transcript entries are checked for duplicate nonces within their own transcript, and A2A requests are not signed |
| `eddi.a2a.signing.nonce.clock-skew-ms` | `30000` | Unused, as `eddi.a2a.signing.nonce.max-age-ms` |
| `eddi.a2a.task-timeout-seconds` | `systemRuntime.agentTimeoutInSeconds` | How long a blocking A2A send (`SendMessage`, `message/send`, `tasks/send`) waits for the turn before answering with the task still `working` — the peer then polls `GetTask`. Inherits the REST surface's budget, because an operator who raised that has already decided how long a turn may take |
| `eddi.a2a.files.inbound` | `off` | File parts of inbound A2A messages. `off`: a message made only of file parts is refused with `-32005` and the file parts of any other message are ignored. `inline`: inline bytes are stored into the task's conversation through the attachment store (size limit, MIME check, quotas, with the peer as the user) and reach the turn as `attachment_N`; a URI part is refused with `-32005`. `inline-and-uri`: a URI is also fetched, SSRF-checked on every hop, at most `eddi.attachments.max-size-bytes`. Not `off` also adds the file media types to the Agent Card's input modes. See [A2A — file parts](a2a-protocol.md#file-parts) |
| `eddi.a2a.files.max-per-message` | `5` | Most file parts one inbound A2A message may carry; more is refused with `-32602`, never dropped. Capped at `eddi.attachments.max-per-turn` when that is positive |
| `eddi.a2a.files.fetch-budget-seconds` | `30` | With `inline-and-uri`: how long the URI fetches of one inbound A2A message may take together. Checked before each fetch, and each fetch gets at most what is left; never longer than `eddi.a2a.task-timeout-seconds`. Once it is spent the message is refused with `-32602` and nothing is stored. `0` or less means the default |
| `eddi.a2a.files.outbound.max-bytes-per-call` | `10485760` | Most bytes of files one outbound A2A tool call may carry, all files together (sent as inline base64, never a URL). A peer's `a2aAgents[].files.maxBytesPerCall` may only lower it: a higher value is refused at save, a stored one clamped with a warning. Files go out only with the peer's `files.allow`, an active tool-approval gate and a human approval of each call; at most `eddi.attachments.max-per-turn` files per call. See [A2A — Sending files to a peer](a2a-protocol.md#sending-files-to-a-peer) |
| `eddi.a2a.files.outbound.allow-cleartext` | `false` | Whether a call carrying files may go to a peer over plain `http://`. Off: such a call is refused before anything is sent, so file bytes and the credential never cross the network unencrypted. |
| `eddi.a2a.max-concurrent-requests` | `64` | How many A2A turns may run at once, across all peers and agents. The excess is refused with HTTP `503`, `Retry-After: 1` and a JSON-RPC error, before any conversation is started. A slot is held for the turn (a `returnImmediately` send and a stream keep it until the turn settles) and released at the latest task timeout + 30 s after it was taken. Also the most A2A `message/stream` responses a node holds open at once, since a stream whose peer stopped reading outlives its turn |

### Slack

Full guide: [slack-integration.md](slack-integration.md).

| Property | Default | Description |
|---|---|---|
| `eddi.slack.request-timeout-seconds` | `60` | How long EDDI waits for a single agent turn before telling the thread it is taking longer. The turn is not abandoned: its answer is posted when it completes, within `eddi.slack.late-answer-window-seconds`. A turn that routinely needs more than this can raise it, so the answer arrives without the interim notice |
| `eddi.slack.group-completion-timeout-seconds` | `300` | How long a whole group discussion may take before follow-up routing gives up |
| `eddi.slack.late-answer-window-seconds` | `900` | After `eddi.slack.request-timeout-seconds` a turn is not abandoned: the thread is told the answer will follow, and the answer (or a failure notice) is posted when the turn ends. This is how long after the first wait gave up a still-running turn is waited for; then the thread is told to ask again. `0` turns late answers off — the thread is told to ask again at once, as before. At most 200 turns are waited for at once per node, and pending late answers are lost on a restart. An [observer](slack-integration.md#observe-mode-passive-watching)'s turn is never announced as late: it is waited for, silently, for up to this window on top of the request timeout |
| `eddi.slack.api-max-retries` | `3` | Attempts, including the first, for a Slack Web API call |
| `eddi.slack.api-retry-base-ms` | `500` | Base delay for the exponential backoff between those attempts. A rate-limited post of the event handler (answers, notices, help text) waits for Slack's `Retry-After` instead when that is longer, capped at 30 seconds. Approval cards, group-discussion posts and the outcome of a resumed approval are not retried after a 429 |
| `eddi.slack.api-base-url` | `https://slack.com/api/` | Where EDDI calls the Slack Web API (`chat.postMessage`, `chat.update`, `views.open`). **Every bot token of every Slack integration is sent to the URL set here**: pointing it anywhere but Slack is a deployment-level trust decision, for a Slack-compatible test double or a proxy you operate. Must be `https`, or `http` to a literal loopback address (`localhost`, `127.0.0.0/8`, `[::1]`, read as an IP literal — a name that merely resolves there is refused); credentials, a query, a fragment or a port outside 1-65535 are refused, and a URL without a path is warned about (Slack's API lives under `/api/`). A trailing slash is added if missing. The value is checked when EDDI starts, a bad one stops the startup, and a non-default one is logged by host. Each call refuses a cloud-metadata or link-local address, whatever the host resolves to, and no redirect is followed with the token. The `allowedHosts` of a vaulted bot token is judged against **this** URL's host: a secret allowed only at `slack.com` is withheld — its integration has no usable token — while this points elsewhere |
| `eddi.slack.max-concurrent-events` | `32` | How many inbound Slack events are processed at once, across all workspaces. Further accepted events wait for a slot. Zero/negative falls back to `32` |
| `eddi.slack.max-queued-events` | `256` | How many accepted events may wait for a processing slot. Past running plus waiting, the Events API webhook answers `503` with `Retry-After: 1` instead of `200`, so Slack redelivers the event (it retries up to three times, backing off over minutes) rather than EDDI dropping it. Negative falls back to `256` |
| `eddi.slack.hitl.approval-record-retention` | `30d` | How long a posted HITL approval card's binding record is kept. A decision (Approve/Reject) on a card older than this is refused; the pause can still be resolved via REST/MCP, and a new message in the thread posts a fresh card. Zero/negative falls back to `30d` |
| `eddi.slack.hitl.notify.default-integration` | unset | Name of the Slack channel integration that posts the approval card for every pause whose agent or group sets no `hitlConfig.notify.slack` — scheduled runs, team cadences, webhook-triggered agents, REST/MCP conversations included. Unset = no additional cards: only agents and groups that name an integration get them, while a pause a Slack message started still gets its card through the integration it came through, as before. See [hitl.md → Slack cards for pauses started anywhere](hitl.md#slack-cards-for-pauses-started-anywhere) |
| `eddi.slack.hitl.notify.sweep-interval` | `60s` | How often each instance replaces the buttons of tracked approval cards whose pause ended elsewhere (Manager, REST, MCP, timeout, cancel) |
| `eddi.slack.max-body-bytes` | `1048576` | Largest body, in bytes, the Slack webhooks (`POST /integrations/slack/events`, `/interactive`) accept (413 above). A declared length over it is refused before the body is read; otherwise at most this much is read, before the signature is checked. Slack's own payloads are a few KB |
| `eddi.webhook.max-body-bytes` | `262144` | Largest body, in bytes, the signed inbound webhook endpoint (`POST /integrations/webhook/{integrationId}`) reads before answering 413. The cap is applied to the raw bytes before the signature is checked, so it also bounds what an unauthenticated caller can make EDDI buffer |
| `eddi.teams.max-body-bytes` | `262144` | Largest Bot Connector activity, in bytes, the Microsoft Teams messaging endpoint (`POST /integrations/teams/messages`) reads before answering 413. Applied before the token is checked, so it bounds what an unauthenticated caller can make EDDI buffer ([Teams](teams-integration.md#settings)) |
| `eddi.teams.request-timeout-seconds` | `60` | How long a Teams message waits for the agent's answer before EDDI posts a "took longer than …" notice instead (one budget per message, shared with the replacement of a conversation that turned out to have ended); the agent may still finish the turn, but that answer is not posted, and a turn still queued at that moment does not run |
| `eddi.teams.max-in-flight` | `200` | Most Teams activities a node processes at once, from acceptance until the handler is done (the answer or the timeout notice is posted). An agent turn that runs on after the timeout no longer holds a slot, so this does not cap agent turns; `eddi.conversation.max-in-flight-turns` is the node's turn ceiling. Beyond it the endpoint answers 503 without acknowledging the activity, so a redelivery is processed, unless in cluster mode the shared cache could not be reached to release its de-duplication key (see [teams-integration.md](teams-integration.md#how-a-message-is-handled)) |

### Discord

Full guide: [discord.md](discord.md).

| Property | Default | Meaning |
| --- | --- | --- |
| `eddi.discord.max-body-bytes` | `262144` | Largest body, in bytes, `POST /integrations/discord/interactions/{applicationId}` and `/events/{applicationId}` read before answering 413, applied before the Ed25519 signature is checked |
| `eddi.discord.request-timeout-seconds` | `300` | How long one Discord turn may run before EDDI stops waiting and posts a timeout notice in the thread |
| `eddi.discord.group-completion-timeout-seconds` | `900` | How long a Discord thread running a group discussion waits for it to complete, pause or fail before posting that it is still running; the discussion itself is not stopped |
| `eddi.discord.max-concurrent-turns` | `32` | Discord commands waited on at once on a node; a further command gets a private "try again" answer instead of a background task. A turn that outlives `request-timeout-seconds` keeps running without a slot, so it bounds the waits, not the engine turns |
| `eddi.discord.erase-on-deauthorize` | `false` | Erase the EDDI data of `discord:<userId>` when Discord sends `APPLICATION_DEAUTHORIZED` for that user, after Discord confirms the signing key. Off by default: the identity is shared by every Discord application of the deployment |

### Email

These settings govern the **system mailer** — the deployment's one SMTP sender, used for
[HITL email notifications](hitl.md#email-notifications) and the email channel's owner notices — the email message
ledger, the mail socket guard every IMAP/SMTP connection goes through, the DNS lookups of sender authentication (DKIM
and DMARC), and the polling and replies of [email channel integrations](email-integration.md) (trigger and
conversation mode). An email integration's own settings — its SMTP relay for replies included — are its
`platformConfig`, listed in [email-integration.md](email-integration.md#every-key); a channel reply never goes through
the system mailer.
Details:
[security.md → Mail Sockets](security.md#mail-sockets--safesocketconnector),
[security.md → Mail Sender Authentication](security.md#mail-sender-authentication--dkim-and-dmarc).

| Property | Default | Description |
|---|---|---|
| `eddi.mail.smtp.host` | *(unset — disabled)* | The SMTP relay for system mail. Unset, no system mail is sent and one INFO line says so at startup. Operator configuration: a private address, a loopback sidecar, an IP literal and any port are allowed (`SafeSocketConnector`'s operator policy), the socket is still pinned to one resolution, and TLS still verifies the certificate |
| `eddi.mail.smtp.port` | `587` | The relay port; `465` implies implicit TLS, `25` is allowed |
| `eddi.mail.smtp.tls` | `starttls` (`implicit` on port 465) | `starttls` (required, never opportunistic), `implicit`, or `none` |
| `eddi.mail.smtp.allow-plaintext` | `false` | **Must be `true` for `tls=none`**, which sends system mail unencrypted; without it the mailer is disabled with an ERROR. Even then no credential is sent over plaintext: a credential with `tls=none` disables the mailer |
| `eddi.mail.smtp.from` | *(required when a host is set)* | The sender address of system mail. An invalid or missing value disables the mailer with an ERROR |
| `eddi.mail.smtp.from-name` | `EDDI` | The sender's display name |
| `eddi.mail.smtp.connection` | *(unset)* | Name of a connection holding the relay credential: `BASIC` (username + vault-backed password, `AUTH PLAIN/LOGIN`) or `OAUTH2_CLIENT_CREDENTIALS` (SASL `XOAUTH2`, e.g. Exchange Online, with the sender as the mailbox). Its `baseUrlAllowlist` must name the relay's mail origin (`smtp://smtp.office365.com`, `smtps://…`). Mutually exclusive with `username`/`password` |
| `eddi.mail.smtp.username` | *(unset)* | SMTP username, together with `eddi.mail.smtp.password`. Neither this nor a connection means no `AUTH` (an IP-allowlisted relay) |
| `eddi.mail.smtp.password` | *(unset)* | SMTP password. Supply it through the environment (`EDDI_MAIL_SMTP_PASSWORD`) or a secret-backed config source, not `application.properties` |
| `eddi.mail.notify.allowed-recipient-domains` | *(unset — the domain of `eddi.mail.smtp.from` and its subdomains)* | Comma-separated domains HITL email notifications may be sent to: an exact domain (`example.com`), `*.domain` for its subdomains (not the domain itself), or `*` for any. Recipients come from agent configs that anyone with EDIT on an agent can change, while the mail leaves through this relay from this sender, so the default keeps it inside the sender's organisation. A recipient outside is refused at agent save time when a mailer is configured (accepted with a WARN when not) and is never mailed (ledger row `SUPPRESSED`, `outcome=not_allowed`). An entry that is not a domain makes notifications go to nobody, with an ERROR at startup |
| `eddi.mail.notify.max-per-recipient-per-hour` | `30` | Flood brake: at most this many notifications per recipient in any hour, counted across the cluster from the email ledger (suppressed rows do not count). Over it, rows are `SUPPRESSED` (`outcome=rate_limited`) and each instance logs one WARN per recipient per hour, naming the recipient by its GDPR pseudonym (keyed or salted; see [HITL](hitl.md)). Concurrent pauses on several instances can overshoot by a few. `0` or less disables the limit |
| `eddi.email.ledger-retention` | `30d` | How long an email ledger row (one per notification, reply or inbound mail: address, state, Message-ID — never a body) is kept. Zero or negative falls back to `30d`. A reply's Message-ID stops threading the conversation once its row expires (the `References` thread key still does) |
| `eddi.email.outbound.max-attempts` | `6` | Send attempts before a notification or a conversation-mode reply is marked `FAILED`. A 5xx refusal fails it at once |
| `eddi.email.outbound.retry-backoff` | `1m` | Delay before the first retry; it doubles per attempt, capped at one hour |
| `eddi.email.ledger.sweep-interval` | `30s` | How often each instance claims due retries, removes expired rows and refreshes `eddi_email_ledger_pending`. Claims are conditional updates, so two instances never work the same row at once; a node that dies after the relay accepted a message but before its row was completed leaves it to be sent again when the lease runs out |
| `eddi.email.allowed-hosts` | *(empty — any public host)* | Comma-separated mail servers (IMAP/SMTP) that channel and knowledge-base authors may name: exact host names, or `*.domain` for its subdomains (not the domain itself). Applied on top of the always-on refusal of private, loopback, link-local and metadata addresses, which an entry here does not lift. An entry that is not a host name fails the first mail connection rather than being ignored |
| `eddi.email.tls13-only` | `false` | `true` makes every TLS-protected IMAP and SMTP connection (mail channels and the system mailer) TLS 1.3 only, refusing a server that offers nothing newer than TLS 1.2. Hybrid post-quantum key exchange exists only in TLS 1.3, so a 1.2 session is always classical. It does not apply to system mail sent with `eddi.mail.smtp.tls=none`, which is plaintext when `eddi.mail.smtp.allow-plaintext=true`. Off by default, because some mail servers still stop at 1.2. See [cryptography.md → TLS key exchange](cryptography.md#tls-key-exchange) |
| `eddi.email.dns.servers` | *(unset — the system's resolvers)* | Comma-separated DNS servers for DKIM key and DMARC record lookups: `host`, `host:port` or `[v6]:port`. Point an air-gapped deployment at its own resolver. DNSSEC is not required; a validating resolver adds it. A value that cannot be used makes every lookup fail temporarily, with one ERROR — no mail is then authenticated |
| `eddi.email.dns.timeout` | `5s` | Timeout of one DNS query (one retry). A timeout makes that signature or policy check temporary, never a pass |
| `eddi.email.dns.cache-max-entries` | `10000` | Size of the TXT answer cache shared by all mailboxes |
| `eddi.email.dns.cache-max-ttl` | `1h` | Longest time an answer is cached; shorter record TTLs (and, for a missing name, the zone's SOA minimum) are honoured. A temporary failure is cached for two minutes, so a key server that times out costs one timeout, not one per signature and mail; a deferred mail is retried after five |
| `eddi.email.dkim.max-signature-age` | `7d` | How old a DKIM signature may be, at the delivery instant, for an aligned pass — judged on its `t=`, else on the `Date` if the signature covers it (a signature with neither is not an aligned pass). Anyone holding someone's genuine signed mail can deliver it to the mailbox again; this bounds for how long that runs as its author. `0` disables the bound, leaving replays to the message ledger (`eddi.email.ledger-retention`) |
| `eddi.email.dkim.require-signed-content-headers` | `false` | How an aligned pass treats `Content-Type`, `Content-Transfer-Encoding` and `MIME-Version`. A signer that does not list one of them in `h=` at all (Gmail leaves out `Content-Type`) may leave **a single unsigned instance**: with `false`, a single unsigned `multipart/*` `Content-Type` is accepted only when the signed body begins with exactly `--<its boundary>` (a header swapped for one with an attacker's boundary then fails, since the body is covered by the body hash), `message/*` never, other types unless the signed body begins with a MIME delimiter or, after a preamble, holds a delimiter line followed by a part header (a multipart relabelled as one part), transfer encodings always. Beyond that one exception, an instance the signature does not cover — a second one prepended or added above signed ones — always refuses the pass. **`true` is the hardened setting** for deployments whose senders all sign `Content-Type` (Microsoft 365 does): it also refuses any single unsigned `Content-Type`, whatever its value, and an unsigned non-identity transfer encoding, which stops ordinary Gmail mail from authenticating |
| `eddi.email.max-html-characters` | `2097152` | Characters of a mail's HTML (all its HTML parts together) handed to the HTML parser; the rest is cut and the mail flagged `html_truncated`. The plain-text part, when there is one, is what the agent reads anyway |
| `eddi.email.max-plain-characters` | `1000000` | Characters of a mail's plain text (all its plain-text parts together) that are read; the rest is cut, quoted history included, and the mail flagged `text_truncated`. This is what is read before quoted history is removed; the agent gets at most 100,000 characters of a mail's text |
| `eddi.email.dkim.max-delivery-age` | `7d` | When a transport passes the time the mailbox server accepted a message (IMAP `INTERNALDATE`), DKIM `x=` (expiry) and `t=` (not in the future) are judged at that instant, so a short-lived signature that was valid on delivery still verifies when the mail is processed later. The instant is never taken as later than now nor earlier than now minus this, so a broken or forged value cannot revive an old signature; without one, signatures are judged at the current time |
| `eddi.email.poll.max-messages-per-poll` | `50` | Mails one poll of one mailbox processes at most; the rest wait for the next poll. Mails that are still deferred (a budget, a temporary authentication result) do not count |
| `eddi.email.poll.max-duration` | `2m` | Time one poll may spend before it stops starting new mails. Keep it well below `eddi.schedule.fire-timeout` |
| `eddi.email.inbound.stranded-after` | `30m` | How long a mail's turn may stay submitted without its completion being recorded before the inbound sweep resolves it from the conversation's state (a lost completion, e.g. a node that died). A mail is never run twice |
| `eddi.email.inbound.sweep-interval` | `5m` | How often each instance runs the inbound sweep: stranded turns (in conversation mode also rebuilding a reply a dead node did not send, and resubmitting a mail whose turn never ran), and re-creating a missing poll schedule |
| `eddi.email.smime.max-hold` | `72h` | How long a conversation-mode reply held under `emailControl.smime.sign: "required"` (it cannot be S/MIME-signed) waits before it is given up: the row becomes `FAILED` with reason `smime_unavailable:expired`, the reply is audited and the owners get the notice `smime_hold_expired`. The signature is tried first every hour, so a certificate fixed in time still sends it. Less than `1h` reads as `1h`; a value not at least two hours shorter than `eddi.email.ledger-retention` is lowered to that, with a WARN, and a `eddi.email.ledger-retention` below `3h` is raised to `3h`, so retention never removes a held row unannounced |
| `eddi.email.smime.check-interval` | `24h` | How often each instance checks the S/MIME signing certificate of every email integration that names one (`emailControl.smime.connection`): sets `eddi_email_smime_certificate_days_left` and tells the owners once a day when it expires within 30 days or can no longer sign |
| `eddi.email.reply.sweep-interval` | `30s` | Conversation mode: how often each instance claims due reply retries (`eddi.email.outbound.max-attempts`, `eddi.email.outbound.retry-backoff`). Claims are conditional updates, so two instances never work the same reply at once; a node that dies after the relay accepted a reply but before its row was completed leaves it to be sent again (same Message-ID) when the lease runs out |
| `eddi.email.approval-gate.expiry` | `PT72H` | How long a pause caused by the email approval gate waits before it is rejected automatically (ISO-8601 duration). A value that is not a positive duration falls back to the default |
| `eddi.microsoft.graph.base-url` | `https://graph.microsoft.com/v1.0` | The Microsoft Graph endpoint every Graph call goes to (the email channel's `transport: graph` and the `microsoft365Files` knowledge source). Change it for a national cloud: `https://graph.microsoft.us/v1.0` (US Gov L4), `https://dod-graph.microsoft.us/v1.0` (US Gov L5) or `https://microsoftgraph.chinacloudapi.cn/v1.0` (21Vianet); it must be https. A link Graph returns is followed only on this host under this path |
| `eddi.microsoft.graph.user-agent-company` | `LabsAI` | The company in the decorated `User-Agent: ISV\|<company>\|EDDI/<version>` sent on every Graph call (SharePoint deprioritises undecorated traffic) |
| `eddi.microsoft.graph.max-retries` | `2` | How often one Graph call is retried after a `429` or `503`, each time after the `Retry-After` Graph asked for |
| `eddi.microsoft.graph.max-retry-wait` | `30s` | The longest one Graph call waits out throttling in total; a longer `Retry-After` fails the call at once (the mail poll then backs off; an ingestion run stops as throttled and resumes from its cursor) |
| `eddi.microsoft.graph.max-concurrent-per-key` | `3` | Graph calls for one mailbox or one document library (drive) that run at once on one node (Graph allows 4 per app per mailbox). A call that waits more than 30 s for a slot fails as throttled |
| `eddi.email.dns.max-lookups-per-message` | `10` | Network lookups one message may cause (cache hits are free): one per DKIM signature, at most 5 of which are evaluated, plus up to two for DMARC. Past it, the remaining checks are temporary failures |

### OpenAI-compatible API

Full guide: [open-webui-integration.md](open-webui-integration.md).

| Property | Default | Description |
|---|---|---|
| `eddi.openai-compat.enabled` | `false` | Serve `/v1` |
| `eddi.openai-compat.api-key` | *(empty)* | Shared key clients present. With authorization on, startup is refused in production for a key that is a published example (`sk-eddi-demo`, `sk-eddi-change-me`), shorter than 16 characters or of too few distinct characters; elsewhere such a key is a startup warning. Generate one with `openssl rand -hex 32` |
| `eddi.openai-compat.allow-weak-api-key` | `false` | Opt-out for that refusal: the start then warns instead. For booting a deployment that already runs on such a key so the key can be replaced; remove it afterwards |
| `eddi.openai-compat.http-policy` | `permit` | `permit` accepts the shared key; `authenticated` has Quarkus OIDC validate per-user tokens instead, which, with `authorization.enabled=true`, must carry `eddi-admin`, `eddi-editor` or `eddi-user` (else 403) |
| `eddi.openai-compat.trust-user-headers` | `true` | Believe `X-OpenWebUI-User-Id` as the EDDI userId. Safe only because the caller proved possession of the shared key — **a leaked key therefore permits impersonating any user** |
| `eddi.openai-compat.allow-anonymous` | `false` | Serve requests carrying no user identity |
| `eddi.openai-compat.default-user` | `openai-anonymous` | userId used when anonymous is allowed. An OIDC principal of the same name (ignoring case) is refused with `401` on every endpoint: it is a reserved principal name, like the shipped value |
| `eddi.openai-compat.environment` | `production` | Deployment environment agents are resolved from |
| `eddi.openai-compat.expose-stateless-variants` | `true` | Also list `…-stateless` model ids |
| `eddi.openai-compat.adopt-legacy-header-mappings` | `false` | Let an `openwebui:<id>` caller adopt a chat mapped under the raw header id from before namespacing. Enable only if `/v1` never ran with `http-policy=authenticated` — such a mapping may belong to an OIDC principal. Adopted conversations stay owned by the raw id: address both ids in GDPR export/erasure |
| `eddi.openai-compat.model-cache-seconds` | `30` | How long `/v1/models` is cached |
| `eddi.openai-compat.max-concurrent-requests` | `64` | Concurrency ceiling for the adapter |
| `eddi.openai-compat.request-timeout-seconds` | `120` | Per-request timeout. A stream that runs out of it ends with an OpenAI error event (`code: timeout`) and one `[DONE]` |
| `eddi.openai-compat.chat-key-fallback` | `history` | How a request that names no chat (`X-OpenWebUI-Chat-Id`, `X-EDDI-Chat-Id`, `metadata.chat_id` or `user`) is mapped: `history` keys it by a hash of its first system and first user message, so each client-side chat gets its own conversation; `shared` keeps one conversation per user and agent, as earlier releases did. See [open-webui-integration.md](open-webui-integration.md#session-mapping) |
| `eddi.openai-compat.max-conversation-steps` | `0` (off) | Steps after which an idle mapped conversation is ended and the chat continues in a fresh one, bounding the size of one conversation document. The agent no longer sees the earlier history; the ended conversation stays readable |

### Connections

Full guide: [connections.md](connections.md).

The first four are **runtime settings**: an administrator changes them without a
restart through `PUT /connectionstore/settings` (or the Manager's Connections page).
Setting the property **pins** the value instead — it wins over the stored one, and
the endpoint refuses to change it (409). Unset and unstored, each takes the default
below. See [Enabling connections](connections.md#enabling-connections).

| Property | Default | Description |
|---|---|---|
| `eddi.connections.enabled` | `false` | Master switch for the connection credential model. Runtime setting `enabled` |
| `eddi.connections.public-base-url` | *(none)* | Externally reachable base URL for OAuth redirect URIs. Runtime setting `publicBaseUrl`. A pinned value that is not a bare https origin refuses the boot; without one, per-user account linking answers 400 |
| `eddi.connections.credential-endpoint-allowlist` | *(empty)* | Origins that may receive the **client secret** — a connection's token and authorization endpoints, and only those (RFC 9728 resource-metadata discovery is not implemented). Not where the access token goes: that is each connection's own `baseUrlAllowlist`. Runtime setting `credentialEndpointAllowlist` |
| `eddi.connections.allow-plaintext-remote-origins` | `false` | Whether a connection's `baseUrlAllowlist` may send its credential over plaintext `http://` to a non-loopback host. While `false` such an origin is refused at save time (400), refused per request (`TARGET_NOT_ALLOWED`) and reported at ERROR at boot; `true` accepts it with a WARN. Loopback `http://` is always allowed. Runtime setting `allowPlaintextRemoteOrigins`. **Upgrade note:** existing connections with a remote `http://` origin stop resolving until this is set |
| `eddi.connections.settings.allow-unauthenticated-writes` | `false` | Whether `PUT /connectionstore/settings` accepts a write with no verified identity. Outside dev and test, while `authorization.enabled=false`, such a write is refused (403) unless this is `true` — `@RolesAllowed` is a no-op without OIDC, and an anonymous caller must not be able to approve a credential endpoint. Not a runtime setting |
| `eddi.connections.state-sweep-interval` | `1h` | How often expired OAuth state entries are cleared |
| `eddi.connections.jwt.min-rsa-bits` | `2048` | Shortest RSA key a connection's `oauth.privateKey` may sign JWT assertions with (the `jwt-bearer` grant and `private_key_jwt`). A shorter key is refused when the token is requested (`INVALID_CONFIGURATION`, nothing is sent); the key lives in the vault, so it is judged at use, not at save. `2048` is also the floor a lower value cannot go below. Below 3072 bits a key works, with a WARN once per connection — see [Cryptography](cryptography.md). Not a runtime setting |

> **Upgrade note.** Any of the first four properties that is *set* — even to its
> default, e.g. `EDDI_CONNECTIONS_ENABLED=false` copied from an old example — now
> **pins** that value, and the settings page shows it read-only. Unset it to let
> administrators manage the value at runtime.

---

## Groups, tenancy & variables

| Property | Default | Description |
|---|---|---|
| `eddi.groups.max-depth` | `3` | Nesting limit for groups-of-groups |
| `eddi.groups.cadence.claim-ttl` | `PT24H` | How long a standing-team cadence claim is held |
| `eddi.groups.handoff.max-hops` | `3` | How many team boundaries one piece of work may cross by [cross-team handoff](team-handoff.md) before further handoffs are refused as a loop |
| `eddi.groups.handoff.decline-memory` | `P30D` | How long a declined handoff blocks the same handoff being filed again. An upper limit, not a guarantee: only the 200 most recent decline tombstones are kept per workspace, so older declines can be forgotten sooner |
| `eddi.groups.team-budget.admin-only-edits` | `true` | Changing a group's `teamBudget` needs `eddi-admin`; `false` lets editors change it (and so raise their own cap). See [Team Budgets](team-budgets.md#who-may-change-what) |
| `eddi.groups.team-budget.metering-enabled` | `true` | Charge root-discussion spend to the owning team's monthly budget of groups that configure a `teamBudget` (a group without one is never metered or gated). `false` is one global kill switch: no metering, no in-run ceiling, and no admission refusals for any team. A discussion already running when it is switched keeps its team ceiling until its current leg ends; its next leg (a resume, continuation or follow-up) drops it |
| `eddi.groups.team-budget.retention-months` | `13` | How many months of team budget history are kept |
| `eddi.dynamic-agents.standalone.max-live-per-user` | `20` | How many sub-agents `create_sub_agent` may keep deployed for one user **outside** group discussions, counted across all their conversations. At the cap the tool answers with an error naming `teardown_agent`. Such agents are torn down when the conversation that created them ends or is deleted, unless the model retained them. A non-retained agent whose conversation is stored as ended does not count (a leftover from before this cleanup existed, or one whose teardown failed); a retained one, one whose conversation is gone, and one whose conversation's state cannot be read, do. At the cap, a creation first tears down the user's agents whose conversation is gone and whose own retain flag is `false`, then counts again. `0` or less switches the cap off. Enforced atomically per node; across a cluster it is best-effort: each node reserves locally, so with cap C and N nodes admitting at the same moment, the user can end up with up to C × N live standalone agents, i.e. an overshoot of up to C × (N − 1) above the cap. The coordination between ending a conversation and `retain_agent` / `unretain_agent` is cluster-wide: both take the agent's lease (`subagent.<agentId>`, the cluster's lease store), so a retain cannot succeed while any node is tearing the agent down; a retain that cannot get the lease within a short wait is refused ("try again"), and a teardown that cannot get it skips that agent this time rather than delete it unprotected. With the lease manager degraded (clustering on, NATS unreachable, an unfenced handle) a retain or unretain is refused ("cluster coordination is unavailable, try again") and teardown keeps the agent; teardown also keeps it when the lease is lost before the undeploy or the delete, or when the agent was retained or changed while it was being undeployed. The remaining window: the agent store has no conditional (version-checked) permanent delete, so a delete call that outlasts the lease's safety margin (the gap of two heartbeats between the lease's local validity and its server-side expiry) could overlap a retain on another node. See [Group Conversations](group-conversations.md#sub-agents-outside-a-group-discussion) |
| `eddi.dynamic-agents.pending-delete.sweep-interval` | `5m` | How often each node finishes the permanent deletes of sub-agents that their teardown could not finish. Before any such delete starts, the automatic teardown, `teardown_agent(delete=true)` and a discussion's ephemeral cleanup record an *intent* — a pending-delete marker (`subagentpendingdeletes` on MongoDB, `subagent_pending_deletes` on PostgreSQL, ids only) — and delete nothing if it cannot be written (`eddi_subagents_pending_delete_total{outcome="intent_failed"}`). A teardown that finishes clears it or rewrites it to name what was left (the version history, the deployment records); one that fails, crashes or cannot update the marker leaves it to the sweep. The sweep retries each marker holding the agent's cluster guard (held elsewhere: `outcome="deferred"`, retried later) and removes it only once every leftover is gone. An intent first comes due ten minutes after it was written; a node's claim on a marker lasts ten minutes and is not renewed, and a pass starts no retry after five. When the agent's configuration survived, the sweep puts back the deployment records the automatic teardown marked undeployed — each only while it still carries that teardown's write token, so a deploy or undeploy decided since stands — and drops the marker (`outcome="survived"`); `teardown_agent` and the ephemeral cleanup undeploy on purpose and name nothing to put back. See [Group Conversations](group-conversations.md#sub-agents-outside-a-group-discussion) |
| `eddi.dynamic-agents.pending-delete.max-per-sweep` | `50` | How many pending-delete markers one node retries per sweep (at least 1); the rest wait for the next sweep |
| `eddi.dynamic-agents.pending-delete.max-attempts` | `10` | Failed retries after which a pending-delete marker is no longer retried: it stays, marked exhausted, the log names the agent at ERROR and `eddi_subagents_pending_delete_total{outcome="exhausted"}` counts it, for an administrator to remove what is left by hand (for an intent whose outcome was never confirmed, first check whether the agent's configuration survived; if it did, nothing is left to remove — redeploy the agent only if it should serve, since `teardown_agent` and a discussion's ephemeral cleanup undeploy it on purpose). Retries wait 1, 2, 4 … minutes, at most 6 hours. `0` or less retries without limit |
| `eddi.org.mode` | `single` | Organizations. `single` is one org, `default`, and is today's behaviour. `multi` (several orgs on one cluster, designed in `planning/multi-tenancy-plan.md`) is not available in this release, and startup refuses it |
| `eddi.org.resolver` | `single` | How a request's org is derived. Only `single` (always `default`) exists in this release; any other value refuses startup |
| `eddi.org.layout-guard.wait` | `PT60S` | At startup EDDI reads the data-layout record before anything else and refuses to start on a layout it does not support. When the record cannot be read (the database is unreachable or refuses the read), it retries for this long, then **refuses to start**, where earlier releases started anyway. A record this release cannot interpret is refused at once. Raise it if your database routinely becomes reachable after EDDI does |
| `eddi.tenant.default-id` | `default` | Tenant assigned when a request names none. In single mode it is also the org's quota key, so counters are not re-keyed |
| `eddi.tenant.quota.enabled` | `false` | Per-tenant quota enforcement |
| `eddi.tenant.quota.max-conversations-per-day` | `-1` | `-1` = unlimited |
| `eddi.tenant.quota.max-agents-per-tenant` | `-1` | `-1` = unlimited |
| `eddi.tenant.quota.max-api-calls-per-minute` | `-1` | `-1` = unlimited |
| `eddi.tenant.quota.cost-reservation.enabled` | `false` | Hard ceiling: hold a call's maximum cost against the monthly budget before the call and refuse it when it does not fit — see [Tenant Quotas](tenant-quotas.md#hard-ceiling-cost-reservation-opt-in) |
| `eddi.tenant.quota.cost-reservation.ttl` | `PT10M` | How long a hold that was never released (node died mid-turn) may pin the budget |
| `eddi.tenant.quota.cost-reservation.default-max-output-tokens` | `4096` | Output-token cap assumed when sizing a hold for a model that sets none |
| `eddi.tenant.quota.max-monthly-cost-usd` | `-1` | `-1` = unlimited. Priced LLM and tool spend per UTC month; once reached, LLM tasks serve their fallback answer and tool calls are refused. Unpriced models meter $0 — see [Tenant Quotas](tenant-quotas.md#the-monthly-cost-budget) |
| `eddi.variables.cache-ttl-minutes` | `2` | [Global variable](global-variables.md) cache lifetime |
| `eddi.deployment.env` | `development` *(when unset)* | Value matched by the `deploymentContext` behavior-rule condition, letting one agent behave differently per environment |

---

## White-labeling

The brand is normally edited at runtime (`/administration/branding`, `eddi-admin`) and stored in the database. These properties **seed** every field the stored brand leaves unset; with `eddi.branding.locked=true` they are the whole brand and nothing can be edited at runtime. Every value passes the same validation as a REST write, and an invalid one fails startup naming the property. See [White-Labeling](white-labeling.md).

| Property | Default | Description |
|---|---|---|
| `eddi.branding.locked` | `false` | Properties are authoritative: the stored brand is ignored and every branding write answers 409. For installs that keep their brand in Git |
| `eddi.branding.product-name` | *(unset: `EDDI`)* | The product name the UIs show. At most 40 characters; no `<`, `>` or control characters |
| `eddi.branding.short-name` | *(unset: the product name)* | For tight spaces. At most 12 characters |
| `eddi.branding.tagline` | *(unset)* | One line for link previews and the welcome page. At most 120 characters |
| `eddi.branding.color.primary` | *(unset: EDDI amber)* | Primary colour: `#rgb`, `#rrggbb`, or `rgb()`/`hsl()`/`oklch()` with plain numbers |
| `eddi.branding.color.primary-foreground` | *(unset)* | Text on the primary colour. Below 4.5:1 contrast logs a WARN |
| `eddi.branding.color.dark-primary` | *(unset: the primary)* | Primary colour in dark mode |
| `eddi.branding.color.dark-primary-foreground` | *(unset: the foreground)* | Text on it in dark mode |
| `eddi.branding.color.chat-accent` | *(unset: the primary)* | The Chat UI's accent |
| `eddi.branding.powered-by` | *(unset: `true`)* | Show "Powered by EDDI" |
| `eddi.branding.show-update-check` | *(unset: `false`)* | Keep the Manager's update check UI while branded |
| `eddi.update-check.enabled` | `true` (env `EDDI_UPDATE_CHECK_ENABLED`) | The daily "is a newer EDDI out?" check against `api.github.com`, with a notification for administrators. `false` stops it entirely, the first check after the first boot included, and locks the Manager's switch off. See [Docker → Update check](docker.md#update-check) |
| `eddi.update-check.interval` | `24h` | How often the update check runs |
| `eddi.update-check.initial-delay` | `1m` | Delay after boot before the first update check |
| `eddi.update-check.url` | GitHub `labsai/EDDI` `releases/latest` API | Release lookup endpoint; change only for a mirror or a test |
| `eddi.branding.assets-dir` | *(unset)* | Directory of brand images under fixed names (`logo.svg\|png\|webp`, `logo-dark.*`, `icon.*`, `favicon.ico\|png\|svg`, `og-image.*`), each checked like an upload. A missing directory or a refused file fails startup |

The Helm chart sets each of these from its `eddi.branding.*` values, and mounts a ConfigMap of images as `assets-dir` ([White-Labeling → Helm](white-labeling.md#helm)). The MCP server's `serverInfo` follows the product name unless `quarkus.mcp.server.server-info.name` is set.

---

## Logging & documentation surfaces

| Property | Default | Description |
|---|---|---|
| `eddi.logs.buffer-size` | `10000` | In-memory ring buffer backing `/administration/logs` |
| `eddi.logs.db-enabled` | `true` | Also persist logs to the database |
| `eddi.logs.db-flush-interval-seconds` | `5` | Persistence batch cadence |
| `eddi.logs.db-persist-min-level` | `WARN` | Minimum level persisted. Lowering this to `DEBUG` in production will fill the database quickly |
| `eddi.logs.exception-max-frames` | `10` | Stack frames kept per throwable in a log entry's `exception` field (ring buffer, SSE stream and database history). The type, message and `Caused by:` chain are always kept, within an 8 KB total; `0` keeps no frames. Redacted like the message |
| `eddi.logs.db-retention-days` | `-1` | Delete persisted log entries older than this many days. `-1` (or `0`) keeps them until deleted by hand. Persisted entries carry the user id (pseudonymized on GDPR erasure) and the message text, so set this wherever a data-retention policy applies. Applies to entries already stored even after `eddi.logs.db-enabled=false` |
| `eddi.logs.db-retention-interval` | `24h` | How often the retention sweep runs |
| `eddi.logs.db-retention-initial-delay` | `4m` | Delay before the first sweep after startup |
| `eddi.docs.enabled` | `true` | Serve EDDI's own docs at `/administration/docs`, as MCP resources (`eddi://docs/*`) and as the `list_docs`/`read_docs` MCP tools. One switch covers all three. The content is the public repository documentation, so this is an exposure policy, not a secrecy control |
| `eddi.docs.path` | `docs` | Directory the above is served from |

---

## Metrics & tracing

`eddi.metrics.http-policy` (who may read `/q/metrics`) is under [Security & authentication](#security--authentication). The rest of the telemetry configuration is Quarkus' own; these are the settings EDDI ships or that an operator usually changes. The alert rules and dashboards that read the metrics are described in [monitoring-guide.md](monitoring/monitoring-guide.md).

| Property | Default | Description |
|---|---|---|
| `quarkus.otel.sdk.disabled` | `true` | Tracing is off until a collector exists. Set `false` (env `QUARKUS_OTEL_SDK_DISABLED=false`) together with the endpoint below; `docker-compose.monitoring.yml` and the Helm chart's `tracing.otlpEndpoint` value (under `eddi:`) do both |
| `quarkus.otel.exporter.otlp.endpoint` | `http://localhost:4317` | OTLP endpoint spans are exported to |
| `quarkus.otel.exporter.otlp.protocol` | `grpc` | Set explicitly: Quarkus 4's own default is `http/protobuf` on port 4318. For an HTTP-only collector set `http/protobuf` together with its 4318 endpoint |
| `quarkus.otel.traces.sampler` | `parentbased_traceidratio` | Build-time. A ratio sampler, so that the ratio below can be changed without a rebuild; an incoming `traceparent`'s decision is honoured |
| `quarkus.otel.traces.sampler.arg` | `1.0` | Share of traces kept (Quarkus 4's own default is `0.1`). Env `QUARKUS_OTEL_TRACES_SAMPLER_ARG`, e.g. `0.1` to keep 10% |
| `quarkus.otel.metrics.enabled` / `quarkus.otel.logs.enabled` | `false` | Build-time. Quarkus 4 turns both on by default; EDDI's metrics go to Prometheus through Micrometer, and logs exported over OTLP would ship every log line to the trace collector |
| `eddi.tracing.propagate-outbound` | `true` | Adds the W3C `traceparent`/`tracestate` of the current span (a tool call's `execute_tool` span) to EDDI's outbound calls — httpcalls, everything on the `OutboundHttp` facade (built-in tools, A2A, the RAG crawler, OAuth, Slack, …) and MCP (header and `params._meta`) — so downstream services join the trace. Never sends `baggage`, never overwrites an author-configured header, drops the headers on cross-origin redirects. Inert while `quarkus.otel.sdk.disabled=true`. Set `false` to keep EDDI's own spans without revealing trace ids. See [trace propagation](monitoring/monitoring-guide.md#trace-propagation-to-the-services-eddi-calls) |
| `quarkus.micrometer.binder.http-server.max-uri-tags` | see `application.properties` | Distinct `uri` tag values `http_server_requests_seconds_*` may carry; requests past the cap are not measured. `http.server.requests` publishes no histogram buckets on purpose — buckets would multiply every one of these series — so the dashboards chart HTTP latency as mean and peak |
| `quarkus.datasource.metrics.enabled` | `true` | Build-time. Publishes the Agroal pool meters (`agroal_*`) for the PostgreSQL datastore; on the MongoDB datastore the datasource is inactive and nothing is registered. MongoDB pool meters (`mongodb_driver_pool_*`) come from a listener on EDDI's own client and need no setting |
| `quarkus.thread-pool.max-threads` | `max(8 × CPUs, 200)` | Size of the worker pool conversation turns run on, reported as `eddi_runtime_executor_max_threads`. Raise it when `eddi_runtime_executor_queued` stays above zero (alert `EddiExecutorSaturated`) |

---

## Other keys EDDI reads

Outside the `eddi.*` namespace, EDDI reads a few keys of its own from `application.properties`:

| Property | Default | Meaning |
|----------|---------|---------|
| `httpClient.maxConnectionPerRoute` | `200` | Legacy HTTP client: connections per route |
| `httpClient.connectTimeoutInMillis` | `10000` | Legacy HTTP client: connect timeout |
| `httpClient.idleTimeoutInMillis` | `60000` | Legacy HTTP client: idle connection timeout |
| `httpClient.maxRedirects` | `5` | Legacy HTTP client: redirects followed |

Standard Quarkus keys (for example `quarkus.http.ssl.certificate.*` for TLS on the HTTPS port, `quarkus.http.non-application-root-path`, `quarkus.oidc.*`) are documented by Quarkus and are not repeated here.

## Migration

These run once against an existing database and then stay off.

| Property | Default | Description |
|---|---|---|
| `eddi.migration.v6-rename.retention-confirmed` | `false` | Confirms that 6.x's ended-conversation retention (`eddi.conversations.deleteEndedConversationsOnceOlderThanDays`) may delete on a database that came from EDDI 5. EDDI 5 kept ended conversations for ever, so until this is `true` the sweep deletes nothing on such a database and logs daily how much it would delete. That applies once the rename migration has run (recorded in `migrationlog`, so on every later boot and replica), while it is pending, and while the v5 collections still hold documents. Set the retention to `-1` instead to keep them. A PostgreSQL deployment is never held: EDDI 5 ran on MongoDB only |
| `eddi.migration.v6-rename.enabled` | `false` | Rewrite v5 resource URIs to v6 spellings, and rename the v5 collections (`bots` → `agents`, …). While this is on and has not completed, the ten-second deployment sweep is **parked**: before the rename the agent configs are still under their v5 names, so the sweep would read every deployed agent as deleted and retire its deployment row. Nothing is deployed or reconciled until the migration records completion, so a run that keeps failing shows as agents that never come back — read the migration's own ERROR line for why |
| `eddi.migration.v6-qute.enabled` | `false` | Convert Thymeleaf templates to Qute. A document whose template cannot be converted is left unchanged and logged at ERROR with its collection, id and field the first time it is found; later starts list the documents already reported in one WARN (the list is kept in `migrationlog` as `v6-qute-migration-unconvertible`). The migration is then *not* recorded as complete — so it runs again on the next start, converting any document fixed meanwhile, until none is left |
| `eddi.migration.backupBeforeWrite` | `true` | Before the legacy-format migration (`MigrationManager`: v5-era property, httpcalls and output formats) rewrites a document, copy it into `<collection>[.history].premigrationbackup`. It covers **only** that step: the v6 rename and Qute migrations rewrite in place with no backup of their own, so take a `mongodump` first. See [Upgrading from 5.x](upgrading-from-5x.md) |
| `eddi.migration.skipConversationMemories` | `false` | Skip conversation memories, which are the bulk of the data and rarely need rewriting |
| `eddi.migration.properties.skip-keys` | `userInfo` | Top-level keys of the EDDI 5 `properties` collection that are **not** copied into long-term memory (`usermemories`) on the first 6.x boot. `userInfo` was the caller's per-request identity in 5.x — a platform bearer token beside names and ids — not a memory. Independently of this list, any key whose value holds a credential by the export scrubber's rules is skipped too. Skipped keys are logged by name and count and stay in `properties_migrated_v6` |

---

## See also

- [Metrics & Monitoring](metrics.md) — what to watch once these are set
- [Security](security.md) — the reasoning behind the security defaults
- [Kubernetes](kubernetes.md) — how these map onto Helm values and ConfigMaps
- [`.env.example`](../.env.example) — the Docker Compose subset, ready to copy
- `src/main/resources/application.properties` — the shipped defaults, with inline commentary
