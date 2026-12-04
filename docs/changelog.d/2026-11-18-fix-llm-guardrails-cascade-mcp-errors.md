## fix(llm,mcp): guardrail types, cascade credentials, MCP errors, audit and bounds (2026-11-18)

**Repo:** EDDI (`fix/llm-guardrails-cascade-mcp-errors`)

Findings O1, O3, O4, O7 (LLM providers, cascade, guardrails) and N1, N2, N3, N5 (MCP server) of the November 2026 code review.

### Upgrade notes (each one is a behaviour change)

**The policy for the save-time checks added here:** an *interactive* save (REST, MCP, the Manager) refuses; an *import*,
instance-to-instance *sync*, *upgrade* or *duplicate* of an LLM config only logs one WARN per problem (it is a config that
existed and ran before), via `LenientConfigWrite`; the hard failure for an unknown guardrail type is at **deploy**, and
that stays. The setup wizard writes configs it generates itself, so it needs no lenient path
(`SetupWizardLlmConfigsPassLlmChecksTest` holds every generated LLM config to the strict checks). **Left strict:** the
API-agent re-sync (`ApiAgentSyncService`, `POST …/sync-api`) rewrites the *stored* LLM config through the loopback REST
client — a separate HTTP request the thread-bound lenient marker cannot reach — so re-syncing an agent whose stored LLM
config carries an unknown guardrail type or a keyless cross-provider step is refused until that config is fixed. No
client-settable switch was added; one mechanism for all stores is being settled in
`fix/config-validation-import-and-delete-guards`.

- **An unknown or mistyped input/output guardrail type fails the deploy** (`pii-redacton`): the message names the config
  (its URI, so id and version), the task, the list, the index, the type and the known types. A stored config written by an
  older version that carries one now stops deploying, and cannot be saved interactively. Importing or duplicating it still
  works (with a WARN). Intended fail-closed behaviour: until now the entry was skipped with one WARN and the protection did not exist.
- **A cascade step of another provider type inherits only an allow-list of the task's parameters**: `temperature`,
  `topP`, `topK`, `maxTokens`, `maxOutputTokens`, `maxCompletionTokens`, `maxNewTokens`, `seed`, `stopSequences`,
  `frequencyPenalty`, `presencePenalty`, `responseFormat`, `jsonMode`, `timeout`, `logRequests`, `logResponses`,
  `logRequestsAndResponses`, the model name (`model`, `modelName`, `modelId`) and the task's own `systemMessage`, `prompt`,
  `addToOutput`, `convertToObject`, `responseSchema`, `logSizeLimit`, `includeFirstAgentMessage`. Everything else — every credential and
  endpoint, `customHeaders`, every account/region/project/deployment/organisation key (Azure `deploymentName` and
  `apiVersion`, Vertex `project`/`location`, Bedrock `guardrailId`, Gemini `cachedContentName`, …), end-user ids (`user`,
  `safetyIdentifier`) and vendor-specific options (`thinkingBudget`, `reasoningEffort`, `customParameters`,
  `safetySettings`, …) — is no longer inherited across types, so a step of another vendor must set its own. A stored
  config whose cross-provider step relied on the task's `apiKey` fails to deploy and to save interactively ("give the step
  its own apiKey"); keyless types (`ollama`, `jlama`, `openai-compatible`, `bedrock`, `gemini-vertex`, `oracle-genai`) are exempt.
- **A `judge_model` cascade with no usable verdict now escalates.** A missing or unbuildable judge, a judge call that throws
  or returns no usable confidence, and a structured-output wrapper whose confidence is unusable all score 0.0 (on the last
  step the answer is still returned) instead of the heuristic's accepting 0.8. `heuristic.fallbackWhenJudgeUnavailable: true`
  restores the heuristic — despite its name, for every one of these cases. **Expect more escalations** (and so more cost)
  wherever a judge was flaky or a model answered with a confidence outside the range; the new counter
  `eddi.llm.confidence.unusable{source}` (charted next to *Escalations by reason*) says how many and why.
- **Confidences are read one way** (judge, structured-output wrapper, task-force bids): `0..1` as is (a JSON number, a
  numeric string or a decimal comma `"0,85"`), `1` is 1.0, a whole number 2..100 or `"85%"` is a percentage, anything
  else (`1.5`, a 1-5 scale, a negative, above 100, text, `null`) is unusable. A model answering `7` on a 1-10 scale reads
  as 7 % and escalates. A bid with an unusable confidence now bids 0.0 instead of a clamped, winning 1.0.
