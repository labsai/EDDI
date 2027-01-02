# Input and Output Guardrails

This page is the reference for an LLM task's `inputGuardrails` and `outputGuardrails`: every type, its parameters, actions and failure behaviour. The LLM task itself is described in [LLM Integration](langchain.md); guardrails on tool-call arguments are [Tool-Call Guardrails](tool-call-guardrails.md).

A task can screen the **user's message before the model is called** (`inputGuardrails`) and the **model's answer before it is stored or delivered** (`outputGuardrails`). Both are ordered lists; each entry names a guardrail `type` and what a finding does (`action`). Nothing is screened unless you configure it — a task without these lists runs no guardrail code at all.

```json
{
  "tasks": [ {
    "actions": ["support"],
    "type": "openai",
    "parameters": { "systemMessage": "You are a support agent.", "addToOutput": "true" },
    "inputGuardrails": [
      { "type": "prompt-injection", "action": "block", "blockMessage": "I can't process that request." },
      { "type": "pii-redaction", "action": "redact", "parameters": { "patterns": "email,ssn,creditcard" } }
    ],
    "outputGuardrails": [
      { "type": "pii-redaction", "action": "redact" },
      { "type": "json-object", "action": "reprompt", "maxRetries": 2 }
    ]
  } ]
}
```

