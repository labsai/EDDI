# Metrics & Monitoring

E.D.D.I exposes comprehensive metrics via [Micrometer](https://micrometer.io/) in Prometheus format, covering conversations, tool execution, caching, rate limiting, cost tracking, multi-agent group discussions, scheduled triggers, tenant quotas, audit integrity, and JVM internals.

## Quick Start — Grafana Dashboards

E.D.D.I ships three dashboards that the Kubernetes monitoring component and
`docker-compose.monitoring.yml` provision into Grafana. The compose file also provisions a fourth,
`eddi-cluster-dashboard.json` (uid `eddi-cluster`, 36 panels, NATS cluster mode; see
[Clustering](clustering.md)), which the Kubernetes component does not ship:

| Dashboard | UID | File | Shape | Use it for |
|-----------|-----|------|-------|------------|
| **Operations Command Center** | `eddi-ops` | `eddi-operations-dashboard.json` | 58 panels, KPI strip + 9 rows | The front door. Is the platform healthy, and if not, roughly where. |
| **Full Metrics Reference** | `eddi-metrics-all` | `eddi-full-metrics-dashboard.json` | 240 panels, 28 rows | Every meter E.D.D.I registers. Go here when the number you need is not on the ops dashboard. |
| **EDDI Observability** | `eddi-observability` | `eddi-grafana-dashboard.json` | 16 panels, 6 rows | The original dashboard: Coordinator Health, Pipeline Tasks, Tool Execution, Vault & Security, NATS, HTTP & JVM. |

The Full Metrics Reference covers **every `eddi.*` meter the codebase
registers**, and that is a checked property rather than an aspiration:
`MetricsDashboardCoverageTest` scans the registration sites in `src/main/java`
and fails the build if any meter is queried by no panel. Add a meter without a panel and
`./mvnw test` tells you, naming the meter and the file that registers it. The same
test parses all three dashboards and fails on a query naming a series no meter
produces (a counter without `_total`, a timer percentile with no buckets), on a
duplicate panel id, on a pinned datasource uid or scrape job, and on a rate KPI
that would read "No data" on a quiet system.

All rows but the first are collapsed; open the subsystem you care about. Two
template variables scope every dashboard that has them (the Operations Command
Center and the Full Metrics Reference): the Prometheus **data source** and the
scrape **job**, which lists the jobs that have `process_uptime_seconds`.

**Quiet is 0, not "No data".** Panels over a counter that has never moved fall
back to `0` (`… or on() vector(0)`); ratios and latencies, which have no honest
value without traffic, say why they are empty instead ("no tool calls (1h)",
"no samples yet").

**Alerts.** `docker-compose.monitoring.yml` also loads the shipped alert rules
(`docs/monitoring/eddi-alerts.yml`); see [Prometheus Alerts](#prometheus-alerts).

### Enable Monitoring

```bash
# Docker Compose
docker compose -f docker-compose.yml -f docker-compose.monitoring.yml up -d

# Or via the install wizard
./install.sh --with-monitoring     # Linux / macOS
./install.ps1 -WithMonitoring      # Windows
```

| Service    | URL                        | Credentials    |
|------------|----------------------------|----------------|
| Grafana    | http://localhost:3000       | admin / `GRAFANA_ADMIN_PASSWORD` (default `admin`) |
| Prometheus | http://localhost:9090       | —              |
| Metrics    | http://localhost:7070/q/metrics | —          |

The Grafana login is `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD` — `admin`/`admin` for a plain `docker compose up` (the port is published on `127.0.0.1` only), a generated password in `.env` when the installers set up the stack. Log in with it, then open **Dashboards → EDDI** — the provisioned folder holding all three. Grafana's built-in Home is still the landing page; anonymous access is not enabled.

### Dashboard Sections

| Row | Title | Key Panels |
|-----|-------|------------|
| **KPI Strip** | _(always visible)_ | EDDI up, Uptime, Agents Deployed, Active Conversations, Messages/sec, Tool Success % (1h), Cache Hit % (1h), 5xx Ratio, Tool Cost (last 1h) |
| **Row 1** | Platform Overview & HTTP Traffic | Request rate by status (2xx/4xx/5xx), latency mean and peak, CPU usage, top 10 slowest endpoints |
| **Row 2** | Conversations | Start/end/processing rate, processing duration mean and peak, active gauge, undo/redo, start vs load latency, dead-lettered turns, pending approvals and the oldest one's age |
| **Row 3** | Tool Execution Engine | Success vs failure rate, per-tool execution duration, cached/rate-limited breakdown, per-tool call counts |
| **Row 4** | Tool Cache Performance | Hit rate %, hits vs misses, cache size, get/put duration |
| **Row 5** | Rate Limiting & Cost | Allowed vs denied, denied by tool, total cost, budget exceeded events, cost accumulation, cost by tool |
| **Row 6** | Multi-Agent Group Discussions | Started vs failed, failure rate gauge, discussion duration |
| **Row 7** | Scheduled Triggers | Poll/fire/failed, fire duration, claim conflicts, dead-lettered |
| **Row 8** | Tenant Quotas & Audit | Quota allowed vs denied, denied by type, audit entries dropped, tenant usage, audit queue depth vs capacity |
| **Row 9** | JVM & Infrastructure | Heap/non-heap memory, threads, GC, MongoDB pool, PostgreSQL Agroal pool, NATS messaging, turn executor load, Quarkus worker pool |

> **Database-agnostic**: Row 9 includes panels for both MongoDB (`mongodb_driver_pool_*`) and PostgreSQL (`agroal_*`). Whichever backend is active shows data; the other shows "No data". Both used to be empty on every backend: EDDI builds its own MongoDB client, which `quarkus.mongodb.metrics.enabled` never reached, and Agroal's meters were off. A pool listener on that client and `quarkus.datasource.metrics.enabled=true` now publish them.

### Full Metrics Reference — rows

`Overview` (open by default) · `LLM — Per-call latency, tokens and errors` ·
`Conversations` · `Coordinator & Lifecycle Pipeline` ·
`Tool Execution Engine` · `Tool Cache` · `Tool Rate Limiting` ·
`LLM — Model Cascade & Streaming` · `Guardrails, Counterweights & Masking` ·
`Human-in-the-Loop` · `Group Conversations & Standing Teams` · `Scheduling` ·
`Persistent Memory — Dream & Summarization` ·
`Integrations — MCP, A2A Identity, OpenAI-compatible API` ·
`Capability Registry & Connections` · `Secrets Vault` · `Tenancy, Quotas & Audit` ·
`Platform Operator` · `Cluster mode (when eddi.messaging.type=nats)` · `Backup — Export, Import & Sync` ·
`RAG Ingestion` · `Outbound HTTP` ·
`Runtime context (Quarkus / JVM built-ins)` · `LLM Guardrails` ·
`Model Pricing` · `Team Budgets` · `Conversation Ratings` · `Alerts`

---

## Naming: what the exposition actually looks like

All metrics are served at `/q/metrics`. Micrometer mostly uses **dot notation** in
source (`eddi.tool.cache.hits`) and Prometheus renders it with underscores. The
rules below are worth knowing exactly, because guessing wrong yields a panel that
is silently empty rather than an error. They were verified against Micrometer
1.17.0 with `micrometer-registry-prometheus-simpleclient`, the registry Quarkus 3
pulled in. Quarkus 4 uses `micrometer-registry-prometheus` (Prometheus client
1.x). The rules below still hold, and EDDI's own series kept their names. What
differs from 3.40, checked on a live scrape of Quarkus 4.0.2.1 (2026-12-16, HTTP/1.1
and HTTP/2 requests):
- **Number format:** the `_count` of a timer or summary renders as an integer (`1`, not
  `1.0`), while counters (`_total`) still render as `0.0`.
- **Label sets:** these lost their trailing comma.
- **`jvm_info_total`** became `jvm_total`.
- **`http_server_connections_seconds_active_count` / `_duration_sum`** became `_count` /
  `_sum`.
- **`netty_allocator_pooled_*` and `netty_allocator_memory_pinned`** are gone (Netty 4.2's
  adaptive allocator).
- **`worker_pool_rejected_total`** is no longer published.
- **HTTP connection meters:** `http_server_connections_*`, `http_server_active_connections`
  and `http_server_bytes_*` carry values, and no `tcp_*` series is published. (Quarkus 4.0.0
  and 4.0.1 left the `http_server_*` series at 0 and published `tcp_*` instead,
  [quarkus#58810](https://github.com/quarkusio/quarkus/issues/58810), fixed in 4.0.2.)
- **HTTP/2 requests** are tagged with the path template (`uri="/agentstore/agents/{id}"`), like
  HTTP/1.1 ones (4.0.0 and 4.0.1 used the raw path,
  [quarkus#58978](https://github.com/quarkusio/quarkus/issues/58978), fixed in 4.0.2).
- **Histogram plus percentiles:** a meter that asks for both now publishes only the
  histogram. This one was measured on 4.0.1; no meter in the 4.0.2.1 scrape published a
  histogram, so it was not re-checked.
No shipped dashboard or alert reads any of the changed series.

| Meter | Source name | Prometheus series |
|-------|-------------|-------------------|
| Counter | `eddi.tool.calls` | `eddi_tool_calls_total` |
| Counter, name already ends in `_count` | `eddi.vault.errors.count` | `eddi_vault_errors_count_total` |
| Counter, name already ends in `_total` | `eddi_group_cost_ceiling_hit_total` | `eddi_group_cost_ceiling_hit_total` — **not** doubled |
| Timer | `eddi.pipeline.task.duration` | `_seconds_count`, `_seconds_sum`, `_seconds_max` |
| Distribution summary | `eddi.llm.cascade.confidence` | `_count`, `_sum`, `_max` |
| Gauge | `eddi_agents_deployed` | `eddi_agents_deployed` |
| Tag key with a dot | `.tag("task.id", …)` | label `task_id` |

Tag keys that are already camelCase stay camelCase — `connection.resolve.time`
carries `authType`, not `auth_type`. Only dots are rewritten.

### Timers do not publish percentiles

Every E.D.D.I timer exposes `_seconds_sum`, `_seconds_count` and `_seconds_max`.
Only **two** — `eddi.pipeline.task.duration` and `eddi.llm.request.duration` —
call `publishPercentileHistogram()`, so they are the only ones with a
`_seconds_bucket` series and therefore the only ones where `histogram_quantile()`
returns anything.

Quarkus' own `http.server.requests` publishes no buckets either, deliberately:
it is tagged by `uri`, `method`, `status` and `outcome`, and a percentile
histogram adds about seventy series to each of those combinations. The
dashboards chart HTTP latency as mean and peak instead.

```promql
# Mean over the interval — works for every timer
sum(rate(eddi_tool_execution_duration_seconds_sum[5m]))
  / clamp_min(sum(rate(eddi_tool_execution_duration_seconds_count[5m])), 1e-9)

# Peak — the decaying max, not p100 of the window
max(eddi_tool_execution_duration_seconds_max)

# A true quantile — ONLY for eddi_pipeline_task_duration and eddi_llm_request_duration
histogram_quantile(0.99, sum by (le) (rate(eddi_pipeline_task_duration_seconds_bucket[5m])))
```

`histogram_quantile` over any other EDDI timer returns an empty result, which
Grafana renders as "No data" — indistinguishable from an idle system. If you want
percentiles on a timer, add `.publishPercentileHistogram()` at its registration
site first; it is not free (one series per bucket per tag combination).

### One name, one tag shape

A `PrometheusMeterRegistry` keeps only the **first** tag-key shape registered
under a given metric name and silently drops every later one — no exception, no
log line. Registering `foo` untagged and then `foo{tenant,type}` means the tagged
series never reaches `/q/metrics` at all. (Re-verified for this page against
`micrometer-registry-prometheus-simpleclient` 1.17.1, the registry in the 6.5.0
image, both directly and behind the composite registry Quarkus wraps it in:
the second registration returns normally and the scrape shows only the first
shape.) **Quarkus 4 switched registries:** it uses `micrometer-registry-prometheus`
and builds it with `throwExceptionOnRegistrationFailure()`, so the second
registration now **throws** instead of being dropped. A conflict is no longer
silent, but it fails the code path that registers the meter.

So a metric must be registered with the same tag keys at every call site. Where
you want both a total and a breakdown, tag everything and aggregate at query time
with `sum(rate(...))` — do not add a second untagged counter under the same name.
`TenantQuotaService` had exactly this bug; `TenantQuotaServiceTest`
(`PrometheusExpositionTests`) now pins the exposition against a real scrape,
because a `SimpleMeterRegistry` tolerates the collision and will not catch it.

---

## Metrics Reference

### Conversation Metrics

```text
eddi_conversation_start_count_total         # Conversations started
eddi_conversation_end_count_total           # Conversations ended
eddi_conversation_processing_count_total    # Messages processed
eddi_conversation_load_count_total          # Conversations loaded from DB
eddi_conversation_undo_count_total          # Undo operations
eddi_conversation_redo_count_total          # Redo operations
eddi_conversation_agent_version_switch_count_total  # Conversations moved to another compatible version of their agent
eddi_conversation_generation_upgrade_count_total  # Conversations moved onto the current compatibility generation by upgradeconversations
eddi_conversation_store_conflict_count_total  # Writes refused: another writer changed the conversation first
eddi_turn_idempotency_total                  # Keyed (Idempotency-Key) duplicate requests; tag: outcome (replayed|waited|wait_timeout)
eddi_processing_conversation_count          # Currently active (gauge)
eddi_conversation_abandoned_running         # Turns the agent-timeout watchdog gave up on that are still running (gauge, normally 0)

eddi_conversation_start_duration_seconds    # Start latency (timer)
eddi_conversation_end_duration_seconds      # End latency (timer)
eddi_conversation_load_duration_seconds     # Load latency (timer)
eddi_conversation_processing_duration_seconds  # Processing latency (timer)
eddi_conversation_undo_duration_seconds     # Undo latency (timer)
eddi_conversation_redo_duration_seconds     # Redo latency (timer)
```

### Tool Execution Metrics

```text
eddi_tool_execution_success_total           # Successful executions
eddi_tool_execution_failure_total           # Failed executions, also those the tool reports in its result (see below)
eddi_tool_execution_cached_total            # Cache-served executions
eddi_tool_execution_ratelimited_total       # Rate-limited executions
eddi_tool_execution_timeout_total           # Executions abandoned at their per-tool timeout
eddi_tool_execution_escalation_refused_total  # Calls refused because an email-started turn tried to change a channel or decide an approval (tag: tool)
eddi_tool_execution_sender_role_refused_total  # Calls refused because the email sender role of the turn does not name the tool (tag: tool)
eddi_tool_execution_abandoned               # Timed-out workers still running, nobody waiting (gauge)
eddi_tool_repeat_refused_total             # Repeated identical failing calls refused without running (tags: source, reason)
eddi_tool_arguments_refused_total          # Calls refused before the approval gate because their arguments violate the tool's argumentSchema (tag: source)
eddi_httpcalls_tool_argument_refused_total # httpcall tool request attempts the argument guard refused, before the first send or on a retry after an attempt was sent (`raw_alias` is a template error, refused whatever the value); tagged by reason, not tool (tag: reason = structure | not_json | bare_value | empty | reference | header | raw_alias | path)
eddi_tool_quota_decisions_total            # toolQuotas decisions per call (tags: tool, outcome = allowed | refused | precheck_refused | unavailable | released)
eddi_tool_quota_store_failures_total      # toolQuotas counter-store operations that failed, calls refused fail closed (tag: operation = reserve | precheck | release)
eddi_tool_execution_duration_seconds        # Execution duration (timer)
```

All execution metrics support a `tool` label for per-tool breakdown (except `eddi_httpcalls_tool_argument_refused_total`, which is labelled by `reason` only):
```promql
rate(eddi_tool_execution_success_total{tool="weather"}[5m])
```

A call counts as failed when it threw, timed out or was rate limited, and also when
its result says so: a text starting with `Error:`, an HTTP call's `{"error": …}` or a
status other than 2xx. That is the reading the `tool_result` event, the trace and the
repeat guard use. A result that says the call did not run
(`{"status":"NOT_EXECUTED"}`) is in neither counter. An HTTP tool that often answers
404 therefore has a high failure rate, also in the `EddiToolFailureRatio` alert.

**Which call was slow — tracing.** The duration timer says a tool is slow on
average; a trace says which call, in which turn, and where the time went. With
tracing on (`QUARKUS_OTEL_SDK_DISABLED=false` plus an OTLP endpoint) every tool
call is an `execute_tool <tool>` span with `gen_ai.tool.name`,
`gen_ai.tool.call.id`, `eddi.tool.source` and, when it never reached the tool,
`eddi.tool.cache_hit=true` or `error.type=rate_limited`/`timeout`; a failure the tool
returned in its result is `error.type=tool_error`. While it runs,
EDDI sends that span's W3C `traceparent` to the httpcall, MCP (header and
`params._meta`), A2A or built-in-tool endpoint it calls, so a traced downstream
service shows up as its child. Switch the propagation off with
`eddi.tracing.propagate-outbound=false`. Backends (Jaeger, Tempo, Langfuse, Phoenix)
and the propagation rules are in the
[monitoring guide](monitoring/monitoring-guide.md#sending-traces-to-langfuse--arize-phoenix--jaeger--tempo).

### Tool Cache Metrics

```text
eddi_tool_cache_hits_total                  # Cache hits
eddi_tool_cache_misses_total                # Cache misses
eddi_tool_cache_puts_by_tool_total{tool}    # Cache puts (per tool; there is no untagged variant)
eddi_tool_cache_skipped_oversized_total{tool}  # Results not cached: longer than eddi.tools.cache.max-entry-chars (counter)
eddi_tool_cache_hits_by_tool_total{tool}    # Cache hits, per tool
eddi_tool_cache_misses_by_tool_total{tool}  # Cache misses, per tool
eddi_tool_cache_get_duration_seconds        # Get latency (timer)
eddi_tool_cache_put_duration_seconds        # Put latency (timer)
eddi_tool_cache_size                        # Current entries (gauge)
eddi_tool_cache_bypassed_total              # Calls that skipped the cache (per tool)
```

> `eddi_tool_cache_bypassed_total` counts tool calls where caching was enabled
> but no identity could be derived to scope the entry to, so the cache was
> skipped on both the read and the write side. A sustained non-zero rate means
> tool calls are running without a user id **or** a conversation id and are
> paying full tool cost every time — investigate the caller rather than widening
> the cache scope.

### Rate Limiting Metrics

```text
eddi_tool_ratelimit_allowed_total{tool="..."}  # Allowed calls (per tool)
eddi_tool_ratelimit_denied_total{tool="..."}   # Denied calls (per tool)
eddi_tool_ratelimit_remaining                  # Remaining capacity (gauge)
```

Per-tool and aggregate queries:
```promql
# Per-tool denied rate
rate(eddi_tool_ratelimit_denied_total{tool="weather"}[5m])

# Aggregate allowed rate across all tools
sum(rate(eddi_tool_ratelimit_allowed_total[5m]))
```

### Cost Tracking Metrics

```text
eddi_tool_calls_total                       # Total tool calls
eddi_tool_costs_accrued                     # Cumulative cost in USD since start (gauge)
eddi_tool_budget_exceeded_total             # Budget exceeded events
```

Per-tool breakdown — note the `_total`, which the exposition adds to every
counter. `eddi_tool_calls{tool="weather"}` without it matches no series and
returns an empty result rather than an error:

```text
eddi_tool_calls_total{tool="weather"}       # Calls per tool
eddi_tool_costs_total{tool="weather"}       # Cost per tool
```

> **The total-cost gauge was renamed to `eddi_tool_costs_accrued`.** It used to
> be registered as `eddi.tool.costs.total`, which the exposition renders as
> `eddi_tool_costs_total` — the same name as the `tool`-tagged counter above.
> The Prometheus registry keeps only the first meter registered under a name
> (see [One name, one tag shape](#one-name-one-tag-shape)), so one of the two
> never reached the scrape — the registration returns normally and nothing is
> logged; re-verified on the 6.5.0 registry. `eddi_tool_costs_total` now always means the per-tool counter; take the
> all-tools total from the gauge, or as `sum(eddi_tool_costs_total)`. A dashboard
> or alert written against the old gauge must switch to `eddi_tool_costs_accrued`.

### Group Discussion Metrics

```text
eddi_group_discussion_count_total           # Discussions started
eddi_group_discussion_failure_count_total   # Rounds whose outcome is FAILED (see below), whether or not the discussion stays COMPLETED
eddi_group_discussion_duration_seconds      # Duration (timer)
eddi_group_cost_dollars                     # Cumulative discussion cost (gauge)
eddi_group_cost_ceiling_hit_total           # maxCostPerDiscussion reached
eddi_group_facilitator_moves_total{move,outcome}  # Facilitator moves
eddi_group_member_pause_skipped_count_total # Member turns skipped instead of paused
eddi_group_continue_count_total             # Continuation rounds
eddi_group_followup_count_total             # Member follow-ups
eddi_group_close_count_total                # Conversations closed to further rounds
eddi_group_task_reworks_total               # Tasks VERIFY sent back for rework (maxReworks)
eddi_group_chapter_cache_hit_total          # Document chapters completed from the SUMMARY cache (no member turn)
eddi_group_chapter_cache_miss_total         # Document chapters looked up in the SUMMARY cache and not found
eddi_group_chapter_retried_total            # Document chapters retried once on another member
eddi_group_chapter_capped_total             # Document chapters stopped at maxCostPerUnit
eddi_group_chapter_gap_total                # Document chapters named as a gap in the merge
eddi_group_approved_action_total{outcome}   # phase.onApproved calls: succeeded|failed|outcome_unknown|skipped
eddi_group_verify_unparseable_total         # VERIFY verdicts that could not be parsed (tasks auto-verified)
eddi_group_verify_unanswered_total          # VERIFY passes whose verifier did not answer (tasks failed, not verified)
eddi_group_discussion_unanswered_total{outcome,reason}  # Rounds that ended NO_ANSWER or FAILED, once stored (see below)
eddi_group_vote_tiebreaks_total{policy,resolution}  # HUMAN_DECIDES tie-breaks resolved (human, timeout_none, timeout_moderator)
eddi_group_convergence_judge_duration_seconds{judge,mode,outcome}  # SERVICE convergence judge calls (timer)
```

What the two round counters count. Every round of a discussion, a continuation included, ends
with an `outcome` (`ANSWERED`, `NO_ANSWER` or `FAILED`) and a `reason`; see
[Group Conversations](group-conversations.md).

- **`eddi_group_discussion_failure_count_total`** counts each round whose outcome is `FAILED`:
  member turns ran and none answered because they failed or timed out (`NO_MEMBER_ANSWERED`),
  the run failed with an error (`DISCUSSION_ERROR`), or a TASK approval cycle made no progress
  (`NO_PROGRESS`). It counts the round, not the discussion. A failed continuation of a discussion
  that answered earlier counts, although the discussion stays `COMPLETED`. A `NO_ANSWER` round is
  not a failure and is not counted here: members were all skipped, the synthesis did not answer,
  or no decision was reached. A `DISCUSSION_ERROR` round is counted as soon as its error reaches
  the failure handler, before the stored state is checked, so it is counted even when another
  pod has already stored a cancel (for example a continuation whose configuration fails to load).
  The exception is an error from a member turn that the run sees only after re-reading a stored
  cancel: the run then stops as superseded and is not counted. Settled rounds and `NO_PROGRESS`
  failures are counted only once their result is stored.
- **`eddi_group_discussion_unanswered_total{outcome,reason}`** counts each round that ended
  `NO_ANSWER` or `FAILED`, once that outcome is stored. A round whose result was discarded
  because a cancel won the conditional write is not counted. This includes rounds that fail with an
  error (`DISCUSSION_ERROR`) and no-progress failures (`NO_PROGRESS`). A result rejected at an
  approval gate (`REJECTED_BY_HUMAN`, `APPROVAL_TIMED_OUT`) is not counted.
- **Cut-short rounds.** `TURN_LIMIT_REACHED` and `COST_CEILING_REACHED` are never a `FAILED`
  outcome. A cut-short round is in the unanswered meter under that reason only when it ended
  `NO_ANSWER`. A cut-short round that still answered is in neither meter. A cut-short round
  whose member turns ran and all failed is `FAILED` with reason `NO_MEMBER_ANSWERED`, and so it
  is in both meters.

### Standalone Sub-agent Metrics

```text
eddi_subagents_standalone_cleanup_total{outcome}  # Sub-agents create_sub_agent deployed outside a discussion, per cleanup attempt when their conversation ended or was deleted: deleted, retained, skipped, failed, pending
```

`deleted` is a sub-agent undeployed and permanently deleted. `retained` is one kept by its retain
flag. `skipped` is one left for a later cleanup because its lease was unavailable or degraded,
or it changed while it was being torn down. A skip at purge time is not retried: the purge deletes
the conversation snapshot anyway, so undeploy and delete that sub-agent by hand, as
[Group Conversations](group-conversations.md#sub-agents-outside-a-group-discussion) describes.
`failed` is one whose version or deployment records could not be read or written, or whose
teardown failed. A failure before the undeploy leaves the agent deployed. A failure after it (the
permanent delete) puts its deployment records back, so it is unavailable until the deployment sweep
redeploys it; if putting them back fails too, it stays undeployed (logged as an error) and no
longer counts against the cap until it is redeployed by hand. A skipped sub-agent, and a failed one
that is still or again deployed, counts against its user's
`eddi.dynamic-agents.standalone.max-live-per-user` cap, so a steady rate of either means
sub-agents are accumulating. `pending` is one whose permanent delete failed while the primary
could not say whether it had removed the configuration: its records stay undeployed and the
pending-delete intent recorded before the delete (below) decides later, so until then it does not count against
the cap. The log names each one; the counter carries no conversation or user label.

```text
eddi_subagents_pending_delete_total{outcome}  # Permanent deletes of dynamic sub-agents that the pending-delete sweep owns: intent_failed, recorded, record_failed, cleared, retry_failed, exhausted, abandoned, survived, deferred
```

Before any permanent delete of a sub-agent starts — by the automatic teardown,
`teardown_agent(delete=true)` or a discussion's ephemeral cleanup — the teardown records an *intent*:
a pending-delete marker naming the deployment records it is about to mark undeployed. From then on,
whatever the teardown cannot finish (a failure, a crash part-way, a marker update that fails) is the
sweep's on every node ([Group Conversations](group-conversations.md#sub-agents-outside-a-group-discussion)).
A teardown that finishes clears its intent and counts nothing here. `intent_failed` is an intent
that could not be written: the agent is not deleted that time (the automatic teardown and the
ephemeral cleanup keep it, `teardown_agent` writes its intent before undeploying and answers that
nothing was changed). `recorded`
is a delete that removed the configuration but left the version history or deployment records
behind, and `record_failed` one whose marker could not be updated to say so — the intent written
before the delete still hands it to the sweep, so nothing has to be removed by hand. `cleared` is a
marker whose leftovers were all removed. `retry_failed` is a retry that left something behind; the
marker is tried again after a backoff. `exhausted` is a marker given up on after
`eddi.dynamic-agents.pending-delete.max-attempts` retries: it leaves data for an administrator to
remove by hand, and the ERROR log names the agent and its marker (keyed by the agent id) so the
alert is actionable without an agent label here. `abandoned` is a confirmed marker dropped because
its agent id has a configuration again (read from the primary); nothing more is deleted for it.
`survived` is an intent whose configuration turned out to be still there — the delete never ran, or
failed before it removed anything: the sweep sets each deployment record the teardown marked
undeployed deployed again, but only while that record still carries the write token the teardown
stamped on it, so a deploy or undeploy decided since (by an operator, by `teardown_agent`) stands,
and drops the marker. Only the automatic teardown names records to put back: `teardown_agent` and
the ephemeral cleanup undeployed on purpose, so a `survived` agent of theirs stays undeployed, and
their intent also cancels what an earlier failed teardown of the same agent left to put back.
`deferred` is a marker the sweep left for later because the agent's guard (the cluster lease
teardown, retain and unretain take) was held elsewhere; no attempt is counted. An intent that ends
`exhausted` may name an agent that survived undeployed rather than leftovers: check whether its
configuration exists and redeploy it, or remove what is left. No agent, conversation or user label.

### Standing Team (Cadence) Metrics

```text
eddi_team_cadence_runs_started_total        # Cadence fires that started a discussion
eddi_team_cadence_runs_skipped_total        # Fires skipped (run still in flight, empty backlog, claim lost)
eddi_team_cadence_writebacks_total          # Completed runs written back to the backlog
eddi_team_cadence_claims_reclaimed_total    # Stale claims reclaimed after claim-ttl
eddi_team_cadence_runs_parked_total         # Paused runs parked so a new run could start (hitlConfig.maxPausedCadenceRuns)
eddi_team_handoff_total{trigger,mode,outcome}  # Cross-team handoff attempts (see team-handoff.md)
eddi_group_outcomes_total{outcome}  # Team outcome reports: recorded, duplicate, disabled, invalid, not_found, subject_full (see team-learning-loop.md)
eddi_group_lessons_total{outcome}  # Team lesson consolidation: merged, retired, rejected, skipped_changed, run_completed, run_skipped, run_failed (see team-learning-loop.md)
eddi_team_handoff_intake_total{outcome}      # Intake decisions: approved, approved_edited, rejected
eddi_team_handoff_store_failures_total{operation}  # Store failures while handing off
eddi_evidence_tool_total{operation,outcome}  # Evidence sheet tool calls (see evidence-sheets.md)
eddi_evidence_correction_total{outcome}  # Correction tasks for teams using a changed claim, by handoff outcome
```

### Team Budget Metrics

Per-team monthly budgets ([Team Budgets](team-budgets.md)). All counters are registered at 0, so a
panel shows "no refusals" rather than "no data".

```text
eddi_team_budget_metering_total             # Charges of root-discussion spend to the owning team; tags: outcome (recorded|unavailable|error)
eddi_team_budget_refusals_total             # New work refused for a spent budget; tags: surface (discussion|cadence|followup|handoff), reason (exhausted|tenant|unavailable)
eddi_team_budget_adjustments_total          # Admin changes to a month's cap; tags: kind (set|transfer)
```

### Spend-Control Change Metrics

Writes to the model price catalog and tenant quotas over MCP, and the decisions on the looser ones
([Spend-Control Changes](spend-control-changes.md)).

```text
eddi_spendcontrol_changes_total             # tags: kind (MODEL_PRICES|TENANT_QUOTA), result (APPLIED|PROPOSED|APPROVED|REJECTED|WITHDRAWN|STALE|EXPIRED)
```

### Configuration Change Log Metrics

Rows of the [configuration change history](config-change-history.md), charted in the
`Tenancy, Quotas & Audit` row.

```text
eddi_config_changes_recorded_total          # rows appended, one per configuration write
eddi_config_changes_unbound_total           # rows written with no change context in effect (recorded as SYSTEM); non-zero = a writer path to fix
eddi_config_changes_append_failures_total   # rows that could not be written while the write itself succeeded; alert on it
eddi_config_changes_erasure_check_failures_total  # post-append erasure checks that did not complete: an unreadable check still pseudonymises the row (fail closed); a failed rewrite leaves it naming the actor, logged at error with the row id: re-run that actor's erasure
```

### Input Parser Metrics

The parser's [semantic fallback](semantic-parser.md#semantic-fallback). The counter appears on the
first consultation, so a deployment whose parsers have no `semanticFallback` shows no data.

```text
eddi_parser_semantic_fallback_total         # Turns the dictionaries did not understand that were sent to the embedding model; tags: outcome (match|no_match) — a provider failure, or a consultation skipped during the back-off after one, counts as no_match; not the provider request volume
```

### Scheduled Trigger Metrics

```text
eddi_schedule_poll_count_total              # Poll cycles
eddi_schedule_fire_count_total              # Schedules fired
eddi_schedule_fire_failed_total             # Fire failures
eddi_schedule_fire_skipped_total            # Fires the coordinator dropped without running the turn
eddi_schedule_fire_timedout_total           # Fires interrupted at eddi.schedule.fire-timeout (recorded FAILED, retried)
eddi_schedule_nextfire_exhausted_total      # Fires that completed with no next fire to arm (the schedule is disabled, reason no-next-fire)
eddi_schedule_claim_conflict_total          # Claim conflicts (multi-instance)
eddi_schedule_fire_deadlettered_total       # Dead-lettered schedules
eddi_schedule_fire_duration_seconds         # Fire latency (timer)
eddi_schedule_firelog_pruned_total          # Fire-log rows removed by the retention sweep
```

`eddi_schedule_fire_skipped_total` is neither a success nor a failure. The
coordinator dropped the turn without consuming the input — the conversation was
already IN_PROGRESS or AWAITING_HUMAN — so the schedule is re-armed at its next
cadence with `failCount` untouched, and it will never dead-letter on skips
alone. A skip rate that stays high is therefore the one scheduling problem the
failure and dead-letter counters cannot show you: a
`conversationStrategy=persistent` heartbeat aimed at a conversation that is
never free (a human is chatting in it, or it is parked on a HITL approval) has
its message dropped every single cycle while every other metric stays green.

`eddi_schedule_firelog_pruned_total` counts rows, not sweeps. Flat while the
fire-log table keeps growing means either retention is switched off
(`eddi.schedule.fire-log-retention=0`) or the sweep is throwing — the poller
logs that failure at ERROR.

### User Event Stream Metrics

The per-user stream `GET /me/events` (see [User Events](user-events.md)). Charted
in the **User event stream** row of the Full Metrics Reference. Every value is
per node: in a cluster, sum across pods.

```text
eddi_user_events_connections                # Open /me/events streams on this node (gauge)
eddi_user_events_delivered_total            # Events written to a stream; tag: kind
eddi_user_events_dropped_total              # Events or streams dropped; tag: reason
eddi_user_events_rejected_total             # Streams refused at a cap (429); tag: reason
```

`kind` is the event kind (`approval.pending`, `team.ended`, …). `dropped` has two
reasons: `slow_consumer` (a stream more than `eddi.user-events.buffer-size` frames
behind was closed — its client reconnects) and `dispatch_queue_full` (an event
found the node's fan-out queue full and nobody on this node got it). `rejected`
is `user_limit` (`eddi.user-events.max-connections-per-user`) or `node_limit`
(`eddi.user-events.max-connections`). A steady `user_limit` rate usually means a
client that opens a stream per component instead of one per tab.

### Self-continuation Metrics

Turns an agent starts itself with the reserved `CONTINUE_CONVERSATION` action
(see [Long jobs](long-jobs.md)). Charted in the **Scheduling** row of the Full
Metrics Reference, since every continuation is delivered as a one-shot schedule.

```text
eddi_continuation_scheduled_total           # Continuations armed after a committed turn
eddi_continuation_run_total                 # Continuation turns that ran
eddi_continuation_refused_total             # Continuations ignored or stopped; tag: reason
eddi_continuation_recovered_total           # Decided continuations the recovery sweep armed after a crash
eddi_continuation_deferred_total            # Fires deferred behind a newer decision not yet confirmed armed
```

`reason` is one of `disabled` (the agent sets no `maxContinuations`), `limit`,
`cost_ceiling`, `not_settled` (the asking turn failed, ended or paused),
`group_member`, `shared_discussion` (the turn works for a discussion other people
read; also decided when the schedule fires), `schedule_failed`, and — decided when the schedule fires —
`ended`, `awaiting_human`, `gone` (deleted or erased), `restricted` (GDPR Art.
18), `undeployed`, `interrupted`, `duplicate`, `superseded` (a newer turn decided again since
the schedule was armed), `withdrawn` (a cancel or an end withdrew it, and its schedule was still there or already claimed)
and `owner_mismatch` (the schedule's
user does not own the conversation — a schedule the engine did not mint; alert on
any) and `access_revoked` (enforced workspaces: the owner may no longer use the
agent). Every reason except
`undeployed`, `schedule_failed` and `superseded` ends the chain; a `superseded` fire stops only the
older decision's schedule, while the newer decision carries the job on; an `undeployed` fire is retried with the schedule
backoff and dead-lettered like any failed fire. `schedule_failed` does not by itself
mean the job stopped: while the recovery sweep is on and the decision was stored, the sweep may arm
it later, and it is then counted in `recovered` — though nothing guarantees that it will. With the
sweep off, or no stored decision for it, the chain ends there. A steady `disabled` rate means a
rule emits the action on an agent that never opted in. `duplicate` counts
re-delivered fires that found their turn already ran — the at-least-once
delivery working as designed, not an error.

`recovered` counts continuations a turn decided and committed but never armed —
its node stopped between the commit and the schedule write, or the write kept
failing (`schedule_failed`) — which the recovery sweep then armed (see
[Long jobs → Crash recovery](long-jobs.md#crash-recovery)). It should be near
zero; a steady rate means nodes are dying mid-turn or the schedule store is
failing writes.

`deferred` counts fires of an older decision that waited because a newer turn's decision
was not yet confirmed armed: the recovery sweep had not marked its record handled. The newer
schedule may already be enabled. Each fire is retried 30 seconds later (see
[Long jobs → When a continuation does not run](long-jobs.md#when-a-continuation-does-not-run)).
A few around crashes are expected. A steady rate with no `recovered` beside it does not prove
decisions went unarmed: it can also mean newer decisions are waiting for the sweep to confirm
them, so check the sweep (its WARN logs, `eddi.continuation.recovery.enabled`) first.

### Agent Test Metrics

```text
eddi_agent_tests_runs_total{status}         # Finished agent test runs, by PASSED / FAILED / ERROR
eddi_agent_tests_turns_total                # Turns the runs executed (each a real test-environment turn)
eddi_agent_tests_run_duration_seconds       # Wall time of a run (timer)
```

A run drives real conversations in the `test` environment, so its model and
tool cost also appear in the conversation and cost metrics. See
[Agent Testing](agent-testing.md).

### Tenant Quota Metrics

```text
eddi_tenant_quota_allowed_total             # Slot acquisitions granted (untagged)
eddi_tenant_quota_denied_total{tenant,type} # Quota denials, always tagged
eddi_tenant_quota_unavailable_total{tenant,type} # Refusals caused by the quota store failing, not by a limit
eddi_tenant_usage_conversations_total       # Conversation usage (per tenant)
eddi_tenant_usage_api_calls_total           # API call usage (per tenant)
eddi_tenant_usage_cost_total                # Metered USD charged to the monthly cost budget (per tenant)
eddi_tenant_cost_metering_total{outcome}    # Settle-time cost charges: recorded / over_budget / unavailable / error
eddi_conversation_titles_total{outcome}     # Conversation titles: auto / auto_skipped (already titled) / llm / llm_skipped (owner renamed meanwhile) / llm_empty / llm_busy / llm_refused_budget / llm_refused_unpriced / llm_error / error
eddi_tenant_cost_reservation_total{outcome} # Hard-ceiling reservations (opt-in): reserved / refused / unavailable / release_failed
eddi_tenant_cost_reservation_usd_total{direction} # USD held (held) and given back (released) by those reservations
eddi_llm_spend_refused_total{reason}        # Paid LLM calls skipped by the spend checks — a task's model call, a re-ask, a cascade escalation, a guardrail reprompt, a `classifier` or `judge` guardrail call (tenant_budget / tenant_accounting_unavailable / conversation_ceiling / delegation_accounting_unavailable — a ceiling applies and the stored delegation allowances cannot be read / tenant_check_error — the budget check threw, a defect). Tool calls are counted only when the tool loop stops on the conversation ceiling (conversation_ceiling, delegation_accounting_unavailable) or the tenant budget check throws (tenant_check_error); a tool call refused because the tenant budget is spent or its accounting is unavailable returns an error to the model without incrementing it
```

`eddi_tenant_usage_cost_total` moves whenever a settled turn (or a Dream run) with
**priced** spend is charged to an enabled tenant quota — see
[Tenant Quotas → The monthly cost budget](tenant-quotas.md#the-monthly-cost-budget).
An unpriced model meters $0, so a flat line on a busy deployment usually means
the models carry no `inputPricePer1M` / `outputPricePer1M`. A
[system charge](tenant-quotas.md#charges-the-store-could-not-take) that had to be posted more than once
moves it once, when it is settled. A rising
`outcome="unavailable"` means turns spent money the counter could not record at
the time — the quota store was down when they settled. The amount is carried on the
conversation (`audit:pending_cost`) and charged at its next settle.

Denials carry `tenant` and `type` (`conversation` / `api_call` / `agent` / `cost`);
aggregate at query time rather than expecting an untagged total:

```promql
# One tenant, one limit type
rate(eddi_tenant_quota_denied_total{type="cost", tenant="acme"}[5m])

# All denials
sum(rate(eddi_tenant_quota_denied_total[5m]))
```

> **Upgrade note.** Before this was fixed, the denial counter was *also*
> registered untagged, which — per [One name, one tag
> shape](#one-name-one-tag-shape) — meant the tagged series never reached
> `/q/metrics` and the per-tenant breakdown above did not work at all. After
> upgrading, Prometheus keeps the old label-less samples for its retention window,
> so breakdown queries should filter them out with `{tenant!=""}`. The shipped
> dashboard already does.

`eddi_tenant_quota_allowed_total` counts **slot acquisitions only**. The read-only
gates (`checkAgentQuota`, `checkCostBudget`) deliberately do not touch it, so
`allowed / (allowed + denied)` is not a true accept rate.

`eddi_tenant_quota_unavailable_total` is the *other* reason a request is refused:
the quota store could not answer at all — a driver failure in whichever store is
configured (a `MongoException` in `MongoTenantQuotaStore`, which is the default
backend, or a `SQLException` in `PostgresTenantQuotaStore`) — so the turn is
denied for safety without any limit having been reached. It covers **both** store
calls a gate makes: reading the tenant's configuration and incrementing the
counter. The read runs first, so on a full outage it is the one that fails —
which is why a failing read used to exit as an opaque `500` on MongoDB and to
bypass enforcement silently on PostgreSQL, while only a partial outage (reads up,
writes down) ever reached the counter. It used to be counted on `eddi_tenant_quota_denied_total`
and answered `429` with `Retry-After: 60`, so a database outage looked exactly
like a tenant burning through its allowance on the very graph you would use to
decide whether to raise a limit. It now answers `503`
(`quota_accounting_unavailable`) and carries the same `tenant` / `type` tags, so
the two can sit side by side:

```promql
# Infrastructure, not allowance
sum(rate(eddi_tenant_quota_unavailable_total[5m])) by (tenant)
```

### Coordinator Metrics

```text
eddi_coordinator_active_conversations       # Conversations with a live queue (gauge)
eddi_coordinator_queue_depth                # Total queued messages across all conversations (gauge)
eddi_coordinator_total_processed_total      # Messages processed since start
eddi_coordinator_total_dead_lettered_total  # Turns dead-lettered (failed after they started, or could not be scheduled)
eddi_coordinator_dead_letters               # Dead letters retained right now (gauge; in cluster mode the shared stream's count)
eddi_coordinator_dead_lettered_total        # The same count under the name the shipped alert rules use (both modes)
eddi_coordinator_dead_letters_retained      # The same gauge under the name the shipped dashboards use (both modes)
eddi_runtime_executor_active                # Conversation work running; tag: pool (turn|nested|managed)
eddi_runtime_executor_queued                # Conversation work waiting for a thread; tag: pool
eddi_runtime_executor_max_threads           # Worker pool size (quarkus.thread-pool.max-threads); tag: pool
eddi_turn_rejected_total                    # Turns refused before they were queued; tag: reason (in_flight_limit|conversation_queue = 503 capacity_exceeded, caller_timed_out = 408)
eddi_turn_skipped_total                     # Queued turns dropped unrun; tag: reason (caller_timed_out)
eddi_turn_not_stored_total                  # Turns that ran but are not (verifiably) stored; tag: reason (conversation_too_large|data_rejected|conflict|fenced|conversation_ended|store_failure|outcome_unknown)
eddi_turn_long_term_writes_total            # Deferred long-term memory writes that failed after a stored turn, or were dropped with an unstored one; tag: outcome (failed|discarded|skipped_newer|skipped_erased|skipped_shared_discussion|dropped_shared_discussion)
eddi_conversation_max_in_flight_turns       # The node's resolved eddi.conversation.max-in-flight-turns (gauge; heap-derived with auto)
eddi_datastore_pool_wait_seconds            # Wait for a pooled MongoDB connection, per checkout (timer; PostgreSQL: agroal_blocking_time_*)
eddi_datastore_pool_wait_timeouts_total     # Checkouts that gave up waiting for a connection
```

`queue_depth` rising while `total_processed` flattens is the signature of a
backlog: work is arriving faster than it drains. Both coordinators register the
same seven meters (from their shared base class); `dead_letters > 0` means a turn failed and is waiting for an
operator (list, replay or discard it — see [Coordinator Admin](coordinator-admin.md)).

`dead_lettered_total` counts turns that failed after they had started (alert
`EddiConversationTurnsDeadLettered`); it keeps counting through the
`eddi.coordinator.max-dead-letters` cap and through a purge, while
`dead_letters_retained` is what `GET /administration/coordinator/dead-letters`
lists. Both coordinators register them; in cluster mode the gauge is the shared
dead-letter stream's count, and the console at `/administration/cluster` lists it.

`queue_depth` counts turns waiting behind an earlier turn of the **same**
conversation. The executor gauges count work by where it runs: `pool="turn"` is
the coordinators' turns and `pool="nested"` their pipelines, both on virtual
threads; `pool="managed"` is the bounded worker pool, which now carries deploys,
retention sweeps and the parser endpoint, not turns. `queued{pool="managed"}`
above zero for minutes means that pool is saturated (alert
`EddiExecutorSaturated`). Quarkus' `worker_pool_*` meters do not see this work —
they count only what is dispatched through Vert.x.

Turns are bounded by `eddi.conversation.max-in-flight-turns` instead of by
threads: past it a turn is refused with 503 `capacity_exceeded` and counted in
`eddi_turn_rejected_total{reason="in_flight_limit"}` (alert
`EddiTurnCapacityReached`). A turn holds its place until its task has ended,
persistence included, and a new conversation's start turn counts too, so the
limit is reached slightly before `eddi_processing_conversation_count` shows it:
that gauge drops as soon as the client has its answer.

A refusal at the limit happens before the turn reads anything: the REST and SSE
entry points check capacity before the ownership check and the conversation
load, and a new conversation's start is checked before the access check, the
GDPR restriction read and the agent lookup. A node at its limit spends no
database round trips on turns it turns away, which matters most in a burst,
when every refused client comes back after `Retry-After`. A conversation with more than
`eddi.conversation.max-queued-turns-per-conversation` turns waiting refuses the
next one with `reason="conversation_queue"`. Under load the MongoDB pool is
where a turn's time goes; `eddi_datastore_pool_wait_seconds` shows how long
operations wait for a connection, and `eddi_datastore_pool_wait_timeouts_total`
how many gave up at the effective pool-wait limit: `waitQueueTimeoutMS` when the
connection string sets it, otherwise `eddi.mongodb.max-wait-time-ms` (10 s by
default; `0` leaves the driver's own 120 s).

`reason="caller_timed_out"` counts REST turns whose caller had already given up:
`systemRuntime.agentTimeoutInSeconds` had passed since the request arrived. In
`eddi_turn_rejected_total` the request had used up that time before it reached
the engine, and was answered `408` without queueing a turn; in
`eddi_turn_skipped_total` the turn was queued and dropped when its turn came
(`eddi.conversation.skip-turns-of-timed-out-callers`). Either one rising means
the node takes longer to start a turn than its callers wait: it is overloaded,
so add nodes or shed load earlier with a lower `max-in-flight-turns`.

`eddi_turn_not_stored_total` counts turns that ran but were not stored: the
conversation write failed, or the size guard (`eddi.conversations.max-document-bytes`)
refused it. The caller is answered with `error.code` `TURN_NOT_STORED` instead of
the answer (REST: 507, 422, 410, 409 or 503 by reason; a stream ends with an `error`
event), and the log line names the conversation, the agent and the reason.
`conversation_too_large` means the turn would have pushed the conversation past
its size limit (`eddi.conversations.max-document-bytes`, or the database's own). The
turn was not stored and the stored conversation is unchanged, so a later, smaller
turn can still succeed; once the stored conversation itself is over the limit (an
upgrade can leave existing ones there), each further say turn is refused before it
runs. `data_rejected` is a PostgreSQL data error;
`conflict` and `fenced` are lost races with another writer or node,
`conversation_ended` an end that won the race; `store_failure` (the database did
not confirm the write) and `outcome_unknown` (the watchdog gave up on the turn, or it
failed after its answer) mean the turn *may* have been stored.
`eddi_turn_long_term_writes_total{outcome="failed"}` counts long-term memory
writes that failed after their turn was stored (the next turn tries to make them
up, which can fail again while the long-term store is unavailable);
`outcome="discarded"` counts writes dropped with a turn that was not stored;
`outcome="skipped_newer"` counts make-up writes left out because the stored entry is
newer (another conversation wrote it, possibly between the make-up write's read of the
entry and its conditional write), already holds the same value, or was removed after
that read. `outcome="skipped_erased"` counts make-up writes left out because the user's
data was erased after the conversation changed the memory. `outcome="skipped_shared_discussion"` counts `longTerm` properties that were
not written because the turn answered into a group discussion other people take part in
and the property was not shared with the group
([group-conversations.md](group-conversations.md#discussions-other-people-take-part-in)).
`outcome="dropped_shared_discussion"` counts memories an earlier turn still owed its user
that could not be written when other people joined the discussion; they are lost, and the
log names the conversation. `failed` also counts a member's conversation that gets no
further turn and whose owed memories could not be written.

### Pipeline Metrics

```text
eddi_pipeline_task_duration_seconds         # Per-task latency; tags: task.id, task.type
eddi_pipeline_task_errors_total             # Per-task failures; tags: task.id, task.type, error.type
```

`eddi_pipeline_task_duration` is one of the two EDDI meters publishing histogram
buckets (with `eddi_llm_request_duration`), so `histogram_quantile` gives a real
percentile for it. See [Timers do not publish percentiles](#timers-do-not-publish-percentiles).

### LLM Call Metrics

Emitted by `LlmTelemetryListener` for **every** LLM call, on every provider and on
both the synchronous and streaming paths. Until these existed, the only LLM meters
were the cascade ones below, which `LlmTask` reaches solely under
`if (cascadeActive)` — so an agent naming a single model, which is almost every
agent, produced no LLM latency, token or error signal at all.

```text
eddi_llm_request_duration_seconds           # Provider call latency (timer); tags: provider, model, outcome (success|error)
eddi_llm_tokens_total                       # Tokens consumed; tags: provider, model, type (input|output|cache_read|cache_write|reasoning) — cache_* are subsets of input, reasoning of output
eddi_llm_cost_usd_total                     # Priced LLM spend in USD per model phase; tags: provider, model, source (task|catalog|mixed|unpriced)
eddi_llm_calls_unpriced_total               # Model calls with no price ($0); tags: provider, model, site (llm_task|group_system|document|…)
eddi_llm_pricing_explicit_zero_evaluations_total  # Pricing evaluations at an explicit 0 on a hosted (non-local) provider; tag: provider (a known provider type, else `other`). A partial zero counts too. A call can be priced more than once, so this is not a call count. Their spend is invisible to budgets
eddi_llm_pricing_refused_total              # Calls refused by the strict unpriced policy; tags: site, reason (the policy)
eddi_llm_price_catalog_entries              # Entries in the deployment price catalog (gauge)
eddi_llm_price_catalog_oldest_asof_days     # Age of the oldest asOf in the catalog (gauge)
eddi_llm_price_catalog_load_failures_total  # Failed catalog reads; the last good catalog is kept

eddi_llm_request_errors_total               # Failed calls; tags: provider, model, error (exception simple name)
```

**Tag values are bounded.** `provider` is langchain4j's provider name (`OPEN_AI`,
`ANTHROPIC`, …) or, where langchain4j has no name for the provider and reports
`OTHER` (Jlama and HuggingFace, which used to share `provider="OTHER"`), EDDI's own
model type (`jlama`, `huggingface`). A self-hosted `openai-compatible` endpoint
reports its `serverName` (`vllm`, `llama-server`, …; default `openai-compatible`)
instead of `OPEN_AI`, bounded to 32 characters of `a-z 0-9 . _ -`. `model` keeps its own
series for the first 100 distinct model names a node sees, cut to 128 characters;
every name after that is tagged `model="other"`. A model name can be templated from
a property, and a property can be user input, so an uncapped tag was an unbounded
number of series. Spans keep the real name. A failed call's span carries the error
class and a secret-redacted, 256-character excerpt of the provider's message —
never the raw text or the stack trace, which can echo the request.

**These count attempts, not turns.** `AgentExecutionHelper.executeWithRetry`
re-enters the model on a retryable failure, and each entry dispatches the
listeners again. That is the right granularity for latency — you want the
distribution of actual provider calls — but it means `eddi_llm_request_errors_total`
counts failed *attempts*, and a turn that succeeded on its second try contributes
one error and one success.

**The duration timer publishes percentile buckets.** It is registered with
`publishPercentileHistogram()`, so a Prometheus scrape carries
`eddi_llm_request_duration_seconds_bucket` alongside `_count` and `_sum`, and the
p95 panel on the bundled dashboard works without any extra registry
configuration. A Micrometer timer publishes no buckets by default, and a
`histogram_quantile` query over a series that does not exist renders as an empty
panel — which reads as "no LLM traffic" rather than "this was never published".
The cost is one series per bucket per `provider`/`model`/`outcome`; the tag set is
bounded the same way `eddi_pipeline_task_duration_seconds` is, which makes the
same trade.

**Do not add these to the cascade meters.** A cascading task reports through both:
once here per step, and once through `eddi_llm_cascade_*` tagged by step. They
measure the same calls from different angles.

**`error` is the exception's simple name**, which is what separates a rate limit
from a timeout from a bad request on a dashboard. A wall-clock timeout configured
via the `timeout` parameter reports as `ChatTimeoutException`.

A matching span, `gen_ai.client.inference`, carries the OpenTelemetry GenAI
attributes (`gen_ai.provider.name`, `gen_ai.request.model`,
`gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`). Those conventions are
still Development-status upstream, so the span also carries
`eddi.semconv.schema_version` recording which revision the names came from. Spans
only reach a collector when OpenTelemetry is enabled — it is off by default, see
`quarkus.otel.sdk.disabled` in `application.properties`. The meters above are
always recorded.

### Model Cascade Metrics

Full guide: [model-cascade.md](model-cascade.md).

```text
eddi_llm_cascade_executions_total           # Cascade runs started; tag: agentMode
eddi_llm_cascade_escalations_total          # Moves to a costlier step; tag: reason (low_confidence|timeout|<error type>)
eddi_llm_cascade_accepted_step_total        # Which step answered; tag: step
eddi_llm_cascade_step_errors_total          # Per-step failures; tags: provider, type
eddi_llm_failure_total                      # Failed model calls by failure class: each failed cascade step, and each failed single-model task (a cascade's overall failure is not counted twice); tags: class (TRANSIENT, RATE_LIMITED, QUOTA_EXHAUSTED, AUTH, ...), model (the resolved name, not a ${vars:...} template)
eddi_llm_cascade_ceiling_exceeded_total     # Run cut short; tag: kind (cost|duration|spend — the conversation ceiling or tenant budget refused the next step)
eddi_llm_turn_deadline_exceeded_total       # A layer stopped because the turn deadline left no room; tag: stage (attempt|sleep|attempt_timeout|cascade|tool|httpcall|httpcall_retry)
eddi_llm_cancelled_total                    # An attempt / cascade step abandoned on timeout, or a streamed call stopped because its turn was cancelled; tag: scope (attempt|cascade_step|stream)
eddi_llm_lazy_tools_activated_total         # Tools discover_tools loaded into the request (toolLoadingStrategy LAZY)
eddi_llm_lazy_tools_refused_total           # Calls to a lazily-loaded tool the model had not loaded, refused NOT_EXECUTED before the gate; tag: source
eddi_llm_cascade_tokens_total               # Tokens consumed; tag: provider
eddi_llm_cascade_cost_total                 # Dollars spent; tag: provider
eddi_llm_cascade_step_latency_seconds       # Per-step latency (timer); tag: provider
eddi_llm_cascade_confidence                 # Confidence scores (distribution summary — `_count`/`_sum`/`_max`, no `_seconds`)
eddi_llm_confidence_unusable_total          # Confidences that could not be read, so the step escalated (a task-force bid counts 0.0); tag: source (judge_unavailable|judge_failed|judge_value|structured_output|bid). Counted also when heuristic.fallbackWhenJudgeUnavailable scores the answer instead
```

**`accepted_step` is the metric that says whether cascading is working.** Mass at
`step="0"` means the cheap model is carrying the load, which is the entire point.
Mass at the last step means every turn pays for the cheap attempt *and* the
expensive one.

### LLM Circuit Breaker Metrics

Full guide: [langchain.md](langchain.md#circuit-breaker-skip-a-model-that-keeps-failing). Only recorded for tasks that set `circuitBreaker.enabled`.

```text
eddi_llm_circuit_total                      # State changes of a model's circuit; tags: state (open|half_open|closed), class (INVALID_OUTPUT|BAD_REQUEST|MODEL_NOT_FOUND|AUTH|QUOTA_EXHAUSTED — what opened it; none on a close)
eddi_llm_circuit_skipped_total              # Turns that did not call the model because its circuit was open; tag: class
eddi_llm_circuit_open                       # Gauge: circuits open or half-open on this node right now
```

Every `state="open"` is also one ERROR log line (`LLM circuit OPEN …`) naming the agent, version, provider, model, the class and EDDI's reason (never model output). Alert on `increase(eddi_llm_circuit_total{state="open"}[5m]) > 0`, or on `eddi_llm_circuit_open > 0` for a standing condition. The breakers are per node and in memory: with several nodes, each opens on its own traffic.

### Streaming Metrics

```text
eddi_llm_streaming_downgraded_total         # Fell back to a single chunk; tag: reason
eddi_llm_output_total                       # convertToObject reply parse outcome; tag: outcome (valid|repaired|invalid|empty|schema_mismatch)
eddi_llm_answer_tool_total                  # answerMode "tool" decisions; tag: outcome (reply|text|duplicate|discarded_by_pause|no_reply|collision_dropped|choice_downgraded|choice_downgrade_retry)
eddi_llm_lazy_tools_unloaded_total          # Lazily loaded tools evicted to keep a request within maxToolsInContext
eddi_llm_recovery_total                     # Recovery actions of the LLM task; tags: action, outcome, trigger
                                            #   action=fallback, outcome=served,  trigger=onError|validation   (a turn answered with the configured fallback)
                                            #   action=retry,    outcome=recovered|still_invalid|failed|skipped_budget|skipped_no_time|skipped_cost|skipped_spend|skipped_breaker,
                                            #                    trigger=empty|truncated|content_filter|invalid_json|context_too_long   (a same-model re-ask)
                                            #   action=escalate, outcome=invalid_output|timeout|error|retryable_error|low_confidence, trigger=<reply problem or failure class>   (a cascade step handed over)
                                            #   action=repair,   outcome=recovered, trigger=invalid_json       (a reply parsed only after fence stripping / extraction)
                                            #   action=circuit_skip, outcome=skipped, trigger=<class>          (a model with an open circuit was not called)
                                            # every action also writes one INFO line, "LLM recovery conversationId=... action=..." (see llm-resilience.md)
eddi_llm_stream_text_field_total            # How a streamTextField reached the client, once per task execution that streams
                                            #   to a client and completes postResponse (not a task count); tag: outcome (streamed|single_chunk|not_found)
eddi_llm_stream_retracted_total             # Streamed reply text withdrawn (stream_retracted); tags: reason (retry|guardrail|fallback|replaced),
                                            #   cause (the re-ask trigger, the guardrail type, fallback, or for replaced
                                            #   parse|best_across_steps|rejected|failed|paused)
eddi_llm_streaming_no_partials_total        # Provider streamed, but emitted no partial tokens
eddi_llm_stream_timeouts_total              # EDDI abandoned a stream at its own backstop; tag: path (legacy|tool_loop)
eddi_llm_stream_no_finish_reason_accepted_total # A lenient endpoint's stream completed without a finish reason and was accepted; tag: path
eddi_streaming_active                       # Gauge: SSE streams open on this node; tag: kind (agent|group|openai|a2a)
eddi_streaming_closed_total                 # Native SSE streams ended; tags: kind, reason (completed|failed|cancelled|client_gone|idle_timeout|backpressure|refused)
eddi_streaming_refused_total                # Streams refused because the node was at eddi.streaming.max-concurrent-streams; tag: kind
eddi_streaming_first_token_seconds          # Timer: from opening a stream to its first token; tag: kind
eddi_streaming_disconnect_dropped_total     # Disconnect cancels whose store part was dropped because eddi.streaming.disconnect-queue-capacity was full (the turn's cancel flag was raised regardless)
eddi_llm_stream_idle_timeouts_total         # A stream went silent for streaming.idleTimeoutSeconds after its first event; tag: path (legacy|tool_loop)
eddi_llm_stream_incomplete_total            # A stream ended without a finish reason (a connection that closed mid-answer) and was failed; tag: path (legacy|tool_loop)
eddi_llm_tool_context_evictions_total       # Exchanges dropped to fit the tool-context budget; tag: outcome (within_budget|still_over_budget)
eddi_llm_tool_context_entries               # toolContext block: earlier tool calls shown per turn (distribution summary — `_count`/`_sum`/`_max`)
eddi_llm_tool_context_tokens                # toolContext block: estimated tokens per turn (distribution summary)
eddi_llm_tool_context_dropped               # toolContext block: earlier tool calls that did not fit the budget per turn (distribution summary)
```

`still_over_budget` means eviction ran and the context *remains* too large — the
turn proceeds degraded. A persistent non-zero rate is a configuration problem,
not a blip.

### Attachment Metrics

Full guide: [attachments-guide.md](attachments-guide.md).

```text
eddi_attachment_forwarded_total             # Attachments converted to LLM content
eddi_attachment_reinlined_total             # Extracted text stitched back into history
eddi_attachment_errors_total                # Drops, cap-skips and capability gates
eddi_attachments_quota_rejected_total       # Uploads refused by a quota; tag: scope (conversation, user)
eddi_attachment_derived_stored_total        # Derived files (views of an upload) newly stored; a deduplicated write is not counted; tag: kind
eddi_attachment_derived_bytes_total         # Bytes of those derived files; tag: kind
eddi_attachment_shared_total                # Files shared from one conversation to another; tag: path (delegation, nested_group, group_delegation, …)
eddi_attachment_share_refused_total         # Share requests refused; tag: reason (not_found, depth, shares_per_turn, …)
eddi_attachment_blob_bytes_total            # Bytes a blob backend of large files wrote (direction=in) or handed out (direction=out); tags: backend, direction
eddi_attachment_blob_tombstones_total       # Cumulative failed immediate blob discards (a delete, or an upload that failed), left to the tombstone sweep; never reduced by a sweep, see pendingTombstones for the backlog; tag: backend
eddi_document_images_extracted_total        # Images taken from a PDF into a part's blocks and stored as IMAGE files; one found again under its own id is not counted, a second draw of identical bytes is (the store keeps one copy); tag: origin (EMBEDDED, PAGE_RENDER for a page rendered whole, REGION_RENDER for a rendered figure or table; EMBEDDED_AUDIO counts embedded audio files stored as AUDIO files the same way)
eddi_document_refused_total                 # Document content refused or left out; tag: reason (IMAGE_UNSUPPORTED_FORMAT, IMAGE_TOO_MANY_PIXELS, IMAGE_DERIVED_CAP, IMAGE_QUOTA, IMAGE_PER_DOCUMENT_CAP, AUDIO_TOO_LONG, RENDER_TIMEOUT when a page had nearly the whole eddi.documents.render.deadline-seconds and is not drawn again, RENDER_CUT_BY_TURN when a read ran out of time and brought no rendering, without a page having had that time to itself, TABLE_DERIVED_CAP, TABLE_QUOTA, TABLE_NOT_STORED when a table file was not stored, BRIDGE_CONFIGURATION when a bridge model's restricted provider is pointed by a variable an editor can write, …)
eddi_document_structure_duration_seconds    # Timer: working out a document's structure (its units) when it is not stored yet; tag: strategy (OUTLINE, HEADINGS, PAGES)
eddi_document_blocks_total                  # Blocks put into a message as text and figures; tag: type (TEXT, NOTE, IMAGE, IMAGE_NAMED, IMAGE_OMITTED, TABLE, AUDIO, AUDIO_NAMED, AUDIO_OMITTED, and those of the modality bridge below)
```

The share meters are recorded by `AttachmentShareService`; the full tag lists are in [attachments-guide.md → Sharing between agents](attachments-guide.md#sharing-between-agents--the-rule).

`kind` is one of `MANIFEST`, `MANIFEST_PART`, `TEXT_PART`, `IMAGE`, `TABLE`, `AUDIO`, `PDF_SLICE`, `SUMMARY`, `DESCRIPTION`, `EMBEDDED`. No file name or reference is ever a tag. See [attachments-guide.md → Derived files](attachments-guide.md#derived-files).

The two `eddi_document_*` meters are recorded by `DocumentStructureService` when a part of a PDF is read as blocks with images ([langchain.md → Images in a document's parts](langchain.md#images-in-a-documents-parts)). A `reason` of `IMAGE_` followed by an image decoder's refusal (`UNSUPPORTED_FORMAT`, `TOO_MANY_PIXELS`, `OVER_BUDGET`, `BAD_DIMENSIONS`, `UNDECODABLE`, …) is an image that could not be decoded; `IMAGE_DERIVED_CAP`, `IMAGE_QUOTA`, `IMAGE_PER_DOCUMENT_CAP` and `IMAGE_NOT_STORED` are images decoded but not kept. Embedded audio files ([document-handover.md → Embedded audio files](document-handover.md#embedded-audio-files)) use the same two meters: `origin` `EMBEDDED_AUDIO` for one stored, and `reason` `AUDIO_TOO_LARGE`, `AUDIO_OVER_BUDGET`, `AUDIO_DURATION_UNKNOWN` or `AUDIO_TOO_LONG` for one not read, `AUDIO_DERIVED_CAP`, `AUDIO_QUOTA`, `AUDIO_PER_DOCUMENT_CAP` or `AUDIO_NOT_STORED` for one read but not kept. The modality bridge ([document-handover.md → The modality bridge](document-handover.md#the-modality-bridge)) counts its refusals on `eddi_document_refused_total` too: `BRIDGE_TURN_BUDGET`, `BRIDGE_UNPRICED`, `BRIDGE_SPEND_<refusal>` (the daily spend gate's refusal, e.g. `BRIDGE_SPEND_USER_DAILY_CEILING`), `BRIDGE_TIMEOUT`, `BRIDGE_FAILED` and `BRIDGE_NOT_CACHED` (a text used but not stored), `BRIDGE_PASS_DEADLINE` (the time one request may spend on bridge calls ran out) and `BRIDGE_CONFIGURATION`. Tags are enum names only: never a file name, a caption or a reference.

`eddi_document_structure_duration_seconds` is recorded by `DocumentStructureService` each time it extracts a document's structure (a stored one is reused and not timed), tagged with the split strategy that cut it. `eddi_document_blocks_total` is recorded by `DocumentContentAssembler` when a part of a PDF goes to a model as text and figures ([document-handover.md → How a part reaches the model](document-handover.md#how-a-part-reaches-the-model)): `TEXT` for a text block, `IMAGE` for a figure sent, `IMAGE_NAMED` for a figure only named (the model sees no images), `IMAGE_OMITTED` for a figure left out by a cap, `TABLE` for a table written as a table ([document-handover.md → Tables](document-handover.md#tables)), and `AUDIO`, `AUDIO_NAMED` and `AUDIO_OMITTED` the same three for an embedded audio file. `TABLE_DERIVED_CAP`, `TABLE_QUOTA` and `TABLE_NOT_STORED` on `eddi_document_refused_total` are table files (a long table's CSV, or an `exportTable` file) that were not stored. With the modality bridge: `IMAGE_DESCRIBED` / `IMAGE_NOT_DESCRIBED` and `AUDIO_TRANSCRIBED` / `AUDIO_NOT_TRANSCRIBED` for a figure or audio file whose text was or was not put in, and `IMAGE_DESCRIPTION_CACHED` / `AUDIO_TRANSCRIPT_CACHED` for one taken from the cache, at no cost. A prompt rebuilt for a cascade step does not count again.

### Document Job Metrics

Background document jobs and their sweeper ([scheduling.md → Document job sweeper](scheduling.md#document-job-sweeper)).

```text
eddi_document_jobs_queued                   # Jobs waiting, deployment-wide, as the last sweep on this node counted them (gauge; take the max across nodes)
eddi_document_jobs_running                  # Jobs running, deployment-wide, as the last sweep on this node counted them (gauge)
eddi_document_jobs_cleanup_owed             # Deleted or moved documents, among the jobs the last sweep on this node looked at, whose index chunks could not all be removed yet (gauge)
eddi_document_job_requeued_total            # Running jobs put back in the queue because their heartbeat went stale (a node crashed or stalled)
eddi_document_job_refused_total             # Job requests refused; tag: reason (queued_per_user, queued_deployment, processing_restricted, root_not_found, invalid, unavailable)
eddi_document_job_duration_seconds          # How long one stage of one run of a job took, however it ended (timer); tag: stage (outline, structure, index, summary)
```

A steady `eddi_document_job_requeued_total` rate means runners keep dying or stalling mid-window; jobs that run out of `eddi.documents.processing.max-attempts` end `FAILED`. `eddi_document_jobs_cleanup_owed` staying above zero usually means a document index is unreachable or busy, which the log names; after many deletions it can also be a backlog that a sweep had no time to finish. No tag carries a file name, a reference or a user id.

```text
eddi_document_search_total                  # searchDocument calls that searched a document; tag: mode (lexical, or semantic when a document index answered)
```

```text
eddi_document_summary_cost_total            # Dollars spent on background document summary calls, at the model's prices (unpriced calls add 0)
eddi_document_summary_partial_total         # Summary runs that stopped early (a ceiling, the job's time, a failed call), leaving a partial summary
```

The summary meters are recorded by the `SUMMARY` stage ([document-handover.md → summarizeDocument](document-handover.md#summarizedocumentfile-instruction-units)). A summary served from the cache costs nothing and is not counted. No tag carries a file, a user or the focus.

`eddi_document_search_total` is recorded by `LexicalDocumentSearch` (`mode=lexical`) or `SemanticDocumentSearch` (`mode=semantic`) each time `searchDocument` searches a document's text ([document-handover.md → searchDocument](document-handover.md#searchdocumentfile-query-maxresults)), whether or not anything matched; a call refused before the text is read (the per-turn cap, a query that is too long) is not counted. Neither the query nor the file is ever a tag.

### Document Library Metrics

The personal document library and its tools ([document-handover.md → The personal library](document-handover.md#the-personal-library)).

```text
eddi_document_library_documents_total       # Documents put into a library; tag: scope (self, global, team)
eddi_document_library_refused_total         # Library operations refused; tag: reason (not_found, ambiguous, withheld, not_owned, library_full, scope_not_offered, turn_limit, not_confirmed, not_admitted, unavailable)
eddi_document_library_audit_lost_total      # Team library operations done without an audit record, because the ledger did not take it; no tag
eddi_document_library_reaped_total          # Library documents the reaper deleted; tag: reason (expired, removed, team-expired, orphaned)
eddi_document_library_orphans_total         # Checks of whether a team still exists: grace period started, ended, or could not tell; tag: transition (orphaned, returned, unknown)
```

`eddi_document_library_audit_lost_total` should stay at zero. Above it, the [team library audit trail](audit-ledger.md#team-library-records) has gaps.

`eddi_document_library_documents_total` is a counter of saves, not a gauge of what the libraries hold: the attachment store has no deployment-wide count of library documents, and a count kept per node would be wrong after a restart and across nodes. A rising `library_full` rate means users hit `eddi.documents.library.max-per-user` or `.max-total-bytes-per-user`; `withheld` counts files of a turn an input guardrail refused that an agent tried to save or open. `eddi_document_library_reaped_total` counts deletions by the hourly `document-library-reaper` ([scheduling.md](scheduling.md#document-library-reaper)): `expired` for retention, `removed` for soft-removed documents purged after the grace period, `team-expired` for a team's retention, `orphaned` for documents of a team that no longer exists. `eddi_document_library_orphans_total` counts team libraries whose grace period started (`orphaned`) or ended because the team is back (`returned`), and checks that could not tell (`unknown`, once per library and pass): a steady `unknown` rate means the user directory is off, unreadable or empty, and that no library of a vanished team is ever cleaned up. Alert on `orphaned`: the documents are deleted when the grace period ends. No tag carries a title, a document name, a reference or a user id.

On `eddi_document_library_refused_total`, `not_confirmed` is an add to a team's library without the member's own confirmation, and `not_admitted` an opening of a team document in a conversation, or by an agent, that it may not reach.

### Outbound HTTP Metrics

Requests through the outbound HTTP facade: the built-in tools, the RAG crawler, OAuth token requests, attachment downloads, A2A peers and Slack (profile `default`), and remote agent sync (profile `internal-peer`). `httpcalls` and the LLM providers use their own clients and report nothing here until they migrate. Settings: [configuration-reference.md](configuration-reference.md#outbound-http-client).

```text
eddi_http_outbound_requests_total           # Exchanges, a redirect chain counted once; tags: profile, engine (jdk|vertx), method, status (2xx..5xx|none), outcome (success|blocked|timeout|error)
eddi_http_outbound_duration_seconds         # Exchange time, to the end of a buffered body or the headers of a streamed one; tags: profile, engine, outcome
eddi_http_outbound_blocked_total            # Refused by policy; tags: profile, reason (ssrf|cap|redirect)
eddi_http_outbound_bytes_total              # Response body bytes read into memory or a file; tag: profile
```

Target hosts are never a tag: most targets are chosen by a user or a model, and a tag per URL would be unbounded. A rising `reason="ssrf"` rate means something keeps steering tools at internal addresses.

### TLS Key Exchange Metrics

Read once at startup from the JVM's default TLS parameters, which every client that leaves the named groups at the JDK default uses (see [cryptography.md → TLS key exchange](cryptography.md#tls-key-exchange)).

```text
eddi_tls_hybrid_kex_available               # 1 when the default named groups include a hybrid post-quantum group (name contains MLKEM), 0 when not (gauge, 1|0)
```

It says what EDDI **offers**, not what a peer chose: a server without the hybrid group still gets a classical one. `0` means the JDK has no hybrid group (a run outside the production image) or a `jdk.tls.namedGroups` setting dropped it; the startup log names the effective list.

### HITL Metrics

Full guide: [hitl.md](hitl.md).

```text
eddi_hitl_pause_count_total                 # Turn-level pauses; tag: surface
eddi_hitl_resume_count_total                # Turn-level resumes; tag: surface
eddi_hitl_timeout_count_total               # Approvals that expired unanswered
eddi_hitl_timeout_arm_failures_total        # Timeouts that could not be scheduled at pause time, or that crash recovery could not re-arm because reading the pause's timeout rows kept failing (nothing written; an armed timeout for the pause still fires, and without one the pause waits for a human); tag: surface (regular, group, group-human) — a later recovery pass re-creates them
eddi_hitl_timeout_undecidable_total         # Timeout decisions that can never apply (the stored plan changed, or a group discussion lost its email approval gate); tags: surface (regular, group, group-human), reason (email_gate_lost: the paused discussion was cancelled; unbound_email_gate_lost: an older build's row names no pause, so it was NOT cancelled; plan_changed: the pause was cancelled; unbound_plan_changed: an older build's row names no pause, so it was NOT cancelled — under a finite policy recovery arms a bound timeout about an hour later, a single node at its next start; under WAIT_INDEFINITELY nothing automatic ends it, a person must cancel it)
eddi_hitl_timeout_rearmed_spent_total       # Timeouts that fired and completed while their pause still waits, re-armed an hour later by crash recovery; tag: surface
eddi_hitl_decision_not_applied_total        # Accepted decisions that were not, or not completely, carried out, so their pause was put back (audience_changed: ended); tags: surface (regular), reason (store_failed: the database or the execution journal failed; lease_lost: the resume lost its cluster lease; dropped: it was dropped before it ran; audience_changed: somebody joined the group discussion while a member's turn waited, so the turn ended), decider (timeout: an expired AUTO_APPROVE/AUTO_REJECT; other: anyone else)
eddi_hitl_tool_pause_count_total            # Per-tool-call pauses
eddi_hitl_tool_resume_count_total           # Per-tool-call resumes; tag: verdict
eddi_hitl_tool_guard_count_total            # Guard evaluations; tag: guard
eddi_hitl_rule_matched_total                # Approval rules that matched; tag: match
eddi_hitl_revision_total                    # Rejected rule pauses under onRejection: REVISE; tag: outcome
eddi_hitl_decision_total                    # Decided HITL units (answer, tool call, phase, task); tags: surface, outcome, channel
eddi_hitl_edit_chars                        # Summary: characters an approver changed per edit; tag: kind
eddi_hitl_answer_edit_total                 # Approved rule-pause answer edits; tag: outcome (applied, screened_out, config_drift, redacted_content)
eddi_hitl_approval_context_render_total     # approvalContext blocks rendered at pause commit; tags: outcome (ok, empty, failed, too_large), surface (regular, group)
eddi_mcp_hitl_pending_listed_total          # Pending approvals listed via MCP; tag: surface
eddi_mcp_hitl_decision_total                # Decisions via MCP; tags: surface, verdict
eddi_mcp_hitl_cancelled_total               # Cancellations via MCP; tag: surface
eddi_mcp_session_refused_total              # MCP requests that named a session another account opened; answered 404
eddi_slack_hitl_notify_total                # Slack approval cards for hitlConfig.notify.slack; tag: outcome (posted, duplicate, failed, no_integration, no_channel, no_token, resolved)
```

```text
eddi_hitl_pending                           # Conversations waiting for a human right now (gauge)
eddi_hitl_pending_oldest_age_seconds        # How long the oldest of them has waited (gauge)
```

The two gauges read the backlog from the conversation store every
`eddi.hitl.metrics.refresh-interval` (default 60 s) — a bounded, projected read
of at most 1000 rows, never on the scrape thread. Every replica reports the
store-wide number, so aggregate with `max`, not `sum`; past 1000 pending
approvals the count saturates, while the oldest age stays exact (the store
lists the oldest pauses first, so the cap drops the newest). They read `NaN` until the first refresh and
after a failed one. Pauses minus resumes, the old way of estimating the backlog,
reset with every restart and never saw pauses taken before it; alert on
`eddi_hitl_pending_oldest_age_seconds` instead (`EddiApprovalWaitingLong`).

**Oversight — approval analytics, sampled audit, earned autonomy** ([hitl-oversight.md](hitl-oversight.md)). No meter carries
an agent or category tag; the per-category numbers are in `GET /hitl/analytics/summary`.

```text
eddi_hitl_decision_latency_seconds          # Timer: how long a pause waited for its decision; tags: surface, pause_type
eddi_hitl_decision_projection_failures_total # Decision units that could not be stored for analytics (a rebuild repairs them)
eddi_audit_sample_total                     # Allowed calls considered by the sampled audit; tag: outcome (sampled|capped|dropped|skipped)
eddi_audit_sample_review_total              # Sample verdicts; tag: verdict (OK|FLAGGED)
eddi_audit_sample_expired_total             # Samples that expired unreviewed — an oversight-capacity signal
eddi_audit_sample_pending                   # Samples waiting for review, store-wide (gauge)
eddi_autonomy_recommendation_total          # Recommendations opened; tag: kind (PROMOTE|REVERT)
eddi_autonomy_promotion_applied_total       # Recommendations a human applied
eddi_autonomy_demotion_total                # Categories suspended; tag: trigger (REASON_CODE|SAMPLE_FLAGGED|MANUAL)
eddi_autonomy_suspension_active             # Categories suspended right now, store-wide (gauge)
eddi_autonomy_suspension_gated_total        # Calls the suspension overlay gated
```

**Email notifications** ([hitl.md → Email notifications](hitl.md#email-notifications)):

```text
eddi_email_outbound_total                   # Mail EDDI sends, by outcome; tags: kind (notify|notice|reply|self_test), outcome (sent|retry|failed|suppressed|not_allowed|rate_limited; for reply also throttled|refused|bounced|bounce_unverified|cc_bounced|no_output|held), signed (true only for a message that left S/MIME-signed)
eddi_email_ledger_pending                   # Email ledger rows not yet sent, failed or suppressed (gauge)
```

`outcome=retry` counts a deferred attempt that will be retried with backoff; `failed` a row given up on (a 5xx
refusal, or the last of `eddi.email.outbound.max-attempts`); `suppressed` a notification not sent because its pause
was decided first; `not_allowed` a recipient outside `eddi.mail.notify.allowed-recipient-domains`; `rate_limited` a
recipient over `eddi.mail.notify.max-per-recipient-per-hour` (a sustained rise means something keeps an agent pausing). The gauge is read store-wide on every ledger sweep (`eddi.email.ledger.sweep-interval`, default
30 s), so aggregate with `max`; it reads `NaN` until the first sweep and after a failed one. No tag carries an
address, an agent or a conversation.

**Mail sender authentication** ([security.md → Mail Sender Authentication](security.md#mail-sender-authentication--dkim-and-dmarc)):

```text
eddi_email_auth_total                       # Verdicts of DKIM + DMARC alignment; tag: result (aligned_pass|pass_unaligned|fail|none)
eddi_email_dns_lookups_total                # TXT lookups for DKIM keys and DMARC records; tags: result (found|not_found|tempfail|budget_exhausted|oversize|invalid_name), cached (true|false)
eddi_email_dkim_signatures_total            # DKIM signatures whose published key was read; tags: algorithm (rsa-sha256|ed25519-sha256), key_bits (256|<1024|1024-2047|2048-3071|3072-4095|4096+), outcome (pass|fail|testing)
```

`eddi_email_auth_total` counts the verdicts for all mail the selected instances processed, so it shows whether your
correspondents can be authenticated at all: if most mail is `none`, it comes from senders that do not sign (only an aligned pass is authenticated); a rise in `fail` is
tampered, forwarded or list mail, or forged mail — **or a DNS problem**: a key lookup that fails temporarily or runs
out of budget (`tempfail` / `budget_exhausted` below) is counted as `fail` too when no signature passes. If a signature
passes, DMARC alignment determines the verdict: an aligned signature yields `aligned_pass` (never temporary), and an
unaligned signature yields `pass_unaligned`. A caller can retry a temporary verdict, so a `fail`
rise that comes with a rise in `tempfail` points at DNS, and one that comes with `budget_exhausted` at the lookup
limit, rather than at the senders. An unexpected error inside the verifier is counted as `fail` as well (the mail is
treated as unauthenticated, not retried) and logs the WARN `Sender authentication failed internally`, so a `fail` rise
with neither DNS signal is worth checking against that log before blaming the senders. No tag carries a domain or an
address. For
`eddi_email_dns_lookups_total`, `cached=true` is an answer served from the cache (no query sent); a sustained
`tempfail` means TXT lookups are failing temporarily, of which an unreachable resolver (`eddi.email.dns.servers`) is
one possible cause; `budget_exhausted` is a local limit, not a DNS failure: a message needed more DKIM key and DMARC
record lookups than `eddi.email.dns.max-lookups-per-message` allows, and the lookups past it were not sent.

`eddi_email_dkim_signatures_total` shows what your correspondents' signatures rest on: how much mail is signed with
`ed25519-sha256` (`key_bits="256"`) or with RSA keys of 1024 to 2047 bits, the classes [Cryptography](cryptography.md)
flags. It counts each signature whose key was read, so a key that was never found or could not be parsed is absent.
RSA keys EDDI refuses for their size are counted too, as `outcome="fail"`: below 1024 bits in `key_bits="<1024"`, and
above 8192 bits (or with an oversized exponent) in `key_bits="4096+"`. Filter on `outcome="pass"` to see which algorithms and key sizes the cryptographically passing signatures use (the counter says nothing about DMARC alignment: a valid signature on an unaligned domain is counted `pass` here and classified `pass_unaligned` elsewhere); the `fail` series also holds forged and tampered mail. The algorithm tag is EDDI's name for
what it checked, never the sender's `a=` text. EDDI refuses neither `ed25519-sha256` nor RSA of 1024 bits or more: the
counter is for deciding, not enforcing.

**Email channel** ([email-integration.md](email-integration.md#metrics)):

```text
eddi_email_inbound_total                    # Inbound mail by outcome; tags: integration, transport (imap|graph), mode (trigger|conversation), outcome (processed|duplicate|unauthenticated|unauthenticated_preamble|blocked|loop|bounce|throttled|budget|too_large|gone|parse_error|deferred|unroutable|not_addressed|failed)
eddi_email_poll_duration_seconds            # One mailbox poll (timer); tags: integration, transport, mode, outcome (ok|error)
eddi_email_poll_cursor_resets_total         # Cursors that could not be continued (IMAP UIDVALIDITY change, an expired Graph delta token); tags: integration, transport, mode
eddi_email_poll_marked_total                # Processed mail marked in the mailbox; tags: integration, transport, mode, result (flagged|moved|flagged_not_moved|nothing)
eddi_email_ledger_stranded_recovered_total  # Claims given back and submitted turns resolved after a crash; tag: outcome (requeued|done|failed|awaiting_human|lost|resubmitted|reply_rebuilt)
eddi_email_outbound_latency_seconds         # Conversation mode: from a reply being queued to the relay accepting it, retries included (timer); tag: kind (reply)
eddi_email_outbound_recipients              # Conversation mode: envelope recipients of a sent reply — 1, or 1 plus its copies under replyAudience: thread (distribution summary)
eddi_email_outbound_cc_capped_total         # Thread replies answered to the sender alone because they had more than maxReplyRecipients copies
eddi_email_suppressions_total               # Addresses added to an integration's suppression list; tag: reason (bounce)
eddi_email_smime_certificate_days_left      # Days until an email integration's S/MIME signing certificate expires, negative once expired (gauge, set by the daily check); tag: integration
```

`integration` is the channel integration's resource id, never an address. `processed` means a turn was submitted;
`deferred` mail stays in the mailbox and is retried by a later poll (a temporary authentication result, an agent that
is not deployed, a busy conversation); `throttled` and `budget` mail waits for the next UTC day or the next poll, and
the integration's owners hear about it once a day (`eddi_email_outbound_total{kind="notice"}` when a system mailer is
configured). `gone` is a mail deleted between being listed and being fetched (a Graph delta entry whose message
no longer exists); it is settled rather than retried. Every refusal (`unauthenticated`, `unauthenticated_preamble`, `blocked`, `loop`, `too_large`, `gone`, `parse_error`, `unroutable`) is recorded
in the email ledger and never answered. `unauthenticated_preamble` is usually genuine mail that fails only because the
sender's client wrote a MIME preamble and their provider does not sign `Content-Type` (see
[Email Integration](email-integration.md)); a signed mail whose `Content-Type` was swapped looks the same, which is why
it is refused. A steady count from the same senders usually names senders who cannot reach the mailbox. A
`poll_duration` with `outcome=error` is a failed poll (connection, login,
folder); the integration backs off on its own. `poll_marked{result="nothing"}` means the server takes no custom
keywords (Exchange Online, some hosters) and no move is configured: polling continues on the cursor and the ledger, and
`processedAction: move:<folder>` is the fix. `stranded_recovered{outcome="requeued"}` is a claim whose node died before
anything left EDDI — the mail was processed again; `outcome="lost"` is mail whose node stopped while starting its
conversation: it is not run again, and the integration's owners get the `lost` notice; `outcome="resubmitted"` is a
mail whose conversation was started but whose own turn never ran — it is found again in the mailbox and run once;
`outcome="reply_rebuilt"` is a conversation-mode reply the dead node had not queued, rebuilt from the conversation.

Conversation-mode replies are `eddi_email_outbound_total{kind="reply"}`: `retry` a deferred attempt, `failed` a reply
given up on (the owners get the `reply_failed` notice, or `reply_unconfirmed` when no outcome of its submission was recorded), `suppressed` a reply to an address on the suppression list
(or a pause decided before its notice went out), `throttled` a conversation over `maxRepliesPerThreadPerHour` — a
sustained rise is usually a mail loop — `refused` a reply the recipient rules did not allow (for example an
integration switched to trigger mode while a retry was pending), `bounced` a sent reply a proven delivery report failed,
`bounce_unverified` a recipient that a report nothing proves calls undeliverable (counted once per reply and recipient), and
`no_output` a turn that had nothing to say. `eddi_email_suppressions_total` counts the addresses put on the suppression
list: by a proven permanent bounce at once, for an unproven report only when an administrator confirms it. The list is read and cleared through `GET`/`POST /channelstore/channels/{id}/email-suppressions[/clear]`.

**Microsoft Graph** (the shared Graph client: every call it makes, whichever feature makes it):

```text
eddi_microsoft_graph_requests_total         # Graph calls by outcome; tags: operation (mail.delta|mail.mime|mail.move|mail.send|mail.folder|mail.folder.create|mail.find|mail.canary), outcome (success|throttled|unauthorized|forbidden|not_found|cursor_invalid|bad_request|server|credential|policy|too_large|timeout|transport)
eddi_microsoft_graph_throttled_total        # 429/503 answers and calls refused for want of a per-mailbox slot; tag: operation
```

A call retried after throttling counts once as `success` (or `throttled` when the budget ran out) and once per throttled
answer in `eddi_microsoft_graph_throttled_total`. A steady `forbidden` on `mail.delta` or `mail.mime` is a mailbox the
app may no longer read (an Exchange role removed); `cursor_invalid` on `mail.delta` is a delta token Graph gave up,
which restarts the scan (`eddi_email_poll_cursor_resets_total`).

### Source Watch Metrics

[source-watch.md](source-watch.md). No metric carries an integration, URL or title.

```text
eddi_watch_polls_total                      # Polls of one watch; tag: outcome (ok|partial|failed|interrupted|not_found)
eddi_watch_poll_duration_seconds            # One poll, reading and delivering (timer)
eddi_watch_items_total                      # Items by what was made of them; tag: result (new|changed|filtered|baseline|overflow)
eddi_watch_deliveries_total                 # Deliveries; tags: target (agent|group|backlog|none), outcome (started|temporary|permanent|retry|failed)
eddi_watch_pending_items                    # Items waiting for delivery, across the deployment (gauge; every node reports the same number)
eddi_watch_possible_gaps_total              # Reads that contained no known item: the feed moved faster than the poll interval
```

### Platform Operator Metrics

```text
eddi_operator_write_approval_total          # Gated operator writes; tag: decision
eddi_operator_gate_verified                 # Write gate is verified and active (gauge, 1|0)
eddi_operator_gate_last_verified_timestamp_seconds # When this process last received a verified report (epoch s; 0 = never)
eddi_operator_canary_total                  # Canary probes of the write gate
eddi_operator_canary_duration_seconds       # Canary probe latency
```

`eddi_operator_gate_verified` dropping to `0` means the Platform Operator's
human-approval gate is no longer proven — treat it as a security alert. It also
reads `0` before any report has arrived (a deployment that never activated the
operator), so the shipped rule `EddiOperatorGateRegressed` fires on the
transition — verified by the running process, unverified now — not on the value.
`eddi_operator_gate_last_verified_timestamp_seconds` records when this process last
received a verified report (0 until it has). Both gauges restart at `0` on every
boot, so a restart alone is not a regression, while a regression minutes after a
restart still pages. Both gauges exist from startup.

### Prompt & Guardrail Metrics

```text
eddi_snippets_cache_hits_total              # Prompt-snippet cache hits
eddi_snippets_cache_misses_total            # Prompt-snippet cache misses
eddi_counterweight_activation_count_total   # Counterweight activations; tag: level (normal|cautious|strict|unknown)
eddi_counterweight_strict_downgraded_total  # strict downgraded because the model could not honour it
eddi_identity_masking_applied_total         # Identity-masking passes applied
eddi_guardrail_toolresult_count_total       # Tool results screened by the tool-result guardrail, whole and before truncation (a `summarize` summary is screened and counted again); tags: action, source (a null source reads as `unknown`)
eddi_guardrail_triggered_total              # An LLM task's input/output/tool-call guardrail fired; tags: phase (input|output|tool_call), type, action (block|redact|reprompt|warn|require_approval)
eddi_guardrail_toolcall_decisions_total     # One tool call screened by toolCallGuardrails; tags: stage (live|resume), outcome (allowed|rewritten|blocked|reprompted|undecided|approval_required)
eddi_guardrail_classifier_duration_seconds  # Timer: one `classifier` guardrail evaluation (outcome=spend_refused makes no provider call); tags: provider (a registered provider type, or unknown|unsupported), outcome (safe|unsafe|unparseable|unavailable|timeout|spend_refused)
eddi_guardrail_judge_duration_seconds       # Timer: one `judge` guardrail evaluation (outcome=spend_refused makes no provider call); tags: provider (a registered provider type, or unknown|unsupported), outcome (pass|fail|unparseable|unavailable|timeout|spend_refused)
```

`eddi_guardrail_triggered_total` counts findings, not evaluations: a guardrail that
passes the text records nothing. Unknown guardrail types are skipped before they are
counted, so `type` only ever carries a registered guardrail. See
[Input and Output Guardrails](guardrails.md).

### Conversation Rating Metrics

```text
eddi_conversation_ratings_total             # Ratings people gave; tags: kind (conversation|message), scale (THUMBS|FIVE_STAR), bucket (low|neutral|high), agentId
eddi_conversation_ratings_normalized        # Distribution summary of the normalized score (0..1); tags: agentId, kind (_count, _sum, _max)
eddi_conversation_ratings_withdrawn_total   # Ratings withdrawn by the person who gave them; tag: kind
```

The counter measures rating *events*: a person who changes a rating counts twice.
The current state — one rating per conversation and per reply — is what
`GET /ratings/summary` reports. `bucket` is `low` below a normalized 0.4 (one or
two stars, thumbs down), `neutral` below 0.6 (three stars) and `high` otherwise.
See [Conversation Ratings](conversation-ratings.md).

### Alert Metrics

```text
eddi_alerts_fired_total             # Alerts recorded; tag: source (RATING|CONVERSATION_ERROR|OUTPUT_MATCH|HEALTH|WATCH|digest)
eddi_alerts_deduplicated_total      # Alerts folded into an earlier one of the same rule, agent and conversation in the same window
eddi_alerts_throttled_total         # Alerts held back past the rule's cap (for its digest, or the inbox only)
eddi_alerts_deliveries_total        # Delivery attempts; tags: type (slack|webhook), outcome (success|failure|gave_up)
eddi_alerts_digests_total           # Digests created (see eddi_alerts_deliveries_total for send outcomes)
eddi_alerts_dropped_total           # Alert work dropped because a queue was full; tag: reason (queue_full: evaluation dropped; delivery_queue_full: first send left to the maintenance pass)
eddi_alerts_queue_depth             # Gauge: work waiting for the alert worker
```

No tag carries an agent id (a rule over every agent would mint a series per agent).
`eddi_alerts_dropped_total` should stay at zero; anything else means the alert
worker cannot keep up — see [Alerts](alerts.md#operating-alerts). A Grafana alert
rule on `outcome="gave_up"` is in the
[Monitoring Guide](monitoring/monitoring-guide.md#alerting-on-alert-delivery).

### Slack Metrics

```text
eddi_slack_thread_replies_ignored_total   # Unmentioned thread replies dropped because the bot takes no part in the thread
eddi_slack_late_answers_total             # Turns that outlived the wait; tag: outcome (posted|failed|expired)
```

`eddi_slack_thread_replies_ignored_total` is not an error: it is the rule "the bot answers an unmentioned
thread reply only in a thread it already takes part in" working. A high rate means the Slack app receives a lot
of conversation between people (`message.channels` is subscribed); none of it reaches a model. See
[Slack Integration](slack-integration.md#when-the-bot-answers).

`eddi_slack_late_answers_total` counts the turns that did not finish within `eddi.slack.request-timeout-seconds`:
`posted` — the answer was posted to the thread when the turn completed; `failed` — the turn ended in an error and the
thread got a failure notice; `expired` — the turn was still running after `eddi.slack.late-answer-window-seconds`
and the thread was told to ask again. A steady `expired` rate means turns routinely run longer than both limits.
The series of an outcome appears with its first count, so a query over an instance that has had no late answer
finds none. An observer's turn is never deferred and is not counted here.
See [Slack Integration](slack-integration.md#slow-answers).

### Agent Health Metrics

```text
eddi_health_recorded_total          # Agent Health turn rows written
eddi_health_dropped_total           # Turn records lost; tag: reason (queue_full|store_error|shutdown|erased|orphaned)
eddi_health_queue_depth             # Gauge: turn records waiting for the health worker
eddi_health_rollup_duration_seconds # Timer: one pass of the health-rollup system job
eddi_health_rollup_days_total       # Agent days the rollup recomputed
eddi_health_rollup_rows_total       # Daily rows the rollup wrote
eddi_health_rollup_failures_total   # Agent days whose rollup failed (retried next pass)
eddi_health_rollup_pending          # Gauge: agent days waiting for the rollup (read from the shared queue, cached 10 s)
eddi_health_rollup_lag_seconds      # Gauge: age of the oldest waiting agent day (same)
eddi_health_outcomes_sessions_total # Session outcome rows the outcome evaluation wrote (each re-evaluation counts again)
eddi_health_outcomes_failures_total # Conversation evaluations that failed, also those the erasure guard refused while an erasure ran (the feed retries them for up to an hour, then with their next change or due time)
eddi_health_outcomes_lag_seconds    # Gauge: how far the outcome evaluation's watermark is behind the clock (shared state, cached 10 s)
eddi_health_events_total            # Business events of health-outcomes webhook targets; tag: outcome (accepted|duplicate|refused|matched|expired|restricted|erased)
eddi_health_outcomes_rating_overflow_total # Rating changes the outcome hand-off queue had no room for, or whose mark the store refused; tag: result (deferred = marked once it catches up or at the node's next pass | dropped = lost — the deferred set was full, with a rate-limited WARN, or a shutdown could not keep it for the next pass | trimmed = kept by a shutdown, then removed as the oldest beyond the 50,000 kept marks, with a WARN; all should stay at zero)
```

No tag carries an agent id. `eddi_health_dropped_total` should stay at zero for its first three reasons:
`queue_full` means the health worker cannot keep up with the turn rate (raise
`eddi.health.queue-capacity` or look at the datastore's latency), `store_error`
that writes fail, `shutdown` that rows were offered while the node stopped. `erased` and `orphaned` are not faults: rows withheld
or removed because their user was erased or their conversation deleted — `erased` by the
[erasure guarantee](gdpr-compliance.md#the-erasure-guarantee-for-asynchronously-written-data) on the health worker, `orphaned` by
the daily orphan sweep (rows of purged agent-test conversations, the one delete outside the guarantee). `erased` also counts
writes the guard refused because the erasure tombstones could not be read (fail closed): a rising `erased` together with
`eddi_gdpr_guard_writes_skipped_total{reason="check_failed"}` is a tombstone-store fault, not erasures. A dropped row is a gap in
the health views, never a slower or failed turn. `eddi_health_rollup_lag_seconds` should stay below a few rollup
intervals (`eddi.health.rollup-interval`, 5 minutes by default); a lag that keeps
growing, or a rising `eddi_health_rollup_failures_total`, means the daily rows —
and with them the health views — are falling behind the turns. Both gauges read
the shared queue when scraped, so every node reports the same cluster-wide
backlog. See [Agent Health](agent-health.md#daily-rollup).

`eddi_health_events_total` counts what became of the business events of `health-outcomes` webhook targets:
a steady `expired` share means events arrive for references no session set (a wrong `externalRefs`
name, or a reference the agent never records) — it also counts events whose match the erasure guard
refused (they stay pending until the window ends); `refused` that senders send malformed or unbound
events, or events for deleted conversations (`conversation_unavailable`) or refused while the erasure
tombstones could not be read (`erasure_check_unavailable`, together with
`eddi_gdpr_guard_writes_skipped_total{reason="check_failed"}`); `restricted` events dropped for a user
with restricted processing; and `erased` events removed right after their write (a match or an
ingest) because an erasure or a conversation delete started meanwhile. See [Agent Health](agent-health.md#business-outcomes).

### GDPR Erasure Guarantee Metrics

```text
eddi_gdpr_guard_writes_skipped_total        # Guarded async writes not stored because their user or conversation was erased; tag: reason (tombstone|check_failed)
eddi_gdpr_guard_self_deletions_total        # Rows an async writer removed again because an erasure started while it wrote them; tag: writer
eddi_gdpr_guard_pending_removals_total      # Pending removals of erased rows; tag: outcome (recorded|cleared|record_failed)
eddi_gdpr_guard_drain_seconds               # Timer: how long an erasure or permanent conversation delete waited for this node's async writers (_count, _sum, _max)
eddi_gdpr_guard_drain_timeouts_total        # Drain barriers an async writer did not pass within eddi.gdpr.drain-timeout; tag: writer
eddi_gdpr_guard_key_mismatch_total          # The tombstone key did not match the stored check value; every guarded operation fails closed until it is restored
eddi_gdpr_guard_pending_backlog             # Gauge: pending removals stored, for every node, as counted by this node's last maintenance pass (every 5 minutes); NaN before the first
```

`eddi_gdpr_guard_key_mismatch_total` must stay at zero: any increase means the
tombstone key changed and erasures are failing — see
[The tombstone key](gdpr-compliance.md#the-tombstone-key) for the operator action.
`check_failed` and `record_failed` should stay at zero: the first means the
tombstone store could not be read and a write was skipped to be safe, the second
that a row of an erased user could neither be removed nor recorded for a retry (the
erasure's own delete still reaches it). The `pending_removals_total` counters are
removal *activity* of one process: they start at zero after a restart while the
stored removals stay, so `recorded` minus `cleared` is not the backlog — it can read
zero with removals outstanding, or go negative when a pass clears removals recorded
before the restart. The backlog is `eddi_gdpr_guard_pending_backlog`, a count of what
is actually stored; every node reports the same deployment-wide number, so chart its
`max`. Each pending removal keeps erasures of its user or conversation failing until
the five-minute retry clears it, and one that fails again moves to the back of the
retry queue. A drain timeout fails the erasure or delete that waited. See [GDPR](gdpr-compliance.md#the-erasure-guarantee-for-asynchronously-written-data).

### Agent Identity & Signing Metrics

```text
eddi_agent_identity_sign_count_total        # Agent configurations signed
eddi_agent_identity_verify_success_total    # Signature verifications that passed
eddi_agent_identity_verify_fail_total       # Signature verifications that failed
eddi_agent_nonce_replay_rejected_total      # Requests rejected as replays
eddi_agent_nonce_freshness_rejected_total   # Requests rejected as stale
eddi_agent_nonce_clockskew_rejected_total   # Requests rejected for clock skew
```

Any sustained `verify_fail` or `replay_rejected` rate is an attack signal or a
misconfigured peer — never routine.

### Capability Registry Metrics

Full guide: [capability-match-guide.md](capability-match-guide.md).

```text
eddi_capability_query_count_total           # Capability lookups
eddi_capability_query_time_seconds          # Lookup latency (timer)
eddi_capability_miss_count_total            # Lookups matching no agent (untagged)
eddi_capability_strategy_applied_total      # Resolution strategy used; tag: strategy
```

`miss_count` is deliberately **untagged**: the skill string is caller-supplied
(REST, A2A discovery, templated rules, LLM tools), so a `skill` label would be
unbounded. The rate says how often a capability is missing; which one is in the
WARN log line `No capability match`. (The Full dashboard's "Top missing skills"
panel grouped by a `skill` label that does not exist and was always empty; it
is now "Capability misses (1h)".)

### Secrets Vault Metrics

Full guide: [secrets-vault.md](secrets-vault.md).

```text
eddi_vault_resolve_count_total              # Secret resolutions
eddi_vault_store_count_total                # Secrets written
eddi_vault_rotate_count_total               # Key rotations
eddi_vault_grant_update_count_total         # allowedAgents edited without the value (PUT .../grant)
eddi_vault_delete_count_total               # Secrets deleted
eddi_vault_errors_count_total               # Vault operation failures (store unreachable, decryption failed) — not "no such key"
eddi_vault_reseal_failures_total            # Sealed rows a DEK rotation could not open and skipped; tag: participant
eddi_vault_legacy_unbound_opened_count_total # Reads and DEK rotations that needed the no-AAD legacy fallback (refused ones included). The pass at each start re-seals such values without counting here
eddi_vault_grant_binding_tagged_count_total # Secrets whose grant lists were tagged after the fact: existing rows during the upgrade window, or an administrator's confirmation
eddi_vault_grant_binding_refused_count_total # Reads refused because allowedAgents or allowedHosts has no valid tag (changed outside EDDI). Refused attempts over time, not the current state: see grantUnverified in the secret listing for what needs review now
eddi_vault_grant_audit_lost_total           # Entries the audit ledger did not take: grant edits and confirmations that are in effect, and attempted edits whose outcome is unknown; the entry is in the log as a [SECURITY] line
eddi_vault_grant_refusals_total             # Resolutions refused under enforce because the secret's agent grant leaves out the asker or cannot be read; a missing secret is not counted
eddi_vault_cache_hits_total                 # Resolved-secret cache hits
eddi_vault_cache_misses_total               # Resolved-secret cache misses
eddi_vault_resolve_errors_total             # Resolution failures seen by SecretResolver
eddi_vault_resolve_duration_seconds         # Resolution latency, provider side (timer)
eddi_vault_resolve_time_seconds             # Resolution latency, resolver side (timer)
eddi_vault_store_duration_seconds           # Write latency (timer)
```

### MCP & Integration Metrics

```text
eddi_mcp_discovery_total                    # Remote tool discoveries; tag: outcome
eddi_mcp_tool_schema_governed_total         # Remote tool parameter schemas changed before prompting; tag: outcome (redacted|truncated|dropped|dropped_server_cap)
eddi_mcp_response_truncation_count_total    # Tool responses truncated to fit the context
eddi_mcp_conversation_access_denied_total   # MCP conversation access refused; tag: tool
eddi_openai_requests_total                  # OpenAI-compatible API requests; tags: mode (sync|stream), outcome (ok|paused|busy|timeout|error|client_gone)
eddi_openai_request_duration_seconds        # Request latency (timer)
eddi_openai_conversations_created_total     # Conversations created via the /v1 adapter
eddi_openai_conversations_rolled_over_total # /v1 conversations ended at max-conversation-steps
eddi_openai_chat_keys_total                 # Stateful /v1 requests by chat-key source; tag: source
eddi_a2a_tool_schema_governed_total         # Peer tool parameter schemas changed before prompting; tag: outcome (as the MCP counter)
eddi_a2a_requests_total                     # A2A JSON-RPC calls; tags: method (send|stream|get|cancel|..., disabled when A2A is off), dialect (1.0|0.3|legacy|none), outcome (ok|error|invalid|busy)
eddi_a2a_tasks_total                        # A2A tasks by the state their turn settled in; tag: state
eddi_a2a_in_flight                          # A2A turns holding an in-flight slot (gauge; cap: eddi.a2a.max-concurrent-requests)
eddi_a2a_files_total                        # Files over A2A; tag: direction — inbound (taken in and stored, eddi.a2a.files.inbound) or outbound (sent to a peer after the file-egress approval, a2aAgents[].files)
eddi_caller_identity_resolution_total       # Caller-identity resolutions; tags: outcome, reference
eddi_httpcalls_context_reference_total      # ${context:<key>} header resolutions from secret context; tag: outcome (resolved|missing|not_secret|expired|cross_origin|insecure_transport|mixed|not_configured|misplaced)
eddi_setup_api_total                        # setup-api dry runs and re-syncs; tags: operation (api_agent|sync), outcome (dry_run|synced|unchanged|dangling_reference|unmarked)
eddi_channel_observe_decisions_total        # Observe-mode reply decisions; tags: reason, type
eddi_channel_config_rejected_total          # Channel integration saves refused by type validation; tags: type, reason
eddi_channel_config_keys_dropped_total      # Undeclared platformConfig keys the router dropped from stored documents; tag: type
eddi_channel_credential_refused_total       # Channel sends whose connection could not be resolved; tags: type, reason
eddi_teams_requests_refused_total           # Teams requests whose Bot Connector token failed a check, or could not be checked (keys_unavailable, answered 503); tag: reason (missing|malformed|algorithm|unknown_key|keys_unavailable|signature|endorsement|issuer|audience|expired|not_yet_valid|service_url)
eddi_teams_activities_total                 # Verified Teams activities; tag: outcome (handled|duplicate|no_integration|tenant_refused|identity_mismatch|identity_unverified|targeted_ignored|bot_removed|busy|dedup_unavailable)
eddi_webhook_events_total                   # Inbound signed-webhook events; tag: outcome (accepted|duplicate|in_progress|refused_capacity|refused_<http status>)
```

`eddi_channel_observe_decisions_total` is one sample per message an observer
saw. `reason` is the gate that settled it: `MATCHED` (it replied), `NO_TRIGGER`
(the message was not for it), `COOLDOWN` / `DAILY_RESPONSE_CAP` /
`DAILY_COST_CAP` (it wanted to and was stopped), or `CONTENTION` (it could not
book the reply because concurrent events kept winning the compare-and-set --
a load signal, not a configuration one). `type` is the observer's
target type — `AGENT` today, since observe mode is refused on anything else —
not the channel platform. A rising throttle share with a flat `MATCHED` share is
an observer whose triggers are too broad for its budget.

The three `eddi_channel_config_*` / `eddi_channel_credential_*` counters cover
connection-backed channel types, whose credential comes from an EDDI
connection rather than `platformConfig`. `type` is a registered channel type
id, or `other` for an unknown one. A save's `reason` is a short refusal code
such as `platform_config` (an undeclared key), `routing_key_taken`,
`connection_not_usable` or `application_needs_edit`, and a send's is the
lower-cased `ConnectionException` reason (`target_not_allowed`,
`unsupported_placement`, …). A
non-zero dropped-key count means a document reached the store without save
validation (a direct store write). It is counted once per document version and
key, not on every refresh. A credential refusal means the connection changed
after the integration was saved, for example it was switched to `PER_USER` or
its allowlist no longer covers the platform.

### Discord Channel Metrics

```text
eddi_discord_requests_refused_total         # Inbound Discord requests refused before the body was acted on; tag: reason (bad_signature|missing_header|malformed|stale_timestamp|unknown_application|application_mismatch|too_large|cluster_unavailable)
eddi_discord_interactions_total             # Verified interactions; tag: outcome (handled|ping|duplicate|guild_refused|user_install_refused|dm_refused|channel_not_served|unsupported_channel|unknown_command|unsupported_type|help|busy)
eddi_discord_thread_created_total           # Conversation threads; tag: source (deferred_response|own_message|existing|failed)
eddi_discord_api_requests_total             # Outbound Discord calls; tags: route (followup|edit_original|get_original|create_message|start_thread|start_thread_from_message|get_application|get_channel|upsert_command|edit_channel|other), outcome (ok|client_error|unauthorized|rate_limited|server_error|network|circuit_open)
eddi_discord_circuit_opened_total           # Per-integration breakers opened after five 401/403 answers to bot-token calls without a successful (2xx) answer in between
eddi_discord_app_events_total               # Webhook events; tags: event (application_authorized|application_deauthorized|other), outcome (allowed|guild_not_allowed|user_install|erased|erasure_disabled|erasure_unproven|erasure_failed|key_disagreement|ignored)
eddi_discord_key_disagreement_total         # Requests for an application whose integrations carry different public keys
eddi_discord_group_runs_total               # Group discussions in a Discord thread; tag: outcome (started|continued|busy|not_owner|failed|start_failed|timeout|superseded|cluster_unavailable|budget_refused)
eddi_discord_hitl_total                     # Discord approval cards; tag: outcome (card_posted|modal_opened|decision_accepted|decision_refused|plan_changed|decision_failed|correction_failed)
```

`handled` means a command passed triage; when every turn slot is taken the dispatch then also counts
`busy` and no turn runs, so the two are not exclusive. A request without a signature header counts
`missing_header`, not `bad_signature`, once it reaches signature verification (a blank signature or
timestamp counts the same); an unsigned request for an unknown application counts
`unknown_application` first. `bad_signature` at a low, steady rate is usually Discord probing the
interactions endpoint with invalid signatures (it removes the URL if one is
accepted), but the counter records the verification outcome whoever sent the
request, so unrelated requests can produce the same series. `thread_created_total{source}` answers the D1 spike on a live
system: `deferred_response` means Discord let EDDI start the thread from its
deferred reply, `own_message` that it fell back to a message of the bot's own.
`circuit_opened_total` rising means an integration's bot token was revoked or
the bot lost access to its channel, or that five 403 answers in a row came from one route
(for example `upsert_command` for a server where the command could not be registered) while the
token and the channel are fine: check `eddi_discord_api_requests_total{outcome="unauthorized"}`
by `route` before rotating the token or changing channel permissions (a 404 neither adds to nor
clears the count; only a 2xx does); new bot-token calls are refused for ten minutes (replies that use
the interaction token, `edit_original` and `followup`, are not stopped) so that the
per-IP invalid-request budget every integration shares is not spent.
`app_events_total{outcome="guild_not_allowed"}` is the bot added to a server
outside its integrations' `allowedGuildIds` — alert on it. A non-zero
`key_disagreement_total` means an integration reached the store without the
save-time proof (an import); only the integrations holding the key that
verified a request answer it, webhook events are ignored for that application
(`app_events_total{outcome="key_disagreement"}`), and the odd integration
should be re-saved with the application's correct public key copied from Discord (re-saving the unchanged key is rejected). `interactions_total{outcome="busy"}` is a command refused
because `eddi.discord.max-concurrent-turns` commands were already being waited on. See
[Discord](discord.md).

### Backup, Export & Sync Metrics

```text
eddi_backup_export_count_total                    # Agent exports attempted
eddi_backup_export_failure_count_total            # Exports that failed
eddi_backup_import_count_total                    # Archive imports attempted
eddi_backup_import_failure_count_total            # Imports that failed
eddi_backup_upgrade_count_total                   # Upgrade/sync runs attempted (ZIP upgrade, /sync, /sync/batch)
eddi_backup_upgrade_failure_count_total           # Upgrade/sync runs that failed outright
eddi_backup_upgrade_resource_updated_count_total  # Resources updated in place by a sync
eddi_backup_upgrade_resource_created_count_total  # Resources created in the target by a sync
eddi_backup_upgrade_resource_skipped_count_total  # Matched resources whose content was already identical
eddi_backup_upgrade_resource_failure_count_total  # Resources a sync could not process (the 207 body lists them)
```

> The four `resource` counters explain a successful no-op. An all-skipped run is
> answered with `200 OK`: source and target already agree, nothing was written and
> no agent version was burned. (`201 Created` means something *was* written,
> `207 Multi-Status` that part of it failed — see `IRestImportService`.) A
> `created` line where `updated` is expected means the matcher is not joining
> source and target extensions and every sync is duplicating the configuration
> tree.

### Session & Listing Metrics

```text
eddi_session_checkpoint_count_total         # Conversation memory checkpoints written
eddi_conversations_listing_owner_scan_exhausted_total  # Conversation listing gave up scanning for an owner
eddi_conversations_listing_orphaned_descriptors_total  # Descriptors a listing skipped because their conversation memory is gone
eddi_conversations_listing_scan_bound_exceeded_total   # Admin listings refused with 422 after rejecting 10,000 rows without filling the page
```

### Audit Ledger Metrics

```text
eddi_audit_entries_dropped_total            # Audit entries dropped (compliance-critical)
eddi_audit_sequence_collisions_total        # Chain positions allocated by another replica
eddi_audit_queue_depth                      # Entries waiting to be written to the audit store (gauge)
eddi_audit_queue_capacity                   # eddi.audit.max-queue-size (gauge)
eddi_audit_checkpoint_runs_total            # Audit checkpoint runs; tag: outcome (created|idle|lost_race|failed)
eddi_audit_checkpoint_entries_total         # Ledger entries covered by checkpoints written on this node
eddi_audit_checkpoint_run_duration_seconds  # Duration of a checkpoint run (timer)
eddi_audit_checkpoint_last_created_seconds  # Signing time of the newest checkpoint this node has seen, epoch seconds (gauge; 0 until its first run)
eddi_audit_checkpoint_publications_total    # Checkpoint publications; tags: sink (log|webhook), outcome (delivered|failed|refused|superseded)
```

The drop counter moves only once the queue is already full. Depth against
capacity is the warning before it — `EddiAuditQueueFilling` fires at half.

The checkpoint meters exist only to be alerted on: `outcome="failed"` rising, or `eddi_audit_checkpoint_last_created_seconds`
falling more than a few intervals behind the clock while the ledger is being written, means entries are accumulating
without a [checkpoint](audit-ledger.md#checkpoints). A failed run never affects ledger writes.

With a [publication sink](audit-ledger.md#publishing-checkpoints) switched on, alert on every
`eddi_audit_checkpoint_publications_total` outcome other than `delivered`: `failed` means the sink did not
accept a checkpoint (retried by the next run), `refused` a stored checkpoint that does not verify, a gap
in the stored chain or an unreachable vault (the signature could not be checked), and `superseded` a checkpoint that was delivered and is now gone from the store or
replaced: someone deleted checkpoints.

`eddi_audit_sequence_collisions_total` is non-zero only on a multi-replica deployment
without conversation affinity, where two nodes allocate the same per-conversation chain
positions and `/auditstore/verify` then grades those conversations `BROKEN`. See
[Chain sequences and multi-replica deployments](audit-ledger.md#chain-sequences-and-multi-replica-deployments).

### Database Log Retention Metrics

```text
eddi_logs_db_retention_deleted_total        # Persisted log entries the retention sweep deleted
```

Stays at zero while `eddi.logs.db-retention-days` is off (the default). See
[log-administration.md](log-administration.md#retention).

### Dream (Background Memory Consolidation) Metrics

```text
eddi_dream_users_processed_total            # Users a dream cycle worked through
eddi_dream_entries_pruned_total             # Stale memory entries removed
eddi_dream_entries_summarized_total         # Entries folded into a consolidation
eddi_dream_contradictions_found_total       # Same-key/different-value pairs flagged
eddi_dream_contradictions_contested_total   # Entries marked CONTESTED (mark_contested / supersede_older)
eddi_dream_contradictions_superseded_total  # Older entries marked SUPERSEDED (supersede_older)
eddi_dream_contradictions_cleared_total     # Contests lifted and superseded entries restored once the disagreement was gone
eddi_dream_cycles_failed_total              # Dream cycles that aborted
eddi_dream_summarization_failed_total       # LLM summarization steps that failed
eddi_dream_conflicts_skipped_total          # Writes skipped because the memory changed during the cycle
eddi_dream_duration_seconds                 # Dream cycle duration (timer)
```

Read the two failure counters together. A summarization failure the service classifies as
transient — a socket timeout, a connection refusal, a rate-limit message — is skipped and the
cycle carries on, so `eddi_dream_summarization_failed_total` rises while
`eddi_dream_cycles_failed_total` stays flat. **Every** other failure aborts consolidation for
that cycle and increments both.

So both counters rising together narrows the cause to a non-transient one; it does not identify
it. Missing credentials are the common case — a provider 401 lands here, and stale pruning keeps
working, so the cycle looks partly healthy — but so does a bad model name, a rejected request or
a provider outage that does not present as a timeout. Confirm from the ERROR line the cycle
logs: it names the provider, the model and the configured parameter *keys*, which is enough to
tell a missing `apiKey` from a wrong `llmModel` without exposing the value. If credentials are
the cause, set `userMemoryConfig.dream.parameters` — see [user-memory.md](user-memory.md).

`eddi_dream_conflicts_skipped_total` counts the prunes, in-place overwrites and deletes a cycle
did **not** make because the memory was written after the cycle read it — every Dream write is a
compare-and-set on `updatedAt`, so the user's newer fact wins. Occasional increments are normal
on active users; a steady rise means cycles keep racing live conversations, and scheduling them at
a quieter hour helps. An assessment Dream could not write for the same reason
(`contradictionResolution`) counts here too.

`contested` and `superseded` stay at zero under the default
`contradictionResolution: keep_newest`, which only detects. With `mark_contested` or
`supersede_older`, they count entries newly marked — an entry already marked is not counted
again. `cleared` counts entries returned to `ACCEPTED` because the other side of the
disagreement was rewritten, deleted or retired, and it is **not** limited to those two
strategies: a stale verdict is lifted under every strategy, `keep_newest` included, so after
switching back to the default `cleared` still rises while the next cycles lift the flags the
earlier strategy left. See [user-memory.md](user-memory.md#contradiction-resolution).

### Conversation Summarization Metrics

```text
eddi_summarization_calls_total              # Rolling-summary generations attempted
eddi_summarization_errors_total             # Rolling-summary generations that failed
eddi_summarization_duration_seconds         # Summarization duration (timer)
eddi_summary_citation_checks_total          # Summaries checked under citeSources, by source and outcome
```

`eddi_summary_citation_checks_total` carries `source` (`conversation` for the rolling summary,
`dream` for a Dream consolidation group) and `outcome`: `passed` (the first answer passed),
`retried` (it failed and the one retry passed), `kept` (it failed and was stored anyway under
`onValidationFailure: keep`) and `fallback` (it failed and was discarded — the previous summary,
or for Dream the original entries, stay). It stays at zero unless `citeSources` is on. A steady
`fallback` rate on `conversation` is worth a look: each one leaves the summary boundary where it
was, so the next turn pays for another summarizer call. See
[langchain.md](langchain.md#traceable-summaries-citesources) and
[user-memory.md](user-memory.md#traceable-consolidation-citesources).

### RAG Ingestion Metrics

```text
eddi_ingestion_segments_stored_total        # Chunks embedded and written by source ingestion
eddi_ingestion_errors_total                 # Pages that failed to fetch, convert or embed
eddi_ingestion_files_stored_total           # Files accepted onto an upload source
eddi_ingestion_files_rejected_total         # Files an upload source refused, with a reason
eddi_ingestion_files_deleted_total          # Files removed from an upload source
eddi_ingestion_cursor_resets_total          # Partitions listed in full instead of resuming their change cursor, by reason
eddi_ingestion_cursor_held_total            # Partitions whose change cursor stayed at its last checkpoint for the rest of a run (a document not recorded, or a cursor too long to store)
eddi_ingestion_throttled_total              # Throttles: documents left for later because the embedding provider or the source throttled, and listings a source throttled past its retry budget
eddi_ingestion_budget_exhausted_total       # Runs stopped by a cost ceiling, by scope
eddi_rag_vector_space_refused_total         # Retrievals, ingests and runs refused because the vector store holds another embedding space
eddi_rag_approval_checks_total              # Checks of whether a personal knowledge base's owner approved the agent version, by result
eddi_provider_throttle_wait_seconds         # Waits sat out on an embedding provider's rate limit (timer, tag provider)
```

Every `eddi_ingestion_*` meter a run records (all but the three `files` meters) carries `knowledgeBase`,
`source` and `sourceType` (`web`, `upload`, …). `budget_exhausted` adds `scope`: `sourceMonthly`
(the source's `maxCostPerMonthUsd`) or `tenantMonthly` (the tenant's budget). A throttled or
budget-stopped run is not a failure: its stop reason says which, and the next run resumes. An
incomplete listing authorizes no deletion by absence, whatever stopped it. A budget stop or a throttle
met in the drain does not undo the reconciliation of the complete listing before it: such a run still
removes what that listing no longer saw.

The cursor resets also carry a `reason`:
`invalid` (the provider rejected the cursor, so the partition was listed again in the same
run), `resync` (`fullResyncEveryDays` passed), `partition_removed` (the source stopped listing
a partition), `removal_pending` (a complete listing could not remove a deleted document, so the
next listing starts in full to retry; a vault refusal of the store key counts too. A steady rate means one document's removal keeps failing, and every listing starts in full until it succeeds), `drain-failure` (a queued document could not be settled after the feed moved past it, or a queued image removal was dropped because media is on again, so the next run lists in full), or `operator` (`POST …/sources/{sourceId}/reset-cursor`). A source whose cursor is
held on every run has a document that fails transiently each time; see
[rag.md](rag.md#source-connectors-for-contributors).

`eddi_rag_vector_space_refused_total` carries `reason` alone — `space` (another model's vectors),
`dimension` (vectors of another size) or `maintenance` (the knowledge base is being re-embedded, or a
re-embed of it did not finish) —
never a knowledge base, whose number is unbounded. A refusal repeats on every turn of every agent that
uses the knowledge base, so the log line for it is written once a minute per knowledge base and the
rate is the signal. A `space` or `dimension` rate that does not fall means a knowledge base needs
`POST /ragstore/rags/{id}/reembed`. For `maintenance`, check `GET /ragstore/rags/{id}/vector-space` first:
`rebuilding: true` while a re-embed request is still running is the rebuild itself, so wait for its answer;
`rebuilding: true` with no re-embed running means the last one did not finish, and it has to be started again.
A re-embed removes the documents sent through `POST /ingest`, which EDDI keeps no copy of: send them again
(the answer's `notReEmbedded` names them; see [Changing the embedding model](rag.md#changing-the-embedding-model)).

`eddi_rag_approval_checks_total` carries `result`: `approved`, `not_approved` (the personal knowledge base
was not searched; its owner has to [approve the agent](rag.md#approving-an-agent-for-a-personal-knowledge-base))
or `unreadable` (part of the agent or the approvals could not be read, so nothing was searched; the log says what).

`knowledgeBase` is the RAG configuration's name and `source` the ingestion source's name. For the
first two, unchanged pages are not counted, so a scheduled re-crawl of a
static site stores nothing.

The three `files` counters carry `source` alone and belong to sources of type `upload`.
Rejections are the one worth alerting on: a rate that climbs means operators are being
turned away, and the reason is in the response rather than in the metric — a file that
is too large, a format nothing can read, or a source that has reached its own limit.

### Connection Resolution Metrics

```text
eddi_connection_resolve_count_total         # Connection resolutions; tags: authType, binding, purpose (call, ingestion), outcome
eddi_connection_resolve_time_seconds        # Connection resolution duration (timer); tags: authType, binding
eddi_connection_grant_missing_count_total   # Resolutions refused for a missing grant; tag: binding
eddi_connection_oauth_authorize_count_total # Per-user OAuth link flows started; tags: outcome (issued), authType
eddi_connection_oauth_callback_count_total  # OAuth callback outcomes; tags: outcome (success, bad_state, binding_mismatch, provider_error, exchange_failed, account_mismatch, account_unverified, own_mailbox), authType
eddi_connection_token_refresh_count_total   # Token endpoint outcomes; tag: outcome (success, minted, invalid_grant, transient, account_mismatch, credential_changed)
eddi_connection_token_refresh_claim_count_total # Refresh lease protocol; tag: outcome (claimed, awaited, lease_released, lease_expired)
```

### Organization Context Metrics

These count how EDDI binds the organization (org) each piece of work runs for. Organizations are
being built in phases: this release runs single mode only (`eddi.org.mode`, see
[configuration-reference.md](configuration-reference.md#groups-tenancy--variables)).

```text
eddi_org_context_fallback_total             # Org lookups that found no binding and used the default org (single mode); tag: site (class#method). Expected to stay 0
eddi_org_platform_scope_total               # Entries into OrgScope.platform, the audited way to cross orgs; tag: reason
```

A non-zero `eddi_org_context_fallback_total` is harmless in single mode, but the `site` it names
has to be fixed before multi mode can be enabled. Each call site is also logged once, at DEBUG. To keep the series bounded, only the first 200
call sites and the first 100 reasons get a tag of their own. Later ones are counted under
`(overflow)`.

### Deployed Agents

```text
eddi_agents_deployed                        # Currently deployed agents (gauge)
eddi_deployment_failed_total{reason}        # Failed deployments by reason code: VAULT_GRANT_MISSING, STEP_TYPE_UNKNOWN, CONFIG_INVALID, REFERENCE_MISSING, DEPLOYMENT_FAILED
```

### Cluster Metrics

> Registered only when `eddi.messaging.type=nats` — an in-memory deployment
> exposes none of them. Charted on the **EDDI Cluster** dashboard
> (`docs/monitoring/eddi-cluster-dashboard.json`). The `eddi_nats_*` meters of
> the former build-profile coordinator no longer exist.

```text
eddi_cluster_nats_connected                 # 1 while this node is connected to NATS (gauge)
eddi_cluster_degraded                       # 1 while degraded: NATS unreachable for longer than the grace (gauge)
eddi_cluster_nats_reconnects_total          # Reconnects of this node
eddi_cluster_nats_errors_total              # NATS errors {cause=auth|tls|config|permission|timeout|io|slow_consumer|server|other}; every cause registered at 0
eddi_cluster_nats_misconfigured             # 1 while the connection fails for a reason retrying cannot heal (auth, TLS, client options); the node is not ready (gauge)
eddi_cluster_members                        # Members in the presence bucket (gauge)
eddi_cluster_node_duplicate                 # 1 while another live JVM uses this node's id; readiness is DOWN (gauge)
eddi_cluster_versions                       # Distinct EDDI version/payload-protocol pairs among the live members; >1 during a rolling upgrade (gauge)
eddi_cluster_lease_acquire_seconds          # Lease acquisition {outcome=acquired|timeout|degraded|degraded_reject, contended} (timer)
eddi_cluster_lease_held                     # Leases this node holds (gauge)
eddi_cluster_lease_lost_total               # Leases lost while a turn ran {reason=taken_over|force_released|unconfirmed|gone}; unconfirmed = no renewal acknowledged for ttl - 2 x heartbeat
eddi_cluster_lease_takeover_total           # Leases taken over from a dead or restarted holder
eddi_cluster_lease_release_conflicts_total  # Releases that found the lease already taken over
eddi_cluster_lease_adopted_total            # Writes of this node applied by NATS although the reply was lost, recognised and kept {op=create|renew}
eddi_cluster_lease_orphans_deleted_total    # Leases this node wrote but never took (the reply was lost), deleted
eddi_cluster_lease_handoffs_total           # Leases handed to the next turn queued on the same node, without a release
eddi_cluster_lease_renew_failures_total     # Lease renewals that could not reach NATS (the lease stays valid until ttl - 2 x heartbeat)
eddi_cluster_kv_reopens_total               # KV bucket handles (re)opened {bucket}; a steady rise means calls keep failing on stale handles
eddi_cluster_fence_rejected_total           # Turn writes refused by the database fence (a zombie write stopped)
eddi_cluster_kv_seconds                     # KV calls {bucket, op, outcome} (timer)
eddi_cluster_kv_cas_conflicts_total         # Lost compare-and-sets {bucket}
eddi_cluster_events_published_total         # Cluster events published {type}
eddi_cluster_events_consumed_total          # Cluster events handled from other nodes {type}
eddi_cluster_events_publish_failed_total    # Events that went to the outbox instead
eddi_cluster_events_outbox                  # Events waiting in the outbox (gauge)
eddi_cluster_events_transient_published_total # Transient events (core NATS, never stored or queued — the user event stream) published {type}
eddi_cluster_events_transient_dropped_total   # Transient events dropped because NATS was unreachable {type}
eddi_cluster_events_resync_total            # Full local cache flushes after possibly missed events
eddi_cluster_events_resync_coalesced_total  # Resync requests that joined one already queued (N nodes asking at once flush each node once more, not N times)
eddi_cluster_events_dispatch_queue          # Received events waiting to be handled on this node, both lanes (gauge)
eddi_cluster_events_dropped_total           # Received events a full dispatch lane could not take (each one triggers a resync)
eddi_cluster_signing_rejected_total         # Cluster messages refused {kind=rpc|rpc-reply|event, reason=unsigned|malformed|unknown_key|bad_signature|expired|replayed|nonce_capacity}
eddi_cluster_signing_unsigned_total         # Unsigned cluster messages accepted because eddi.cluster.signing.required=false {kind}
eddi_cluster_payload_newer_total            # Messages of a newer payload version than this node knows {kind}
eddi_cluster_rpc_seconds                    # Node RPCs {op, outcome} (timer)
eddi_cluster_degraded_decisions_total       # Degraded-mode decisions {area, action}
eddi_cluster_ratelimit_decisions_total      # Cluster-wide tool rate-limit decisions {scope, outcome=allowed|denied|degraded}
eddi_cluster_ratelimit_cas_retries_total    # Lost compare-and-sets on a shared rate-limit bucket (retried)
eddi_cluster_audit_sequence_total           # Audit chain positions {outcome=allocated|seeded|unsequenced|conflict}; seeded = a counter (re)started from the store's highest position
eddi_agent_nonce_unavailable_total          # Signed envelopes refused: the shared nonce store was unreachable (fail closed)
eddi_cluster_admin_actions_total            # Recovery actions from the cluster console {action, outcome}
```

Alert on `eddi_cluster_degraded == 1` for 5 minutes, any increase of
`eddi_cluster_fence_rejected_total`, a rising
`eddi_cluster_lease_acquire_seconds_count{outcome="timeout"}` and
`eddi_coordinator_dead_letters > 0`, `eddi_cluster_node_duplicate == 1`, any increase of
`eddi_cluster_signing_rejected_total` (someone publishes on NATS without the key) — the rules ship in
`docs/monitoring/eddi-cluster-alerts.yml`. See [Clustering](clustering.md).

### JVM & HTTP Server (auto-exposed)

Standard Micrometer metrics for Quarkus:

```text
jvm_memory_used_bytes{area="heap|nonheap"}
jvm_memory_committed_bytes{area="heap|nonheap"}
jvm_memory_max_bytes{area="heap"}
jvm_threads_live_threads
jvm_threads_daemon_threads
jvm_threads_peak_threads
jvm_gc_pause_seconds{action="..."}
process_uptime_seconds
process_start_time_seconds
process_cpu_usage
system_cpu_usage
jvm_memory_usage_after_gc{area="heap",pool="long-lived"}   # live data after GC / max; EddiHeapAfterGc*
worker_pool_ratio{pool_name}                               # Quarkus worker pools, Vert.x-dispatched work only
http_server_requests_seconds{method,uri,status,outcome}    # _count, _sum, _max — no _bucket
```

`jvm_info` is exposed as `jvm_total` (a counter of 1; it was `jvm_info_total` before
Quarkus 4); the Full dashboard's `$job` variable used to be sourced from `jvm_info`
and found nothing.

`uri` is the endpoint's template (`/agentstore/agents/{id}`), so it has one value per endpoint, not per resource. Static files would otherwise get one value each, which is ~800 for the Manager's hashed chunks alone. Instead they fold into one value per directory: `/assets/{file}`, `/fonts/{file}`, `/scripts/{file}` and `/img/{file}`. Unknown paths share `NOT_FOUND`. Micrometer registers at most `quarkus.micrometer.binder.http-server.max-uri-tags` (500) values. A URI first seen after that has no request metrics, and the log says "Reached the maximum number … of URI tags" once.

### Database Connection Pool (auto-exposed)

**MongoDB** (when `eddi.datastore.type=mongodb`), from Micrometer's
`MongoMetricsConnectionPoolListener` on the client EDDI builds itself; tags
`cluster_id`, `server_address`:
```text
mongodb_driver_pool_size
mongodb_driver_pool_checkedout
mongodb_driver_pool_waitqueuesize
```

**PostgreSQL / Agroal** (when `eddi.datastore.type=postgres`), from
`quarkus.datasource.metrics.enabled=true`:
```text
agroal_active_count
agroal_available_count
agroal_awaiting_count
agroal_max_used_count
```

---

## Prometheus Alerts

E.D.D.I ships its alert rules: [`docs/monitoring/eddi-alerts.yml`](monitoring/eddi-alerts.yml),
25 rules in nine groups. They are loaded

- by `docker-compose.monitoring.yml` (mounted and listed under `rule_files`),
- by the Kubernetes monitoring component (`k8s/overlays/monitoring`, a generated
  `prometheus-rules` ConfigMap), and
- by the Helm chart as a Prometheus Operator `PrometheusRule`
  (`--set prometheusRule.enabled=true`, with `serviceMonitor.enabled=true` for the
  scrape).

They cover availability (`EddiDown`, `EddiMetricsAbsent`, `EddiRestartLoop`),
the 5xx ratio, the coordinator backlog and dead letters, pipeline task errors,
executor saturation, LLM error ratio and p95 latency, the tool failure ratio, the
vault, the Platform Operator gate and canary, audit drops, queue fill and chain
collisions, quota-store failures, schedule dead letters, and heap after
GC. Every rule has a runbook in
[monitoring-guide.md → Alert runbooks](monitoring/monitoring-guide.md#alert-runbooks),
linked from its `runbook_url` annotation; `promtool test rules` cases in
`docs/monitoring/eddi-alerts.test.yml` make each essential alert fire on synthetic
series and stay quiet on a healthy one.

The thresholds are starting points for a single replica with modest traffic, and
every ratio alert also requires a minimum number of events. Tune them in the YAML.
The rules over generic series (`up`, `http_*`, `jvm_*`, `process_*`) select on
`job="eddi"`; every shipped scrape configuration uses that job name.

---

## REST API Endpoints

EDDI also exposes tool metrics via REST:

All of them live under `/llm/tools` (`RestToolHistory`):

```bash
# Tool history for one conversation
GET    /llm/tools/history/{conversationId}

# Result cache
GET    /llm/tools/cache/stats
GET    /llm/tools/cache/ttl/{toolName}
DELETE /llm/tools/cache

# Rate limiting
GET    /llm/tools/ratelimit/{toolName}
POST   /llm/tools/ratelimit/{toolName}/reset

# Cost tracking
GET    /llm/tools/costs
GET    /llm/tools/costs/conversation/{conversationId}
GET    /llm/tools/costs/tool/{toolName}
POST   /llm/tools/costs/reset
```

The history endpoint reads the conversation's stored tool-loop trace and answers
`{"toolCalls": [...], "hasErrors": bool}`. Each call carries `toolName`,
`callId`, `arguments`, `result`, `success` and `error`. `success` is false for a
result the tool-outcome classifier (the one the repeat guard uses) reads as a
failure, such as a non-2xx `httpCode`, an `{"error": ...}` object or an `Error:`
string; for a call refused before it ran (argument schema, budget, quota,
repeat guard, call cap, not-yet-activated LAZY tool, a gated call a human
rejected or the resume refused); and for a result the tool-result guardrail
blocked. `error` says why: the trace's own error code or message, the
refusal's trace type (such as `hitl_rejected`), or the result's outcome
(`failed_retryable`, `failed_terminal`, `not_executed`). Two kinds of call are
not listed, because the trace cannot identify them: a call a
`toolCallGuardrails` entry refused, and an approved call replayed from the
HITL journal. The trace records no per-call timing, cost or cache hits, so the
history does not report them; a conversation's tool spend comes from
`/llm/tools/costs/conversation/{conversationId}`.

> The pre-v6 prefix `/langchain/tools` still answers, because
> `LegacyPathRewriteFilter` rewrites it to `/llm/tools`. That is a compatibility
> shim for existing clients, not a second spelling to write in new code — it can
> be withdrawn, and it makes stale documentation look correct while it lives.

---

## Monitoring Best Practices

### Key Metrics to Watch

| Metric | Target | Why |
|--------|--------|-----|
| Cache Hit Rate | > 70% | Below this, tool calls are mostly un-cached → higher latency & cost |
| Tool Success Rate | > 95% | Dropping below indicates tool integration issues |
| Mean tool latency | < 2s | Conversation responsiveness depends on tool speed |
| Cost Per Request | < $0.001 | Runaway costs indicate misconfigured tools or abuse |
| Audit Drops | = 0 | Any non-zero value is a compliance incident |
| Error Rate (HTTP 5xx) | < 1% | Proxy for overall platform health |

### Key PromQL Queries

**Cache Hit Rate:**
```promql
sum(rate(eddi_tool_cache_hits_total[5m])) /
  (sum(rate(eddi_tool_cache_hits_total[5m])) +
   sum(rate(eddi_tool_cache_misses_total[5m])))
```

**Tool Success Rate:**
```promql
sum(rate(eddi_tool_execution_success_total[5m])) /
  (sum(rate(eddi_tool_execution_success_total[5m])) +
   sum(rate(eddi_tool_execution_failure_total[5m])))
```

**Mean Conversation Processing Latency:**
```promql
sum(rate(eddi_conversation_processing_duration_seconds_sum[5m]))
  / clamp_min(sum(rate(eddi_conversation_processing_duration_seconds_count[5m])), 1e-9)
```

> **There is no P95 for this timer.** See [Timers do not publish
> percentiles](#timers-do-not-publish-percentiles) — `eddi_conversation_processing_duration`
> exposes no `_bucket` series, so `histogram_quantile` over it returns nothing at
> all. Use the mean above, or `max(eddi_conversation_processing_duration_seconds_max)`
> for the peak.

**P99 Pipeline Task Duration** (the one timer that *does* have buckets):
```promql
histogram_quantile(0.99,
  sum by (le) (rate(eddi_pipeline_task_duration_seconds_bucket[5m])))
```

**Cost in the last hour:**
```promql
sum(increase(eddi_tool_costs_total[1h]))
```

> `rate()` would be dollars per **second** — 3600 times too low for a figure
> labelled per hour. The Operations dashboard's "Cost / hr" KPI had exactly that
> bug.

---

## Additional Resources

- **[LLM Integration Guide](langchain.md)** — Full LangChain and agent documentation
- **[Audit Ledger](audit-ledger.md)** — Audit compliance and dropped entry monitoring
- **[Security](security.md)** — Authentication and RBAC configuration
- **[Kubernetes](kubernetes.md)** — Production deployment with monitoring overlay
- **[Prometheus Documentation](https://prometheus.io/docs/)** — Prometheus setup
- **[Grafana Documentation](https://grafana.com/docs/)** — Dashboard creation
- **[Micrometer Documentation](https://micrometer.io/docs)** — Metrics framework