- **`read_conversation_log` returns the newest 50 steps by default** (at most 500); it returned the whole conversation.
- **MCP tool errors no longer carry exception text** (an `INTERNAL` error with a reference id; the log has the exception).
  Messages EDDI authors for the caller (the setup wizard's validation, a cascade request that cannot be applied, spend-control
  refusals, review validation, the conversation service's own refusals) are still described.
- **MCP results are bounded** (100,000 characters; an over-long result is valid JSON of the same shape with the newest list
  entries and `truncated`, `total…`, `returned…`, `hint`); `list_user_memories` pages in the store; page limits are clamped.
- **New switch `eddi.llm.pricing.catalog-floor`** (default `false`, no change): the price catalog as a floor under configured
  prices (base, cache and long-context; never on local providers). An explicit 0 (full or partial) on a hosted provider is
  warned about at save and deploy and counted in `eddi.llm.pricing.explicit_zero_calls{provider}` either way.
- New admin-action ledger entries for in-process MCP mutators, with the target ids — every outcome, refusals included
  (also of an anonymous caller, who exists only where authentication is off). `list_team_cadences` and
  `get_visible_memories` are recorded too (they write as a side effect), and the spend-control tools now also leave an
  admin-action entry for a refusal.
- **Paging is stable:** `list_user_memories` orders by last update, then id. MongoDB gets an index of that order
  (`idx_user_updated_id`); PostgreSQL reads it from its existing `idx_um_user_updated` and sorts only the ties, because
  its schema setup runs on first use and a new index there is a write-blocking build on an existing table.
- `fire_schedule_now` and `read_schedule` reduce a fire's thrown-failure text to its exception type.

### O1 — credentials never cross provider types in a cascade

`CascadeCredentialPolicy` decides which keys are provider-bound and which steps need their own key;
`CascadingModelExecutor.mergeParams(base, step, taskType, stepType)` applies it at run time (global variables resolved,
so a templated type is covered), `CascadeConfigValidator` refuses at deploy (was a WARN), `LlmStore` refuses an interactive
save. The judge never inherited task parameters. The deploy message is prefixed with the config URI.

**Files:** [`CascadeCredentialPolicy.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadeCredentialPolicy.java),
[`CascadingModelExecutor.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadingModelExecutor.java),
[`CascadeConfigValidator.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadeConfigValidator.java),
[`LlmTask.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LlmTask.java), [`model-cascade.md`](../model-cascade.md)

### O4 — unknown guardrail type is a deploy error

`GuardrailService.unknownTypeProblems(listName, configs)`; `LlmTask.validateGuardrails` (deploy) and `LlmStore`
(interactive save, via the new `GuardrailService` constructor argument; the two-argument constructor skips the check).
Import, sync, upgrade and duplicate (`RestImportService`, `UpgradeExecutor`, `RestLlmStore.duplicateLlm`) run inside
`LenientConfigWrite`, where `LlmStore` only logs.

**Files:** [`GuardrailService.java`](../../src/main/java/ai/labs/eddi/modules/llm/guardrails/GuardrailService.java),
[`LenientConfigWrite.java`](../../src/main/java/ai/labs/eddi/configs/LenientConfigWrite.java),
[`LlmStore.java`](../../src/main/java/ai/labs/eddi/configs/llm/mongo/LlmStore.java),
[`RestImportService.java`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java),
[`UpgradeExecutor.java`](../../src/main/java/ai/labs/eddi/backup/impl/UpgradeExecutor.java),
[`langchain.md`](../langchain.md), [`security.md`](../security.md), [`tool-call-guardrails.md`](../tool-call-guardrails.md)

### O7 — confidence values; a missing judge escalates

`ReportedConfidence` is the one reading (see above); `ConfidenceEvaluator` and `TaskBidEngine` use it. The documented range
is 0.0 to 1.0, so a percentage reading was chosen only for whole numbers and `%` values.

### O3 — an explicit zero price is visible, and can be forbidden

`ExplicitPrices` warns (save: log; deploy: `PricingLint`), counts (`provider` tag from the known provider types, else
`other`) and `eddi.llm.pricing.catalog-floor` raises configured prices to the catalog's. The Full metrics dashboard
charts the counter. There is no warnings channel in the store's REST response, so the save-time warning is a log line.
Not done: an admin-only lock on price fields.

### N1 — no internal exception text to MCP callers

The two-argument `errorJson(prefix, exception)` is gone; tools use `toolFailure(LOGGER, tool, what, e)` or
`safeMessage(e, fallback)` (the message only of a type `isCallerFacing` lists). `McpToolErrorLeakScanTest` flags
`getMessage()`, `getLocalizedMessage()`, `toString()`, `String.valueOf(` and `describe(` inside `errorJson(` and
`put("…error…", …)` arguments in the `Mcp*Tools` classes, and the two-argument form. **It is a tripwire for those forms,
not a guarantee:** exception text that reaches a result through a variable or a helper is not seen.

### N3 — mutating MCP tools write an admin-action entry

`@McpAudited(subject, target)` marks the tool and the class-level `@McpAuditBinding` binds `McpAuditInterceptor`
(the same mechanism as `@McpErrorResults`); the entry carries actor, tool, target ids, pseudonymised subject and outcome.
`apply_agent_changes` and `update_agent` (in-process cascade / redeploy) and the five HITL decision tools are audited.
`McpToolAuditCoverageTest` enumerates every `@Tool` against explicit lists drawn up by reading each body.

**Refused REST-backed tools are on record too (review follow-up, 2026-12-02).** The eleven tools that change state only
through the REST loopback (`create_agent`, `delete_agent`, the resource, trigger and channel-integration
create/update/delete) check their role before the loopback request, so a refused caller never reached
`AdminActionAuditFilter` and left no entry. They now carry `@McpAudited(refusalsOnly = true)`: the role gates
(`requireAnyRole`, `requireRole`) throw `McpRoleRefusedException`, a `ForbiddenException` subclass that every existing
handler treats as before, `McpErrorResultInterceptor` keeps it as the cause of the `ToolCallException` (the server
answers with the message only), and `McpAuditInterceptor` records that refusal, and only that one, as `403`. A call that
gets past the gate stays the filter's single entry; a `FORBIDDEN` code alone is not taken for the role gate, because a
refusal further in can carry it too. Central recording inside `requireAnyRole` was not chosen: the helper is static, also
gates read-only tools, and would write a second entry for every fully audited tool. `McpToolAuditCoverageTest` now
requires `refusalsOnly` on every `REST_BACKED` tool and on no other; `McpAuditInterceptorTest` drives the real
`McpAdminTools` methods through the real role gate and error interceptor; `McpAuditInterceptionIT` checks that a
REST-backed call over `/mcp` leaves no second entry.

**`deploy_agent` refusals carry their status.** A deploy the administration resource answered outside 2xx fell through
to the `deployed` envelope, which is not an error payload, so the ledger recorded it as `200`. It now goes through
`responseJson`, as `undeploy_agent` already did: a coded error (`BAD_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`,
`INTERNAL`, ...) that the audit interceptor records with that status.

### N5 — bounded MCP results

See the upgrade notes; [`mcp-server.md`](../mcp-server.md). `IUserMemoryStore.getEntriesPage` (Mongo and PostgreSQL) pages
`list_user_memories` newest update first, the id breaking ties.

### N2 — remote MCP tool names

Not changed here: open PRs #1401 and #1403 rewrite `McpToolProviderManager`, and #1403 drops invalid tool names.

### Final review pass

Checked the fix round against the review item by item and corrected what was left:

- **Audit proof.** quarkus-mcp-server invokes a tool through an ArC invoker with instance lookup, i.e. on the contextual
  reference, so the class-level binding applies; `McpAuditInterceptionIT` (`@QuarkusTest`, CI only) proves it end to end:
  a `tools/call` on `/mcp`, then the entry in `/auditstore/admin-actions`, and none for a read-only tool.
- **Audit corrections.** The anonymous-refusal exemption is gone (it let any refused attempt of an unauthenticated
  deployment go unrecorded; with authentication on, an anonymous request never reaches a tool). A thrown
  `UnauthorizedException` records 401, the spend-control codes their REST statuses. Target/subject indices fixed:
  `run_agent_tests` also records the agent, `delete_team_cadence` the cadence, `submit_group_human_input` the member
  (pseudonymised) and `create_schedule` the user it runs as (pseudonymised). Target segments escape `%` before `/`.
  `McpToolAuditCoverageTest` now checks every audited index against the signature and classifies by explicit lists only.
- **Error text.** `AgentMismatchException` no longer names the stored agent; schedule fire errors drop the exception text.
- **Credentials across provider types** are an allow-list (`CascadeCredentialPolicy.MAY_CROSS`) instead of a deny-list,
  which had missed Azure `deploymentName`/`apiVersion`, Vertex `project`/`publisher`, end-user ids and future keys.
- **Bounds.** `bounded` copies shallowly and does not re-parse a document over 8,000,000 characters.
- **Test stability.** `CascadingModelExecutorPartialExchangeTest`: the scripted-failure cases no longer race a 1 s step
  timeout on a loaded machine.
- **Dashboard:** the Kubernetes copy is regenerated by `scripts/sync-monitoring-assets.py`.

**Files:** [`McpAuditInterceptor.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpAuditInterceptor.java),
[`AdminActionRecorder.java`](../../src/main/java/ai/labs/eddi/engine/audit/rest/AdminActionRecorder.java),
[`McpToolUtils.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpToolUtils.java),
[`CascadeCredentialPolicy.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadeCredentialPolicy.java),
[`ReportedConfidence.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ReportedConfidence.java),
[`ConfidenceEvaluator.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ConfidenceEvaluator.java),
[`MongoUserMemoryStore.java`](../../src/main/java/ai/labs/eddi/configs/properties/mongo/MongoUserMemoryStore.java),
[`PostgresUserMemoryStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresUserMemoryStore.java),
[`model-cascade.md`](../model-cascade.md), [`mcp-server.md`](../mcp-server.md), [`audit-ledger.md`](../audit-ledger.md),
[`metrics.md`](../metrics.md)

**Left open:** the API-agent re-sync stays strict (above); `SpendControlChangeService`'s own `spendcontrol` entries still
cover successes only (the admin-action entry now covers refusals); `OpenApiSpecFetcher` wraps an I/O exception's text in
the caller-facing `create_api_agent` refusal (an admin-only tool; the URL is the caller's own).

### Review round on 70fdc0830b

- **`undeploy_agent` refusals.** A non-2xx answer from REST (a version that does not exist, a 403, a 409) is now an
  error payload with its code, so the caller is no longer told `undeployed` and the admin-action entry carries the
  refusal's status instead of 200.
- **Cascade best answer.** An earlier usable answer scored 0.0 (judge unavailable, which now escalates instead of
  falling back to the heuristic) beats an unusable last step, and displaces an earlier unusable reply of the same rank.
  Usability is tracked beside the best candidate; it was inferred from `confidence > 0.0`.
- **Catalog floor on cache prices.** With `eddi.llm.pricing.catalog-floor=true`, a configured cache price is floored at
  what the catalog bills cached tokens at: its cache price, or its input price when it sets none. The long-context
  tier is floored the same way. A configured cache price of 0 had stayed 0 against a catalog with no cache price.
- **`responseSchema` crosses providers.** A cascade step of another provider type inherits the task's `responseSchema`
  (it is on `MAY_CROSS` with `convertToObject`), so its step-level schema check, re-ask and native enforcement run.
- **Schedule fire errors.** `fireErrorForCaller` also reduces a bare `Exception:`/`Error:`/`Throwable:` and an
  anonymous class's empty name to the type. A thrown failure whose class name has none of those suffixes still keeps
  its text (deferred: closing it needs the fire log to mark thrown failures, not a name pattern).
- **openai-compatible deploy check.** A cascade step under a task type that still holds a template (`${vars:provider}`)
  is checked as a step of the task's own provider, with the task's endpoint underneath. Compared raw, it had been refused
  for a `baseUrl` it inherits at run time. Its flags are still judged at deploy; a step that resolves to another
  provider without its own `baseUrl` fails when its model is built.

**Files:** [`McpAdminTools.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpAdminTools.java),
[`CascadingModelExecutor.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadingModelExecutor.java),
[`BucketPrices.java`](../../src/main/java/ai/labs/eddi/modules/llm/pricing/BucketPrices.java),
[`ModelPriceResolver.java`](../../src/main/java/ai/labs/eddi/modules/llm/pricing/ModelPriceResolver.java),
[`CascadeCredentialPolicy.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadeCredentialPolicy.java),
[`McpToolUtils.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpToolUtils.java),
[`OpenAiCompatibleConfigValidator.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/OpenAiCompatibleConfigValidator.java),
[`model-pricing.md`](../model-pricing.md), [`model-cascade.md`](../model-cascade.md)

### Review round on 45d19a2e93

- **A REST 403, 404 or 409 keeps its status.** `McpToolUtils.toolFailure` described a caller-facing JAX-RS failure but
  dropped its status, so a tool that caught a store's `NotFoundException` answered without an `errorCode` and the
  admin-action entry recorded 400. Those three statuses now carry `FORBIDDEN`, `NOT_FOUND` or `CONFLICT`
  (`clientErrorCode`), which the caller can branch on and `McpAuditInterceptor.statusOf` records as 403, 404 or 409.
  Any other 4xx stays uncoded and recorded as 400; mapping it the way `responseJson` does would record a 422 as 500.
- **No new PostgreSQL index for paging.** `idx_um_user_updated_id` is no longer created. `ensureSchema` runs its DDL on
  the first memory request, and a plain `CREATE INDEX` there would have blocked writes to `usermemories` on an existing
  deployment while it built, for callers that never page. The existing `(user_id, updated_at DESC)` index serves the
  paged query. The MongoDB index stays: its build does not block writes.

**Files:** [`McpToolUtils.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpToolUtils.java),
[`PostgresUserMemoryStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresUserMemoryStore.java),
[`mcp-server.md`](../mcp-server.md)

- **`run_email_self_test` is audited on refusal (2026-12-04).** main added this tool after the audit-coverage test was written; it is REST-backed (the self-test POST is recorded by `AdminActionAuditFilter`), so it carries `@McpAudited(refusalsOnly = true, target = 0)` like the other channel-integration tools and is listed in `McpToolAuditCoverageTest.REST_BACKED`. The `token` argument is not recorded.
