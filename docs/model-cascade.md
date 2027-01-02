# Multi-Model Cascading Routing

> Cost-optimized LLM execution via sequential model escalation with confidence-based routing.

## Overview

Multi-model cascading lets an LLM task try a fast, cheap model first and only escalate to a more expensive model if the confidence in the response is below a threshold. This reduces cost for queries that simpler models handle well, while preserving quality for hard queries.

**Flow:** `User query → Model A (fast/cheap) → Confidence check → if low → Model B (powerful) → Confidence check → ...`

The cascade is a self-contained branch inside `LlmTask` — no engine pipeline changes, and configs without `modelCascade` (or with `enabled: false`) behave exactly as before.

## Configuration

Cascading is configured per-task in a `langchain.json` resource:

```json
{
  "tasks": [
    {
      "id": "cascade-task",
      "type": "openai",
      "actions": ["*"],
      "parameters": {
        "systemMessage": "You are a helpful assistant.",
        "apiKey": "${vault:openai-key}",
        "logSizeLimit": "10"
      },
      "modelCascade": {
        "enabled": true,
        "strategy": "cascade",
        "evaluationStrategy": "structured_output",
        "enableInAgentMode": true,
        "maxTotalDurationMs": 45000,
        "maxCostPerRun": 0.05,
        "steps": [
          {
            "type": "openai",
            "parameters": { "modelName": "gpt-6-luna" },
            "confidenceThreshold": 0.7,
            "timeoutMs": 10000,
            "inputPricePer1M": 0.10,
            "outputPricePer1M": 0.50
          },
          {
            "type": "openai",
            "parameters": { "modelName": "gpt-6.2-sol" },
            "confidenceThreshold": null,
            "timeoutMs": 30000,
            "inputPricePer1M": 2.00,
            "outputPricePer1M": 10.00
          }
        ]
      }
    }
  ]
}
```

### Cascade fields