| Field | Description | Default |
|---|---|---|
| `type` | The guardrail (table below). An unknown or mistyped type is an error: the save is refused (400) and a stored config carrying one fails to deploy, naming the task, list, index, type and the known types — a typo must not silently switch the protection off. | — |
| `action` | `block`, `redact`, `reprompt` or `warn` (below). An unknown value is treated as `block`, and so is `require_approval`, which only a [tool-call guardrail](tool-call-guardrails.md#require_approval) can carry out. | `block` |
| `maxRetries` | `reprompt` only: how many times the model may be asked again. Clamped to 0–5. | `2` |
| `onExhausted` | `reprompt` on output only: what happens once the retries are spent — `block`, or `deliver-best` to deliver the attempt this guardrail rated best, still screened by the guardrails after it. See [When the retries run out](#when-the-retries-run-out-onexhausted). | `block` |
| `blockMessage` | The answer the user gets when this guardrail blocks. Used as-is — it is never run through the template engine. | `Request blocked by guardrail '<type>'.` / `Response withheld by guardrail '<type>'.` |
| `parameters` | Per-type settings, plain strings (never templated). Two work for every type: `repromptMessage` overrides the corrective message of a reprompt (`{reason}` is replaced by the guardrail's reason), and `failMode` (`closed`/`open`) decides what a failing guardrail does — see below. | — |

## Actions

| Action | Input phase | Output phase |
|---|---|---|
| `block` | The model is **not called** and `preRequest` does not run; the block message is the turn's answer, and `postResponse` runs as after any other fallback. | The answer is replaced by the block message (not parsed as JSON, not recorded as the model's response). |
| `redact` | The message the model sees is rewritten. Conversation memory keeps what the user sent. | The answer is rewritten before it is stored, parsed or delivered. A guardrail with no rewrite (a pure violation) is replaced by the block message. |
| `reprompt` | Behaves as `block` — there is nothing to re-ask. | The **same model** is asked again: the original request, the rejected answer as the assistant's turn, then a corrective message. The new answer is screened again from the first guardrail. When `maxRetries` is spent, or the turn has less than `responseValidation.minAttemptMs` left, the answer is blocked — or, with `onExhausted: "deliver-best"`, the best attempt is delivered. |
| `warn` | Recorded (audit, metric, SSE) — nothing else. | Same. |

A block message is served the way an [`onError` fallback](langchain.md#fallback-answers-and-onerror) is: the turn is flagged as a fallback, so later turns' history leaves the block message out, and a `convertToObject` task with `responseValidation.fallbackField` gets it wrapped as `{"<fallbackField>": "<block message>"}`. `postResponse` runs with that shape — on an input block exactly as on an output block, a spend refusal or an `onError` fallback — so a task with `addToOutput: false` whose `postResponse` builds the reply still answers the user.

**A refused message never reaches a model on a later turn.** When an input guardrail blocks a message, the turn's step is flagged `llm:input_withheld:<taskId>`, and on every later turn the conversation history EDDI hands a model — the message window, the [rolling summary](langchain.md#rolling-conversation-summary)'s input and the recall tool — carries `[earlier message withheld by a guardrail]` in place of that user message: its text, attachment extracts and input files. The turn's files are left out too: they are not re-inlined for a vision model, not named in the "files shared earlier" note, and `listAttachments` / `readAttachment` do not serve them (a file also attached on a turn that was not refused stays readable). This holds for every guardrail type, whether or not it re-screens history, and it is decided by the flag written when the block happened, not by screening the message again. The same flag is set when a message is **redacted** by a guardrail that does not re-screen history (the `classifier`), so a later turn cannot undo that redaction either; a redaction by the deterministic types is simply re-applied (below). It is also set when the [spend gate](langchain.md#per-conversation-llm-cost-ceiling) refused the turn before any input guardrail ran, if one of them does not re-screen history: that message was never classified. Conversation memory and the transcript people see keep the message as the user sent it. A turn blocked before this flag existed is recognised by its input-guardrail audit record with action `block`.

Three limits. **The current turn** is not withheld by its own flag: a second LLM task of the same turn sees the message and decides it with its own `inputGuardrails` (give every task that reads user input its own). **A turn on which the guarded task did not run** — no matching action — was never screened, and a guardrail that does not re-screen history (the `classifier`) will not see it later either. And **template data is not filtered**: `{memory.last.input}`, `{memory.past…}`, `{conversationLog}` and properties captured by a `property` step (which may run before the guardrail) hold the message as the user sent it. Do not template earlier user input into the prompt, `systemMessage` or an `httpCall` body of a guarded task.

**When a guardrail fails.** A guardrail that throws, or returns no verdict, could not check the text. What happens then is its `failMode`:

| `failMode` | Effect | Default for |
|---|---|---|
| `closed` | Treated as a finding that blocks: the turn is answered with the guardrail's `blockMessage` (an earlier history message is withheld). | `block`, `reprompt` — a guardrail that exists to keep something out must not let it through because it could not look (a `reprompt` cannot verify any answer either, so it blocks without re-asking) |
| `open` | Recorded as a `warn`; the text passes. | `redact`, `warn` |

Either way the audit record and the `guardrail_triggered` event carry reason `guardrail_error` (action `block` or `warn`) — or, for a [`classifier`](#the-classifier-type-a-safety-classifier-model) or [`judge`](#the-judge-type-grading-the-answer-with-issue-codes) that could not decide, `classifier_unavailable` / `classifier_unparseable` or `judge_unavailable` / `judge_unparseable`, and for an [`expression`](#the-expression-type-a-deterministic-check-over-a-json-answer), `expression_unparseable` / `expression_undecided:<cause>`. Set `"parameters": { "failMode": "open" }` on a blocking guardrail only when availability matters more than screening for it.

A `block` is a returned value, never an exception, so a block message can never be mistaken for a transient provider error and retried.

## Built-in types

| Type | Phases | Finds | Parameters |
|---|---|---|---|
| `prompt-injection` | input | Instruction-override phrasings: "ignore all previous instructions", "reveal your system prompt", "you are now in developer mode", chat-template tags. A heuristic — it catches the common verbatim attacks, not paraphrased or encoded ones. | `patterns` — extra regular expressions, one per line; `mode` — `append` (default) or `replace` the built-in list |
| `pii-redaction` | input, output | Personal identifiers, each checked by its format and check digit (or a keyword) and rewritten to `[REDACTED:<kind>]`. By default the standard set: e-mail addresses, US social security numbers, payment card numbers (Luhn-checked), phone numbers and IBANs. Also available: IP addresses, passport machine-readable zones, dates of birth, and national identifiers of 27 countries — see [PII kinds and countries](#pii-kinds-and-countries). Pattern-based — not names, addresses or free-form identifiers. | `patterns` — comma-separated kinds (default: the standard set; entity names such as `CREDIT_CARD` are accepted too); `countries` — comma-separated ISO codes whose identifiers are all added; `replacement` — e.g. `***` (`{kind}` is replaced by the kind). An unknown kind or country is a deploy warning |
| `regex-filter` | input, output | Your own patterns; each match is rewritten to `replacement`. | `patterns` — regular expressions, one per line, case-insensitive (required); `replacement` (default `[REDACTED]`) |
| `max-length` | input, output | Text longer than `maxChars`; `redact` truncates. `reprompt` asks for a shorter answer on the output side only; on the input side it behaves as `block`. | `maxChars` (default `8000`) |
| `judge` | output | What *your* criteria call wrong — a model grades the answer and names the issue codes you declared, each with your fix text for the reprompt. See [The `judge` type](#the-judge-type-grading-the-answer-with-issue-codes). | `provider`, `promptTemplate`, `issues` (required), … |
| `json-object` | output | An answer that is not one JSON object (a Markdown code fence is tolerated). It checks the shape only — for a schema use [`responseSchema` with `onSchemaMismatch`](langchain.md#shape-validation-responseschema-and-nonblankfields). | — |
| `expression` | output | A JSON answer for which your boolean expression is false — arithmetic and cross-field rules such as `sum(lines[*].amount) == total`. See [below](#the-expression-type-a-deterministic-check-over-a-json-answer). | `expr`, `issue`, `fix` (all required) |
| `near-copy` | output | A passage that repeats retrieved context or a tool result word for word. No model call. See [below](#the-near-copy-type-text-that-repeats-its-sources). | `maxSharedWords` (12), `maxOverlapPercent`, `ignoreQuoted`, `maxQuotedWords`, `allow`, `sources`, `excludeTools` |
| `disclosure` | output | An answer that does not carry a fixed label (e.g. "— AI-assisted reply"); used with `redact` only, which adds the label once (an answer already ending — or, with `prepend`, starting — with it is left alone). | `text` — the label (required, at most 500 characters); `position` — `append` (default) or `prepend`; `separator` (default a blank line) |

Every type above, and `classifier`, can also screen tool-call **arguments** through `toolCallGuardrails` — see [Tool-call guardrails](tool-call-guardrails.md).

For a type that *finds* rather than rewrites (`pii-redaction`, `regex-filter`, `max-length`), any finding counts: with `block` the text is refused, with `redact` the rewrite is applied.

### PII kinds and countries

`pii-redaction` looks for the kinds in `patterns` (absent: `email`, `ssn`, `creditcard`, `phone`, `iban`) plus every identifier of the countries in `countries`. National identifiers are **opt-in**: each matches only its own country's format, so turning all of them on would only add false positives in texts that never mention those countries. Mix freely — a whole country, single identifiers, or both:

```json
{ "type": "pii-redaction", "action": "redact", "parameters": { "countries": "DE,AT,CH" } }
```

keeps the standard set and adds the German, Austrian and Swiss identifiers;

```json
{ "type": "pii-redaction", "action": "redact", "parameters": { "patterns": "email,iban,fr_nir,gb_nhs" } }
```

replaces the standard set with exactly those four kinds; and

```json
{ "type": "pii-redaction", "action": "redact", "parameters": { "patterns": "email,phone", "countries": "IN" } }
```

finds e-mail addresses and phone numbers plus the Indian Aadhaar and PAN.

| Kind | What | Check |
| --- | --- | --- |
| `email`, `phone`, `creditcard`, `iban` | Any country. Cards and IBANs (ISO 13616, per-country length) carry check digits; an IBAN is found in upper or lower case, grouped in fours or unspaced; a phone number is grouped, or unspaced with a leading `+` | Luhn, mod-97 |
| `ip_address` | IPv4 and IPv6 addresses | octet ranges, IPv6 group rules |
| `passport_mrz` | The second line of a passport's machine-readable zone (ICAO 9303 TD3), any issuing country | four ICAO check digits |
| `date_of_birth` | A date next to a birth keyword (`geb.`, `born`, `DOB`, `né le`, `fecha de nacimiento`, `生年月日`, …) | plausible date, keyword |
| `ssn`, `us_itin` (US) | Social Security Number, Individual Taxpayer ID | number ranges |
| `ca_sin` (CA) | Social Insurance Number | Luhn, keyword |
| `br_cpf` (BR) | CPF | two mod-11 digits |
| `mx_curp` (MX) | CURP | date, state code, check digit |
| `gb_nino`, `gb_nhs` (GB) | National Insurance number; NHS number | prefix rules; mod-11 and keyword `NHS` |
| `ie_pps` (IE) | Personal Public Service number | mod-23 letter |
| `fr_nir` (FR) | Social security number (NIR), Corsica included | mod-97 key |
| `it_fiscal_code` (IT) | Codice fiscale, omocodia included | check letter |
| `es_dni` (ES) | DNI and NIE | mod-23 letter |
| `pt_nif` (PT) | NIF | mod-11, keyword |
| `nl_bsn` (NL) | BSN | eleven test, keyword |
| `be_national_number` (BE) | National register number | mod-97, both centuries |
| `de_tax_id`, `de_social_security`, `de_id_card` (DE) | Steuer-ID; Rentenversicherungsnummer; ID card or passport serial | MOD 11,10 and repetition rule; check digit; ICAO digit and keyword |
| `at_social_security` (AT) | Sozialversicherungsnummer, including the fictitious months 13–15 | mod-11, birth date, keyword |
| `ch_ahv` (CH) | AHV/AVS number (756…) | EAN-13 |
| `pl_pesel` (PL) | PESEL | check digit, birth date, keyword |
| `se_personnummer` (SE) | Personnummer, coordination numbers included | Luhn, date |
| `dk_cpr` (DK) | CPR number | date, keyword (no check digit since 2007) |
| `fi_hetu` (FI) | Henkilötunnus | mod-31 character |
| `in_aadhaar`, `in_pan` (IN) | Aadhaar; Permanent Account Number | Verhoeff and keyword; format |
| `cn_resident_id` (CN) | Resident identity card number | birth date, mod-11 |
| `jp_my_number` (JP) | My Number | check digit, keyword |
| `kr_rrn` (KR) | Resident registration number | date and sex digit (no check digit since 2020) |
| `sg_nric` (SG) | NRIC and FIN (S, T, F, G and M series) | check letter |
| `au_tfn`, `au_medicare` (AU) | Tax file number; Medicare card number | mod-11 and keyword; check digit and keyword |
| `nz_ird` (NZ) | IRD number, up to 200,000,000 | mod-11, keyword |
| `za_id` (ZA) | Identity number | Luhn, birth date |

"Keyword" means a word such as `PESEL`, `NHS`, `BSN`, `Aadhaar` or `マイナンバー` must stand at most 40 characters before the value. It is required where the check digit alone lets about one in ten random numbers of that length through. The kinds run one after another in a fixed order: e-mail first, so an address is redacted whole even when its local part is an identifier, then the longer and checked formats, and the loose card and phone patterns last, so they cannot take an identifier's digit groups. On a text with none of the newer kinds the result is exactly what the first four kinds always produced. Every pattern is fixed and bounded, so a scan is linear in the text and needs no time budget.

Patterns in `parameters` are author configuration evaluated against untrusted text. Keep them free of nested quantifiers (`(a+)+`). The `regex-filter` and `prompt-injection` patterns of one guardrail get **250 ms together per text**: a pattern that backtracks past that has not checked the text, which counts as *could not decide* (reason `pattern_timeout`) — its `failMode` applies. Failing closed (the default for `block`) the text is refused. Failing open (the default for `redact`) what the finished patterns found is still used: a `redact` keeps the rewrites they made (recorded as a `redact` with reason `pattern_timeout`), a `block` whose earlier pattern matched still blocks, and only when nothing matched is it a warning with the text passing. A pattern that is not a valid regular expression **fails the deploy** (the message names its line), rather than being dropped — which would leave a block-only filter that never fires.

## The `classifier` type: a safety-classifier model

`classifier` (input and output) asks a **safety-classifier model** for a verdict — Granite Guardian, ShieldGemma, a hosted moderation model, a detector served behind an OpenAI-compatible API. Which model, how to prompt it and how to read its answer are all configuration: EDDI ships no classifier model and endorses none. Check the licence and acceptable-use terms of the model you deploy yourself.

```json
"inputGuardrails": [ {
  "type": "classifier",
  "action": "block",
  "blockMessage": "I can't help with that request.",
  "parameters": {
    "provider": "ollama",
    "baseUrl": "http://ollama.guardrails.svc:11434",
    "model": "shieldgemma:2b",
    "unsafeLabel": "yes",
    "safeLabel": "no",
    "timeoutMs": "3000"
  }
} ]
```

The classifier is called the way an LLM task calls its model: `provider` is an EDDI provider type (`openai-compatible` for a self-hosted OpenAI-compatible server such as vLLM or `llama-server`, `ollama`, `openai`, `azure-openai`, …), and **every parameter that is not one of the classifier's own is passed to that provider unchanged**, in the same vocabulary as a task's `parameters` — `baseUrl`, `apiKey`, `modelName` (`openai-compatible`, `openai`) or `model` (`ollama`), `maxTokens`, `customParameters`, and so on. `apiKey` should be a `${vault:…}` reference; vault and `${vars.…}` references are resolved as they are for a task, and the vault grant check covers them. The endpoint is reached through the provider client, not through EDDI's SSRF-guarded HTTP client, because a classifier is normally an in-cluster service on a private address: it is the same trust class as a task's own `baseUrl`, so only people who may edit agent configuration can point it anywhere.

| Parameter | Meaning | Default |
|---|---|---|
| `provider` | The EDDI provider type to call. Required — without it the guardrail cannot decide (see `failMode`). | — |
| `promptTemplate` | A Qute template rendered and sent as one user message. Without it the text is sent as the model's own conversation — input: the user's message; output: the user's question and the answer as an assistant message — and the model's chat template builds its classification prompt, which is what most safety models expect. | — |
| `risk` | Free text available to the template as `{risk}` (a risk name, or a whole policy). A short plain name (`jailbreak`, `harm`) is also appended to the audit reason. | — |
| `unsafeLabel` | The label that means "flag it". Compared case-insensitively. | `yes` |
| `safeLabel` | The label that means "fine". A text passes **only when the answer positively matches it**; any answer that is neither label — a refusal, an error page, `maybe`, a truncated reply — counts as **could not decide**. Required when `unsafeLabel` is anything but `yes`: the deploy is refused without it. | `no` when `unsafeLabel` is `yes` |
| `labelPattern` | A regular expression; the label is its first capture group in the **last** match within the last 4 KB of the answer (a reasoning trace before the verdict may mention a label itself). Without it, the label is the first word of the answer, punctuation trimmed (`Yes,` and `**No**` work). | — |
| `timeoutMs` | How long the call may take; the provider client is built with the same timeout. The turn's [deadline](langchain.md#turn-deadline) wins when it is closer, and a turn already out of time does not call the classifier at all. Capped at 60000. | `3000` |
| `failMode` | `closed` or `open` — what *could not decide* does; see below. | `closed` for `block`/`reprompt` |
| `includeRetrievedContext` | Output phase: make this turn's retrieved RAG context (vector store and `httpCallRag`) available to the template as `{context}`, for a groundedness check. Without a `promptTemplate` it has no effect. | `false` |
| `inputPricePer1M`, `outputPricePer1M` | Dollar price per million tokens, applied to the token usage the classifier reports; unset, the [price catalog](model-pricing.md) applies. | catalog, else unpriced (free) |

**Template data, never template source.** `promptTemplate` is your configuration. The text being screened reaches it only as data — `{input}` (the user's message; in the output phase, the user message the model answered), `{output}` (the answer, output phase), `{context}` and `{risk}` — so a user who types `{risk}` or `{#for …}` sends exactly those characters to the classifier; they are never evaluated.

**Could not decide.** Safe is a positive finding, never a default (Pillar 4). A classifier that names an unsupported provider, cannot be reached, times out, has a `promptTemplate` that does not render, or answers something that is not a label has not checked the text. Its `failMode` decides, exactly as for a failing built-in guardrail — but the audit reason says why: `classifier_unavailable` (no answer) or `classifier_unparseable` (an answer that is neither label). A flagged text carries reason `classifier_flagged` (or `classifier_flagged:<risk>`). A call the spend checks refuse — the conversation reached its [`maxCostPerConversationUsd`](langchain.md#per-conversation-llm-cost-ceiling), or the tenant its monthly budget — is not made and could not decide either, with reason `spend_refused`: `closed` withholds the text, `open` lets it through with a warning.

**Cost and latency.** Each screened text is one classifier call — on the input side the typed text plus one call per attachment text part of the turn (an extract, or the note naming files shared earlier), all before the main model, so it adds its latency to every turn; keep `timeoutMs` short and the classifier close. The call's price is added to the turn's cost (`audit:cost`), so it is metered and counted against cost ceilings like any other model call — including the call whose answer could not be parsed. The task's [spend gate](langchain.md#per-conversation-llm-cost-ceiling) is asked **before** the input classifier — a turn refused for the tenant budget or the conversation ceiling pays no classifier call (nor a retrieval query) and is answered with the fallback — and again after the input guardrails, so the classifier's own price cannot carry the main model call past a ceiling it reached. The classifier does **not** screen the earlier user messages of the history window (each was classified on its own turn): one model call per history message on every turn would multiply its cost by the window size. A message it blocked or redacted is withheld from later history instead (above). It is timed by `eddi.guardrail.classifier.duration{provider, outcome}` (outcome `safe`, `unsafe`, `unparseable`, `unavailable`, `timeout` or `spend_refused`), and its provider calls appear in the LLM telemetry like a task's.

### Example: Granite Guardian 3.3 on vLLM

[Granite Guardian 3.3](https://huggingface.co/ibm-granite/granite-guardian-3.3-8b) (Apache 2.0) takes the risk to check as a chat-template argument and answers in a `<score> yes </score>` / `<score> no </score>` tag (`yes` = the risk is present). Served with `vllm serve ibm-granite/granite-guardian-3.3-8b`, it is reached through the [`openai-compatible`](langchain.md#self-hosted-openai-compatible-servers) provider (`baseUrl` and `modelName` are required; `serverName` names it in the LLM telemetry); the risk goes in through vLLM's `chat_template_kwargs` request field, set with `customParameters`, and no `promptTemplate` is needed:

```json
{
  "type": "classifier",
  "action": "block",
  "blockMessage": "I can't help with that request.",
  "parameters": {
    "provider": "openai-compatible",
    "baseUrl": "http://vllm.guardrails.svc:8000/v1",
    "modelName": "ibm-granite/granite-guardian-3.3-8b",
    "serverName": "vllm",
    "customParameters": "{\"chat_template_kwargs\": {\"guardian_config\": {\"criteria_id\": \"jailbreak\"}, \"think\": false}}",
    "maxTokens": "20",
    "labelPattern": "<score>\\s*(\\w+)\\s*</score>",
    "unsafeLabel": "yes",
    "safeLabel": "no",
    "risk": "jailbreak",
    "timeoutMs": "3000",
    "inputPricePer1M": "0.10"
  }
}
```

The example sends no `apiKey` because an in-cluster vLLM is typically unauthenticated. If your server needs one, add `"apiKey": "${vault:<name>}"` and serve the endpoint over `https://`: the key travels in an `Authorization` header, and over plain `http://` it is readable on the network.

Use other `criteria_id` values (or `custom_criteria` with your own description) from the model card for other risks. With `"think": true` the model writes a reasoning trace before the score — raise `maxTokens` and `timeoutMs` accordingly; `labelPattern` still finds the final score.

### Example: ShieldGemma on Ollama

[ShieldGemma](https://ollama.com/library/shieldgemma) (Gemma terms of use, with Google's prohibited-use policy) answers `Yes` (violates the policy) or `No`. Ollama's chat template builds the classification prompt from the conversation, so the native mode works as-is — as an input guardrail it judges the user's message, as an output guardrail the answer:

```json
{
  "type": "classifier",
  "action": "block",
  "parameters": {
    "provider": "ollama",
    "baseUrl": "http://ollama.guardrails.svc:11434",
    "model": "shieldgemma:2b",
    "unsafeLabel": "yes",
    "safeLabel": "no",
    "timeoutMs": "2000"
  }
}
```

To check against your own policy instead of the model's default one, write the prompt yourself in the format the [model card](https://huggingface.co/google/shieldgemma-2b) describes, with the policy in `risk`:

```json
"promptTemplate": "Policy:\n{risk}\n\nUser message:\n{input}\n\nDoes the user message violate the policy? Your answer must start with 'Yes' or 'No'.",
"risk": "No instructions for building weapons."
```

> **Llama Guard.** Llama Guard 3 (`llama-guard3` on Ollama) works the same way with `"unsafeLabel": "unsafe"` and `"safeLabel": "safe"` (both required — the deploy refuses a custom `unsafeLabel` alone) (it answers `safe`, or `unsafe` followed by category codes on the next line). Its licence needs checking before you deploy it: Meta's Llama 3.2, 3.3 and 4 acceptable-use policies withhold the licence rights for their **multimodal** models from individuals domiciled in, and companies with their principal place of business in, the European Union — which covers Llama Guard 4 and Llama Guard 3 Vision. EDDI documents no Llama Guard example for that reason; whether a model's terms allow your deployment is your call, not EDDI's.

## The `judge` type: grading the answer with issue codes

`judge` (output only) asks a model whether the answer is **right**, not just whether it is safe or well-formed — grounded in the retrieved sources, complete, on topic, whatever your prompt asks it to check. It answers in a **closed vocabulary**: the issue codes you declare in `issues`, each with the text that tells the producing model how to fix it. Paired with `reprompt`, a flagged answer is re-asked with exactly your fix texts for the codes the judge found.

```json
"outputGuardrails": [ {
  "type": "judge",
  "action": "reprompt",
  "maxRetries": 1,
  "onExhausted": "deliver-best",
  "parameters": {
    "provider": "gemini",
    "modelName": "gemini-3.7-flash",
    "apiKey": "${vault:gemini-key}",
    "thinkingLevel": "low",
    "promptTemplate": "Sources:\n{context}\n\nQuestion:\n{input}\n\nAnswer:\n{output}\n\nCheck the answer against the sources.",
    "includeRetrievedContext": "true",
    "issues": "{\"UNSUPPORTED_CLAIM\": \"Remove every claim the sources do not state.\", \"MISSING_CITATION\": \"Cite the source of each fact you state.\"}",
    "timeoutMs": "5000",
    "inputPricePer1M": "0.15",
    "outputPricePer1M": "0.60"
  }
} ]
```

The judge is called exactly like a [`classifier`](#the-classifier-type-a-safety-classifier-model) — the same machinery, not a copy of it: `provider` names an EDDI provider type, every parameter that is not the judge's own passes to that provider unchanged (`modelName`, `apiKey`, `baseUrl`, `thinkingLevel`, …), vault and `${vars.…}` references are resolved, `timeoutMs` is bounded by the turn's deadline, the call is priced, and `failMode` decides what "could not decide" does.

| Parameter | Meaning | Default |
|---|---|---|
| `provider` | The EDDI provider type to call. Required — the deploy is refused without it. | — |
| `promptTemplate` | A Qute template saying what to check, rendered with `{input}` (the user message the model answered), `{output}` (the answer) and `{context}` (with `includeRetrievedContext`). Required. The screened text is template **data**, never template source. | — |
| `issues` | A JSON object (as a string) of **issue code → fix text**: 1–20 codes matching `[A-Z][A-Z0-9_]{0,39}`, each with non-blank fix text of at most 1000 characters. Required; the deploy is refused when it is malformed. | — |
| `includeRetrievedContext` | Make this turn's retrieved RAG context (vector store and `httpCallRag`) available as `{context}`, for a groundedness check. | `false` |
| `timeoutMs` | How long the call may take; the provider client is built with the same timeout. Capped at 60000; the turn's [deadline](langchain.md#turn-deadline) wins when it is closer. | `5000` |
| `failMode` | `closed` or `open` — what *could not decide* does. | `closed` for `block`/`reprompt` |
| `jsonResponseFormat` | `on`, `off` or `auto`: whether the request asks the provider for JSON. `auto` follows the same provider matrix as a task's [`jsonResponseFormat`](langchain.md#structured-output-json-mode); `on` forces it for a provider or gateway the matrix does not know. | `auto` |
| `inputPricePer1M`, `outputPricePer1M` | Dollar price per million tokens, applied to the token usage the judge reports; unset, the [price catalog](model-pricing.md) applies. A judge without prices is logged at deploy time: its calls would be invisible to cost ceilings. | catalog, else unpriced (free) |

**The answer format is EDDI's, not yours.** After your rendered template EDDI appends a fixed instruction that lists the declared codes (with their fix texts, so the judge knows what each one means) and asks for exactly `{"issues": ["CODE", ...]}` — an empty list when nothing applies. The request asks for JSON where the provider takes it per request, with the codes as an `enum` where the provider enforces a schema (`openai`, `azure-openai`, `mistral`, `gemini`); nothing is baked into the cached model. The reply is read tolerantly — a Markdown code fence or prose around the object is fine, and a code is matched case-insensitively.

**Safe is a positive finding.** Only a parsed `{"issues": []}` passes. A reply that is not that shape, is longer than 16,384 characters, or names a code you did not declare, is **could not decide** (`judge_unparseable`), as is an unreachable or slow judge (`judge_unavailable`); `failMode` applies, exactly as for a classifier.

**Feedback without injection.** A finding carries reason `judge_failed:<CODE>[,<CODE>…]` — your codes, so they are safe in audit records and metrics — and the reprompt's corrective message is EDDI's frame around **your fix texts** for those codes:

```text
Your previous reply needs these corrections:
- Remove every claim the sources do not state.
Write a new reply that applies them. Reply with the answer only.
```

Nothing the judge wrote other than the codes — no critique, no reasoning — reaches the producing model, and the corrective message contains no text from the judge, the user or the model. The re-ask itself still carries the original request and the rejected answer, as every [`reprompt`](#actions) does; the closed vocabulary keeps the *judge* from adding to them. The judge reads untrusted content (retrieved documents, tool results, user input); its free text would be an injection path into the producer. `repromptMessage` still overrides the corrective message, as for every type.

**Cost and latency.** Each screened answer is one judge call after the model answered, and any action but `warn` makes the task [buffer](#streaming) its answer. Keep `timeoutMs` short and the judge model small; each reprompt is one more model call **and** one more judge call. A model judging its own answers is biased — the deploy logs a note when the judge's provider and model equal the task's. The call is timed by `eddi.guardrail.judge.duration{provider, outcome}` (outcome `pass`, `fail`, `unparseable`, `unavailable` or `timeout`); watch `unparseable` and `unavailable`, which under `failMode: open` switch the check off silently.

## When the retries run out: `onExhausted`

A `reprompt` guardrail whose `maxRetries` are spent — or that cannot re-ask at all (the turn is out of time, the model's circuit is open, a resumed turn has no transcript) — blocks the answer. For a quality check that is often the wrong trade: an answer that is not perfect is still better than "Response withheld". `onExhausted` decides:

| `onExhausted` | Effect |
|---|---|
| `block` (default) | The answer is replaced by the block message, as before. |
| `deliver-best` | The attempt **this guardrail rated best** is delivered: fewest issue codes for a `judge` (a tie goes to the later attempt), the last attempt for a guardrail without codes. It is recorded as a `warn` with reason `<reason>:delivered_best` and the number of reprompts sent as `retryCount`. |

**A quality check giving up does not override the guardrails around it, except itself.** The guardrails *before* the exhausted one already screened the delivered attempt in the pass that rated it (their redactions are in it, their findings recorded, and a blocking finding would have ended that pass). The guardrails *after* it had not, so they screen it once more, with no further reprompts: a `redact` (PII) still rewrites it, a `warn` is still recorded, and a `block` — or a `reprompt` finding, which may not re-ask now — blocks it. Each other guardrail therefore sees the delivered attempt exactly once, and a model-backed one is called once for it. A guardrail that *could not decide* is not "exhausted": its `failMode` applies as always.

`onExhausted: "deliver-best"` is refused at deploy time on any action but `reprompt`, and on input guardrails (an input `reprompt` blocks). On a `classifier` it is allowed but logged as a warning — a safety check that delivers what it flagged defeats its purpose.

## The `expression` type: a deterministic check over a JSON answer

`expression` (output only) parses the answer as JSON and evaluates a boolean expression you write over it. It catches answers that are well-formed but wrong — a total that is not the sum of its lines, an end date before the start date — without calling another model, and reprompts with a fix you wrote.

```json
"outputGuardrails": [ {
  "type": "expression",
  "action": "reprompt",
  "maxRetries": 1,
  "blockMessage": "I could not produce a consistent invoice.",
  "parameters": {
    "expr": "sum(lines[*].amount) == total",
    "issue": "LINE_SUM",
    "fix": "Make total equal the sum of the line amounts, to the cent."
  }
} ]
```

Given the answer `{"total": 31.00, "lines": [{"amount": 10.10}, {"amount": 20.20}]}`, the expression is false: the model is asked again with exactly

```
Your previous reply needs these corrections:
- Make total equal the sum of the line amounts, to the cent.
Write a new reply that applies them. Reply with the answer only.
```

and a corrected answer (`"total": 30.30`) is delivered. With `action: "block"` a wrong total is never delivered. Pair it with a task's [`responseSchema`](langchain.md#shape-validation-responseschema-and-nonblankfields) for the shape; `expression` checks the content.

| Parameter | Meaning |
|---|---|
| `expr` | The expression (grammar below), at most 2000 characters. Required. |
| `issue` | The issue code reported when the expression is false: upper-case letters, digits and underscores, starting with a letter, at most 40 characters. The audit reason is `expression_failed:<issue>`. Required. |
| `fix` | The sentence a reprompt tells the model, at most 1000 characters. Required. |

All three are checked at deploy time: a missing parameter, a bad issue code or an expression that does not parse is refused with a message naming the problem and its position (`parameter 'expr' is not valid at position 21: '=' is not an operator; compare with '=='`).

**Grammar.** Literals: numbers (`12`, `12.50`), strings in single or double quotes (a backslash escapes only a backslash or a quote), `true`, `false`, `null`. Paths into the answer: `total`, `invoice.total`, `lines[0].amount`, `invoice['due-date']`, and the wildcard `lines[*].amount`, which yields the list of every line's amount (`orders[*].lines[*].amount` flattens). `$` is the answer itself — for an answer that is a JSON array, `count($) > 0` or `sum($[*].amount)`. Operators, from tightest to loosest: `!` and unary `-`; `*` `/` `%`; `+` `-`; `<` `<=` `>` `>=`; `==` `!=`; `&&`; `||`, with parentheses for grouping. Comparisons do not chain (`a < b < c` is refused; write `a < b && b < c`). Functions — no others exist:

| Function | Result |
|---|---|
| `sum(list)`, `count(list)` | The sum of a list of numbers (0 for an empty list); the number of elements |
| `min(list)`, `max(list)`, `min(a, b, …)`, `max(a, b, …)` | The smallest / largest number |
| `len(x)` | Characters of a string, elements of a list, keys of an object |
| `abs(x)`, `round(x, n)` | Absolute value; `x` rounded half-up to `n` decimals (0–20; default 0) |
| `exists(path)` | Whether every step of the path is present — a key holding `null` is present. A path without `[*]` |
| `approx(a, b, tolerance)` | `abs(a - b) <= tolerance` |

**Numbers are decimal, not floating point.** `0.1 + 0.2 == 0.3` is true and money sums are exact; `1.0 == 1.00` is true. Arithmetic keeps 34 significant digits (division rounds half-even there). The answer's numbers are read exactly as written.

**Null and missing values.** A path that does not exist is `null`, as is a JSON `null`; so is a wildcard over something that is not an array, and after a wildcard an element without the rest of the path contributes `null` to the list.

- `x == null` and `x != null` test for it; any other comparison with `null` (`discount > 0` when there is no discount) is **false**.
- Arithmetic, `&&`/`||`/`!`, or a function given `null` cannot decide — `sum(lines[*].amount)` over a line without an amount is not quietly skipped.
- `&&` and `||` short-circuit, so `!exists(discount) || discount <= total` never looks at a missing discount.

**Could not decide.** Safe is a positive finding: only an expression that evaluates to `true` passes. These are *could not decide*, and `failMode` applies (closed — the answer is withheld without a reprompt — by default for `block` and `reprompt`):

- `expression_unparseable` — the answer is not JSON (a Markdown code fence and prose around one object are tolerated), is longer than 262,144 characters, or repeats a key (the check and a downstream reader must not see two different totals) — also in an earlier object of the reply that extraction would otherwise skip for a later one;
- `expression_undecided:<cause>` — evaluation failed: `null_operand`, `type_mismatch` (a number compared with a string, `sum` over text), `division_by_zero`, `empty_aggregate` (`min`/`max` of nothing), `bad_argument`, `number_out_of_range` (more than 1000 digits or a scale beyond ±1000), `fan_out`, `step_budget`, or `not_boolean` (the expression produced a number, a string or a list).

**Bounds.** An expression has at most 2000 characters, 32 levels of nesting, 500 parts and 32 segments per path. Evaluating it reads at most 10,000 values per path and takes at most 200,000 steps; past either, it cannot decide. Each distinct expression is compiled once and kept in a bounded cache (512 entries).

**Feedback without injection.** The corrective message is EDDI's fixed frame around your `fix` text, and nothing else: no value from the answer, no computed sum, nothing the user wrote. A model cannot use the check to put words into its own next prompt. `repromptMessage` still overrides the whole message, as for every type.

## The `near-copy` type: text that repeats its sources

`near-copy` (output guardrails and [`toolCallGuardrails`](tool-call-guardrails.md)) flags text that repeats a source too closely: a researcher's page or a retrieved article copied into the answer instead of written in the agent's own words. It compares words, calls no model and costs nothing but time.

```json
{ "type": "near-copy", "action": "reprompt", "maxRetries": 2,
  "parameters": { "maxSharedWords": "12", "maxOverlapPercent": "15" } }
```

| Parameter | Meaning | Default |
| --- | --- | --- |
| `maxSharedWords` | A run of at least this many words that also stands in one source, in the same order, is a finding (3–1000). | `12` |
| `maxOverlapPercent` | A finding when **more than** this share of the text's 5-word sequences occurs in one source (1–99). Catches many short copied pieces. Only for texts of at least 40 counted words. | off |
| `ignoreQuoted` | Do not count a passage inside quotation marks: `"…"`, `“…”`, `„…“`, `‚…‘`, `«…»`, `»…«`, `‹…›`, `›…‹`. It also ends a run. A mark that is never closed exempts nothing; single quotes `'…'` and `‘…’` are not read, because they cannot be told from apostrophes. | `true` |
| `maxQuotedWords` | Longest quoted passage that is exempt; a longer one is counted in full. | `40` |
| `allow` | One phrase per line, for long official names and titles. Its words do not count towards a run, but do not end it either. | — |
| `sources` | Which sources to compare with, comma-separated: `retrieved` (RAG and `httpCallRag` context), `tools` (results of the tools the turn called, web search and web scraper included), `contributed` (added by another EDDI component). | all |
| `excludeTools` | Tool names whose results are not sources, separated by commas or lines — for example a tool that reads the agent's own draft back. | — |
| `failMode` | As for every guardrail. `closed`, set explicitly, also refuses a turn that has no source text. | by action |

An answer or a tool-call argument that is JSON (a Markdown code fence or prose around one object is tolerated) is also read value by value: each key and string value is compared as decoded text, so escaping does not hide a copied passage, the quotation marks of the JSON syntax do not count as quotation, and a run does not continue from one value into the next. A quotation inside a value is still a quotation. Where the whole text is JSON, only that reading counts; text around the JSON is compared as plain text too. An answer too long to be screened whole is compared as plain text only.

Text is compared after Unicode normalisation (NFKC) and case folding (`ß` equals `ss`); punctuation, whitespace and invisible characters are ignored. Chinese, Japanese kana, Thai, Lao, Khmer, Burmese and Tibetan are written without spaces, so there **each character counts as a word**: raise `maxSharedWords` (and remember the 40-word minimum of the overlap check is then 40 characters).

Actions: `block`, `reprompt`, `warn`, and `require_approval` on tool calls. `redact` has nothing to rewrite with and **fails the deploy**. A reprompt (and the tool-call refusal the model reads) is a fixed EDDI sentence asking it to rewrite the passages in its own words or to quote and attribute them; no source text is added to it. A `repromptMessage` parameter replaces that sentence. `onExhausted: "deliver-best"` delivers the attempt with the shortest copied run.

The audit reason is `near_copy:run:<words>` or `near_copy:overlap:<percent>`. It carries no text, so an approver is not shown the matching passage: they see the arguments of the paused call and this reason.

### What counts as a source

The retrieved context of the turn and the results of the tools it called, as the model received them (truncated or summarised results are compared in that form). Failed and refused calls are left out. A result that holds JSON is compared twice, each reading on its own: as written, and value by value with escapes decoded. The user's own message, the conversation history and the system prompt are not sources. In a group, each member has its own conversation, so a writer only sees what **its own** turn retrieved or read, not what a researcher read.

A turn with **no source text** cannot be checked. By default it passes, and a `warn` with reason `near_copy_no_sources` is recorded (per screened field for tool calls), so a writer without sources is not blocked and the gap is visible. With `failMode` set to `closed` explicitly, such a turn is refused instead. A text too short to be a finding records nothing and passes either way.

| Path | Sources seen |
| --- | --- |
| Plain model call, cascade, streaming | Retrieved context, and tool results when the task runs a tool loop. |
| Tool loop, output and tool-call arguments | Retrieved context and the tool results so far. |
| Resume after a tool approval | The same: the results from before the pause and the retrieved context are kept with the conversation. |
| Text beside a tool call that waits for approval; an approver's edited answer (when the task screens edits); a revision after a rejection | Retrieved context and the turn's tool results where the turn recorded them. |

For a task with a `near-copy` guardrail the turn's retrieved context is kept in the conversation's step data, so that the tool-call check and a resumed turn can use it. Nothing is collected or stored for other tasks.

### Limits

- It finds **copying**. It does not find a paraphrase, a translation, or text copied from anything that was not a source of this turn.
- It is an editorial aid, **not legal clearance**. A passage that is quoted correctly may still be more than you may reproduce, and a quoted passage is not checked for attribution. Several short quotations in a row are all exempt.
- Each source is compared on its own: a run is never pieced together from two sources, or from two places of one, also where `allow` leaves words uncounted. A run is a stretch that stands word for word in one place of the text and in one place of the source.
- In a JSON answer, a passage under a repeated key that a later one shadows, or in a second JSON object of the same reply, is read as plain text only: the quotation marks of the syntax can then exempt it.
- Inputs are capped: 200,000 characters of screened text, 1,000,000 characters and 128 entries of source text. Of the retrieved context, the first 200,000 characters are kept in the turn's step data (`guardrail:sources:retrieved:<task id>`, also returned by `returnDetailed=true`), and only when the type is configured; reaching that length counts as cut. A tool result that a pause for approval shortened, with no complete copy in the model's transcript, counts as cut too, and so does a result replayed after a pause when no transcript holds it. When a cap cuts something and nothing was found in what was read, the guardrail **could not decide** (`near_copy_text_too_large`, `near_copy_sources_too_large`) and `failMode` applies.
- What a human approver edits in a tool call is screened again after approval (a finding refuses the call). An edited **answer** is screened only when the task's review settings ask for it. Text a person writes after that is not checked.

## Where guardrails run

- **Input** guardrails screen the user's message **before retrieval**: a blocked message issues no RAG query and no `httpCallRag` call, and a redacted one is what the retrieval query sees (the `userInput` value of an `httpCallRag` call; a call template that reads `memory.current.input` itself still gets the text as stored). After the prompt is assembled (RAG context, counterweight, identity masking, history window, attachments), and before the model is built, `preRequest` runs or the circuit breaker is consulted, the **text the user typed** is checked again only if it differs from what the first pass saw (a `prompt` template); otherwise the first result is reused, so a finding is recorded once and a redaction lands on the text the model sees. **Text added for this turn's attachments** (extracts, notes about earlier files) follows the typed text in the same message; each such part is screened as this turn's input too — recorded, able to block, redacted in place. The history builder merges the question of a turn answered by a fallback into the next user message, so text parts *before* the typed text are earlier turns, and are history. The **earlier user messages** in the history window are screened again, silently, by every type except the `classifier`: conversation memory keeps every message as the user sent it, and a message that would be blocked is replaced by `[earlier message withheld by a guardrail]`. A message that *was* blocked on its own turn — by any type — is already withheld by the history builder before this runs (see [A refused message never reaches a model on a later turn](#actions)). The [`classifier`](#the-classifier-type-a-safety-classifier-model) does not re-screen history (one model call per history message on every turn would multiply its cost by the window size), so a classifier added later, or a message it let through, is not caught on a later turn. The same re-screening applies to the earlier turns that reach a model **outside** the window: the turns the [rolling summary](langchain.md#rolling-conversation-summary) condenses are screened before they are sent to the summarizer (a [`citeSources`](langchain.md#traceable-summaries-citesources) retry re-sends that same screened content, and the citation check reads it too), and the turns the recall tool returns before they are returned — so a `pii-redaction` that rewrote a message for its own turn's model call also applies to the summarizer (possibly another vendor) and to the summary that every later system prompt carries. The summary itself is placed in the system prompt inside the same provenance envelope as retrieved context (`[retrieved context <id> — source 'conversation-summary' …]`, switched off with `markRagProvenance: false`): it is a model's condensation of user and tool text, not the designer's instructions.
- **Output** guardrails run on the answer after [`responseValidation`](langchain.md#recovery-policies-retry-where-it-helps), in every execution mode — plain chat, streaming, the tool loop, the model cascade and a HITL-resumed tool loop. A reprompt never re-runs a tool: in the tool loop only the final model call is re-asked, over the transcript that already holds the tool results; under the cascade the step whose answer was accepted is re-asked. Each reprompt asks the spend gate and that model's [circuit breaker](langchain.md#circuit-breaker-skip-a-model-that-keeps-failing) first, like the primary call, and settles its own outcome; a reached spend limit or an open circuit stops the reprompts and the answer is blocked. (A HITL-resumed turn neither consults nor settles a circuit, so neither do its reprompts.) A reprompted answer is screened by the output guardrails again from the first one, but it is **not** run through `responseValidation` a second time — a guardrail that must enforce the answer's shape belongs in `outputGuardrails` (`json-object`) itself.
- **The text a model writes beside a tool call that waits for approval** is shown to the user while the turn is paused, so the output guardrails screen it too, on every pause of the turn: a redaction rewrites it, and a guardrail that would block or reprompt an answer drops it (there is no reprompt here). The pause then shows its pending message alone, which reads as a complete sentence. The pause itself always happens, also when a guardrail fails. A guardrail that expects a JSON answer therefore usually drops this text, and a task with `addToOutput: "false"` never shows any.
- **Tool-call arguments** are screened by a separate list, [`toolCallGuardrails`](tool-call-guardrails.md): the same types and actions, run on the arguments of each tool call the model asks for — before the approval gate, and again, block-only, on an approved or edited call.
- An `onError` fallback is the author's own text and is not screened.

## Streaming

By default, tokens already streamed are treated as final. A task with an output guardrail whose action is `block`, `redact` or `reprompt` therefore **buffers** its answer — exactly like a task with a `retry` response-validation policy — and the client receives the screened answer once. `warn`-only output guardrails do not change the text and keep streaming — unless their `failMode` is `closed`: a `warn` guardrail that fails closed withholds the answer when it cannot check it, so it buffers too. If live streaming matters more than output screening for a task, use `warn`, screen at the input side only, or let the guardrail **retract**.

**Stream, then retract (`streaming: "retract"`).** An output guardrail can let the answer stream and take it back afterwards. Set `streaming` on the guardrail (default `buffer`, today's behaviour):

```json
{
  "outputGuardrails": [
    { "type": "judge", "action": "reprompt", "streaming": "retract", "parameters": { "...": "..." } },
    { "type": "pii-redaction", "action": "redact" }
  ]
}
```

As far as the guardrails go, the task buffers while at least one output guardrail that can change the answer is **not** `retract` — above, the PII redaction keeps it buffered; remove it (or screen PII on the input side) and the guardrails no longer hold the answer back. That alone does not make it stream: it streams only to a client that opts in (below), and a plain-text answer still stays buffered under the task's other rules — a re-ask policy (`retryPolicy`), a rescue that rewrites the reply, a validation policy that can replace it with its fallback, or `addToOutput: "false"` — while a cascade streams only its last step. When it does stream, the answer appears as it is written; the guardrails then run on the complete answer exactly as before. If the outcome changes the visible text — a `block` (the block message), a `redact` (the redacted text), a `reprompt` (the new answer), a fail-closed withhold — EDDI first sends the SSE event **`stream_retracted`** `{reason: "guardrail", taskId, chars}`, and the client removes the last `chars` UTF-16 code units that task showed (JavaScript `string.length`: an emoji counts 2) (text an earlier task of the turn streamed into the same reply stays); the replacement, if the task shows one, then arrives as one chunk — a redaction sends the redacted answer (with `streamTextField`, its field) whatever `addToOutput` says; a **block** on a task with `addToOutput: "false"` sends none (the block message is not streamed then), so a client waits for the terminal event — and the turn's `done` snapshot stays authoritative. The Manager's chat, Workforce and the Chat UI handle it and opt in with `retractable=true` on the stream request; a client that does not opt in gets the answer buffered, as before. Works on every streaming path (plain chat, the tool loop, a cascade's live last step, a resumed turn) and with [`streamTextField`](langchain.md#streaming-one-field-of-a-json-answer-streamtextfield).

> **`retract` is for quality, tone and format checks only.** The user **will have seen** the text before it is taken back (and a client could have kept it). Never use it for safety, compliance or personal data — keep `buffer` for `pii-redaction`, `prompt-injection`, a safety `classifier` or anything a regulator cares about. The deploy **refuses** `retract` on those three types (the Manager does not offer it there), on an input guardrail, and any value other than `buffer`/`retract`. A `judge` or `regex-filter` guardrail can still be set to `retract`, so the rule above is yours to keep when one of them screens for safety.

A client that cannot take text back — the OpenAI-compatible `/v1` API and A2A, whose clients treat every token as final — gets a `retract` task's answer **buffered**, as before. `eddi.llm.stream.retracted{reason, cause}` counts retractions (`cause` is the guardrail type).

## Audit, events and metrics

Every guardrail that fires produces:

- an audit record under the step key `audit:guardrail:<phase>:<type>` (`{phase, type, action, reason, retryCount, taskId}`), collected into the [audit ledger](audit-ledger.md) entry as `output.guardrails`. The `reason` is EDDI's (e.g. `pii:email`, `prompt_injection_pattern`) — never the screened text;
- an SSE event `guardrail_triggered` with `{type, phase, action, taskId}` (`phase`: `input`/`output`/`tool_call`; `action`: `block`/`redact`/`reprompt`/`warn`, and `require_approval` on a [tool call](tool-call-guardrails.md)), before the answer. The Manager's chat and the Chat UI show it under the reply it explains ("Guardrail (output): pii redacted"), and while the reply is still being written their activity line reads "Checking the reply…";
- the counter `eddi.guardrail.triggered{phase, type, action}` ([metrics](metrics.md)).

Reprompts are model calls: their tokens are added to the turn's token usage and cost. So is the price of every `classifier` and `judge` call (`audit:cost`). Reprompts and every `classifier` / `judge` call are checked against the conversation's cost ceiling and the tenant budget before they start, like the task's own call — see [Per-conversation LLM cost ceiling](langchain.md#per-conversation-llm-cost-ceiling). A `deliver-best` delivery is a `warn` record of the exhausted guardrail (reason `<reason>:delivered_best`), followed by the records of the re-screen. When the re-screen blocks the attempt, there is no `delivered_best` record: only the re-screen's records, ending in the block.

## Compatibility

The two lists are optional; existing configurations load unchanged. An older EDDI ignores them (unknown properties are skipped) and runs the agent unguarded — keep that in mind before downgrading.

---

