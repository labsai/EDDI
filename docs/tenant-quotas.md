# Tenant Quotas

EDDI meters usage per tenant and can refuse work once a tenant passes its limits. The limits
themselves are stored per tenant and are editable at runtime through the admin API below — you do
not need a restart to raise one tenant's ceiling.

The deployment-wide defaults that seed a new tenant live in
[configuration-reference.md](configuration-reference.md) under `eddi.tenant.quota.*`. Only the
**default tenant** (`eddi.tenant.default-id`) gets a row created from those defaults, once, on the
first start against an empty database; editing the properties afterwards does not rewrite a row that
already exists, and a mismatch between a stored row and the configured default is reported in a
startup WARN. **Any other tenant has no row and is treated as unlimited (unmetered)** until an
administrator creates one with `PUT /administration/quotas/{tenantId}`.

Quotas are **off by default**: `eddi.tenant.quota.enabled=false`, and that value seeds the default
tenant's per-tenant `enabled` flag. Nothing is enforced for a tenant until its row has
`enabled: true`.

## What is metered

| Limit | Meaning | Unlimited |
|---|---|---|
| `maxConversationsPerDay` | New conversations started in the current calendar day | `-1` |
| `maxAgentsPerTenant` | Agents the tenant may own | `-1` |
| `maxApiCallsPerMinute` | API calls in the current calendar minute | `-1` |
| `maxMonthlyCostUsd` | Dollar spend in the current calendar month | `-1` |
| `enabled` | Whether enforcement is active for this tenant at all | — |

