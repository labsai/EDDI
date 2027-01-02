# Model Pricing and Cost Accounting

EDDI turns every model call's token usage into dollars, and those dollars feed the
conversation's tracked cost (`audit:cost`), the agent's `maxCostPerConversationUsd`, a
cascade's `maxCostPerRun`, a group's `maxCostPerDiscussion`, the tenant's
[monthly cost budget](tenant-quotas.md#the-monthly-cost-budget) and the audit ledger. (The
`/v1` usage block reports tokens only.) This page explains how a call is priced, where the prices come from,
how to see spend that has no price, and how to refuse it.

## In short

- **Token usage is normalized** in the decorator around every chat model, so every
  provider's counts mean the same thing before they are priced (see
  [What the providers report](#what-the-providers-report)).
- **One price resolution** prices every call: the config's own prices first, then its
  optional `pricing` object, then the deployment's **price catalog**, then fallbacks.
- **The catalog** is one document per deployment, edited in the Manager under
  *Model prices* (or `PUT /administration/model-prices`). It starts **empty**: an
  empty catalog prices exactly as EDDI did before it existed.
- **Unpriced calls are visible** — deployment warnings, a per-step `audit:pricing`
  record, the `eddi.llm.calls.unpriced` metric and an *Unpriced models seen* panel.
- **Strict mode is opt-in**: `unpricedPolicy` `REFUSE_WHEN_BUDGETED` or `REFUSE`
  refuses an unpriced call before it is made.

## Explicit zero prices

An explicit `0` is a real price — a self-hosted model is free — and by default it
beats the catalog. On a **hosted** provider it also keeps `audit:cost` at 0, so
cost ceilings, tenant budgets and `unpricedPolicy` never see that model's spend.
That stays allowed, but it is made visible and can be forbidden:

- **Visible.** A task, cascade step or judge priced at an explicit zero on a
  provider other than `ollama`, `jlama` or `openai-compatible` produces a warning
  at save (server log) and at deploy (the deployment's warnings), and every pricing
  evaluation at such a zero increments `eddi.llm.pricing.explicit_zero_evaluations{provider}`
  (a call's usage can be priced more than once, so this shows that such prices are
  in use rather than counting calls).
- **Forbidden, if you want.** `eddi.llm.pricing.catalog-floor=true` makes the
  catalog a floor: a configured price for a model the catalog knows is raised to the
  catalog's (a higher configured price stays; a model the catalog does not know
  keeps what the config says). The base, cache and long-context prices are all
  floored, a cache price against what the catalog bills cached tokens at (its
  input price when the catalog sets no cache price); a local or self-hosted provider (`ollama`, `jlama`, `openai-compatible`)
  is never floored, so a free model stays free. Default `false`, today's behaviour.
- A **partial** zero (`inputPricePer1M: 0, outputPricePer1M: 10`) hides half of the
  spend and is warned about and counted like a full one.

## Price resolution

For one call, each price — input, output, cache read, cache write, and the
long-context tier's — is chosen in this order:

1. The config's explicit `inputPricePer1M` / `outputPricePer1M`: the LLM task's; a
   cascade step's, else the cascade's defaults (a step never inherits the task's);
   the cascade judge's; a guardrail's, a group window or stance summary's, Dream's.
2. The config's optional `pricing` object (LLM tasks and cascade steps):
   `cacheReadPricePer1M`, `cacheWritePricePer1M`, `longContext`.
3. The catalog entry matched by the model that answered (see [Matching](#matching)).
4. Fallbacks:
   - a cache price that is still unknown is the **input price**. That is conservative for
     cache reads (they cost less than input) but **not** for cache writes, which several
     providers price above input (Anthropic: $3.75 against $3.00): an absent cache-write
     price under-counts those writes, and an under-count can let spend pass a hard
     budget. Set `cacheWritePricePer1M` whenever it exceeds the input price;
   - a long-context price that is unknown is the base price of the same kind;
   - **no input and no output price anywhere is _unpriced_**: the call costs $0 and
     is counted. An explicit `0` is a real price (self-hosted models) and is never
     counted as unpriced. A price for only one side is enough to make the call _priced_
     (strict mode admits it), but the side with no price costs $0, so **set both the
     input and the output price** to account for both token buckets. This is deliberate:
     a model that is genuinely free on one side is priced `0` on it, and treating every
     half-priced entry as unpriced would refuse those.

When a config sets no price of its own, each call is priced at the catalog entry it
matched **when it returned** — a catalog edit in the middle of a turn cannot tear one
call's price.

The cost of a call is

```text
cost = ( max(0, input − cacheRead − cacheWrite) × inputPrice
       + cacheRead  × cacheReadPrice
       + cacheWrite × cacheWritePrice
       + output     × outputPrice ) / 1,000,000
```

where `input` is **all** prompt tokens (cached ones included) and `output` includes
thinking. Tokens of a call whose own prompt is longer than the matched entry's
`longContext.thresholdTokens` (strictly greater, as providers phrase it: "over 200K")
are priced at the tier's prices. Each call is classified on its own prompt, so the
summed rounds of a tool loop never move a short call into the tier.

### The `pricing` object on a task or cascade step

```json
{
  "type": "anthropic",
  "parameters": { "modelName": "claude-sonnet-4-6" },
  "inputPricePer1M": 3.0,
  "outputPricePer1M": 15.0,
  "pricing": {
    "cacheReadPricePer1M": 0.30,
    "cacheWritePricePer1M": 3.75,
    "longContext": { "inputPricePer1M": 6.0, "outputPricePer1M": 22.5 }
  }
}
```

Every field is optional; absent means the catalog (then the fallbacks) decides. The
long-context **threshold** is a property of the model and comes from the catalog
entry, so `longContext.thresholdTokens` is ignored here. Prices must be finite and
between 0 and 10 000; anything else fails the deployment. The maximum a save accepts is [lower by default](#the-range-of-a-configured-price).

### The range of a configured price

Whoever writes an agent sets prices that are charged to the budget of the whole tenant. Every
such price is held to a range. The maximums are operator settings:

| Price | Default maximum | Setting |
|---|---|---|
| `inputPricePer1M` / `outputPricePer1M` of an LLM task, a cascade, its steps and its judge, a guardrail, `titleGeneration`, Dream, a group's `contextWindow`, `stanceSummary`, `lessonConfig.consolidation` and SERVICE judge, `documents.bridge.images`; the `pricing` object; an ingestion source's `costPerMillionTokens` | 1 000 USD per 1M tokens | `eddi.llm.pricing.max-configured-price-per-1m`, up to 10 000 |
| `toolPricing` (per call), `documents.bridge.audio.pricePerMinute`, an ingestion source's `mediaCostPerItemUsd` | 10 USD | `eddi.llm.pricing.max-configured-price-per-unit`, up to 100 |

Raise a maximum if a model or tool really costs more. The price catalog is for administrators and keeps its own
limit of 10 000, so a model above the maximum can also be priced there.

- **A save above the maximum is refused** with a `400` that names the field and the range, for
  administrators too. `NaN` and a number too large to represent (`1e400`) are refused as well. A price
  sent as text (`"12"`) is read as a number. A `${vars:…}` or template expression is not a price and is
  refused, except in a guardrail's parameters, which are text: there it counts as no price.
  Import, sync and copy keep the value and log a warning, with one exception: importing a knowledge base with a
  dollar budget (`maxCostPerRunUsd`, `maxCostPerDayUsd`) fails when its source's price is above the maximum and the
  catalog has no price for the embedding model, because nothing then enforces the budget.
- **A stored price above the maximum is not charged as written.** The agent still deploys. For an
  LLM task the deployment's warnings name the field; for the other documents the log names the document.
  - A token or per-minute price counts as *not set*: the catalog prices the call, otherwise it is unpriced and
    [`unpricedPolicy`](#strict-mode) decides. Under the default `ALLOW` such a call **costs $0 and counts against no
    budget**. When only one of `inputPricePer1M` and `outputPricePer1M` is unusable, a negative one in a guardrail
    included, both count as not set.
    The catalog has no prices for audio transcription: one whose `pricePerMinute` is above the maximum stays unpriced until
    that price is corrected or the maximum raised. In Dream and a group's settings a negative price means "not set" and leaves the
    other one in use.
  - A tool price or media item price is charged at the maximum, because it has no catalog to fall back to. That holds
    for the default of a media item as well, if the maximum is below it.
  - An ingestion source with a budget per run or day (`maxCostPerRunUsd`, `maxCostPerDayUsd`) and no catalog price stops
    running, and its run says which price to correct. With `maxCostPerMonthUsd` alone it goes on with a warning in the log, and
    the monthly budget then does not count its embeddings.
- **A high price inside the range is charged.** The range catches typing errors and invented numbers. It does not
  keep one agent from using up the tenant's budget: at 1 000 USD per 1M tokens, a turn of 100 000 tokens costs 100 USD.
  The agent's own `maxCostPerConversationUsd` does not prevent that, since the same author sets it. EDDI has no budget per
  agent that an operator sets. The tenant's budget is the limit, and the log
  [names the charge that reached it](tenant-quotas.md#finding-what-used-up-the-budget).
  [Cost reservation](tenant-quotas.md#hard-ceiling-cost-reservation-opt-in) largely keeps the total from going past the budget: what it
  holds for a call is an estimate, false usage within the caps below can exceed it, and a call that fits into what is left is allowed.

### Reported token counts are checked

A provider reports how many tokens a call used, and an agent's author can choose the endpoint (`baseUrl`) that reports it.
A count is therefore charged only up to what the call can plausibly have used:

| Count | Most that is charged |
|---|---|
| Input, text-only request | 2 × the UTF-8 bytes EDDI sent (messages, tool definitions, response schema) + 10 000 |
| Output, when the call sets an output limit | 2 × that limit + 10 000 |
| Any call; the only cap with images, audio or files, or without an output limit | `eddi.llm.pricing.max-input-tokens-per-call` (2 000 000) and `eddi.llm.pricing.max-output-tokens-per-call` (200 000) |
| Embedding tokens | 2 × the characters embedded + 10 000 |

Cached, reasoning and long-context tokens are parts of the input or output and are held to the same cap. A call above its
cap succeeds and is **charged at the cap**. A WARN names the agent, the conversation and both numbers, and
`eddi.llm.usage.capped` counts it.

The cap can be wrong: a provider may add a long hidden prompt or run its own tools, and some do not count reasoning
against the output limit. Real spend above the cap is then undercounted. Watch the metric, and compare with the provider's
bill if it rises. The two settings move only the absolute caps.

A provider that reports **no usage** is charged for an estimate of one token per three UTF-8 bytes of text: somewhat high
for English, about one token per character for Chinese, Japanese and Korean. `eddi.llm.usage.estimated` counts it.
Images, audio and files are not part of the estimate. A figure description by the
[document bridge](document-handover.md) is charged for the bridge's own estimate instead, which counts the image.

### What gets priced where

| Call | Priced at |
|---|---|
| LLM task, tool loop, HITL resume, format re-asks, reprompts | the task's prices, completed by the catalog |
| Cascade step | the step's prices, else the cascade's defaults — never the task's |
| Cascade confidence judge | the judge's prices |
| Rolling conversation summary, tool-response `summarize` | the task's prices **only when it runs on the task's own model**; another model is priced from the catalog (it used to be charged at the task's rates) |
| Guardrail classifier and judge | the guardrail's `inputPricePer1M`/`outputPricePer1M` parameters |
| Group window and stance summaries | their config's prices — and now **charged to the tenant** (see [Spend attribution](#for-other-features-spend-attribution)) |
| Dream consolidation | the Dream config's prices, else the catalog |
| Embeddings written by source ingestion | the source's `costPerMillionTokens`, else the catalog's input price for the knowledge base's embedding model. Tokens come from the provider when it reports them, otherwise characters ÷ 4. The tenant's budget is checked before each document is embedded, even when the model has no price, and charged after it; see [rag.md](rag.md#ingestion-sources) for the source's own monthly ceiling |
| Embeddings at query time (RAG retrieval) | not priced (next gap) |

## The deployment price catalog

```json
{
  "revision": 7,
  "unpricedPolicy": "REFUSE_WHEN_BUDGETED",
  "entries": [
    { "provider": "anthropic", "model": "claude-sonnet-4-6*",
      "inputPricePer1M": 3.0, "outputPricePer1M": 15.0,
      "cacheReadPricePer1M": 0.30, "cacheWritePricePer1M": 3.75,
      "asOf": "2026-11-02", "source": "https://platform.claude.com/docs/en/about-claude/pricing" },
    { "provider": "anthropic", "model": "claude-haiku-5-5*",
      "inputPricePer1M": 0.10, "outputPricePer1M": 0.50,
      "longContext": { "thresholdTokens": 100000, "inputPricePer1M": 0.50, "outputPricePer1M": 2.50 } },
    { "provider": "ollama", "model": "*", "inputPricePer1M": 0, "outputPricePer1M": 0 },
    { "provider": "openrouter", "model": "openrouter/auto", "inputPricePer1M": 15, "outputPricePer1M": 75,
      "note": "cap price: the routed model is not known before the call" }
  ]
}
```

The prices above illustrate the shape; take real prices from the provider.

- **One document per deployment**, stored in MongoDB (`modelpricecatalog`) or
  PostgreSQL (`model_price_catalog`). It is operational settings, not a versioned
  resource, and it is **not** part of an agent ZIP: prices belong to the deployment.
  Move it between environments with the Manager's JSON export and import. A file that
  holds only `entries` leaves `unpricedPolicy` as it is; when a file names a looser
  policy than the one on the page, the Manager says so before you save and offers to
  keep yours. An unknown policy name is refused and nothing is imported.
- **Writes are compare-and-set** on `revision`: send the revision you read (as
  `If-Match` or in the body); a stale one answers `409` with `currentRevision`.
- **A `PUT` replaces the whole catalog**, so `unpricedPolicy` and `entries` are both
  required. A body that leaves one out is refused with a `400` naming it, and nothing
  is stored; send `"entries": []` to empty the catalog on purpose.
- **Only `eddi-admin` writes.** The catalog is a budget lever — lowering a price to $0
  is raising a budget. Over MCP, `update_model_prices` applies only changes that make
  spending stricter; anything that could lower what a call costs waits for an
  administrator to approve it in the Manager (see [Spend-Control Changes](spend-control-changes.md)).
  The Platform Operator has no write grant. Editors can read it and resolve a model.
- **Limits**: at most 500 entries; `model` is 1–128 characters of `A–Z a–z 0–9 . _ : / @ + -`
  with `*` only as a leading and/or trailing wildcard; `provider` is a model type of
  this deployment or `*`; prices 0–10 000; `thresholdTokens` 1 000–10 000 000; `note`
  and `source` ≤ 512 characters, `source` must be an http(s) link (display only, never
  fetched); no duplicate provider/model pairs; ≤ 256 KB in all.
- **Multi-node**: a write applies on its node immediately; every node re-reads the
  catalog every 30 seconds.
- **Store outage**: at boot the catalog is empty (prices from configs only); later
  the last good catalog is kept. `eddi.llm.price.catalog.load.failures` counts it.

### Matching

`provider` is the EDDI model type (`anthropic`, `openai`, `gemini`, `bedrock`,
`xai`, `openai-compatible`, …) or `*`. `model` compares case-insensitively:

1. an entry for the provider whose model is the exact name;
2. an entry for the provider whose wildcard has the **longest literal part** —
   `gpt-4o-mini*` beats `gpt-4o*`;
3. the same over entries for provider `*`.

Both the name the provider **reported** (OpenAI's dated snapshots, the model behind an
Azure deployment, the model OpenRouter routed to) and the name that was requested are
looked up. When only one has an entry, that one prices the call. When both have one, the
entry that makes the call cheaper does: without prices of the configuration's own, the requested
model's entry is then the most a call can cost, so an endpoint cannot name a more expensive model than the one configured, and a
router's cap price still gives way to the price of the model it chose. If a more expensive model
really answered, the call is undercounted; `eddi.llm.usage.capped` with `kind="model"` counts these calls. So an exact `gpt-4o` entry also prices a response from
`gpt-4o-2024-08-06` requested as `gpt-4o`.

### Reference prices

EDDI ships **no active prices**. It bundles a read-only reference list
(`GET /administration/model-prices/reference`) of list prices for Anthropic, OpenAI
and Gemini (Google AI) models, each entry with its `asOf` date and the `source` page
it was read from. The Manager's *Load reference prices* shows a diff and merges it
into the catalog only when an admin saves — from then on the admin owns every
number. Upgrading EDDI never changes what a tenant is charged.

Prices go stale. The Manager flags entries whose `asOf` is older than 120 days, and
`eddi.llm.price.catalog.oldest_asof_days` exposes the age of the oldest one
(`eddi.llm.price.catalog.entries` counts the entries).

## What the providers report

Normalization happens once, in the decorator `ChatModelRegistry` wraps around every
chat model, against langchain4j's per-provider usage classes:

| Provider | Input as reported | What EDDI does |
|---|---|---|
| Anthropic, Bedrock | excludes cache reads and writes | adds cache reads and writes to input, keeps both as `cacheReadTokens` / `cacheWriteTokens` |
| OpenAI and every OpenAI-client type (xAI, DeepSeek, Moonshot, Qwen, Zhipu, MiniMax, OpenRouter, Groq, `openai-compatible`) | `prompt_tokens`, cached included | keeps input; takes the cached subset from `prompt_tokens_details` |
| Gemini (Google AI) | cached content included; **output excludes thinking** | adds `thoughtsTokenCount` to output |
| Gemini on Vertex | thinking only visible as `total − input − output` | adds that residual to output |
| Azure OpenAI, Mistral, Ollama, Hugging Face, Jlama, Oracle GenAI | no cache detail | passes through |

Two consequences, both deliberate:

- **Anthropic and Bedrock cache tokens are now charged.** They were $0 before. Without
  a cache price they are charged at the input price until you set one.
  `audit:token_usage.inputTokens` grows because it now includes them.
- **Gemini thinking tokens are now output** — they are billed as output.

OpenAI-family numbers do not change unless a `cacheReadPricePer1M` is configured, in
which case they go down. Presets whose cache fields langchain4j does not map
(DeepSeek reports `prompt_cache_hit_tokens`) are charged at the input price — an
over-count. Anthropic prices 5-minute and 1-hour cache writes differently but reports
one write total: set `cacheWritePricePer1M` to the rate of the TTL you use.

The escape hatch `eddi.llm.pricing.provider-normalization=false` (environment
variable `EDDI_LLM_PRICING_PROVIDER_NORMALIZATION=false`) restores the old counts; the
catalog is still used.

## Seeing unpriced spend

- **Deployment warnings** — `[unpriced-model] llm task '…': the model 'type/name' has no
  price …` in the deployment status and the log, for the task's model, each cascade
  step, the cascade judge, a summary on another model and the tool summarizer. A model
  name that is a template is reported as checked per call.
- **Per step** — `audit:pricing` = `{calls, unpricedCalls, sources, cacheReadTokens,
  cacheWriteTokens}`, copied into the audit entry's `llmDetail.pricing`.
- **Metrics** — `eddi.llm.calls.unpriced{provider, model, site}`,
  `eddi.llm.cost.usd{provider, model, source}`, `eddi.llm.tokens{type=cache_read|cache_write|reasoning}`
  and `eddi.llm.pricing.refused{site, reason}`; see [Metrics](metrics.md).
- **Manager** — *Model prices → Unpriced models seen*: provider, model, site, count
  and last seen on the node that served the page since it started (at most 200
  rows), with an *Add price* shortcut.

## Strict mode

`unpricedPolicy` decides what happens to an unpriced call:

| Policy | Effect |
|---|---|
| `ALLOW` (default) | the call runs, costs $0 and is counted |
| `REFUSE_WHEN_BUDGETED` | refused while a dollar ceiling applies: the tenant's monthly budget, the agent's `maxCostPerConversationUsd`, a cascade's or Dream's `maxCostPerRun` |
| `REFUSE` | every unpriced call is refused |

The policy in force is the **stricter** of the catalog's and the operator's floor,
`eddi.llm.pricing.unpriced-policy-floor` (environment variable
`EDDI_LLM_PRICING_UNPRICED_POLICY_FLOOR`, default `ALLOW`). An admin's catalog edit
cannot loosen the floor, and neither can a store outage. A value that cannot be
parsed reads as `REFUSE`.

The check runs **before** the call against the requested model; the model that
answers is not known yet. A router such as `openrouter/auto` therefore needs a
catalog entry under strict mode — a cap price, as in the example above.

What a refusal does is the caller's existing failure path:

| Caller | On refusal |
|---|---|
| LLM task | serves the fallback; `llm:spend_refused:<taskId>` with reason `unpriced_model` |
| Cascade step | counts as a failed step and escalates; all steps refused fails like an all-failed cascade |
| Model guardrail | "could not decide" — its `failMode` applies |
| Group window / stance summary | plain truncation / an extracted stance |
| Dream | the user's consolidation stops for this run |

Not refused in this version (still priced and counted): the rolling conversation
summary, the tool-response summarizer and the cascade's confidence judge.

A refusing policy never fails a deployment: the deployment warning says the calls
will be refused.

## For other features: spend attribution

Three stable, public entry points for features that call models or keep their own
spend view.

**Pricing a call** — `ModelPriceResolver.price(PriceOverride override, Map<?,?> usage)`
returns `PricedSpend(usd, unpricedCalls, source, cacheReadTokens, cacheWriteTokens)`.
Pass the response's `ToolContextBudget.tokenUsageMap(response.tokenUsage())` (it
carries the metered fields) and `PriceOverride.of(inputPer1M, outputPer1M)` from your
config, or `PriceOverride.NONE`. `ModelPriceResolver.resolve(provider, model)` returns
the catalog entry for a model; `TokenPricing.cost(in, out, usage)` is the same
resolution for callers that hold two prices.

**Refusing unpriced calls** — `UnpricedCallPolicy.check(override, provider, model,
memory, callerHasCeiling, site)` returns a refusal or null; `require(…)` throws.

**Group spend** — a call made for a group outside a member turn asks
`SystemSpendMeter.admit()` first and hands the usage to
`SystemSpendMeter.charge(groupConversation, key, override, usage, detail)` after: it
prices, records in the group's cost ledger by key (a re-run is idempotent), charges the
tenant the increase and notifies the sinks.

**Document spend** — a call made for a document owner outside any turn (a summary job,
the modality bridge) asks `DocumentSpendGate.admit(owner, estimateUsd)` first — the
tenant budget, then the user's and the team's [daily document ceilings](langchain.md#daily-document-spend-ceilings)
— and hands the usage to `SystemSpendMeter.charge(spendOwner, key, override, usage, detail)`
after. `SpendOwner(ownerKey, userId, teamSpaceId, tenantId)` names whom it is charged to
(a null `tenantId` is the default tenant). One call prices, adds to the owner's user and
team day buckets, charges the owner's tenant and notifies the sinks with kind `DOCUMENT`.
There is no ledger to charge by replacement: every call adds its full cost, so a caller
charges each model call once (a cached result is not a call). `key` labels the operation
in logs. An unpriced call costs $0, counts in the buckets and is reported under the
unpriced `site` `document`.

**Receiving spend** — implement `ISpendSink` as an `@ApplicationScoped` bean. Its
`onSpend(SpendEvent)` is called synchronously after every charge the tenant counter
accepted: settled turns (`TURN`, from `TurnCostMeter`: one per accepted charge, so a step
that pauses and resumes can produce two), Dream runs (`DREAM`), group machinery (`GROUP_SYSTEM`),
model-written conversation titles (`CONVERSATION_TITLE`), document work charged to an owner (`DOCUMENT`)
and knowledge-base ingestion (`INGESTION`, detail `rag:<knowledge base id>:<source id>` — see
[rag.md](rag.md#budgets)).
A `SpendEvent` carries `tenantId, conversationId, agentId, agentVersion, userId,
groupId, groupConversationId, kind, detail, usd` (the delta just charged),
`unpricedCalls, inputTokens, outputTokens` (a turn's are the increase since that
step's previous event, i.e. deltas, not step totals; sum them across the events of a
step) and `at`.
A member turn's `groupId` is the group the orchestrator put on the turn. A sink's
exception is logged and swallowed.

## REST

| Method | Path | Role | |
|---|---|---|---|
| GET | `/administration/model-prices` | admin, editor | catalog, effective and floor policy, known model types |
| PUT | `/administration/model-prices` | admin | replace (`If-Match: <revision>`; `unpricedPolicy` and `entries` required); 400 with `violations`, 409 with `currentRevision` |
| GET | `/administration/model-prices/resolve?provider=&model=` | admin, editor | the entry that prices a model |
| GET | `/administration/model-prices/reference` | admin | the bundled reference prices |
| GET | `/administration/model-prices/unpriced` | admin, editor | unpriced sightings on this node |

Changes an MCP client proposed and an administrator decides live under
`/administration/spend-control-changes` — see [Spend-Control Changes](spend-control-changes.md).
