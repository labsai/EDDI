# Upgrading from EDDI 6.5

This guide is for an existing **EDDI 6.5.x deployment** moving to 6.6, 6.7 or 6.8, and for a 6.6 or
6.7 deployment moving on. Everything up to [Changes in 6.7](#changes-in-67) applies from 6.6 on; that
section adds what 6.7 changes on top, and [Changes after 6.7.0](#changes-after-670) what changed after
6.7.0, for 6.8. The behaviour changes of the 6.7.1 patch release are listed in
[its release notes](https://github.com/labsai/EDDI/releases/tag/6.7.1). It collects the changes that a working 6.5 client notices. It is written as the changes land, so
read it again before you upgrade. For an older deployment, start with
[Upgrading from 6.4](upgrading-from-6.4.md).

---

## Authorization defaults

These apply only with authorization on (`QUARKUS_OIDC_TENANT_ENABLED=true`). A 6.5 client that
held a token but no EDDI role, or that relied on an endpoint being open to any token, now gets
refused:

- **Metrics.** `/q/metrics` now needs the `eddi-admin` or `eddi-metrics` realm role
  (`eddi.metrics.roles-allowed`); in 6.5 any token was enough, so a scrape whose service account
  holds neither now gets **403**. Create an `eddi-metrics` realm role and give it to the
  scraper's service account ([Monitoring](monitoring/monitoring-guide.md)). As a stopgap,
  `EDDI_METRICS_HTTP_POLICY=authenticated` restores the 6.5 behaviour.
- **API docs.** `/openapi` and the Swagger UI need an EDDI role.
- **`/v1` (OpenAI-compatible API).** In `authenticated` mode it needs `eddi-admin`, `eddi-editor`
  or `eddi-user`.
- **Other role-gated endpoints.** `/a2a/agents` and the per-conversation `/conversationstore`
  operations need an EDDI role.
- **Descriptor listing.** A `type` that is not a configuration type now gets **400**.
- **Triggers.** Changing a trigger needs EDIT access; a `PUT` whose body names a different intent
  than the path gets **400**.
- **Conversations without an owner** are readable by administrators only.
- **Custom JAX-RS resources** deployed as extensions must carry a security annotation
  (`@RolesAllowed`, `@PermitAll`, …). Unannotated endpoints are now denied
  (`quarkus.security.jaxrs.deny-unannotated-endpoints=true`).
- **`${caller:token}` needs an administrator to save it.** Creating, updating, patching,
  duplicating or importing an httpcalls, mcpcalls or LLM configuration that contains
  `${caller:token}` now needs `eddi-admin` (`eddi.caller-identity.author-roles`); an editor gets
  **403**. Stored configs keep working. See
  [Who may write `${caller:token}`](httpcalls.md#who-may-write-callertoken).

---

## Outbound HTTP calls

- **A templated host is refused while SSRF protection is off.** An httpCall whose scheme, host or
  port contains a template expression (`https://{properties.apiHost}`) now fails to deploy unless
  `eddi.security.ssrf-protection.enabled=true`. Write the host literally or as a `${vars:…}`
  reference, or turn protection on and list the internal hosts you need in
  `eddi.security.ssrf-protection.allowed-hosts`. Production also logs a `[SECURITY]` WARN at
  startup while protection is off. See
  [SSRF protection](security.md#ssrf-protection--urlvalidationutils).

---

## MCP server

### MCP role tiers

Up to 6.5 the MCP tools checked one role each, and those roles disagreed with REST: an editor
could provision agents over MCP that REST setup refuses it, could not deploy although REST lets
it, and a viewer could read agent configurations that REST refuses it. An account without
`eddi-viewer` was refused all 27 tools gated on it (`list_agents` and the conversation tools
among them), whatever else it held. Each tool now belongs to one
tier that lists every role it admits ([Role Mapping](mcp-server.md#role-mapping)).

What an existing MCP client loses, by role:

| Account holds only | Tools it can no longer call | Why |
| --- | --- | --- |
| `eddi-viewer` | `list_agents`, `list_agent_configs`, `get_agent`, `list_team_backlog`, `list_group_templates` | Configuration reads; REST refuses them to a viewer. Use `discover_agents` to find an agent |
| `eddi-editor` | `setup_agent`, `create_api_agent` | REST agent setup is admin-only: provisioning writes API keys into the vault |

What it gains:

- `eddi-admin` and `eddi-editor` no longer need `eddi-viewer` for the conversation, group
  discussion and memory-read tools. Exceptions: `read_audit_trail` and conversation-scoped
  `read_agent_logs` admit `eddi-admin` and `eddi-viewer` only (the REST audit and log endpoints
  are admin-only), so an editor that uses them keeps `eddi-viewer`.
- `eddi-editor` can deploy, undeploy and author agents, resources, triggers and channels, as
  over REST. `eddi-admin` can configure groups, which was editor-only.
- `eddi-user` can converse, run group discussions and read its own memories, as over REST.

**What to do:** nothing for a client whose account holds `eddi-admin`. Grant `eddi-admin` to an
editor account that provisions agents through `setup_agent`/`create_api_agent`, and
`eddi-editor` to a viewer account that reads agent configurations.

### Tool failures are `isError: true`

A refused or failed tool call used to come back as an ordinary result whose text was
`{"error": "..."}`, and a missing role came back as a JSON-RPC internal error naming
`io.quarkus.security.ForbiddenException`. Both are now a tool result with `isError: true`
carrying the same JSON body — a missing role with `errorCode: FORBIDDEN`. A client or model that
looked for the word `error` in a successful result keeps working; one that treated a JSON-RPC
error as "not permitted" should read `isError` and `errorCode` instead. See
[Argument contract](mcp-server.md#argument-contract).

### Optional arguments are optional

`tools/list` used to mark every argument required in 75 of the 84 tools, so a client that
omitted an "optional" argument was refused. Optional arguments are now optional and literal
defaults are published as the schema `default`. Clients that sent every argument keep working.
Two defaults changed meaning: `get_agent`, `read_workflow`, `read_resource` and
`list_agent_resources` without a `version` read the **latest** version (they read version 1),
and `create_group` with an unknown `style` is refused instead of becoming `ROUND_TABLE`.

---

## MongoDB least-privilege user

EDDI no longer connects to the bundled MongoDB as its root user. It connects as `eddi_app`, a
user defined in the `eddi` database with `readWrite` and `dbAdmin` there and no role on any other
database (`dbAdmin` because EDDI uses `collMod` to un-hide an index, which `readWrite` alone does
not allow). The root credentials stay with MongoDB and with one helper that creates the user:

- **Docker Compose** (`docker-compose.yml`, `docker-compose.openwebui.yml`,
  `docker-compose.cluster.yml`): a one-shot `mongodb-app-user` service runs before `eddi` on
  every `up`, creates the user or resets its password, and exits.
- **Helm and `k8s/overlays/mongodb`**: an `ensure-mongodb-user` init container in the EDDI pod
  does the same before every start.

A script in `/docker-entrypoint-initdb.d` would run only when MongoDB initialises an **empty**
volume, so an existing deployment would have been left connecting as a user that does not
exist. Because the helper runs every time, **an existing volume needs no manual step** for
Compose or Helm: pull, `up` (or `helm upgrade`), and the user is created against the data you
already have.

What to check:

- **Compose:** `MONGO_APP_PASSWORD` (and `MONGO_APP_USERNAME`, default `eddi_app`) are new. Left
  unset, the password falls back to `MONGO_INITDB_ROOT_PASSWORD`, so an existing `.env` keeps
  working. Set a distinct one, or EDDI's credential is still the root password under another
  name. It goes into `MONGODB_CONNECTIONSTRING` unencoded, so use URL-safe characters
  (`openssl rand -hex 24`). Changing it later is a rotation: the next `up` applies it.
- **Compose healthcheck:** `ping` needs no authentication, so the `mongodb` healthcheck no longer
  carries the root credentials.
- **Helm:** `mongodb.appUsername` (default `eddi_app`) and `mongodb.appPassword` are new. Left
  empty, the password is derived from `mongodb.rootPassword` with SHA-256: stable across renders,
  but not the root password itself. With `mongodb.existingSecret` nothing changes: your
  `eddi.existingSecret` still carries EDDI's connection string, and choosing its user is up to
  you.
- **Kustomize `overlays/mongodb`:** the `mongodb-secrets` Secret you created by hand has no
  `MONGO_APP_*` keys. The init container then does nothing and EDDI keeps connecting as root.
  Add the keys and the new connection string in one patch, then restart EDDI:

  ```bash
  apppw=$(openssl rand -hex 24)
  kubectl patch secret mongodb-secrets -n eddi --type merge -p "{\"stringData\": {
    \"MONGO_APP_USERNAME\": \"eddi_app\", \"MONGO_APP_PASSWORD\": \"$apppw\",
    \"mongodb-secrets.properties\": \"mongodb.connectionString=mongodb://eddi_app:$apppw@mongodb:27017/eddi?authSource=eddi&retryWrites=true&w=majority&connectTimeoutMS=10000&socketTimeoutMS=30000\"}}"
  kubectl rollout restart deployment/eddi -n eddi
  ```

- **Your own MongoDB** (an external connection string): nothing changes automatically. If EDDI
  connects as a root or `readWriteAnyDatabase` user, create one like the above and switch to it:

  ```javascript
  db.getSiblingDB("eddi").createUser({ user: "eddi_app", pwd: passwordPrompt(),
    roles: [{ role: "readWrite", db: "eddi" }, { role: "dbAdmin", db: "eddi" }] })
  ```

  and connect with `authSource=eddi`. If you changed `mongodb.database`, use that name instead
  of `eddi` throughout.

## NATS: cluster mode replaces the build-profile coordinator

Only for a 6.5 deployment that ran `eddi.messaging.type=nats` on an image built with the `nats`
Quarkus build profile (the 6.5 NATS coordinator existed only in such a build). 6.6 removes that
coordinator; the published image selects cluster mode at runtime. The old
`eddi.nats.stream-name`, `eddi.nats.max-retries`, `eddi.nats.ack-wait-seconds` and
`eddi.nats.stream-max-*` settings no longer do anything (a WARN names each one that is still set),
and the `EDDI_CONVERSATIONS` stream is unused. See
[Upgrading from the build-profile NATS coordinator](clustering.md#upgrading-from-the-build-profile-nats-coordinator).

## Newly reserved names

- **`CONTINUE_CONVERSATION` is a reserved action** ([self-continuation](long-jobs.md)). A behaviour
  rule that already emits an action with this exact name keeps working unless the agent also sets the
  new `maxContinuations`; until then the action is ignored with a WARN and
  `eddi_continuation_refused_total{reason="disabled"}` counts it. Rename such actions anyway.
- **`selfContinuation` is an engine-reserved context key.** Like `groupId`, it is dropped from client
  context, and so is any key that starts with it (`selfContinuationStep`, for example). Rename a client
  key with that name.
- **`POST /agents/{conversationId}/cancel`** on a conversation that is neither paused nor running
  answers `200` instead of `409` when it has a pending self-continuation — the cancel withdrew it.

## Keycloak admin password off loopback

`docker-compose.auth.yml` now refuses to start Keycloak when `KEYCLOAK_BIND` is not a loopback
address and `KC_BOOTSTRAP_ADMIN_PASSWORD` is unset or `admin`. Its one-shot `keycloak-guard`
service exits 1 with the fix in its message. Installs made by `install.sh` / `install.ps1
--with-auth` or the GCP provisioner already have a generated password in `.env` and are
unaffected. If your Keycloak volume predates that and you changed the console password by hand,
put that password in `.env` as `KC_BOOTSTRAP_ADMIN_PASSWORD`: Keycloak reads it only on first
boot, and the guard only needs to see that it is not the default.

A volume that still has the original `admin`/`admin` login is fixed on the next `up`: the one-shot
`keycloak-admin-rotate` service logs in with `admin` once Keycloak is healthy and, if that works,
sets the account to the configured `KC_BOOTSTRAP_ADMIN_PASSWORD` before EDDI starts.

**If your Keycloak is published off loopback (`KEYCLOAK_BIND` set) on a volume from before this
release, start it once on loopback first.** `keycloak-guard` cannot know what an existing volume's
admin password is, so it refuses a wider bind until `keycloak-admin-rotate` has checked the login
and left a marker (`.eddi-admin-verified`) in the volume. One `up` with `KEYCLOAK_BIND=127.0.0.1`
does that; after it, set `KEYCLOAK_BIND` back. A fresh volume is created with your password and
needs nothing.

---

## Changes in 6.7

6.7 is mostly hardening and opt-in features. Stored agent, group and workflow configs keep working:
every new field is optional and absent on existing documents. What an existing deployment notices:

### Defaults that changed

- **A new-release check is on by default.** The backend asks `api.github.com` once a day (through the
  SSRF-safe `OutboundHttp`) whether a newer EDDI exists and raises one admin notification per
  release. Set `eddi.update-check.enabled=false` (or its environment-variable form) to turn it off before
  first boot; that also locks the switch in the Manager. The old browser-only `localStorage` flag is
  ignored. In an air-gapped deployment, disable it so the daily call does not fail.
- **Cost figures rise for some workloads.** Usage is normalised the way each provider bills it, so
  `inputTokens` and spend now include Anthropic/Bedrock prompt-cache reads and writes and Gemini
  thinking tokens. Dashboards and cost ceilings that were tuned on the old, understated numbers may
  trigger sooner. `eddi.llm.pricing.provider-normalization=false` restores the old counting. Prices
  now come from a managed model-price catalog (`/administration/model-prices`); the default
  `unpricedPolicy` is `ALLOW`, so nothing is refused until you opt in.
- **Team budgets are admin-edit only.** `eddi.groups.team-budget.admin-only-edits=true`: editors can
  no longer change a group's `teamBudget`. Set it to `false` to restore editor edits. New root
  discussions, follow-ups and continuations are refused with `409` when the team or tenant is spent
  or its budget cannot be read (fail closed), and scheduled cadence fires are skipped.
- **`HumanInputRequest.content` is optional on the DTO** (REST) and gains `choice`; MCP
  `submit_group_human_input` gains `choice`. A missing `content` is still a `400` for every pause
  kind except a tie-break.
- **The cascade judge sees the request.** With `modelCascade.strategy: judge_model`, the judge now
  receives the last 8,000 characters of the user message along with the answer, so its scores (and
  thus escalation rates) can shift.
- **Imports and syncs are counted.** A node runs at most four agent imports, import previews and
  syncs at once (`eddi.backup.max-concurrent-operations`); one more gets `429` with `Retry-After`.
  One sync reads at most 256 MiB from its source in all, less on a heap under 8 GiB — one
  thirty-second of the maximum heap, 64 MiB at 2 GiB (`eddi.backup.sync.max-total-response-bytes`;
  set it to keep a fixed budget) — and for at most ten minutes (`eddi.backup.sync.max-duration`).
- **The tool-result cache is bounded by size.** It holds at most 64 Mi characters
  (`eddi.tools.cache.max-total-chars`), and a result over 262,144 characters
  (`eddi.tools.cache.max-entry-chars`) is not cached, so such a call runs again instead of being
  answered from the cache.
- **The retrieved-context envelope carries an id.** Its header and closing line read
  `[retrieved context <id> — …]` and `[end of retrieved context <id>]`, with a fresh random id per
  block. Only the model sees it; anything that matched the old fixed closing line in a captured
  prompt must match the prefix instead.

### Several controls fail closed

The review sweep tightened many paths; callers that relied on the loose behaviour see an error
rather than a silent success. Examples: ingestion refuses a source whose ownership it cannot verify;
a resumed conversation re-checks USE access; Slack approval cards need a known pause; every bot-token
reference is checked against `allowedHosts`; scheme-relative and parser references in configs and
exports are vetted; a caller without access to a group gets `403` (not `500`) from the workspace
endpoints; the GDPR stop sequence now waits for the member count it read itself. Check your
automation and Slack/e-mail integrations after upgrading and read the per-area changelog entries for
the exact behaviour.

### Cluster deployments (NATS)

Applies only if you run more than one node.

- **Readiness is loud.** A node that never connected to NATS, or hit an unrecoverable
  authentication or TLS error, now reports not-ready (`eddi.cluster.readiness.require-first-connect`
  and `.fail-on-misconfiguration`, both default `true`). A wrong credential therefore takes every
  node with it out of rotation instead of running silently unfenced. Both switches can be turned
  off.
- **`tls://` and `wss://` servers are host-name verified** against the configured host names;
  `opentls://` fails boot. Boot also refuses non-positive durations, two auth methods at once and a
  malformed inbox prefix.
- **Signing is opt-in.** Set `eddi.cluster.signing.key` to sign every RPC, reply and event
  (`Eddi-Sig`, HMAC-SHA256); `eddi.cluster.signing.required=true` refuses unsigned messages and
  refuses to start without a key. Without a key only a WARN is logged. During a rolling upgrade
  keep `required=false` until every node carries the key. With a key, a node never forgets a nonce
  before its message expires; one that already remembers `eddi.cluster.signing.max-remembered-nonces`
  (500,000 unless the event retention is longer than an hour) refuses further signed messages instead (`reason="nonce_capacity"`).
- **Webhook de-duplication fails closed** (`503`) while NATS is unreachable, under
  `eddi.cluster.degraded.nonces=reject` (the default).
- **Duplicate node ids are detected.** A twin stops announcing, and the new `cluster-node-identity`
  readiness check goes DOWN.
- **New NATS objects.** A `<prefix>_DEPLOYMENTS` KV bucket; `<prefix>_ARCHIVES` is capped
  (`eddi.cluster.archives.max-bytes`, 1 GiB). Account isolation and a custom inbox prefix are opt-in
  because switching an existing release would strand its dead letters and archives.
- **Helm and Kustomize.** The chart is `2.14.0` or later. The Kustomize `nats` component now needs a
  `nats-auth` Secret that you create before applying; `nats.antiAffinity: required` needs at least
  three nodes; a `preStop` sleep and a short readiness grace are added for SIGTERM. The chart exposes
  `eddi.cluster.degradedTurns`; `reject` is recommended for production, though the code default is
  still `local`.
- **Rolling upgrades.** Group conversation schema goes to version 5; a pod that predates it refuses
  to resume a document that holds a human tie-break pause. Finish the rollout before enabling
  `HUMAN_DECIDES`. `SharedTaskList` gains `reviewerEdits`: confirm older pods tolerate the unknown
  field before enabling `allowResultEdits` on a mixed-version cluster. New collections and tables
  (settings, model prices, team budgets, approval analytics) are created on first use and ignored
  by older nodes.
- **Rolling upgrades — the later 6.7 features.** Everything below is created on first use or is an
  optional field, and nothing writes it until you configure it, so a mixed-version cluster is safe
  as long as you finish the rollout before switching the feature on. A backlog task's `bet` is an
  optional field of `TaskItem`, and `lessonConfig` is an optional field of a group: stored documents are
  read leniently, so an older pod ignores them, but an older pod that saves the same document
  silently drops the field. Do not set either until every pod is upgraded.
  New collections and tables (`group_outcomes`, `group_lesson_history`, `conversation_ratings`,
  `alert_rules`, `alert_events`, `alert_windows`, and the email channel's `email_mailbox_state`,
  `email_mailbox_notices`, `email_message_ledger` and `email_suppressions`) are created on first use
  and ignored by older nodes. `ratingConfig` is an optional agent field. The tenant cost reservation
  and `toolQuotas` `"window": "RUN"` store nothing new beyond their own counters.
- **Alerts run their maintenance schedule by default.** `eddi.alerts.enabled` defaults to `true`, which
  creates one background maintenance schedule (retries and digests) at startup; with no alert rules
  nothing is delivered. Set it to `false` to create nothing. **On a mixed-version cluster set it to
  `false` until every pod runs 6.7:** a 6.5 or 6.6 scheduler does not recognise the `alertType` marker
  on that schedule, so it may claim the row and treat it as an ordinary conversation fire, which has no
  agent target and can fail, retry or dead-letter. Enable it once the rollout is complete.
  **Setting it to `false` afterwards does not remove a schedule a 6.7 pod already created** (it only stops
  creating one), and the REST API and the schedule MCP tool refuse to delete or disable it (`409
  SYSTEM_SCHEDULE`). Before you roll back to 6.6 or run mixed versions, stop the 6.7 pods, then delete the row
  directly in the datastore. It is the schedule named `alerts-maintenance` whose `metadata.alertType` is
  `alert_maintenance`; a same-named row without that marker is an ordinary schedule, so match on the marker:
  - MongoDB, collection `eddi_schedules`: `db.eddi_schedules.deleteMany({ "metadata.alertType": "alert_maintenance" })`
  - PostgreSQL, table `eddi_schedules`: `DELETE FROM eddi_schedules WHERE metadata->>'alertType' = 'alert_maintenance';`

  Alert rules, events and windows are separate collections or tables and are untouched. To confirm that
  re-enabling recreates the schedule, return to 6.7 with `eddi.alerts.enabled=true` and restart (or save an
  alert rule): the log shows `Created the alerts-maintenance system schedule`, and the schedule is listed
  again under Schedules.

### New opt-in features

None of these changes behaviour until configured; each has its own page.

| Feature | Switch | Read |
| --- | --- | --- |
| White-label branding | System → Branding in the Manager | [white-labeling](white-labeling.md) |
| `toolQuotas` — per-subject, per-window tool-call caps | `toolQuotas` on the LLM task | [langchain](langchain.md) |
| Tool-call guardrails | `toolCallGuardrails` | [langchain](langchain.md) |
| Edit-on-approve and decision audit v2 | `hitlConfig.review` | [hitl](hitl.md) |
| Approval analytics, sampled audit, earned autonomy | `hitlConfig.oversight` | [hitl](hitl.md) |
| Human tie-breaks and humans as task-force executors | `voteConfig.humanTieBreak`, `tiePolicy: HUMAN_DECIDES` | [group-conversations](group-conversations.md) |
| Cross-team handoff | `teamHandoff.targets`, `handoffConfig` | [group-conversations](group-conversations.md) |
| Model-backed convergence judge | `convergence.judge: SERVICE` | [group-conversations](group-conversations.md) |
| Team budgets | `teamBudget` on a group | [group-conversations](group-conversations.md) |
| Bets on backlog tasks | `bet` on a team backlog task | [team-learning-loop](team-learning-loop.md) |
| Team outcome events | `outcomeConfig` on a group | [team-learning-loop](team-learning-loop.md) |
| Team lessons — sharing between teams and cost-capped consolidation | `lessonConfig` on a group | [team-learning-loop](team-learning-loop.md#lessons) |
| Agent operations tools — team scorecard, budget proposals, follow-ups | `team_scorecard`, `propose_team_budget`, `schedule_followup` in `builtInToolsWhitelist`; optional `agentOps` | [agent-ops-tools](agent-ops-tools.md) |
| Hard tenant ceiling (cost reservation) | `eddi.tenant.quota.cost-reservation.enabled=true` (default `false`) | [tenant-quotas](tenant-quotas.md) |
| Per-run tool caps | `"window": "RUN"` in `toolQuotas` | [langchain](langchain.md#per-run-caps-window-run) |
| Email channel | A channel integration with `channelType: "email"` (`mode: trigger` or `conversation`); `eddi.email.allowed-hosts` confines servers | [email-integration](email-integration.md) |
| Conversation ratings | `ratingConfig` on the agent | [conversation-ratings](conversation-ratings.md) |
| Alert rules | Create rules in the Manager's Alerts page; `eddi.alerts.enabled` (default `true`) | [alerts](alerts.md) |

### Dependency advisories

6.7 clears the Guava advisory GHSA-xxph-c9ww-hj94 and overrides `minimatch` to 11.0.4 in the
Manager and Chat UI. Nothing to do besides pulling the new image.

## Changes after 6.7.0

### Java4Shell (CVE-2026-114938): the images start the JVM with `-XX:-UseBASE64Intrinsics`

The EDDI image adds the flag to `JDK_JAVA_OPTIONS`, and the Keycloak service in the compose `auth` overlay, Helm (chart 2.14.3) and the kustomize `auth` overlay sets it on `JAVA_OPTS_APPEND`. This is an interim mitigation for a pre-authentication code-execution flaw in the JDK's Base64 decoder, until the base images ship a fixed JDK. They do now: EDDI images built from these pins and the demo image run OpenJDK 25.0.5.1, and the bundled Keycloak moves to 26.8.2, pinned by digest, with OpenJDK 21.0.13.1 (Helm chart 2.14.4). The flag stays as a second line of defence. If you set `JDK_JAVA_OPTIONS` yourself, add the flag to your value. If you run 6.7.0 or earlier and cannot upgrade yet, add it by hand. [Security → Java4Shell](security.md#jvm-advisory-java4shell-cve-2026-114938) has the details and how to check that the running JVM has it.

### The default `websearch` price now follows the search provider

Cost tracking used to charge every `websearch` call $0.001 whatever the provider. The default now
depends on `eddi.tools.websearch.provider`: `brave` and `google` are priced at $0.005 per call (both
list $5 per 1,000 requests), `duckduckgo` stays at $0.001. Deployments on `google` therefore see the
price of a search rise from $0.001 to $0.005, five times. Agents, conversations and tenants that
carry a dollar cost ceiling (`maxBudgetPerConversation`, group and team budgets, the tenant's monthly
cost budget) and use web search reach it up to five times sooner for the same number of Google
searches. Agents that set `toolPricing.websearch` themselves are unaffected.

To keep the old price, set `eddi.tools.websearch.price-per-call=0.001` (or
`EDDI_TOOLS_WEBSEARCH_PRICE_PER_CALL=0.001`); it replaces the provider default for whichever provider
is configured, and also lets a plan that differs from list price be recorded as it is. See
[Web Search Tool](langchain.md#web-search-tool).

### API-call steps named `ai.labs.apicalls` are now offered to the LLM as tools

`eddi://ai.labs.apicalls` is an alias of `eddi://ai.labs.httpcalls`: both names run the same API-call
task in the pipeline. Tool discovery used to match the step type literally, so a workflow whose API-call
step was typed `eddi://ai.labs.apicalls` ran that step but never offered its calls to the model as tools.
Discovery now treats both names alike. An existing agent in agent mode whose workflow uses the
`ai.labs.apicalls` name, with `enableHttpCallTools` left at its default of `true`, therefore exposes those
calls to the model as tools from the first turn after the upgrade, and the model may start calling them.
To keep the old behaviour, set `enableHttpCallTools: false` in the agent's `langchain.json`, or remove the
calls you do not want the model to use from the step's httpcalls configuration. The same alias rule applies to
`eddi://ai.labs.langchain` (an alias of `eddi://ai.labs.llm`) wherever the turn budget is checked. See
[Custom HTTP Tools](langchain.md#custom-http-tools).

### The tool-history response lost its totals and per-call timing

`GET /llm/tools/history/{conversationId}` now answers `{"toolCalls": [...], "hasErrors": bool}`, each call
`{toolName, callId, arguments, result, success, error}`. The fields `totalCost`, `totalExecutionTimeMs`,
`cacheHits`, `cacheMisses` and `toolMetrics` are gone from the body, and so are `executionTimeMs`, `cost`,
`fromCache` and `timestamp` on each call: the stored trace never recorded them, so they were always zero or
empty. A client that reads one of them now gets `undefined` or `null`; remove it. A conversation's tool spend
is served by `GET /llm/tools/costs/conversation/{conversationId}`. `success` and `hasErrors` are no longer
always `true` and `false`: a failed or refused call now shows with `success: false` and the reason in `error`,
and a refused call that never ran appears as a call of its own. The Manager and the Platform Operator do not
call this endpoint.

### An httpcall whose literal target is refused now fails at deploy

With `eddi.security.ssrf-protection.enabled=true` (off by default), an httpcall whose `targetServerUrl`, or an
absolute `request.path`, names a host the SSRF check refuses (loopback such as `http://127.0.0.1:7070`, a
private address, `localhost`, `*.internal`, `*.local`, not on `eddi.security.ssrf-protection.allowed-hosts`)
used to save and deploy, and only failed when the first conversation reached the call. It now fails the
deployment. Independent of the flag, a target that is a cloud instance-metadata address fails to deploy too (it
already failed on every call).

Who is affected: deployments with protection on that have agents calling internal APIs, or EDDI itself (the
Platform Operator's tools, for one), without listing the host. What you will see: the deploy request fails
(and an auto-deploy at startup logs the failure for that agent) with a message naming the host and the exact
`host:port` entry to add. To keep the agent working, add that entry to
`eddi.security.ssrf-protection.allowed-hosts`, or point the call at a public address. Templated and
`${vars:...}` hosts, and hosts that do not resolve at deploy (logged as a WARN), are still only checked per call.
There is no switch to restore the old deploy-then-fail behaviour.

DNS lookups made by this check now give up after `eddi.security.ssrf-protection.dns-timeout` (default `5s`) and
count as "does not resolve", so with protection on a call to a host whose name server answers slower than that is
refused instead of waiting for the operating system's resolver. Raise the property if your resolver is that slow.
See [security.md](security.md#ssrf-protection--urlvalidationutils) and [httpcalls.md](httpcalls.md).

### Email: `maxRepliesPerThreadPerHour` counts the mail thread

In email conversation mode, `maxRepliesPerThreadPerHour` used to count the replies of one *conversation*. A thread
with several allowed senders has one conversation per sender, so it could get that many times the cap. It now counts
the replies of the mail *thread* (its first `References` id, else `In-Reply-To`, else the mail itself) across all of
its conversations, and a conversation's own count still applies as well. A reply joins the thread's count only when the
integration's ledger holds the thread's first message and the sender takes part in that thread; anyone else is counted
per conversation, as before. The cap can only get stricter: a busy
thread with several participants may now get fewer replies per hour than before. Replies written before the upgrade
carry no thread key and do not count, so the first hour after the upgrade allows at most one extra round. Nothing to
migrate: PostgreSQL adds the `thread_key` column on first use and then builds its index `CONCURRENTLY` in the
background, so a large ledger keeps taking writes (until it is built, the thread count runs without it); MongoDB adds
the index. See
[Email Integration](email-integration.md#delivery-retries-limits).

The rest of the email addressing release is opt-in: `actWhen` defaults to `always` (every mail runs, as
before), and the new per-target `mentions`, `addresses` and `allowedSenders` do nothing until set. The Manager
does not preselect `actWhen: addressed` for a new email integration: choose it knowingly, since saving it warns
`email.addressed-needs-signed-to`. Five things do change for existing integrations:

- **Routing reads signed headers only.** For an authenticated mail, `To`, `Cc`, `Subject` and `Reply-To` count only
  as far as the aligned DKIM signature lists them in `h=`. A sender whose provider does not sign `To` therefore no
  longer reaches a plus-tag target (`invoices+urgent@…`): unless a signed `Cc`, a mention or a signed subject routes it
  elsewhere, the mail runs on the default target (the fallback when no other rule matches). With
  `actWhen: addressed`, such a sender's first mail to the mailbox is not addressed either — it needs a mention, or a
  reply to EDDI's mail. Check which providers your senders use before relying on plus-tags or `actWhen: addressed`.
- **Unsigned content headers.** A mail whose signature leaves out `Content-Type` authenticates only when the signed body
  matches the header it arrives with: a multipart body must begin with its boundary (a preamble such as "This is a
  multi-part message in MIME format." before it makes the mail unauthenticated; the ledger records it as
  `unauthenticated:multipart_preamble` and `eddi_email_inbound_total` counts it under `outcome="unauthenticated_preamble"`,
  so affected senders can be found), and a single-part type over a body that begins with a MIME delimiter, or holds a
  MIME part after a preamble, is refused. A signature older than the limit does not authenticate: seven days by default, set with
  `eddi.email.dkim.max-signature-age`, and `0` turns the age check off.
- **The strict rule refuses every unsigned `Content-Type`.** With `eddi.email.dkim.require-signed-content-headers=true`,
  a mail whose signature leaves out `Content-Type` no longer authenticates, whatever its value: it used to refuse only an
  unsigned multipart type and pass a single-part one. A deployment that set it now also refuses single-part mail from
  providers that do not sign `Content-Type` (Gmail among them).
- **An unknown stored `emailControl.smime.sign` value reads as `required`** (it read as `true`). With a signing
  connection named, outgoing mail is signed or held and the owners are told; with none, the integration no longer
  validates and its mailbox is not polled until it is saved again with `true`, `false` or `"required"`. This matters
  after a rollback from a later version, or for a hand-edited value.
- **A continuation whose conversation cannot be read** waits, retried every five minutes, for at most one day; past
  that it is refused (`blocked:owner_unreadable`). It used to wait without a bound.

### Alerts: single-agent rules post only into the agent's own Slack channels

An alert rule scoped to one agent may post only into a Slack channel served by a Slack integration that targets that
agent; this is checked at save and again at every delivery. A rule stored before this release carries no record of
having been saved by an administrator, so a **single-agent** rule is checked like an editor's whoever saved it: if it
posts into a channel of another integration (an ops channel, say), that Slack delivery now ends `FAILED`; the rule's
other targets still receive the alert. An administrator re-saving the rule records the exemption. Rules covering several or all agents
are not affected. See [Alerts](alerts.md).

### Behavior rules with `tagMatches` or a reference-less `dependency`

Two condition configs are now refused when you save a ruleset: a `deploymentContext` condition with a
non-blank `tagMatches`, and a `dependency` condition without a `reference`. Neither could ever match.
Rulesets that already carry one are **not** refused: they still deploy, import, sync and duplicate,
and each such condition logs a WARN naming the ruleset and the rule. The condition evaluates as it
did before, so it never matches, and a rule that negates it keeps firing on every turn.

What you will see: the WARN at deploy, and a 400 naming the rule the next time you save that
ruleset. Repair the two conditions differently:

- **`deploymentContext` with `tagMatches`:** remove the `tagMatches` field. This changes what the
  rule does when it was negated. A negated `tagMatches` was always true, so the rule fired in every
  environment; after removing the field, a remaining `when` (for example `"production"`) is
  evaluated for real, so the negation now fails in that environment: the rule stops firing in
  production and keeps firing everywhere else. To keep it unconditional, remove the condition
  together with its negation, or replace it with one that is always true.
- **`dependency` without `reference`:** there is no field to remove. Add the `reference` naming the
  rule it depends on, or replace or remove the condition after checking what the rule was meant to
  do.

See [behavior-rules.md](behavior-rules.md#deployment-context).

### `${caller:token}` agents must be saved again by an administrator

Applies only with authorization on. Saving a **workflow or agent** that runs an httpcalls, mcpcalls
or LLM configuration containing `${caller:token}` now needs `eddi.caller-identity.author-roles`
(default `eddi-admin`), like saving that configuration already did; an editor gets **403**. And the
token is sent only from an agent version and workflow version an author saved after the upgrade:
versions stored before it carry no record of who wrote them, so **every existing caller-token agent
stops sending the token** (its calls fail with a message naming the version) until an administrator
saves its workflow and agent again and redeploys — a save without changes is enough (a save of each
document itself: the agent cascade and MCP `apply_agent_changes` keep the old mark), but **check
what the agent and its workflows run first**: re-saving vouches for every call in them, including
one an editor added to forward data, and an editor's chain re-saved unread leaks again. For the
**Platform Operator**, upgrade it from the Manager, which re-provisions it as the administrator; see
[the next section](#an-operator-set-up-by-65-or-earlier-must-be-upgraded-before-you-can-chat-with-it)
for one set up by 6.5 or earlier. The same holds for a
**group**: its member turns carry the chatting user's credentials only when an administrator saved
the group after the upgrade **and every agent it seats**, in its current and each deployed version.
Until then they run with the credentials withheld, which stops more than `${caller:token}` calls:
`CALLER_SUPPLIED` connections and tools that call EDDI back (such as creating a sub-agent) fail too,
whether or not a member uses the caller's token. **For a group, a successful re-save and redeploy is
not the end of it**: deploying a re-saved agent does not undeploy the version deployed before it, and
that older version keeps the group withheld until it is undeployed; a discussion that was already
running keeps the group version it started with. Find the blocking deployments, retire them and
verify with a new discussion as described in
[Restoring credentials to a group](httpcalls.md#restoring-credentials-to-a-group). At startup EDDI logs
`[CALLER-TOKEN]` warnings naming every agent and every group affected, each group with the versions
that block it. If you know no editor ever assembled a caller-token chain,
`eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts every version **without a mark**
instead. That is every version saved before the upgrade, and also a version an administrator's agent
cascade or a signing-key rotation writes afterwards over one of them, because those keep the absent
mark — so the upgrade date is not a boundary. An ordinary save always records who saved, so the switch
never covers an edit of a workflow or an agent. It leaves any chain an editor did assemble before the
upgrade exploitable. See
[Who may assemble around it](httpcalls.md#who-may-assemble-around-it).

### An operator set up by 6.5 or earlier must be upgraded before you can chat with it

Since 6.6 the Manager marks the Platform Operator it sets up, and opens a chat only with an operator that
carries the mark. One set up by 6.5 or earlier has none, so its chat, its history, **Delete operator** and
the connection checks are off until it is replaced. What you see depends on the release you run:

- **6.6.0 to 6.7.1** say the operator *could not be verified* and offer no upgrade. Use **Reconfigure** on
  the operator page: it creates a new operator with your settings. It leaves the old agent deployed, so
  delete that one from the Agents list afterwards. If the operator's model key is restricted to
  certain agents, the Manager asks to add the new one.
- **Later releases** recognise such an operator and offer **Upgrade** on the operator page, which keeps the
  settings, hands the model key's grant to the new agent and removes the old one.

An old operator is recognised by its name, its verified approval gate and tools that call this EDDI at the
address EDDI reports for itself (`eddi.self.base-url`, or loopback) or at the one you opened the Manager on. If
its *platform base URL* was set by hand to some other address, it stays *could not be verified*: set
`eddi.self.base-url` to that address, or use **Reconfigure** and delete the old agent as above.

### Helm chart 3.0.0: TLS on an authenticated Ingress, SSRF protection on by default

Chart 3.0.0 is a major version because an unchanged values file can break in three ways: the first two
when it sets `eddi.oidc.enabled` or `ingress.enabled`, the third whatever it sets. It takes the place of
2.15.0, which was never released. The
Kustomize `production` overlay turns the same SSRF protection on (`EDDI_SECURITY_SSRF_PROTECTION_ENABLED`
in `eddi-config`); compose installs keep it off.

- **The render fails** when `ingress.enabled` and `eddi.oidc.enabled` are both on and `ingress.tls` is
  empty, because bearer tokens, secret values and vault master keys would cross that Ingress in cleartext.
  If TLS is terminated elsewhere (controller annotations such as an ALB certificate ARN or a GKE managed
  certificate, a load balancer or a service mesh in front), set `ingress.allowPlainHttp=true`.
- **Calls to private addresses are refused at runtime.** `eddi.security.ssrfProtection.enabled` is empty by
  default and then follows the install: on when `eddi.oidc.enabled` or `ingress.enabled` is true. The
  upgrade succeeds, and the first call to an agent-configured target on a private address fails: an
  httpcall, an LLM base URL (an in-cluster model server such as `http://ollama.ai.svc:11434`), an
  embedding endpoint, a vector-store host (the chart's PostgreSQL used for pgvector) or an OpenAPI spec
  location. List each such `host:port` in `eddi.security.ssrfProtection.allowedHosts` (keep the default
  `127.0.0.1:7070` and `localhost:7070` entries), or set `eddi.security.ssrfProtection.enabled=false` to
  keep the previous behaviour. MCP server and A2A peer URLs honour the list only on images newer than
  6.7.1. On 6.7.1 and older, the chart's default `appVersion` among them, an in-cluster MCP server or A2A
  peer stays refused whatever the list says, so such an install needs `enabled=false` (or a public address
  for that server).
- **A pre-escaped credential stops working, on any image.** The chart now escapes `postgres.username` and
  `postgres.password` for the properties file EDDI reads (the `eddi.propertyValue` helper); before, they
  were written raw. A value written pre-escaped for the raw file (a backslash written `\\`, or `$${`) is
  escaped a second time, so EDDI's database logins fail from the chart upgrade on. Write the plain value
  before you upgrade the chart. Only a `$$` workaround depends on the image: images up to 6.7.1 still read
  it as `$`, images after 6.7.1 read it as written, so write it plain when the install moves to such an
  image. On images up to 6.7.1, an external NATS credential (`nats.externalUsername` /
  `nats.externalPassword`) holding a backslash together with `${` read back correctly before and no longer
  does; on those images, avoid that combination.

If you write `postgres-secrets.properties` or `application-secrets.properties` yourself
(`postgres.existingSecret`, the Kustomize `eddi-secrets` Secret), a `$${` written for a literal `${` is read
differently on images after 6.7.1: their SmallRye Config expands only a value holding `${` and then takes a
backslash as its escape character, so in such a value write each `$` as `\\$` and each backslash as `\\\\`
in the file, as `eddi.propertyValue` does. A value without `${` is not expanded, but the file is still read as
Java properties, so a backslash in it is still an escape character: write `ab\\cd` in the file to keep the
password `ab\cd`.

See [kubernetes.md](kubernetes.md) and [security.md](security.md#ssrf-protection--urlvalidationutils).

### OAuth connection grants are bound to the client credential that obtained them

A stored OAuth token is now handed out only while the connection's client secret (or private key) is the one it
was obtained with; a grant stored before the upgrade carries no such binding and is renewed once on its next use.
Two steps may need doing **before** a replica of this release serves traffic:

- **PostgreSQL with a database role that may not run DDL.** The grant store adds a column to `connection_grants`
  on first use, which such a role cannot do, and the store then refuses a table without it: every grant read and
  write of the new replicas fails, and every connection call with them. Have the schema owner run

  ```sql
  ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS credential_binding VARCHAR(128);
  ```

  first. Replicas of the previous release name their columns and are unaffected, so the column can be added while
  they still serve traffic. A role that may run DDL adds it itself; MongoDB needs nothing. The same table and
  `connection_name_claims` need more columns for such a role;
  [the next section](#postgresql-16-tables-get-an-org_id-column-at-the-first-start) has all of them, this one included.
- **Authorization-code grants without a refresh token have to be linked again.** Such a grant cannot be renewed
  under the current credential, so on its first use after the upgrade it is marked `REFRESH_FAILED`, even while its
  access token is still valid. The queries that list them, and the rest of the cutover, are in
  [Connections](connections.md#a-stored-token-belongs-to-the-credential-that-obtained-it).

### PostgreSQL: 16 tables get an `org_id` column at the first start

The groundwork for organizations adds `org_id TEXT NOT NULL DEFAULT 'default'` to 16 PostgreSQL tables. Each
store adds it when it creates its schema, at start-up or on first use. The change rewrites nothing, existing rows
read as the `default` org, and replicas of the previous release keep working beside it. MongoDB needs nothing.
Two situations need a step **before the first replica of this release starts**:

- **The database role EDDI runs as may not run DDL, or does not own the tables.** Only a table's owner can add a
  column to it, and every insert of the new release names the column, so a store whose table lacks it refuses to
  work. The error names the table, the missing columns and the statements to run. For a role without any DDL rights,
  the connection grant and name-claim stores are the ones below that accept a table prepared by its owner. They need
  every column added since 6.7.1, not only `org_id`:

  ```sql
  ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS credential_binding VARCHAR(128);
  ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS relied_on_connection_id VARCHAR(64);
  ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS withdrawing_connection_id VARCHAR(64);
  ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS reliants TEXT[];
  ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS abandoned_connection_id VARCHAR(64);
  ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ```

  A role that may create tables in the schema but does not own the existing ones needs the statements above, and
  the column on the others as well. Leave out a table your database does not have yet; EDDI creates it complete.

  ```sql
  ALTER TABLE agent_triggers ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE branding ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE branding_assets ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE connection_settings ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE conversation_checkpoints ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE conversation_memories ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE conversation_ratings ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE global_variables ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE hitl_tool_execution_journal ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE resources ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE resources_history ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE team_budget_months ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE user_conversations ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ALTER TABLE workspace_settings ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
  ```

  This block covers the column only. The indexes of `conversation_memories`, `conversation_checkpoints`,
  `conversation_ratings`, `team_budget_months` and `user_conversations` only have to exist: a role that does not
  own these tables starts with them. A missing one is logged with its `CREATE INDEX` statement and left out;
  queries are slower until the owner creates it. The other DDL these stores run at start-up needs the same rights
  as before.
- **A long transaction holds the tables at that moment, `pg_dump` for example.** Adding the column takes a brief
  exclusive lock. While EDDI waits for it, other queries on the table queue behind it. EDDI therefore waits at most
  1 second at a time, pauses in between so that the queue drains, and gives up after 4 attempts (about 7 seconds
  per table, whether one column is missing or several). Up to five replicas can start together while a table is locked; a further one may give up waiting for
  the others first. The store then reports the failure and tries again on a later call; a store that creates its schema
  during start-up fails the start. Do not run a long dump during the first start, or add the columns beforehand
  with the statements above: when a table has all its columns, EDDI does not alter it. The `CREATE INDEX IF NOT EXISTS`
  statements still run at every start, as in earlier releases. A dump does not block them, but a transaction that has
  written to the table does, and they wait for it for up to 60 seconds.

### The image runs G1 with G1's own heap sizing: set the heap-free ratios as a pair

The production image now sets `GC_TIME_RATIO=12`, `GC_MIN_HEAP_FREE_RATIO=40` and `GC_MAX_HEAP_FREE_RATIO=70` next to
`GC_CONTAINER_OPTIONS=-XX:+UseG1GC`; the base image's entrypoint used to pass 4, 10 and 20. A deployment that overrides
only **one** of the two heap-free ratios can now fail to start: `GC_MAX_HEAP_FREE_RATIO` set alone below 40 used to be
paired with 10 and is now paired with 40, and the JVM stops with

```
MinHeapFreeRatio (40) must be less than or equal to MaxHeapFreeRatio (30)
Error: Could not create the Java Virtual Machine.
```

With the `Recreate` strategy the old pod is already gone when that happens. Set both variables, with the minimum not
above the maximum. `GC_TIME_RATIO` alone is safe. See [Garbage collector](kubernetes.md#garbage-collector).

### Audit checkpoints: switch them on only after every node runs 6.8

`eddi.audit.checkpoints.enabled` (off by default, see [Checkpoints](audit-ledger.md#checkpoints)) stores
a system schedule named `audit-checkpoints`. It has **no agent**. A node older than 6.8 that shares the
schedule store does not know the schedule: it can claim the row, send it down the ordinary conversation
path, where the missing agent is refused, and, after `eddi.schedule.max-retries` failures, dead-letter it.

- **Rollout order.** Finish the rolling upgrade so that no pre-6.8 node is left, then set
  `eddi.audit.checkpoints.enabled=true`. Enabling it while old nodes still run only costs
  checkpoints until the row is requeued; it does not touch the ledger.
- **A dead-lettered row heals itself at startup.** When a 6.8 node starts with checkpoints enabled and
  finds the row dead-lettered, it requeues it. Without a restart, requeue it from the schedule API
  (`/schedulestore/schedules/{id}/retry`) or the Manager.
- **Rolling back, or setting `enabled=false`, does not remove the row.** It stays in storage. Delete the
  `audit-checkpoints` schedule before pointing a pre-6.8 node at the store, or that node can claim it as
  described above.
- **Only the server's own row counts.** A stored schedule that merely carries the metadata key
  `auditCheckpointType` (any editor could save arbitrary metadata before 6.8) is an ordinary schedule: it
  is not run as the checkpoint job and not adopted at startup. A schedule that holds the reserved name
  `audit-checkpoints` without being the server's row blocks creation: EDDI logs a warning and writes no
  checkpoints until you rename or delete it.

### New agent signing keys are ML-DSA-65: generate them only after every node runs 6.8

6.8 adds a way to generate, supersede and revoke agent signing keys, in the Manager and under
`POST /agentstore/agents/{id}/signing-keys`. A new key is post-quantum by default (`ML-DSA-65`); up to 6.7
every key was Ed25519. Existing keys keep signing and verifying, and nothing is rotated by the upgrade.

- **Rollout order.** Do not generate, supersede or revoke any key, of any algorithm, until every node runs
  6.8. A 6.7 node gives no clear error:
  - It cannot sign with an ML-DSA key, so it sends the agent's messages **unsigned** and logs only a
    warning. It cannot verify ML-DSA signatures either.
  - When it rewrites an agent, it drops the key fields it does not know: `revoked`, `supersededAtMs` and
    `algorithm`, and the agent's `minimumSignatureAlgorithm`. **A revoked key is then no longer marked as
    revoked.**
  - It answers `400` to a save whose body was read from a 6.8 node and holds those fields.
- **Rolling back to 6.7** has the same effects on every agent whose keys were changed on 6.8.
- **Storage.** A signing agent writes about 13 KB more audit data per turn with ML-DSA-65 than unsigned,
  and its group transcripts reach MongoDB's 16 MB document limit sooner. See
  [Agent Signing → Storage](agent-signing.md#storage).

### Slack integrations that share a token or a signing secret

Saving a Slack integration whose `botToken` or `signingSecret` reference (or `teamId`) another Slack integration already
uses now needs edit access to that other integration; for a new or changed reference that the `channels` connector of a
deployed agent uses, it needs edit access to that agent. Stored integrations keep running, and administrators are not affected: if a save
is refused with `400`, have the other integration or the agent shared with you for editing, or let an administrator save it
([Slack user identity](slack-integration.md#slack-user-identity)).

### Slack: replies between people, and the declared workspace

- **Unmentioned thread replies.** With `message.channels` subscribed, the bot answers a reply without
  an @mention only in a thread it already takes part in. A thread between people stays between people;
  mention the bot once to bring it in ([When the bot answers](slack-integration.md#when-the-bot-answers)).
- **`platformConfig.teamId` is checked against the bot token.** EDDI asks Slack (`auth.test`) which
  workspace the token belongs to. If the declared `teamId` is another one, the integration's events are
  answered with 403 and a WARN names the workspace. Before upgrading, compare the `teamId` of each Slack
  integration with its bot token, and let EDDI reach `slack.com`: while Slack cannot be reached, events
  are answered 503 and Slack delivers them again.

### Slack channels still declared on an agent

Applies only if a deployed agent still carries the deprecated `channels` list
([Slack integration](slack-integration.md)). The startup migration that turns those connectors into
channel integrations runs once more on the first 6.8 start, because the configs it created before
were never listed: Slack kept routing through the legacy connector, and the integrations did not
appear in the Manager, the REST listing or `list_channel_integrations`. After this start each
channel has one integration, owned like the agent it routes to by default (its visibility narrowed
to `space` unless the agent is `private`), and Slack routes through it: the default target is the
agent that was served before, the one whose deployed version was modified first (or, if that agent's connector sets a `groupId`, that group), and every other
agent sharing the channel is reached through its trigger keyword, the slug of its name. An agent
whose name slugs to the reserved `help` gets no trigger; give it another one. The configs the
earlier run created stay in the database unreferenced; nothing reads them. A channel that already
has an integration is left alone.

If the default agent has no descriptor, the integration is unowned, and under the default `shared`
legacy policy other editors can read its configuration (literal Slack credentials are redacted for
non-admins). Set `eddi.workspaces.legacy-visibility=admin-only` to restrict it; explicit grants still
apply. If a descriptor write or the descriptor listing fails, the migration stays incomplete and
startup continues: the migration is tried again every ten minutes and at the next start.

### Slack connectors on an agent need an administrator

**Read this before upgrading if several teams use one Slack app and their agents carry its signing secret as plain text.**
With workspaces enforced those connectors are not migrated and **stop working** at the first 6.8 start, until an
administrator deploys each of these agents once with `approveChannels=true`. To avoid the gap, prepare it on 6.7, channel by channel: deploy the agent
without the connector, then create a channel integration for the channel (6.7 refuses it while a connector serves the
channel). Or replace the plain text by one secret in the shared vault (`${vault:<key>}`, stored by an administrator through
the secrets API or the Manager) and deploy the agent again: those are migrated.

**The same happens, whoever shares the app, to a connector whose signing secret is not such a secret and whose bot token is a
space's secret, a `${vars:…}` variable or a key that agent setup vaulted.** Its author could move it to another workspace, so
an administrator cannot release it as it is either. Move the bot token to the shared vault first.

For agents that still carry a `channels` entry after the migration above
([details](slack-integration.md#rules-for-legacy-connectors)):

- With `authorization.enabled=true` an editor can no longer add, change or remove one (`403`). They can still edit the
  rest of such an agent, and use a channel integration instead. Their duplicates and imports come out without it.
- A connector on a version that is not `READY` in production is no longer served. Before, the newest version counted even
  when its deployment had failed. Its `botToken` and `signingSecret` now need the agent's vault grant.
- Two agents whose connectors name the same channel no longer replace one another: the one served first
  keeps the channel, or neither is served. An `ERROR` names both. Remove one of the connectors.
- **A connector is served only once an administrator has approved it**, by deploying the agent with `approveChannels=true`
  (REST, or the MCP tool `deploy_agent`; the Manager cannot send it). Any other deployment works, but the connector stays
  silent, and the response says so. Saving a prompt as an administrator, which redeploys the agent, approves nothing. This also holds for a connector saved before the upgrade, in an older
  version or in an agent that an open conversation brings back into service.
- **The migration above converts only what production served and what its author cannot forge events with**
  ([the rule](slack-integration.md#rules-for-legacy-connectors)). Search the log of the first 6.8 start for
  `is NOT migrated`: each line names the agent, its owner, the channel and the conflict. If the connector is legitimate, an
  administrator **deploys that version of the agent once with `approveChannels=true`**
  (`POST /administration/production/deploy/{agentId}?version=N&approveChannels=true`), and it is served within a minute. If another agent kept the
  channel, add this agent as a target of the channel's integration instead. Agents deployed only to `test`, and versions
  below the newest one in production, are not converted and their connectors are not served.
- **Check what it did convert.** Each created integration is one `WARN` line, `Migrated channel …`, with its owner. An
  administrator can list them later: `GET /channelstore/channels/descriptors` shows name and owner, migrated ones are named
  `slack — <channel id>` unless renamed, and the first row of `GET /channelstore/channels/{id}/changes` says
  `ChannelConnectorMigration`.
- **Deployments that ran a pre-release build of 6.8** (a `main` build) may have completed the migration before these checks
  existed, and it does not run again. Every connector was converted there, deployed to `test` or not. Go through the list
  above: delete each integration whose owner may not serve that Slack workspace. Connectors put into service on such a build
  have no approval yet: an administrator deploys those agents once with `approveChannels=true`.
- To end an approved connector for good, rotate its signing secret in Slack, or revoke the bot token when the
  connector names the signing secret by a vault reference: an older version of the agent still has it.

### Channel integrations: restricted secrets

Saving a channel integration of any type with a vault secret that `allowedAgents` restricts to particular agents now needs
edit access to one of them, or an administrator. Secrets an integration already names stay
([details](secrets-vault.md#on-whose-behalf-a-secret-is-resolved)).

### Approval buttons need an integration that may speak for the agent

With workspaces enforced, a Slack or Discord approval card has buttons only when the owner of the integration may **edit**
the agent (or group), or the agent names the integration in `hitlConfig.notify.slack`, or it is
`eddi.slack.hitl.notify.default-integration` ([Channel approver lists](hitl.md#channel-approver-lists)). Before, anybody
who could use an agent could list themselves as its approver. Clicks on cards posted before the upgrade follow the rule
too. Check integrations **an administrator created for somebody else's agent**: give the integration's owner an `EDIT`
share on the agent, or name the integration in the agent's approval settings. Until then such a pause is decided in the
Manager, over REST or MCP. Without workspace enforcement nothing changes.

Only the integration's owner or an administrator may now change its approver list, or its app credentials while it has one
(`eddi.slack.hitl.notify.default-integration`: administrators only). Lists written before are not judged: check
`hitlApproverUserIds` of integrations that several people may edit. An integration without an owner has nobody but an
administrator to change its list; give it an owner. Of two simultaneous saves with `?version=0` one now gets a `409` instead
of silently overwriting the other. Nobody can take the name of the default integration, or
one that somebody else's agent or group names for its approvals, without an administrator.

Slack decisions are now recorded as `decidedBy: slack:<teamId>:<userId>`; adjust reports that match `slack:<userId>`.

### Vault grants are checked at every resolution: knowledge-base keys must be open to every agent

6.7 checked a secret's `allowedAgents` grant only when an agent was deployed. It is now checked again
whenever the secret is resolved ([Deploy time and resolution time](secrets-vault.md#deploy-time-and-resolution-time)).
Under `eddi.vault.grant-enforcement=enforce`, the default, a deployment that worked on 6.7 notices it in two ways:

- **Knowledge bases whose keys are granted to particular agents stop working outside a conversation.** The
  standalone knowledge-base endpoints (ingestion with `POST /ragstore/rags/{id}/ingest`, search, document
  chunks, and the source run, preview, files and history endpoints) and scheduled source runs resolve the
  knowledge base's embedding and vector-store secrets for no agent, so they admit only a grant open to every
  agent: `["*"]`, or an empty or absent list. A secret whose `allowedAgents` names particular agents is refused
  there whoever calls, an administrator included. Search answers `403` naming the secret; ingestion still
  answers `202`, and the ingestion's status then reads `failed: Vault secret … is not resolved for knowledge
  base ingestion …`. The same rule now covers the other work that runs without an agent: re-embedding, the
  MCP discovery probe of the configuration editor, and group-level models such as team lesson consolidation
  and group window and stance summaries (the SERVICE convergence judge already required it). Grant such a key
  to every agent (`PUT /secretstore/secrets/{tenantId}/{keyName}/grant` with `{"allowedAgents": ["*"], "allowedHosts": ["api.example.com"]}`, both fields in one request so the key is never open to every host) and
  restrict where it may be sent with [`allowedHosts`](secrets-vault.md#destination-allow-list-allowedhosts)
  instead. Retrieval inside a conversation runs for the agent and still needs only that agent on the grant.
- **A narrowed grant cuts off agents that are already deployed.** On 6.7 an agent kept resolving a secret
  whose grant was narrowed until it was redeployed. Now its next turn that needs the secret is refused as soon
  as the narrowed grant reaches the node's cache: at once through the cluster's secret-changed event, at the
  latest after the cache TTL. An LLM task, an HTTP call or a connection then fails the turn; an MCP server or
  A2A peer is left out of the agent's tools. Before narrowing a grant, send it with `?dryRun=true`: the answer
  names the deployed agents that would lose access. Add one back with
  `POST /secretstore/secrets/{tenantId}/{keyName}/grant/agents/{agentId}`.

To find the affected keys before the upgrade, list each tenant's secrets (`GET /secretstore/secrets/{tenantId}`,
for example `default`) and look for keys whose `allowedAgents` is neither `["*"]` nor empty and that a
knowledge-base (RAG) configuration references, directly or through a `${vars:…}` or `${connection:…}`. Under
`warn` such uses are logged instead of refused; under `off` neither check runs.

### Start-up now needs the database, and 6.8 is the floor release for organizations

EDDI now reads a data-layout record before anything else at start-up and refuses to start on a layout it
does not support.

- **Start-up needs the database.** If the database cannot be reached, or refuses the read, EDDI retries for
  `eddi.org.layout-guard.wait` (default `PT60S`) and then **exits non-zero**. 6.7 started anyway and stayed
  not ready until the database came back. On Kubernetes a database outage at pod start now shows as restarts
  rather than a not-ready pod. Raise the wait if your database routinely becomes reachable after EDDI does
  ([configuration reference](configuration-reference.md)).
- **A record it cannot interpret is refused at once**, without retrying.
- **The floor release.** 6.8 is the first release that checks the layout, and every later release does too.
  Nothing in 6.8 writes a layout record and organizations cannot be enabled in it, so an upgrade from 6.7
  writes none and the layout check itself does not stand in the way of a rollback (the other rollback notes in
  this section still apply). Once a later release has enabled organizations, rolling back below 6.8 is not
  supported: an older binary has no check, and on
  MongoDB it would read every organization's data without org filters.

### Personal knowledge bases and SharePoint folder scopes need every node on 6.8

A 6.7 (or earlier) server does not know a knowledge base's `audience` or `owner`, nor the `folders` and
`excludeFolders` of a SharePoint source, and it ignores fields it does not know instead of refusing them. On a
shared database it therefore retrieves from a personal knowledge base **for anybody** who talks to an agent bound
to it, and applies no folder scope. Saving such a configuration through an older server may also drop these
fields.

- Create knowledge bases with `audience: "OWNER"`, and add folder scopes, only once **every** server runs 6.8.
- **Before a rollback**, delete them or unbind them from every workflow, and purge the sources with a folder scope
  if what lies outside it must not be answered.

**A personal knowledge base needs its owner's approval of the agent.** It is searched only for an agent whose content
its owner approved, once per agent and again only when the agent does something else. No release before 6.8 has
personal knowledge bases, so nothing is migrated. A deployment built from `main` that already holds some needs one
approval per agent: until then the agent answers without that knowledge base and says why. See
[Approving an agent for a personal knowledge base](rag.md#approving-an-agent-for-a-personal-knowledge-base).

### Export again: backups made with 6.7.1 or earlier can carry `${vault:REDACTED}`

The export's secret scrubber in 6.7.1 and earlier mistook some ordinary values for keys and wrote
`${vault:REDACTED}` in their place: dotted template paths such as a behavior rule's `valuePath` or an LLM
task's `postResponse.qrBuildInstructions[].pathToTargetArray`, relative httpcall request paths, and an httpcall
`request.body` template that also carried a `${vault:…}` reference. Only the ZIP was affected; the stored
configurations are intact. An agent imported from such a ZIP carries the placeholder instead of the value and
does not work. Search old export ZIPs for `${vault:REDACTED}`, and after the upgrade export the agents again
from the running instance instead of relying on those files. The scrubber still redacts a few values that are
not secrets (model names offered as quick replies, an OAuth `clientId` placeholder), so check a new export for
`${vault:REDACTED}` as well. See [Import and export](import-export-an-agent.md).

### OpenAI: some models now use the Responses API

Some OpenAI models call tools only through the Responses API. For those, `openai` tasks on OpenAI's own endpoint now
use it automatically, because `api` defaults to `auto`: `gpt-6.2-astra`, `gpt-6.2-sol`, `gpt-6.1-sol`,
`gpt-6.1-terra`, `gpt-6-astra`, `gpt-6-sol`, `gpt-6-luna`, `o1-pro` and `o3-pro`. `gpt-6.3-astra` uses the Responses
API too, but as a precaution: OpenAI does not say whether its function tools work on Chat Completions. Other models
and OpenAI-compatible servers stay on Chat Completions.

The Responses API has no field for `customParameters`, `customQueryParams`, `stopSequences`, `seed`, `metadata`,
`user`, `logitBias`, `sendThinking` and the two penalty settings. EDDI leaves them out and logs a warning that names
them. If an agent needs one of them, set `"api": "chat-completions"` on the task; tool calls may then fail on these
models. See [Chat Completions or the Responses API](langchain.md#chat-completions-or-the-responses-api).

### The Chat UI widget shows HTML in replies as text unless the agent enables it

Up to 6.7.1 the Chat UI widget rendered HTML in every agent's replies (through its sanitizer). Agents now
carry `conversationControls`, and the widget follows `conversationControls.rawHtml`, which defaults to
`false`: HTML in a reply of an agent that does not set it appears as literal text, while markdown renders as
before. If an agent's replies are meant to contain HTML, set `"conversationControls": { "rawHtml": true }` on
it and deploy the new version. See
[Chat UI embedding](chat-ui-embedding.md#upgrading-html-in-replies-is-off-by-default).

### Vault grant lists are tagged

*Affects every deployment with a secrets vault.* Each secret's `allowedAgents` and `allowedHosts` now carry a keyed
tag. A normal upgrade needs nothing: the first 6.8 start opens a window in which untagged lists are tagged.

- If a rolling upgrade can take longer than 24 hours, set `eddi.vault.binding-settle-period` higher before it starts.
- After restoring secrets from another copy, or rolling back to 6.7 and editing grants there, the changed secrets are
  marked "Access needs review" and are not handed out. Confirm each on the Secrets page, or all at once with
  `POST /secretstore/secrets/admin/accept-stored-grants`.
- To restore a database copy from before the upgrade, stop every EDDI server first.

See [Grant lists are tagged](secrets-vault.md#grant-lists-are-tagged).

### Agents that use people's own accounts need approval

*Affects deployments with authorization on and a `PER_USER` or `CALLER_SUPPLIED` connection.* Such a connection now
resolves only for agent and workflow versions saved by an author role (`eddi.caller-identity.author-roles`, default
`eddi-admin`). Versions saved by others, or before the upgrade, are refused; a `[PERSONAL-ACCOUNT]` warning at
startup lists the agents.

Approve each one (`POST /agentstore/agents/{id}/personal-accounts/approval?version=N`, or the dialog in the Manager)
and deploy the approved version. `eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts all versions
saved before the upgrade instead, without anyone having checked them. See
[Per-user accounts](connections.md#per-user-accounts).

### An open email mailbox has a daily turn limit

*Affects `email` integrations in conversation mode with an empty `senderAllowlist`.* `maxTurnsPerDay` now defaults
to 1000 turns for all senders together; further mail waits for the next UTC day. Set `maxTurnsPerDay` if you expect
more (`0` means no limit). See [Email integration](email-integration.md#every-key).

### Slack integrations without `teamId`

*Affects Slack integrations and legacy `channels` connectors that declare no `teamId`.* Users are now named
`slack:<team_id>:<user_id>`, so the bot token must be valid: while Slack does not confirm its workspace, events are
answered with `403`. New conversations do not read memories stored under `slack:<user_id>`; an administrator can
copy them. A `[SLACK]` warning at startup lists the integrations. See
[Slack user identity](slack-integration.md#slack-user-identity).

### A weak `/v1` API key stops a production start

*Affects deployments with authorization on that use `/v1` with `eddi.openai-compat.api-key`.* An example key (such
as `sk-eddi-demo`), a key under 16 characters or one with too few different characters is refused. Set a new key
(`openssl rand -hex 32`) and give it to the client. `eddi.openai-compat.allow-weak-api-key=true` lets EDDI start on the
old key while it is set. See [Open WebUI integration](open-webui-integration.md).

### Some LLM providers can only be set up by an administrator

*Affects deployments that use `bedrock`, `gemini-vertex`, `oracle-genai` or `jlama`, or `bedrock` or `vertex`
embeddings.*

- **With authorization on**, only an administrator can add or re-point one of these. Editors get `403`.
- **With authorization on or off**, a model is no longer built when its `type` names one of these four providers only
  through `${vars:…}`. The same goes for a model, region, endpoint, profile, deployment or credential parameter of
  such a provider that comes from a variable editors can write. Write these values literally, and check the judges of
  your model cascades too.

See [Security](security.md#llm-provider-settings-only-an-administrator-may-author).

### Values a model puts into an HTTP call body are escaped

*Affects `httpcalls` that agents use as tools with a JSON, form or XML body.* A template or prompt that already
escapes or percent-encodes these values now encodes them twice: remove that encoding, or set
`"escapeToolArguments": false` on the call and keep it. Leave `{json:serialize(…)}` as it is: it reads the original
value and is not encoded twice. See
[Arguments the model supplies](httpcalls.md#exception-arguments-the-model-supplies-as-an-llm-tool).

### Client context has size limits

*Affects API clients that send large `context` objects.* By default a turn takes 100 entries, 200,000 characters per
value and 500,000 in all; more is refused with `413`. Raise `eddi.conversation.client-context.max-entries`,
`max-entry-chars` or `max-total-chars` if you need it. See
[Size limits](passing-context-information.md#size-limits).

### Saving the model price catalog needs every field

*Affects scripts that call `PUT /administration/model-prices`.* A request with a field missing is refused with `400`.
Read the catalog with `GET`, change it and send all of it back.

### Date filters on knowledge bases need a re-ingest

*Affects knowledge bases you want to filter on `ingestedAt`.* Chunks written before 6.8 carry no numeric ingestion
time, so every date condition leaves them out. Purge and run the ingestion source, send the document again with
`replace=true`, or index a library document again. See [Metadata filters](rag.md#metadata-filters).

### Upgrade every node before using the new 6.8 settings

*Affects mixed clusters and rollbacks to 6.7.* A 6.7 node does not know `evidenceConfig`, knowledge base filters,
the `near-copy` guardrail or correction tasks. Judging from its code (not tested): it ignores unknown fields, so a
filtered search would search everything; it skips an unknown guardrail type on input and output with a warning, so
answers would go unchecked, and refuses to deploy an agent whose `toolCallGuardrails` name one; and it may fail to
read the workspace of a team that holds a correction task. Use these only once every
node runs 6.8, and take them out of use before a rollback.

### Deployment files, installer and Helm chart

| If you run | Do this |
|---|---|
| An install made by `install.ps1` or `install.sh` | Run the current installer once with `-RepairPermissions -EddiDir <folder>` (PowerShell) or `--repair-permissions` (bash); `eddi update` does not do it. See [Security](security.md) |
| The Keycloak overlay | Back up the Keycloak volume, then update: Keycloak moves from 26.8.2 to 26.8.4 |
| Helm with `keycloak.enabled` and your own `keycloak.image` | Update `tag` and `digest` together; the digest wins |
| Helm with `eddi.datastore.externalJdbcUsername` or `externalJdbcPassword` | Write the plain value. One pre-escaped for the old file (a doubled backslash, or two dollar signs before a brace) is escaped again and the login fails |
| The monitoring overlay | Grafana moves from 11 to 13.4.1. Back up its volume first if you keep your own dashboards |
| The Open WebUI demo | Open WebUI moves from 0.6.5 to 0.14.3. Back up its volume first if you want to go back |