Windows are **calendar-aligned, not sliding**. The daily counter resets at midnight UTC, the
per-minute counter at the start of the minute, and the cost counter at the start of the month in UTC.
Each server decides this by its own clock, not by the database's: see
[Clocks of the servers](#clocks-of-the-servers).

## Clocks of the servers

Keep the clocks of all servers in agreement, for example with NTP. The difference has to stay well under
the 10 minutes that a reserved place of an agent and a cost reservation last
(`eddi.tenant.quota.cost-reservation.ttl`, if you changed it), because each server compares their expiry
with its own clock. If one server's clock is ahead by about that much, it treats a place or a
reservation that another server still uses as expired. Then:

- the agent limit can be exceeded by one agent for each deployment affected, and
- the spending ceiling can be exceeded by the amount that was reserved.

A server whose clock is ahead also starts a new day, minute or month earlier than the others.

## While servers are being upgraded

A server of the previous version reserves no place when it deploys an agent. While one still runs, agents
that are deployed at the same time through old and new servers can exceed the agent limit. Finish the
upgrade on all servers before you rely on the limit. If there are more agents than allowed afterwards,
undeploy some; until then every further new agent is refused.

## The monthly cost budget

`maxMonthlyCostUsd` is enforced. It works in two halves:

- **Metering (after the spend).** Every settled conversation turn charges its priced cost to the
  tenant's monthly counter — on a normal or streamed `say`, a rerun, the `CONVERSATION_START` turn
  and a HITL resume. Group member turns and sub-agent conversations are conversations of their own
  and are metered the same way, once. A turn's cost is the step's `audit:cost`: every LLM call of
  the turn priced at its configured prices plus tracked tool cost. Each step remembers what it has
  already been charged (`audit:metered_cost`), so a turn paused for human approval and resumed is
  charged once in total. Dream memory consolidation runs outside conversations and charges its
  priced calls directly.
- **Gating (before the next spend).** Once the month's total reaches the limit, every LLM task
  skips its model call and serves its configured fallback answer (`responseValidation.fallbackMessage`,
  or, when none is configured, "I'm sorry, I can't answer this because a usage limit has been reached."), recording `llm:spend_refused:<taskId>` on the step; a task already
  running sends no further re-ask, cascade escalation or guardrail reprompt, and a `classifier`
  guardrail does not call its model (reason `spend_refused`); tool calls are
  refused with an error result; and Dream stops consolidating. Nothing already running is cut
  short, so the turn that crosses the limit finishes and the total can end a little above it —
  unless you turn on the [hard ceiling](#hard-ceiling-cost-reservation-opt-in), which refuses the
  call that would cross the limit instead.

A turn that crosses the limit is never failed over it, and neither is a turn whose cost could not
be recorded because the quota store was down — the spend already happened. Its cost is not lost:
the turn's step records it as `audit:pending_cost`, and the conversation's next settle charges it
together with its own cost (the pending amount carries forward until a charge succeeds). It is
charged to the month that settle runs in: a charge lost to an outage across a month boundary lands
in the new month, because the closed month's counter has already been reset and there is no
window left to add it to. Undo and redo do not lose it either: each copies the pending amount of
the step it moves aside onto the step that becomes current, so a rerun or a next `say` after an
undo charges what is really owed — not an amount already recovered, and not an older value. Dream consolidation has no conversation to carry
it on, so a Dream charge lost to an outage is held in memory on the node and added to its next
priced consolidation charge — a restart before the store recovers loses it. A store
outage at the *gate* refuses the model call (fail closed), as below.

### Only priced spend counts

A model call is metered at its price — the config's `inputPricePer1M` / `outputPricePer1M`
(LLM task, cascade step, cascade judge, guardrail, group summary, Dream), completed by the
deployment's [price catalog](model-pricing.md). EDDI ships no active prices: with an empty
catalog, a model with no price on its config meters **$0** in token cost, so its calls alone
never reach the budget — but the priced tools a turn calls are charged to the same counter and
can. Price every model you want the budget to bound, in the config or the catalog; unpriced
calls are reported at deploy time, per step and as `eddi.llm.calls.unpriced`, and the opt-in
[strict mode](model-pricing.md#strict-mode) refuses them while a budget applies. Anthropic and
Bedrock cache tokens and Gemini thinking tokens are counted — see
[What the providers report](model-pricing.md#what-the-providers-report).

Group transcript window summaries, stance summaries and the
[SERVICE convergence judge](group-service-judge.md) are charged to the tenant too. Once the budget is
spent the summaries are skipped (plain truncation, an extracted stance) and the judge is not run — that
check counts as "not converged" and the discussion goes on.

Prices in a configuration are [held to a range](model-pricing.md#the-range-of-a-configured-price), and token counts to
[what a call can have used](model-pricing.md#reported-token-counts-are-checked). Neither keeps one agent from
spending the whole budget: a high price inside the range is charged, and there is no budget per agent that an
operator sets. The tenant's budget is the limit.

### Finding what used up the budget

The budget is one counter for the tenant, so one agent can stop all the others. `GET …/usage` shows the
total, not who spent it. To find the cause:

- The server log has a WARN when a charge uses the budget up: `The monthly cost budget of tenant '…' is
  used up: the last charge was $… by agent … (version …), conversation …`. A conversation title, a group's own
  calls and document work are named too; Dream, lesson consolidation and ingestion charges are not.
- That charge need not be the largest one. [Agent Health](agent-health.md) shows each agent's cost over time, and
  the [audit ledger](audit-ledger.md) the cost of every task.

Correct the price or undeploy the agent first, then reset the usage or raise the limit; otherwise the next
message spends the budget again.

### Charges the store could not take

A system charge (the calls above, and [document work](langchain.md)) that the tenant counter cannot
take is written to the `spend_outbox` collection (MongoDB) or table (PostgreSQL) with the time it was
incurred. The daily user and team counters of document spend use the same outbox. Any node posts the
waiting charges, once a minute:

- **Into its own period.** A charge is added to the UTC month (tenant) or UTC day (user, team) it was
  incurred in, not to the one in which the store recovers. The tenant counter holds one month only:
  if it has already moved on, the charge is not added to any month — it would use up a budget it does
  not belong to — but its spend event is still delivered, dated when the spend happened. A daily
  charge older than `eddi.documents.spend.retention-days` is dropped with the day it belonged to.
- **Once.** Each charge has an id that the counter stores together with the amount, so a charge whose
  answer was lost, or that two nodes post, counts once however long it waited. A counter keeps an id
  for as long as it would still take that charge. A month takes charges until 30 days after it ended
  and keeps their ids 10 days longer; a later one is treated like one for a month the counter has
  already left. A day's counter keeps its ids until the retention deletes it. Resetting a tenant's
  usage does not forget ids: a waiting charge that was already counted is not added to the new total.
  Where the ids are: MongoDB in the `tenant_usage` document (the latest) and the `tenant_charge_ids`
  collection (the others), and in the `document_spend_days` document; PostgreSQL in
  `tenant_cost_charges` and `document_spend_charges`.
- **Only into a unique counter.** On MongoDB, `tenant_usage` can hold two documents for one tenant,
  written by an early release; its unique `tenantId` index then cannot be built. Until the duplicates
  are removed, charges stay in the outbox (an ERROR names the collection, and
  `eddi_tenant_quota_unavailable_total{type="cost"}` rises). The index is tried again every minute, so
  no restart is needed. A charge still waiting 30 days after its month ended is no longer added.
- **Spend events** (attribution for analytics; per-team budgets do not use them) are withheld until
  the counter has taken the charge. They carry no such id, so one can be delivered twice when the answer
  to storing a charge was lost and another node had posted it by the time it was stored again.

**What can still be lost.** The outbox is in the same database as the counters, so in a full outage it
cannot be written either. Such charges wait in the node's memory and are stored by the next sweep or
an orderly shutdown. A node that is killed during the outage loses them, and past 256 waiting charges
the oldest are dropped; each of these is logged with its amount. A spend event is lost, though the
amount is counted, when a node dies between posting a waiting charge and delivering its event, or when
the answer to removing the posted charge from the outbox is lost. A user's daily charge (never a tenant
charge) is lost when, right after it was written, both the check whether that user was
[erased](gdpr-compliance.md) and the removal that follows a failed check fail.

Conversation turns do not use the outbox: an unposted turn charge is stored with the conversation and
charged at its next turn, in the month of that turn.

These calls are **not** metered today, priced or not:

| Call | Why |
|---|---|
| Embeddings (RAG retrieval, knowledge-base ingestion) | Embedding calls are not priced anywhere |
| A turn stopped by **lease loss** in cluster mode | Nothing of the turn is stored; the node that took the conversation over runs it again and meters that run |

A replayed idempotent turn (`Idempotency-Key`) is answered from the stored outcome and is not
metered again. A turn whose model phase **failed** is metered for what it spent before the failure
(the answered tool-loop rounds, the tools that ran, the cascade steps that were tried); the rolling
summary and `toolResponseLimits` summarization are metered at the task's prices when they run on
the task's own model, and at the catalog price of their own model otherwise.

To bound one conversation rather than the whole tenant, set the agent-level
`maxCostPerConversationUsd` — see [LLM Configuration → Per-conversation LLM cost
ceiling](langchain.md#per-conversation-llm-cost-ceiling).

## Failing closed

If the quota store cannot be read — the database is down, a query fails — the gate **denies** the
request rather than letting it through. Both the MongoDB and the PostgreSQL store answer with the
same message, `Quota accounting unavailable — denying request for safety`, surfaced as `503`, so a
caller cannot tell which backend refused and cannot get a different answer by retrying against
another node.

The [Admin API](#admin-api) reports such an outage, too. Listing the quotas, reading the usage and
resetting it answer `503` with a message that says what to do, never an empty list, zero usage or a reset
that was not made. `read_tenant_quota` over MCP returns the same message as an error.

The agent gate (`maxAgentsPerTenant`) is exact (with four exceptions, below, and once [every server runs this release](#while-servers-are-being-upgraded)), also when several agents are deployed at once or through several nodes. A deployment first reserves its place in the tenant's usage record (MongoDB: `agentSlots` in `tenant_usage`; PostgreSQL: `tenant_agent_reservations`) and gives it back once the deployment is recorded or has failed. While the deployment runs, its server extends the place every minute, so a deployment that takes long keeps it; a place whose server died, or could not reach the database, is free again 10 minutes after it was last extended. Before the loaded agent goes into service the deployment checks that the place is still its own, and asks for a new one if it is not. If the limit is full by then, or cannot be checked, the deployment ends in `ERROR` with the reason, and the agent serves nobody. This includes the update of an agent that is deployed already: while a limit is in force and the usage record cannot be read or written, it is refused with a `503` too, and the deployed version keeps serving. A new version of an agent that is deployed already reserves a place as well, but the agent counts only once: at the limit it can still be updated, and it keeps its place when the earlier version is undeployed while the new one loads. A deployment that hangs on a running server keeps its place until it ends or the server is restarted. A refused deployment answers `429` and says how many agents are allowed, how many are in use and what to do: undeploy one, or ask an administrator to raise the limit. When the last places are only reserved by deployments still running, it says to try again in a minute.

The gate counts the deployed agents, from the deployment records and every node's runtime registry (any `READY` version, not only the newest — a failed newer version does not hide a live older one). When that count cannot be read the deploy is refused with the same `503`, counted on `eddi_tenant_quota_unavailable_total{type="agent"}` — but only while an agent limit is in force; with no quota, a disabled one or `maxAgentsPerTenant: -1` the outage blocks nothing.

If the agent already serves when the database does not take its deployment record, the deployment ends as failed, but the agent is not taken out of service: its status on this server is `READY`, and the server's log says that it runs and is not recorded. A deploy with `waitForCompletion=true` answers `READY` with that text in `error`; when the wait ends while the record is still being written, `error` says that recording is not confirmed yet. The MCP tools return `error` as `deployError`, and the Manager and Workforce show it as a warning after deploying. Such an agent keeps its place, but it is not deployed on the other nodes or after a restart, and schedules that an undeploy switched off stay off. Nothing writes the record later by itself, because somebody may have undeployed the agent on another node meanwhile. Once the database answers again, deploy the agent again, which records it, or undeploy it. Its server looks once a minute and gives the place back when the agent no longer serves there or is recorded as deployed.

One case counts less than there is, and only in a cluster: an agent deployed with `autoDeploy=false` is not in the deployment records, only in the cluster's shared list of such deployments. While that list cannot be read, a server counts the recorded deployments and the agents it serves itself, writes a warning to its log and does not refuse; an unrecorded agent that only another server serves is then missing from the count, and the limit can be exceeded by it.

The second case needs a server that stands still, for example a paused virtual machine: if it stops right after a deployment confirmed its place, before the deployment is recorded, and stays stopped for more than the 10 minutes a place lasts, the place is free and another deployment can take it. When the server runs again it finishes the first deployment, and the tenant has one agent more than the limit. Undeploy one of them; until then every further new agent is refused.

The third case is an agent that serves without a record, as described above, while the database takes no writes for more than 10 minutes: its place cannot be extended and lapses. If the database answers again but the record still cannot be written, the other nodes do not count this agent.

The fourth case needs three steps that follow each other closely: a new agent reserves its place, then an update of a deployed agent reserves one, and then the deployed version of that agent is undeployed, all before the new agent is counted. The new agent does not see the place of the update, because it was reserved later, so both go into service and the tenant can have one agent more than the limit. Undeploy one of them; until then every further new agent is refused.

The monthly cost gate is the exception to the `503`, because it runs inside a turn: when the
month's spend cannot be read, an LLM task skips its model call and serves its fallback answer
(`llm:spend_refused:<taskId>` with `reason: tenant_accounting_unavailable`), a tool call gets an
error result, and Dream stops consolidating. The turn itself completes. Each refusal also counts on
`eddi_tenant_quota_unavailable_total{type="cost"}`, the same on both backends.

If the budget check itself throws instead of answering — a defect, not an outage — both gates
still refuse (the model call serves its fallback answer, the tool call gets an error result), but
under `reason: tenant_check_error`, counted on `eddi_llm_spend_refused_total{reason="tenant_check_error"}`
and **not** on `eddi_tenant_quota_unavailable_total`. It is logged at ERROR, with the stack trace
at most once a minute.

## Hard ceiling: cost reservation (opt-in)

By default the budget is charged **after** each settled turn, so the turn that crosses the limit
finishes and the month can end above it — and several conversations running at the same moment (on
one node or on many) all read the same remaining budget and can all pass. With a small monthly
budget that overshoot is the whole margin. The reservation mode closes it:

```properties
eddi.tenant.quota.cost-reservation.enabled=true
```

It is **off unless you set it**; with it off, nothing in this section applies and no extra store
operation runs. It applies to a tenant whose quota is `enabled` with a `maxMonthlyCostUsd` of `0` or
more (`-1` has nothing to hold against).

**How it works.** Before a call that costs money, EDDI *reserves its maximum cost* against the
tenant's monthly counter, in one atomic store operation: the call is granted only if
`cost so far + everything already reserved + this call's maximum <= limit`. Two nodes asking for the
last dollar cannot both get it. When the reservation does not fit, the call is **refused** — an LLM
task serves its fallback answer (`llm:spend_refused:<taskId>`, reason `tenant_budget`), a tool call
gets an error result — and nothing is spent.

| Call | Reserved | When |
|---|---|---|
| An LLM task's model phase | prompt tokens x input price + the model's output-token cap x output price, for every round the phase can run (an agent-mode task: `1 + maxToolIterations` rounds, each later round carrying up to `maxToolContextTokens` of tool output — the default cap when that is `0` or less, which switches the loop's own cap off; a cascade: every step) | Once, before the first model request; a tool loop resumed after human approval reserves the rounds it has left |
| A priced tool call (`toolPricing`, or a built-in's default price) | The tool's price | Right before the tool runs |

The prompt is sized from the messages about to be sent at three characters per token, which errs
high. A model without a price (in the config or the [catalog](model-pricing.md)) reserves $0, exactly
as it meters $0 — only priced spend is bounded. A model with no output-token cap of its own is sized
with `eddi.tenant.quota.cost-reservation.default-max-output-tokens` (default `4096`); set
`maxTokens` on the model and the reservation shrinks with it.

**Settling.** A reservation is *not* released when the call ends: the actual cost is charged to the
counter only when the turn settles, and releasing earlier would leave that spend counted nowhere.
So: when each LLM task finishes, its hold is **shrunk to the actual cost** (the difference goes back
at once); when the turn settles, the actual cost is **charged first** and then every hold of the turn
is released — the money is always counted as spent before it stops being counted as held. A turn
that pauses for human approval releases its holds at the pause and takes new ones on resume.

**Fails closed.** If the quota store cannot answer, the reservation is refused (reason
`tenant_accounting_unavailable`, counted on `eddi_tenant_quota_unavailable_total{type="cost"}`), the
same way the read-only gate refuses. A hold that is never released — the node died mid-turn — does
not pin the budget forever: the held total is dropped once **no hold has been added to it** for
`eddi.tenant.quota.cost-reservation.ttl` (default `PT10M`; set it above your longest turn), so every
hold in it is older than the TTL. Holds share one bookkeeping total per tenant, and on a busy tenant
overlapping turns keep that total above zero far longer than any single turn; expiring it by the age
of its first hold would discard the holds of calls still running. The flip side: a dead node's
unreleased hold on a tenant with continuous traffic stays counted until the tenant has a quiet spell
of one TTL, or until every live hold is released. That errs on the safe side, as does a failed
release, which also just waits out the TTL. The `reservedUsd` that the usage snapshot and the
Manager's Quotas page report is the stored total, so it can include such a dead hold until the next
reservation drops it.

The ceiling is only as tight as the estimate: a model hold is sized from the prompt at three
characters per token and the model's output cap (see above), not from a guaranteed maximum, so a
call whose real prompt tokenizes worse than that estimate can cost more than it held.

**What is *not* reserved.** The mode bounds the model phase of each LLM task and priced tool calls.
The smaller paid side calls — a same-model re-ask, a cascade judge, a guardrail classifier, a rolling
summary, group transcript and stance summaries, the SERVICE convergence judge, Dream — still go
through the ordinary read-only gate and are charged at settle, so they can add a little on top of the reservation; the reserved amount of the
task they belong to normally already covers them. Embeddings are not priced. The limit is therefore a
hard ceiling for the calls that carry the cost, not a bit-exact one.

| Setting | Default | Meaning |
|---|---|---|
| `eddi.tenant.quota.cost-reservation.enabled` | `false` | Turn the mode on |
| `eddi.tenant.quota.cost-reservation.ttl` | `PT10M` | How long an unreleased hold may pin the budget |
| `eddi.tenant.quota.cost-reservation.default-max-output-tokens` | `4096` | Output cap assumed for a model that sets none |

**Operating it.** The price of the guarantee is that near the limit the budget is held back by what
running turns *might* spend: with $3 left and a turn that can cost $2.50, a second turn that can cost
$1 is refused until the first settles. Keep `maxTokens` and `maxToolIterations` realistic. Metrics:
`eddi_tenant_cost_reservation_total{outcome}` (`reserved`, `refused`, `unavailable`, `release_failed`)
and `eddi_tenant_cost_reservation_usd_total{direction}` (`held`, `released`) — see
[Metrics](metrics.md). A rise in `refused` while `eddi_tenant_usage_cost_total` is still well below
the limit means holds are bigger than real turns: lower the output caps or the tool-loop depth.

Storage: the held total lives on the same per-tenant usage record as the month's cost (MongoDB:
`reservedUsd` / `reservedSince` on `tenant_usage`; PostgreSQL: the same columns, added to an
existing table on first start), updated with a single conditional write on both backends.

## Admin API

All five operations sit under `/administration/quotas` and require the `eddi-admin` role.

| Method | Path | Description |
|---|---|---|
| `GET` | `/administration/quotas` | List every configured tenant quota |
| `GET` | `/administration/quotas/{tenantId}` | Read one tenant's quota (`404` when the tenant has no row) |
| `PUT` | `/administration/quotas/{tenantId}` | Create or replace one tenant's quota; the path's `tenantId` wins over the body's |
| `GET` | `/administration/quotas/{tenantId}/usage` | Read the tenant's current counters |
| `POST` | `/administration/quotas/{tenantId}/usage/reset` | Zero the tenant's counters |

Over MCP an administrator's client reads the quota and usage with `read_tenant_quota` and changes it with
`update_tenant_quota`: lowering a limit or enabling the quota applies at once, raising a limit, making it unlimited
or disabling it is filed for an administrator's approval in the Manager — see
[Spend-Control Changes](spend-control-changes.md). Resetting the counters has no tool.

### Quota shape

```json
{
  "tenantId": "acme",
  "maxConversationsPerDay": 5000,
  "maxAgentsPerTenant": 50,
  "maxApiCallsPerMinute": 600,
  "maxMonthlyCostUsd": -1,
  "enabled": true
}
```

`-1` means unlimited for any of the four numeric limits. A `PUT` rejects a negative value other
than `-1` with a `400`.

A `PUT` replaces the whole quota, so all four limits and `enabled` are required; `tenantId` is
optional (the path names the tenant). A body that leaves one out is refused with a `400` naming
the missing fields — an omitted limit used to be stored as `0`, so a `PUT` that named only
`maxMonthlyCostUsd` set `maxAgentsPerTenant` to 0 and every deployment in the tenant was refused
with a `429`. To change one limit without restating the others, use the MCP tool
`update_tenant_quota`, which keeps every limit it is not given.

### Raising one tenant's ceiling

```bash
curl -X PUT "http://localhost:7070/administration/quotas/acme" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{
    "tenantId": "acme",
    "maxConversationsPerDay": 20000,
    "maxAgentsPerTenant": 50,
    "maxApiCallsPerMinute": 600,
    "maxMonthlyCostUsd": -1,
    "enabled": true
  }'
```

The write takes effect immediately on the node that took it: the service caches quotas but drops
the tenant's entry on every write, so the next check there reads the new row. Other cluster nodes
pick it up within the 5-second cache TTL.

### Usage shape

```json
{
  "tenantId": "acme",
  "conversationsToday": 143,
  "apiCallsThisMinute": 7,
  "monthlyCostUsd": 0.0,
  "minuteWindowStart": "2026-09-07T14:32:00Z",
  "dayStart": "2026-09-07T00:00:00Z",
  "costMonth": "2026-09",
  "reservedUsd": 0.0
}
```

`reservedUsd` is the budget held for running turns by the [hard ceiling](#hard-ceiling-cost-reservation-opt-in); it is `0` while that mode is off.

Counters from an expired window read as zero rather than as their stale value, so a `conversationsToday`
of `0` on a tenant that was busy yesterday is correct, not a lost write.

Resetting is an operator escape hatch — it zeroes the stored counters for the current windows and
does not change the limits.

## Not to be confused with `toolQuotas`

A tenant quota is shared by everyone in the tenant. To cap what **one user** may do with a **tool**
within a time window — "100 content improvements per user per day", across conversations and nodes — use
the agent designer's [`toolQuotas`](langchain.md#per-subject-tool-quotas-toolquotas), which is configured
per LLM task and counted per subject. The two stack: a call must pass both.

To give each **team** (a group) its own monthly share of the tenant's budget, use a group's
[`teamBudget`](team-budgets.md). Both apply: a team stops at its own cap or when the tenant's runs
out, whichever comes first.

## See also

- [Configuration Reference](configuration-reference.md) — the `eddi.tenant.quota.*` defaults
- [Metrics & Monitoring](metrics.md) — the quota counters exposed at `/q/metrics`