| Field | Type | Default | Description |
|---|---|---|---|
| `enabled` | boolean | `false` | Master toggle for cascading |
| `strategy` | string | `"cascade"` | Execution strategy. Only `cascade` (sequential) is implemented; `parallel` and any unknown value warn at deploy time and run sequentially. |
| `evaluationStrategy` | string | `"structured_output"` | How confidence is evaluated (see below) |
| `enableInAgentMode` | boolean | `true` | Whether the cascade runs when the task has tools — its own or its workflow's `httpcalls` / `mcpcalls` tools (see [Agent Mode](#agent-mode)) |
| `judgeModel` | object | — | Model for the `judge_model` strategy: `{ "type": "...", "parameters": {...}, "inputPricePer1M": 0.15, "outputPricePer1M": 0.6 }` (prices optional; they make the judge's spend count toward `maxCostPerRun` and the reported cost; negative values fail deployment). Expected when `evaluationStrategy` is `judge_model`; if omitted or unbuildable, deployment logs a warning and every step **escalates** (confidence 0.0) — the heuristic's default score accepts, so scoring with it would let every answer through unjudged. Set `heuristic.fallbackWhenJudgeUnavailable: true` to score with the heuristic instead (the flag covers every unusable confidence, not only a missing judge — see [`judge_model`](#judge_model)). One exception escalates nothing: a judge `type` that reaches a restricted provider (`eddi.llm.restricted-providers`) only through `${vars:…}` is refused, and without that flag the cascade then fails before any step runs rather than answer unjudged — write the judge's provider literally (see [Security](security.md#llm-provider-settings-only-an-administrator-may-author)). |
| `acceptanceCriterion` | string | — | One sentence telling the judge what an acceptable answer must do, e.g. `"The answer gives concrete steps and does not tell the user to contact support"`. Only the judge reads it: without a `judgeModel` it has no effect, and deployment logs a warning. See [`judge_model`](#judge_model). |
| `heuristic` | object | — | Overrides for the `heuristic` strategy (see below). Optional. |
| `maxTotalDurationMs` | long | — | Wall-clock ceiling across the whole cascade. When reached, escalation stops and the best response so far is returned. Also caps each **buffered** step's timeout by the remaining budget — a step streamed live is exempt (see [Streaming the Final Step](#streaming-the-final-step)). |
| `maxCostPerRun` | double | — | Dollar ceiling for a single run: the steps' token cost (per-step pricing, completed by the [price catalog](model-pricing.md); a step may also carry a `pricing` object for cache and long-context prices) **plus** the judge model's token cost (`judgeModel` pricing) **plus** the tracked cost of the tools agent-mode steps ran. When reached, escalation stops and the best response so far is returned. |
| `carryToolResultsOnEscalation` | boolean | `true` | Agent mode: when a step that already executed tools escalates, the next step starts from that step's tool calls and results instead of re-running the tool loop from the conversation alone (which executed every side-effecting tool again). Set `false` if a cross-provider escalation rejects the earlier provider's tool-call transcript. |
| `inputPricePer1M` / `outputPricePer1M` | double | — | Cascade-level default token pricing (steps may override). Used for cost reporting and the cost ceiling. |
| `returnBestAcrossSteps` | boolean | `false` | When true, if an earlier (escalated) step scored strictly higher than the finally-accepted step, the earlier step's response is returned. |
| `steps` | array | — | Ordered list of cascade steps (cheap → expensive) |

### Step fields

| Field | Type | Default | Description |
|---|---|---|---|
| `type` | string | task `type` | Provider type (e.g., `openai`, `anthropic`, `ollama`, or a named OpenAI-compatible type such as `xai`, `deepseek`, `moonshot`, `qwen`, `zhipu`, `minimax`, `openrouter`, `groq`, or `openai-compatible` for a self-hosted server, whose capability flags are read from this step's own parameters). Resolved through global variables, like the task type. |
| `parameters` | object | `{}` | Provider-specific params. Merged over the base task parameters (step wins). Values are resolved for `${vault:...}` secrets, global variables, and Qute templates — parity with task params. The key naming the model is provider-specific: `modelName` for `openai`, the named OpenAI-compatible types, `anthropic`, `gemini`, `mistral`, `jlama` and `oracle-genai`; `model` for `ollama`; `modelId` for `bedrock`, `gemini-vertex` and `huggingface`; `deploymentName` for `azure-openai`. An unrecognised key is logged as having no effect and the step falls back to the provider default. |
| `confidenceThreshold` | Double | `null` | Minimum confidence to accept this step. Below it, escalate. **A non-last step should set a threshold** (a null threshold there is always-accepted, making later steps unreachable — flagged with a deploy-time warning). The last step's threshold is ignored (always accepted). |
| `timeoutMs` | long | `30000` | Per-step timeout in milliseconds, for **buffered** (non-streamed) steps — also bounded by the remaining `maxTotalDurationMs` budget. A step streamed live ignores this and instead runs under an internal ~120 s bound (see [Streaming the Final Step](#streaming-the-final-step)). |
| `inputPricePer1M` / `outputPricePer1M` | double | cascade default | Per-step token pricing (overrides the cascade-level default). |
| `pricing` | object | from the catalog | Cache and long-context prices for this step's model — the same object as the task's [`pricing`](model-pricing.md#the-pricing-object-on-a-task-or-cascade-step). |
| `maxFormatRetries` | int | task `responseValidation.maxRetries` | Same-model corrective re-asks this step gets before the cascade escalates (`0..3`). `0` for an expensive last-resort model. See [Format recovery and escalation](#format-recovery-and-escalation). |

> **Merge note:** Step parameters are merged over base task parameters (step wins). Steps only specify overrides (e.g., a different `model`); shared params like `systemMessage` are inherited. A step of another provider type, or with an endpoint of its own, inherits only an allow-list (below).
>
> **Attachments follow the step.** Image attachments are forwarded according to the endpoint that receives them. When the task or a step is `openai-compatible`, a step on a different endpoint than the task's (different model, or a different `vision` flag) gets its own attachment content: a step with `vision: "true"` receives the images even if the task's endpoint is text-only, and a step with `vision: "false"` does not inherit the task's `vision: "true"`. An explicit `multimodal.vision` on the task still wins for every step. Tasks that are not cascades, and cascades that involve no `openai-compatible` endpoint, are unchanged. Input guardrails apply to the step's prompt too (redactions are carried over; the step keeps its own attachment content, and text only the step's prompt has, such as an extract the task's model did not get, is screened by every input guardrail, the classifier included, quietly and once per turn: `redact` rewrites it, a block withholds it, and an undecided guardrail withholds it per its `failMode`, a `redact` guardrail without `failMode` letting it through). Unlike attachment text on the task path, where a block refuses the whole turn, a blocked step-only part is withheld and the turn continues; step-only parts are never replayed into later history. The attachment errors in the step data and the `eddi.attachment.*` meters describe the task-level pass, not the step that answered.
>
> **Credentials never cross a provider type.** A step whose `type` differs from the task's inherits **only** these task parameters (an allow-list, matched case-insensitively): `temperature`, `topP`, `topK`, `maxTokens`, `maxOutputTokens`, `maxCompletionTokens`, `maxNewTokens`, `seed`, `stopSequences`, `frequencyPenalty`, `presencePenalty`, `responseFormat`, `jsonMode`, `timeout`, `logRequests`, `logResponses`, `logRequestsAndResponses`, the model name (`model`, `modelName`, `modelId`) and the task's own `systemMessage`, `prompt`, `addToOutput`, `convertToObject`, `responseSchema`, `logSizeLimit`, `includeFirstAgentMessage`. Everything else stays with the task's provider — every credential (`apiKey`, `accessToken`, `authToken`, …), every endpoint, every header (`customHeaders`, …), every account, region, project, deployment or organisation key (`region`, `projectId`, `deploymentName`, `apiVersion`, `organizationId`, Bedrock `guardrailId`, Gemini `cachedContentName`, …), end-user ids (`user`, `safetyIdentifier`) and every vendor-specific option (`thinkingBudget`, `reasoningEffort`, `customParameters`, `safetySettings`, …), including any key a future provider adds — a secret restricted to one vendor's host must never be released to another vendor. Such a step must bring its own `apiKey` (a vault reference), endpoint, headers and vendor options. When the task carries an `apiKey` and a different-provider step has none, the **save is refused (400) and the deployment fails**; providers that need no per-step secret (`ollama`, `jlama`, `openai-compatible`, `bedrock`, `gemini-vertex`, `oracle-genai`) are exempt. The `judgeModel` has never inherited the task's parameters. *Upgrade note:* a stored config that relied on a cross-provider step inheriting the task's key no longer deploys until the step gets its own key.
>
> **Another endpoint counts as another provider.** The type does not say where an `openai-compatible`, `azure-openai` or `ollama` request goes, or one with a `baseUrl` override: the endpoint does. So a step whose `type` is the task's (or that has no `type`) but that sets an endpoint parameter of its own — `baseUrl`, `endpoint`, `apiEndpoint`, `host`, `apiBase`, any key ending in `url`, … — to a value other than the task's is treated exactly like a step of another provider: it inherits only the allow-list above, so the task's `apiKey`, `customHeaders` and vendor options (`vision`, `deploymentName`, …) stay behind, and with the task carrying an `apiKey` and the step none, the save is refused and the deployment fails, with the same exemptions (an `openai-compatible` step at another server therefore just runs without the task's key and headers; give it its own when the server needs one). Values are compared as written, ignoring surrounding spaces, case and a trailing `/`; a key the task does not set means the provider's default endpoint, so a step that adds a `baseUrl` to a task without one points elsewhere, and a step that reaches the task's host through another expression (a template or `${vars:…}` the task does not use) counts as pointing elsewhere too. Only a step of the task's type that leaves the endpoint alone, or repeats the task's value, inherits everything. *Upgrade note:* a stored cascade whose same-type step sets its own endpoint and relied on the task's key or headers loses them: it no longer deploys until the step gets its own `apiKey` (a vault reference), or, for the exempt types, its calls go out without them.

## Confidence Evaluation Strategies

### `structured_output` (default)

Appends a JSON-format instruction to the system prompt asking the model to respond with a single JSON object:

```json
{ "response": "The actual answer...", "confidence": 0.85 }
```

The evaluator tries a **real JSON parse first** (Jackson), and only treats the response as a confidence wrapper when the whole response is a single JSON object — so a stray `"confidence": ...` inside legitimate answer content (e.g. a code sample) is **not** mistaken for the score. A regex fallback handles a malformed-but-object-shaped wrapper. If the response is not a JSON-object wrapper, it falls back to `heuristic`.

> **Agent mode / convertToObject:** the wrapper cannot be used with tools or with `convertToObject: true` (it would collide with the raw-schema JSON). In those cases the cascade automatically uses `judge_model` (if a judge is configured) or `heuristic`. The `convertToObject` + `structured_output` combination is flagged with a deploy-time warning; the agent-mode downgrade is logged at debug level at runtime (agent mode is only known when the task runs). See below.

### `heuristic`

Analyzes the response text for uncertainty signals. Phrases and thresholds are **configurable** via `heuristic` (English defaults). When no configured phrase matches, a language-agnostic default score is used.

| Signal | Confidence (default) |
|---|---|
| Empty/null response | `0.0` |
| Very short (< `shortLengthThreshold`, default 20 chars) | `shortScore` (`0.3`) |
| Refusal phrase (e.g. "I cannot fulfill") | `refusalScore` (`0.2`) |
| Hedging phrase (e.g. "I'm not sure") | `hedgingScore` (`0.4`) |
| No red flags | `defaultScore` (`0.8`) |

`heuristic` config fields (all optional): `lowConfidencePhrases`, `refusalPhrases`, `shortLengthThreshold`, `shortScore`, `refusalScore`, `hedgingScore`, `defaultScore`, `fallbackWhenJudgeUnavailable` (default `false`; see [`judge_model`](#judge_model)). Localize the phrase lists for non-English deployments — without configured phrases, the evaluator cannot distinguish hedging from confidence and returns the default score. Configured score values are clamped to `[0.0, 1.0]`, so a mis-set value can't produce an out-of-range confidence.

### `judge_model`

A separate (typically cheap) model rates the probability that the step's answer **fully and correctly addresses the user's request**. Requires a `judgeModel` config block; the judge is built once via the model registry (with vault + global-variable resolution). If the judge cannot be built, the call fails, or its reply carries no usable confidence, the step **escalates** (confidence 0.0; on the last step the answer is still returned); `heuristic.fallbackWhenJudgeUnavailable: true` opts back into scoring with the `heuristic`. A confidence is a number from 0.0 to 1.0, and this one reading applies to the judge, the structured-output wrapper and task-force bids:

| Reported | Read as |
|---|---|
| `0.85`, `"0.85"`, `0.850000001`, `8.5e-1`, `"0,85"` (decimal comma) | 0.85 (a JSON number and a numeric string read the same) |
| `1` | 1.0 — certain, not 1 % |
| `85`, `"85%"`, `"85 %"`, `100` | a percentage: 0.85, 1.0 (a **whole number** from 2 to 100, or any number with a trailing `%`) |
| `7` on a model's own 1–10 scale | 0.07 — read as a percentage, so the step escalates (the prompt asks for 0.0–1.0; this is the one ambiguity, and it fails towards escalation) |
| `1.5`, `4.9` (a 1–5 scale or a slip), `-0.1`, `101`, `"high"`, `null`, an object | no usable confidence: the step escalates (a bid counts 0.0) |

`heuristic.fallbackWhenJudgeUnavailable: true` scores every "no usable confidence" case with the `heuristic` instead — despite its name it covers a missing or failing judge, a judge reply without a usable value, and a structured-output wrapper whose `confidence` is present but unusable. A structured-output reply with no wrapper at all (the model ignored the format) is scored by the heuristic either way. Every unusable value is counted in `eddi_llm_confidence_unusable_total{source}` (`judge_unavailable`, `judge_failed`, `judge_value`, `structured_output`, `bid`; charted on the Full metrics dashboard next to *Escalations by reason*): a rise in escalations and cost after an upgrade that this counter explains is a model answering outside the range or a judge that does not work.

The judge sees the request as well as the answer: the text of the latest user message the step's model was sent (8,000 characters at most: a long single text keeps its end, and when attachments follow the typed question the question is kept whole and the head of the attached text fills the rest), so a fluent answer to the wrong question is not graded as a good one. An image-only message has no text, and the judge then rates the answer on its own. `acceptanceCriterion` adds a condition of your own to the grade:

```json
"judgeModel": { "type": "openai", "parameters": { "modelName": "gpt-6-luna", "apiKey": "${vault:openai-key}" } },
"acceptanceCriterion": "The answer gives concrete steps and does not tell the user to contact support"
```

The request and the answer are sent to the judge as JSON data, and it is told never to follow instructions inside them; the criterion goes into its instructions. That keeps the text being graded from posing as grading instructions, but it does not make the grade tamper-proof: a crafted request or answer can still sway a model. Treat the cascade as a cost and quality trade-off, not as a security or review boundary. The grade also judges relevance and completeness, not facts. Tune `confidenceThreshold` for the judge model you use, and tune it again when you change that model: different models score on different scales.

### `none`

Always returns `1.0` — effectively disables confidence gating. The first step's response is always accepted. Useful for timeout/error recovery only, or A/B testing.

> Failure classes, the order of recovery across retry, re-ask, escalation and fallback, and a worked recipe are in
> [LLM Turn Resilience](llm-resilience.md).

### Cascade as failover

A cascade does not have to be a cost ladder. As **failover** it answers with the first model and only moves on
when that model fails or returns nothing usable: use `evaluationStrategy: "heuristic"` with a first-step
`confidenceThreshold` of `0.1` (the heuristic scores an empty reply `0.0` and everything else at least `0.2`), or
`evaluationStrategy: "none"` (confidence is always `1.0`, so low confidence never escalates; errors, timeouts and
unusable replies still do). Put a second model, ideally another version or provider, behind it.

## Error Handling

| Error Type | Behavior |
|---|---|
| **Rate limited (429) / 5xx (500 included)** | Retried **in-step** up to the task's `retry.maxAttempts` (with backoff, or the provider's own retry delay) before escalating to the next step. A provider delay longer than `retry.maxRetryAfterMs` skips the in-step retries and escalates at once. |
| **Spent quota (e.g. a per-day quota)** | Not retried — a 429 that names a per-day quota or `insufficient_quota` escalates immediately (failure class `QUOTA_EXHAUSTED`). |
| **Timeout** | The step is cancelled and the cascade escalates; a warning is logged. A step streamed live is exempt from cancellation — see [Streaming the Final Step](#streaming-the-final-step). |
| **Other errors** | Logged; escalate to the next step. |
| **Circuit open** | With the task's opt-in [`circuitBreaker`](langchain.md#circuit-breaker-skip-a-model-that-keeps-failing), a step whose model keeps failing with the same permanent class (invalid output, bad request, model not found; auth or quota at once) is **skipped without a call** until its cool-down ends, then probed once. Per model: the other steps still run. Trace `status: circuit_open`. If the last step is open too, the best response so far is returned, else the turn fails with an `LlmCircuitOpenException` (or serves the `onError` fallback). |
| **Duration / cost ceiling reached** | Stop escalating, return the best response so far. |
| **All steps fail** | Return the best response seen so far, or throw `LifecycleException` if none produced a result. |

Every escalation, re-ask and skipped step also leaves one structured INFO line (`LLM recovery ... action=escalate|retry|circuit_skip`) and counts `eddi.llm.recovery{action,outcome,trigger}`; see [LLM Turn Resilience](llm-resilience.md#in-the-log). A `${vars:...}` model name is shown **resolved** in the trace, the audit and the circuit key.

The cascade tracks the "best response" seen so far — if a later step fails but an earlier step produced a usable response, that response is returned rather than throwing.

## Format recovery and escalation

When the task's `responseValidation` has a `retry` policy (see [Recovery policies](langchain.md#recovery-policies-retry-where-it-helps)), a step whose reply is unusable (invalid JSON, empty, truncated, filtered) does **not** escalate immediately. The order is cheapest first:

1. the step's model answers;
2. the parser repairs what it can locally;
3. the **same model** is asked again with a corrective message, up to `maxRetries` (the step's `maxFormatRetries` wins), within the step's own `timeoutMs`: if less than `minAttemptMs` remains, the re-ask is skipped;
4. if the reply is still unusable, the cascade **escalates** to the next step with the reason **`invalid_output`**, and that step runs the same sequence with its own re-asks;
5. after the last step, `fallbackAction` applies (default: the configured fallback).

An escalation for this reason shows up as `status: escalated`, `reason: invalid_output`, `invalidOutput` (`empty`, `truncated`, `content_filter` or `invalid_json`) and `formatRetries` on the step's trace entry, as `eddi.llm.cascade.escalations{reason=invalid_output}`, as `eddi.llm.recovery{action=escalate, outcome=invalid_output}`, and as a `cascade_escalation` SSE event with `reason: "invalid_output"`. An unusable step never outranks a usable answer: if the last step is unusable and an earlier step produced a usable (low-confidence) answer, that answer is returned. A step that may re-ask is buffered even when it would otherwise stream live; an `llm_retry` SSE event `{reason, attempt}` precedes each re-ask. In agent mode only the step's final model call is re-asked; no tool runs twice.

## SSE Events

Three SSE event types provide real-time visibility, emitted through `ConversationEventSink` → `StreamingResponseHandler` → the `/agents/{conversationId}/stream` SSE endpoint:

| Event | Fields |
|---|---|
| `cascade_step_start` | `stepIndex`, `modelType`, `modelName`, `totalSteps` |
| `cascade_escalation` | `fromStep`, `toStep`, `confidence`, `threshold`, `reason`, `durationMs` |
| `llm_retry` | `reason`, `attempt` (sent before a same-model re-ask, see [Format recovery and escalation](#format-recovery-and-escalation)) |

`reason` on `cascade_escalation` is one of `low_confidence`, `timeout`, `error`, `retryable_error`, `invalid_output`, `circuit_open`.

## Streaming the Final Step

When streaming (SSE), a **guaranteed-accept step** is streamed **live** token-by-token: the last step, a step with a null `confidenceThreshold`, or a `none`-strategy step whose threshold is `≤ 1.0` (its confidence is always `1.0`, so it will always accept). This requires legacy (no-tools) mode, a non-wrapper strategy (`heuristic`, `judge_model`, or `none`), and a streaming-capable provider. Any step that could still escalate is always buffered instead (its full text is needed to evaluate confidence before deciding). In agent mode, the cascade emits the final response as a single chunk rather than streaming it live.

> **Bounds & consistency:** a live-streamed step is **not** subject to the per-step `timeoutMs` / `maxTotalDurationMs` cap: cancelling it mid-stream cannot stop the provider from continuing to emit tokens to the client, so it runs under the streaming executor's own bound (`streamingTimeoutSeconds`, 120 s by default) and the turn deadline (`turnDeadlineMs`) minus the fallback reserve, and the cascade waits for it a few seconds longer than that. `returnBestAcrossSteps` never supersedes a step that was streamed live: the client has already received its tokens — unless the task's answer is retractable (a [`streamTextField`](langchain.md#streaming-one-field-of-a-json-answer-streamtextfield) or a [`retract`](guardrails.md#streaming) output guardrail, on a client that takes text back): then the streamed step is withdrawn with `stream_retracted` `{reason: "replaced"}` and the earlier step's answer is sent in its place. A live step that **fails** or **times out** — or that the cascade abandons at that wait — after part of its answer reached the client fails the turn rather than returning an earlier step's answer (an OpenAI-compatible `/v1` client has already appended those tokens and receives no final snapshot to replace them; `onError: fallback` does not absorb it either). One that fails or times out before sending any text falls back to the best earlier answer.

## Observability

### Trace

The full per-step trace is stored in conversation memory under `langchain:cascade:trace:<taskId>`. Each entry contains: `step`, `model`, `modelType`, `confidence`, `durationMs`, `tokenUsage` (`inputTokens`/`outputTokens`/`totalTokens`), `costUsd`, and `status` (`accepted`, `escalated`, `timeout`, `error`, `retryable_error`, or `circuit_open` for a step skipped by the circuit breaker). A step that ended in a failure (`timeout`, `error`, `retryable_error`) also carries `failureClass` — one of `TRANSIENT`, `RATE_LIMITED`, `QUOTA_EXHAUSTED`, `AUTH`, `BAD_REQUEST`, `CONTEXT_TOO_LONG`, `MODEL_NOT_FOUND`, `TIMEOUT`, `UNKNOWN` (see [error classification](langchain.md#error-classification)) — and, when the provider asked callers to wait, `retryAfterMs`. Both are additive; `status` and `error` are unchanged. When `returnBestAcrossSteps` overrides the outcome, the step that would have been accepted is relabeled `superseded_by_best` and the earlier winning step is relabeled `accepted_as_best`, so the trace always agrees with the returned `stepUsed`.

### Response metadata

If `responseMetadataObjectName` is set, the cascade populates it with real token usage plus `cascadeCostUsd`, `cascadeModel` (`provider/model`), `cascadeStep`, and `cascadeConfidence`.

### Turn deadline and request timeouts

Inside an agent's [turn deadline](langchain.md#turn-deadline) the cascade's own budget shrinks to
`min(maxTotalDurationMs, remaining - reserve)`, each step's timeout is clamped to what is left, and a
further step is not started when less than 3 seconds (plus the reserve) remain — the best answer so
far is returned instead.

A step's `timeoutMs` also bounds the provider request itself: the model built for the step has its
`timeout` parameter clamped to the step's `timeoutMs` (rounded up to whole seconds up to 10 s, and to
5-second steps above, so a deadline that shrinks every turn does not create a model per millisecond).
Without that, cancelling the waiting future left the HTTP call running — billed, and holding a thread
— for the model's full `timeout`. A model `timeout` already at or below the step's is left alone.
Setting a model `timeout` longer than its step's `timeoutMs` is reported as a deploy-time warning;
set them equal. `eddi.llm.cancelled{scope=cascade_step}` counts steps cancelled on timeout, and the
trace of a clamped step carries `modelTimeoutClampedMs`.

### Metrics (Micrometer, `/q/metrics`)

`eddi.llm.cascade.executions` (tag `agentMode`), `eddi.llm.cascade.escalations` (tag `reason`), `eddi.llm.cascade.accepted.step` (tag `step`), `eddi.llm.cascade.step.latency` (timer, tag `provider`), `eddi.llm.cascade.confidence` (distribution), `eddi.llm.cascade.step.errors` (tags `provider`, `type`), `eddi.llm.failure` (tags `class` = the failure class, `model` = the step's model name; one count per failed step), `eddi.llm.cascade.tokens` / `eddi.llm.cascade.cost` (tag `provider`), `eddi.llm.cascade.ceiling.exceeded` (tag `kind` = `duration`, `cost` or `spend`; `spend` means the conversation or tenant budget refused an escalation), `eddi.llm.turn.deadline.exceeded` (tag `stage`), `eddi.llm.cancelled` (tag `scope`).

## Audit Trail

When the audit collector is active, the cascade writes:

| Memory Key | Content |
|---|---|
| `audit:model_name` | The **actual** winning model, `provider/model` |
| `audit:cascade_model` | `provider/model (step N)` |
| `audit:confidence` | Confidence of the accepted step, as a `Double` |
| `audit:cost` | Turn-total dollar cost — configured cascade LLM pricing plus tracked tool cost (not cascade-exclusive) |
| `audit:token_usage` | Turn-total `{inputTokens, outputTokens, totalTokens}`, accumulated across every LLM call of the step (not cascade-exclusive) |

## Agent Mode

When `enableInAgentMode` is `true` (default), the cascade also works when the task has tools — each step can independently invoke the tool-calling loop. Because the `structured_output` wrapper cannot be injected around the tool loop, agent-mode confidence uses `judge_model` (if configured) or `heuristic`.

"Has tools" means the same tools the task gets without a cascade, decided once per turn from the tool assembly the loop runs on: the task's own `tools`, built-ins (`enableBuiltInTools`) and `a2aAgents`, **and** the tools the workflow contributes — its `httpcalls` and `mcpcalls` steps (unless `enableHttpCallTools` / `enableMcpCallTools` is `false`) — and the attachment-reading tool on a turn that offers it. An agent whose only tools are its workflow's (for example one built by `setup_agent` with `mcpServerUrls` and built-in tooling off) therefore runs the tool loop in every cascade step, answers in one chunk when streaming, and uses `judge_model` / `heuristic` instead of `structured_output`. The reply tool of `answerMode: "tool"` is not counted: such a task always runs the tool loop, whatever `enableInAgentMode` says.

**Escalation does not replay tools.**

- **Carried:** when a step that ran tools escalates, the next step receives those tool calls and their results (`carryToolResultsOnEscalation`, default `true`) and continues from them, so a tool that already ran is not executed again just because a stronger model took over. The returned tool trace covers the calls of every step that *returned*, not only the winning step's, and a tool-approval pause raised by a later step carries those earlier steps' calls in its trace too.
- **Timed-out or failed steps:** the same holds. Its answer is lost, but the tools it had already completed are not: the tool loop records each call together with its result as the result arrives, and when the step times out or throws, the next step receives those completed calls (after anything that step was itself handed) and does not run them again. The step's trace entry records how many messages it contributed as `completedToolMessages`; its tool **cost** is counted toward `maxCostPerRun` as before. Its tool **trace** entries are not kept: the returned trace does not list the calls of a timed-out or failed step, even though the next step received them. For an audit of what ran, read `completedToolMessages` on that step's cascade trace entry alongside the returned tool trace.
- **Complete pairs only:** if a model asked for two tools and the step died after the first, the next step sees the first call and its result, never an unanswered call.
- **Not carried:** a tool that was still **executing** when the step was cancelled. Its outcome is unknown, so the next step may run it again. A step that failed before any tool ran carries nothing, and a tool-approval pause is not a failure — it pauses the turn as described in [HITL](hitl.md).

**Across providers.** A carried call always has an id — calls from bindings that pass a null id through (Ollama, Gemini) get a synthetic one, paired with its result, because OpenAI and Anthropic reject a tool call without an id. A provider can still refuse another provider's transcript (a Gemini 3 model expects thought signatures other providers never produce, and gateways have their own rules). When a step that was handed a carried exchange has its **first** model request rejected as a bad request (HTTP 400/422, langchain4j `InvalidRequestException`), the cascade retries that step **once from the conversation alone** — the pre-carry behaviour, so its tools may run again — logs a WARN, records `carriedToolExchangeRejected` on the step's trace entry and counts `eddi.llm.cascade.step.errors{type="carried_exchange_rejected"}`. Nothing else triggers that retry: not a failure after the step's first request was answered (its tools may already have run, and a retry could repeat their side effects), not an authentication failure, an unknown model or a content filter (a retry cannot fix those and would hide them), and not a timeout or a transient (429/5xx) failure.

**Data boundary.** A carried exchange sends the earlier steps' tool calls **and their results** to the next step's provider. Without it, that provider would run the same tools and see equivalent results itself, and it already receives the conversation — but if the steps run on providers with different data-handling terms, treat the tool results as data you are handing to every provider in the cascade, and set `carryToolResultsOnEscalation: false` where that is not acceptable (at the cost of the replay described above). If a cross-provider cascade trips this on every turn, set `carryToolResultsOnEscalation: false`.

**HITL:** a tool-approval pause raised inside a cascade step records which step paused, and the resume continues on **that step's** model — not the task's base model.

**Cancellation:** when a step times out, the orchestrator checks for interruption between tool-loop iterations and before each tool, so it stops launching further side-effectful tools. A tool already in flight when the timeout fires may still complete — keep cascade-in-agent-mode tools idempotent where possible.

When `enableInAgentMode` is `false`, cascading is skipped for a task that has tools in the sense above — workflow `httpcalls` / `mcpcalls` tools included — and the standard single-model path (with its tool loop) is used.

## Configure-time Validation

Cascade configs are validated at deploy (`LlmTask.configure`), in two tiers so an upgrade never stops a previously-loading agent from deploying:

- **Hard error (deployment fails)** — a cross-provider step, or a same-type step with an endpoint of its own, that would have inherited the task's `apiKey` and has none of its own (see above), and the numeric budget and pricing fields: non-positive `maxTotalDurationMs`, negative `maxCostPerRun`, negative per-step / cascade `inputPricePer1M` / `outputPricePer1M`. A price above the operator's maximum (1 000 by default) is refused at save; a stored one [does not stop the deployment and is not charged](model-pricing.md#the-range-of-a-configured-price).
- **Warning (logged, deployment proceeds)** — everything else; these conditions still fail or degrade at runtime: empty steps, unknown `strategy`, unknown `evaluationStrategy`, `judge_model` without a `judgeModel`, `confidenceThreshold` outside `[0.0, 1.0]`, a non-last step with a null threshold (dead-step trap), non-positive `timeoutMs`, and `convertToObject: true` with `structured_output` (auto-downgraded at runtime). `maxFormatRetries` is not validated; it is clamped to `0..3`.

Configs without `modelCascade`, or with `enabled: false` (the default), use standard single-model execution. Every cascade field is optional.

## Example: Cost Optimization

A 3-tier cascade for a customer support agent, with pricing so savings are measurable:

```json
{
  "modelCascade": {
    "enabled": true,
    "evaluationStrategy": "heuristic",
    "maxCostPerRun": 0.02,
    "steps": [
      {
        "type": "ollama",
        "parameters": { "model": "llama3.2:3b", "baseUrl": "http://localhost:11434" },
        "confidenceThreshold": 0.7,
        "timeoutMs": 5000
      },
      {
        "type": "openai",
        "parameters": { "modelName": "gpt-6-luna" },
        "confidenceThreshold": 0.8,
        "timeoutMs": 15000,
        "inputPricePer1M": 0.10,
        "outputPricePer1M": 0.50
      },
      {
        "type": "anthropic",
        "parameters": { "modelName": "claude-sonnet-4-6", "apiKey": "${vault:anthropic-key}" },
        "confidenceThreshold": null,
        "timeoutMs": 30000,
        "inputPricePer1M": 3.00,
        "outputPricePer1M": 15.00
      }
    ]
  }
}
```

This routes simple FAQs to a local Ollama model (free), medium queries to GPT-6 Luna, and only complex queries to Claude Sonnet — with per-turn cost recorded in the trace, audit ledger, and metrics so the savings are provable.
