# Agent Config Authoring — Rules and Pitfalls

This page collects the rules that are easy to get wrong when writing agent JSON by hand — behavior rules, property setters, output sets, HTTP calls, workflows and import ZIPs. Each one has caused a real defect: a config that saved and deployed cleanly and then misbehaved at runtime. The per-extension pages ([Behavior Rules](behavior-rules.md), [Properties](properties.md), [HTTP Calls](httpcalls.md), [Output Configuration](output-configuration.md)) are the full references; this page is the checklist to read before writing one.

> **Contributors:** the repository's `AGENTS.md` (§5) sends AI coding assistants here before they write a config, so keep this page exact — a wrong sentence is repeated in every config an assistant writes.

## Template Syntax

EDDI v6 uses **Qute templates** with `{expression}` syntax, NOT Thymeleaf `[[${expression}]]`.

### ⚠️ `properties` returns RAW values, NOT Property objects

`MemoryItemConverter.convert()` puts `ConversationProperties.toMap()` into the template context. The `toMap()` method returns **raw Java values** (String, Integer, Map, etc.), NOT `Property` objects.

```
✅ CORRECT:   {properties.agentName}        → returns the String value
❌ WRONG:     {properties.agentName.valueString}  → fails at runtime (String has no .valueString)
```

This is because `ConversationProperties.toMap()` unwraps each `Property` to its value (`valueString`, `valueObject`, etc.) every time the template map is built, and omits properties whose value is null. By the time templates see it, the Property wrapper is gone.

### Template variables available in all contexts

| Variable | Returns | Example |
| --- | --- | --- |
| `{properties.key}` | Raw value (string, int, map) | `{properties.agentName}` |
| `{memory.current.input}` | User's input text for current step | Used in property setter to capture free-text |
| `{memory.current.output}` | Output text for current step | |
| `{memory.last.input}` | Previous step's input | |
| `{context.key}` | Context variable set by client | `{context.language}` |
| `{snippets.name}` | Prompt snippet content | `{snippets.cautious_mode}` |
| `{vars.key}` | Global variable value | `{vars.default-model}` |
| `{userInfo.userId}` | Authenticated user ID | |
| `{conversationInfo.agentId}` | Current agent ID | |
| `{conversationInfo.conversationId}` | Current conversation ID | |
| `{conversationLog}` | Formatted conversation history | |

## Conversation Lifecycle for Rule-Based Agents

```
1. Conversation.init()
   └─→ Step 0 created
   └─→ CONVERSATION_START action added to step 0
   └─→ Pipeline runs with empty input ("")
   └─→ Output for CONVERSATION_START fires (greeting shown BEFORE user says anything)

2. User sends first message → say(message)
   └─→ Step 1 created (startNextStep)
   └─→ User input stored in memory
   └─→ Behavior rules evaluate:
       • lastStep = Step 0 (has CONVERSATION_START action)
       • currentStep = Step 1 (has user's input/expressions)
   └─→ Output fires for matched actions

3. User sends second message → say(message)
   └─→ Step 2 created
   └─→ lastStep = Step 1, currentStep = Step 2
   └─→ ... and so on
```

> **Key insight**: The greeting output fires automatically at `init()` — the user doesn't need to type anything first.

## Behavior Rule Safety Rules

### Rules that belong to a multi-step flow need an `actionmatcher` on `lastStep`

Within a group, rules are evaluated in order and — by default (`executionStrategy: executeUntilFirstSuccess`) — **only the first rule whose conditions match fires**; the rest of the group is skipped. Put independent rules in separate groups, or set `"executionStrategy": "executeAll"` on the group to let every matching rule fire. Either way, a rule that is part of a multi-step flow and has only `inputmatcher` conditions is dangerous — it matches globally regardless of conversation state, so gate it on the previous step's action. Global rules (small talk, "cancel", "start over") intentionally have no `lastStep` gate; they are meant to fire at any step.

```
❌ DANGEROUS: Rule fires on ANY step if user somehow sends matching expression
{
  "name" : "Start over",
  "actions" : [ "ask_for_agent_name" ],
  "conditions" : [ {
    "type" : "inputmatcher",
    "configs" : { "expressions" : "start_over", "occurrence" : "currentStep" }
  } ]
}

✅ SAFE: Rule only fires when the confirmation step was the previous step
{
  "name" : "Start over",
  "actions" : [ "ask_for_agent_name" ],
  "conditions" : [ {
    "type" : "actionmatcher",
    "configs" : { "actions" : "confirm_creation", "occurrence" : "lastStep" }
  }, {
    "type" : "inputmatcher",
    "configs" : { "expressions" : "start_over", "occurrence" : "currentStep" }
  } ]
}
```

### Quick reply expressions must be unique identifiers

Do NOT reuse system action names as quick reply expressions. `CATCH_ANY_INPUT_AS_PROPERTY` also has engine-defined meaning (when it is an action of the previous step, `PropertySetterTask` stores the next raw input as the property `user_input`). The reserved actions are `CONVERSATION_START`, `CONVERSATION_END`, `STOP_CONVERSATION`, `PAUSE_CONVERSATION` (the HITL human-approval gate — see [Human-in-the-Loop](hitl.md)), and `CONTINUE_CONVERSATION` (the agent starts its own next turn; off unless the agent sets `maxContinuations` — see [Long Jobs](long-jobs.md)). Use dedicated identifiers:

```
❌ WRONG:  "expressions" : "CONVERSATION_START"   (system action name)
✅ RIGHT:  "expressions" : "get_started"           (dedicated identifier)
```

Data substituted into a quick reply's `expressions` field (a property, an API value) loses the characters `(`, `)` and `,`, and a value that is only `*` (with any surrounding whitespace) becomes empty — the expression is a trusted dictionary phrase on the next turn, and data such as `x), intent(admin` or `*` (the wildcard, which matches every rule) must not be able to add an expression of its own. Your own notation in the field (`choose({properties.item})`) is kept, conditions and filters compare the data as it is, and the quick reply's `value`, which the user sees and types, keeps the data as it is. What to know when you write the field:

- **Text written in the template is kept; every value an expression emits is stripped** — also a literal returned by an operator: `{x ?: 'intent(help)'}`, `{x.or('a,b')}`, `{flag ? 'a,b' : 'c'}`, `{#let v='a,b'}{v}{/let}` and `{str:fmt(...)}` emit `intenthelp` / `ab`. Only a bare `{'a,b'}` is kept. For notation that depends on a condition, use a section: `{#if flag}intent(help){#else}choose({properties.item}){/if}`.
- **Values change shape:** a list renders as `[a b]`, a formatted number `1,500` as `1500`, a value with a comma or parentheses (`Smith, John`) as `Smith John` — a rule written with the raw value no longer matches it.

The full rule set is in [Security → Data in expression notation](security.md#data-in-expression-notation).

> **`STOP_CONVERSATION` produces no output.** The turn stops right after the task that emitted the action, so an output configured for a rule's `STOP_CONVERSATION` action never runs. Emit `CONVERSATION_END` for a farewell: the output is rendered and the conversation ends.

> **HITL**: EDDI has two human-approval gates. (1) A behavior rule that emits `PAUSE_CONVERSATION` gates a **whole turn** — the conversation pauses (`AWAITING_HUMAN`) until a human approves or rejects via `POST /agents/{conversationId}/resume`. (2) `hitlConfig.toolApprovals` gates **individual LLM tool calls** — when the model invokes a tool matching a `requireApproval` pattern (any of the 8 tool sources: `builtin`, `http`, `mcp`, `a2a`, `dynamic`, `memory`, `recall`, `team`), the conversation pauses *before* the tool runs (`hitlPauseType: "TOOL_CALL"`, resumed through the same endpoint). Both share the same pause/timeout/audit/Slack machinery; timeout behavior is configured via `hitlConfig` on the agent (with a tool-level override). Full reference: [Human-in-the-Loop](hitl.md).

### `actionmatcher` comma-separated values = AND (contiguous sublist), NOT OR

When you specify `"actions" : "action_a,action_b"`, the engine checks if BOTH actions appear as an **ordered, adjacent sublist** of the step's action list (`Collections.indexOfSubList`). This means ALL listed actions must be present, in that order and with nothing between them — it is AND semantics, not OR, and `b,a` does not match a step whose actions are `[a, b]`. The `inputmatcher` and `contextmatcher` expression lists behave the same way.

```
❌ WRONG — tries to match any of these, but actually requires ALL FIVE contiguously:
"actions" : "ask_for_model,ask_for_model_ollama,ask_for_model_jlama,ask_for_model_bedrock,ask_for_model_oracle"

✅ RIGHT — Option A: emit a common action alongside provider-specific ones:
Rule actions: [ "set_provider_ollama", "ask_for_model", "ask_for_model_ollama" ]
Matcher:      "actions" : "ask_for_model"

✅ RIGHT — Option B: use a connector with OR operator:
{
  "type" : "connector",
  "configs" : { "operator" : "OR" },
  "conditions" : [ {
    "type" : "actionmatcher",
    "configs" : { "actions" : "ask_for_model", "occurrence" : "lastStep" }
  }, {
    "type" : "actionmatcher",
    "configs" : { "actions" : "ask_for_model_ollama", "occurrence" : "lastStep" }
  } ]
}
```

## Property Setter Patterns

### Scope values

| Scope | Behavior |
| --- | --- |
| `step` | Cleared at end of turn |
| `conversation` | Lives for the session (default for most agent-building properties) |
| `longTerm` | Persisted to `usermemories` collection across conversations |
| `secret` | Auto-vaulted: plaintext stored in SecretsVault, raw input scrubbed from memory, vault reference (`${vault:...}`) stored as property value |

> **Warning**: `scope: "secret"` requires the vault to be active (`EDDI_VAULT_MASTER_KEY` env var set). If the vault is disabled — which is the shipped default — `autoVaultSecret()` **fails closed**: it scrubs the plaintext from the conversation step, logs an ERROR, and throws a `LifecycleException` naming `EDDI_VAULT_MASTER_KEY`. The whole turn fails; the plaintext is never persisted. (An earlier release persisted the plaintext instead; that behaviour was removed deliberately — see the comment in `SecretPropertyVault.autoVaultSecret` and [Properties](properties.md).) For wizard-style agents that collect API keys and pass them to an endpoint (see [Reference Implementation](#reference-implementation)), `scope: "conversation"` with vaulting delegated to the receiving service works on a dev instance without a master key, which cannot complete a secret-scoped turn at all. **The trade-off:** only `scope: "secret"` scrubs and vaults the value, so with `conversation` scope the plaintext key stays in the stored conversation (the `input:initial` data and the property) and in every later `{properties.x}` render until the conversation is deleted. Use that pattern for a development wizard only; real deployments should use `secret` scope with a vault key.

### Context entries that set properties (`acceptClientProperties`)

A context entry whose key starts with `properties` and whose type is `expressions` (for example `property(role(admin), longTerm)`) is parsed by the property step like a parser result, and applied **after** `setOnActions`. Because that overrides what the agent computed, a chat client may not use it: such an entry is honoured only when the engine itself wrote it (a server-generated context), and a client-sent one is ignored (logged once per turn at DEBUG). To let callers set conversation properties through the context — only when every caller of the agent is trusted — set `"acceptClientProperties": true` next to `setOnActions` in the property configuration (default `false`). Pass trusted values through ordinary context entries and read them as `{context.x}` or with a `valueString` template instead.

### `property(...)` values

A leaf value inside `property(name(value))` is kept verbatim as a string (`1.2.3`, `01234`, `api.openai.com`, a phone number), except a plain integer of ASCII digits without a leading zero or sign, which is stored as a number (an `int`, or a `long` beyond the int range; one beyond the `long` range, such as `9223372036854775808`, stays a string), and `true` or `false` in any letter case, which is stored as a boolean (`property(flag(false))`). Digits of another script (`١٢`) stay the text as written. Nothing in a value can fail the turn.

### Capturing user input vs. setting fixed values

```json
// Capture free-text input from user
{ "name" : "agentName", "valueString" : "{memory.current.input}", "scope" : "conversation" }

// Set a fixed value (from quick reply selection)
{ "name" : "provider", "valueString" : "anthropic", "scope" : "conversation" }

// When a quick reply has a default value, use a dedicated action + fixed value
{ "name" : "baseUrl", "valueString" : "http://localhost:11434", "scope" : "conversation" }
```

### Qute template safety in HTTP call bodies

When embedding `{properties.x}` in HTTP call body templates, be aware:
- A missing property renders as an **empty string**, in every profile. This takes *two* settings in `application.properties`, and both are deliberate:
  - `quarkus.qute.strict-rendering=false` stops the render from throwing. There is no `%prod` override — dev, test and production must fail identically. (Earlier releases turned strict rendering **on** in prod only, which meant a missing property rendered blank in dev but leaked the raw `{properties.x}` literal to the end user in production.)
  - `quarkus.qute.property-not-found-strategy=NOOP` decides what is written instead. Without it a missing value resolves to Qute's NotFound sentinel and the **literal string `NOT_FOUND`** reaches the output — system prompts, HTTP call bodies and user-visible replies alike ("Your favourite programming language is: NOT_FOUND."). Dev mode defaults to throwing instead, so the two did not even agree. This was a live defect, not a hypothetical. The runtime engine now also enforces the empty rendering itself, so it no longer depends on this setting alone.
- Do NOT use `.orEmpty` on properties — it's for Qute iterables, not strings, and fails on `NOT_FOUND`. If you want an explicit fallback in the template itself, the Qute idiom is the elvis operator: `{properties.x ?: 'unknown'}`
- **Only author-written fields are templates; data never is.** A value substituted into a template (`{memory.current.input}`, a property, an API response) is output literally, braces and all — Qute does not re-parse what an expression resolved to. The same holds for values a property instruction reads through `fromObjectPath` (stored verbatim, never rendered) and for output a `postResponse` builds from a response (rendered once, then marked so the templating task does not render it again). Never introduce a code path that passes runtime data as the template *string* to `ITemplatingEngine.processTemplate`; if EDDI must splice generated text into a template's source, wrap it with `TemplateEscaping.unparsedBlock` first.
- **Runtime templates use a restricted engine** (`RuntimeTemplateEngineFactory`), not the Quarkus-injected one: no `config:`/`inject:`/`cdi:` namespaces, no `{#eval}`/`str:eval`/`{#include}`, reflection limited to reading properties, and per-render caps (`eddi.templating.max-output-chars`, `eddi.templating.max-iterations`). Details in [Security](security.md#runtime-template-engine).

### Calling an API as the signed-in user

An HTTP call **header** may reference the authenticated caller, so the agent
calls the API with that user's credentials instead of a static one:

| Reference | Resolves to |
| --- | --- |
| `${caller:token}` | The caller's raw bearer token |
| `${caller:userId}` | The caller's principal name (not a secret) |

```json
"headers": { "Authorization": "Bearer ${caller:token}" }
```

Use this whenever the agent calls **EDDI's own API**. A static credential there
expires within the hour, cannot be least-privilege, and attributes every action
to one synthetic principal.

Resolution is narrow and fails loudly rather than degrading quietly:
- **Same origin, or EDDI itself** — released only to the exact
  `scheme://host:port` the caller addressed (read from the inbound request, not
  config), or to this deployment's own address (`SelfUrlResolver`:
  `eddi.self.base-url`, else the `quarkus.http.host` address when the listener
  binds one specific address (loopback ones such as `127.0.0.5` or `::1`
  included; an IPv6 literal is bracketed, `http://[::1]:7070`), else `http://127.0.0.1:${quarkus.http.port}` for a wildcard, empty
  or `localhost` bind — deployment
  config only, never agent config or a request; on a random port
  (`quarkus.http.port=0`) with no override it is *unresolved* and only the
  caller's origin qualifies). A config naming a third-party
  host cannot exfiltrate the token. The self address bypasses any reverse proxy,
  so EDDI's own authorization is what guards it; a deployment that also relies on
  proxy path rules sets `eddi.caller-identity.self-release.enabled=false`. A
  caller whose origin could not be captured never gets the self release.
- **Headers only** — `${caller:token}` in a query parameter, request body or
  path is rejected. `${caller:userId}` is allowed in headers and query
  parameters. An MCP server's `apiKey` may also carry it, which sends the tool
  call as the chatting user. The same destination rule applies there — the
  MCP server's URL is the target checked — so a third-party MCP endpoint never
  receives the token (see [MCP Server](mcp-server.md)).
- **Authenticated turns only** — scheduled jobs and triggers cannot satisfy it.
- **Fails closed** — an unsatisfiable reference errors instead of sending
  `"Bearer "` with an empty token.

The token is never persisted: authorization headers are scrubbed before the
request is written to conversation memory. Disable with
`eddi.caller-identity.enabled=false`. Full reference: [HTTP Calls](httpcalls.md).

### Requesting specialized input fields from the UI

The output system supports an `inputField` output type that tells the UI to switch its input control. Every chat surface handles it as the composer's "field" mode (`resolveComposerMode` in `ui/packages/conversation/src/controller/composer-mode.ts`): the Chat UI widget (`SecretInput`), and the Manager's and Workforce's chat and the test drawer (`SecretInputField` in `@eddi/app-kit`).

```json
{
  "valueAlternatives": [{
    "type": "inputField",
    "subType": "password",
    "placeholder": "Paste your API key here",
    "label": "API Key"
  }]
}
```

Supported `subType` values: `"password"` (the default when omitted), `"text"`, `"email"`. When the UI receives an `inputField` in the output array, it replaces the standard text input with the appropriate specialized field for that turn. The field reverts to normal text input on the next response, and the user can leave it early with "Type a message instead". Only a `password` field (or one with no `subType`) is masked, sent exactly as typed and flagged `secretInput`; a `text` or `email` field is an ordinary turn with an input of that type. Quick replies the same output offers stay visible beside the field. The item also accepts `defaultValue` and a `validation` object (`minLength`, `maxLength`, `validationErrorMessage`). No chat surface enforces `validation`, so a response can be shorter or longer than the limits; validate it in the agent's own rules. A `sizematcher` is not a safe length check for this: it reads a numeric string as a number, so `"123"` has size 123 and passes a minimum of 8. Do not rely on it to enforce a minimum length for numeric input.

> **Key pattern**: Add the `inputField` output item alongside regular `text` outputs in the same action's output set. The text explains what the user should enter, and the `inputField` controls how the input is rendered.

## Conversation Ratings (`ratingConfig`)

`ratingConfig` on the **agent** configuration (not a workflow extension) lets the
people chatting rate the conversation and, optionally, single replies. Absent —
the default — means off, and so does a `ratingConfig` without `"enabled": true`.
See [Conversation Ratings](conversation-ratings.md) for the API and analytics.

```json
"ratingConfig": {
  "enabled": true,
  "scale": "FIVE_STAR",
  "conversationRating": { "enabled": true, "promptText": "How did we do?", "askOnEnd": true, "askAfterTurns": 0 },
  "messageRating": { "enabled": true },
  "comment": { "enabled": true, "maxLength": 1000, "askBelowScore": 0.6 },
  "reasonTags": ["Wrong answer", "Too slow", "Helpful"],
  "ratingWindowHours": 168
}
```

| Field | Default | Meaning |
| --- | --- | --- |
| `enabled` | `false` | Ratings on for this version |
| `scale` | `THUMBS` | `THUMBS` or `FIVE_STAR`, for the conversation rating. An unknown value fails the save |
| `conversationRating.enabled` | `true` | The conversation as a whole may be rated |
| `conversationRating.promptText` | client wording | The card's question, ≤ 500 characters |
| `conversationRating.askOnEnd` | `true` | Chat client asks when the conversation ends |
| `conversationRating.askAfterTurns` | `0` (never) | Also offer the card after N agent replies |
| `messageRating.enabled` | `false` | Thumbs under each agent reply (always thumbs) |
| `comment.enabled` | `false` | A free-text comment is accepted |
| `comment.maxLength` | `1000` | 1–4000 characters |
| `comment.askBelowScore` | `0` (always) | Open the comment box only below this normalized score (presentation only) |
| `reasonTags` | `[]` | Closed list, ≤ 20 tags of ≤ 60 characters, no duplicates; any other tag is refused |
| `ratingWindowHours` | `168` | Ratings accepted until N hours after the conversation's last activity; `0` = no limit |

The checks are applied against the agent **version the conversation runs on**:
enabling ratings in v3 does not let people rate conversations that ran on v2. A
save with out-of-range values answers 400 naming the field.

## `healthConfig` — how Agent Health judges conversations

`healthConfig` on the **agent** configuration says how [Agent Health](agent-health.md#conversation-outcomes)
decides how a session ended. It is **versioned** and travels with the agent in
export, import and agent sync, like `ratingConfig`; a session is judged by the
`healthConfig` of the version it ran on — its mapping and silence setting those
of the version of its last turn, its inactivity window that of the version it
ran on when it was split and closed — so changing it in v9 never re-judges
sessions that ran on v8. Absent, every default applies.

```json
"healthConfig": {
  "outcomes": { "order_confirmed": "RESOLVED", "handoff_human": "ESCALATED", "out_of_scope": "DEFLECTED" },
  "assumeResolvedOnSilence": true,
  "inactivityWindowHours": { "email": 96 },
  "selfReportTool": false,
  "externalRefs": ["orderId", "ticketId"],
  "outcomeEvents": { "order.placed": "RESOLVED", "ticket.reopened": "FAILED", "order.refunded": "NONE" },
  "hashRefs": false
}
```

| Field | Default | Meaning |
| --- | --- | --- |
| `outcomes` | `{}` | Action → `RESOLVED`, `ESCALATED`, `DEFLECTED`, `FAILED` or `ABANDONED`. A session in which the agent emitted a mapped action ends with that outcome (evidence `agent_action` — the strongest signal there is today); with several, the last one counts. At most 100 mappings, action names ≤ 128 characters. `CONVERSATION_END` and `STOP_CONVERSATION` may be mapped (unmapped they count as `ASSUMED_RESOLVED` from `agent_closed`); `CONVERSATION_START`, `PAUSE_CONVERSATION` and `CONTINUE_CONVERSATION` cannot — they say nothing about how a conversation went |
| `assumeResolvedOnSilence` | `true` | A session that went quiet after a successful last turn — no mapped outcome, no open question, no negative rating — counts as `ASSUMED_RESOLVED` with evidence `silence`. `false` records `ENDED_QUIETLY` instead. Either way the resolution rate shows how much rests on silence |
| `inactivityWindowHours` | `{}` | Origin → hours of quiet after which a session closes (1–720), overriding the deployment's 24 h (`eddi.health.session-window`) and e-mail's 72 h (`eddi.health.email-session-window`) |
| `externalRefs` | `[]` | Property names whose values identify the business object a conversation is about (`orderId`, `ticketId`); at most 10. When a turn ends with one of them set — by `property.json`, an HTTP call's `postResponse` or the model — its value is recorded on the turn's health row, and outcome events from a [`health-outcomes` webhook target](webhook-triggers.md#business-outcome-events-health-outcomes-targets) are matched by it. A secret (`scope: secret`, vaulted) is never recorded; values over 128 characters are not either. Names that look like personal identifiers (`email`, `phone`, `mobile`, `iban`, `ssn`, `passport`, `address`, `name`, `account`, `card`, `first_name`, `user_id`, `customer_no`, … — matched as whole words, so `customerName` counts) are **refused** unless `hashRefs` is on. A name no `property.json` of the agent's workflows sets is saved with the warning `X-Eddi-Warnings: health-ref-not-set:<name>` |
| `outcomeEvents` | `{}` | Business event type → `RESOLVED`, `ESCALATED`, `DEFLECTED`, `FAILED`, `ABANDONED`, or `NONE` (counted, decides nothing). A matched event of a mapped type decides its session's outcome above **every** other source — evidence `external_event` (by reference) or `conversation_id_event`; of several, the one that happened last. Declared types are the agent's business measures (`event:<type>`). At most 50 types |
| `hashRefs` | `false` | Store and match `externalRefs` values only as salted HMAC-SHA256 hashes (a per-deployment salt kept sealed in the secrets vault; without a vault nothing is recorded): nothing in Agent Health then holds the value, identifier-like names are allowed, and exports show the hash |
| `selfReportTool` | `false` | Offer the model the built-in tool `report_conversation_outcome` (`RESOLVED`, `ESCALATED`, `DEFLECTED`, `FAILED`; no reason text). The LLM task must also set `enableBuiltInTools: true`, and name `report_conversation_outcome` in `builtInToolsWhitelist` if it uses one. Its claims are weak evidence (`self_reported`), below a mapped action and never counted as confirmed |

**What the defaults do.** With no `healthConfig` an agent still gets outcomes: a
session the agent ended with `CONVERSATION_END` / `STOP_CONVERSATION` counts as
`ASSUMED_RESOLVED` (`agent_closed`), one that went quiet after a good answer as
`ASSUMED_RESOLVED` (`silence`), one whose last turn failed as `FAILED`, and one
left on an open question as `ABANDONED`. Mapping the actions that mean *done*
or *handed over* turns those assumptions into confirmed outcomes —
`GET /agents/{agentId}/health/outcome-suggestions` lists the actions that end
most sessions and are not mapped yet.

The save is refused (400 naming the field) for an unknown outcome, a reserved
action that cannot be mapped, an empty or overlong action name, more than 100
mappings, or a window of an unknown origin or outside 1–720 hours, an
`externalRefs` name that is not a property name, repeated or identifier-like (without
`hashRefs`), more than 10 refs, or an `outcomeEvents` type or value that is not one. A `create`
or `merge` ZIP import runs the same checks before it writes anything, snippets
and connections included, and is refused with the same 400. An `upgrade` import
or a sync that adopts the source agent's settings runs every check the agent
update applies to them (these, plus HITL, ratings, continuation, Dream and
presentation) before its first write, and is refused with the same 400 (a
signing flag the target cannot honour is turned off with a warning instead):
nothing is written, and a batch sync reports it on that agent's row. No
`healthConfig` that a save accepted is refused either way. An agent
stored without them — written by hand, say — is read leniently: an invalid
entry is ignored.

## Agent Presentation (`appearance`, `conversationControls`)

Two optional blocks on the **agent** configuration decide how chat windows show
it. Both are served — together with the name, the review notice and the rating
controls — by `GET /agents/{agentId}/profile`, which answers anyone who may
*use* the agent, so a chat client reads them before the first message. They
follow the deployed version, like the rest of the profile.

```json
"appearance": {
  "displayName": "Ava",
  "avatar": "https://cdn.example.com/ava.png",
  "accentColor": "#4f46e5",
  "starters": ["Track my order", "Talk to a human"]
},
"conversationControls": {
  "undo": true,
  "redo": true,
  "attachments": false,
  "rating": true,
  "quickReplies": true,
  "streaming": true,
  "rawHtml": false
}
```

| Field | Default | Meaning |
| --- | --- | --- |
| `appearance.displayName` | the agent's name | Name the chat shows; ≤ 80 characters, not blank, no control characters |
| `appearance.avatar` | none | An `https` URL (no credentials in it), or a `data:image/png`, `jpeg`, `gif` or `webp` base64 URI of ≤ 64 KB. SVG and plain `http` are refused. The viewer's browser loads it, never EDDI, so the Chat UI's `img-sources` policy applies ([chat-ui-embedding.md](chat-ui-embedding.md#3-images-in-agent-output)) |
| `appearance.accentColor` | the theme's | `#rgb` or `#rrggbb` |
| `appearance.starters` | `[]` | ≤ 6 one-click starters of ≤ 200 characters, sent as the user's message exactly as written |
| `conversationControls.undo` · `redo` · `attachments` · `quickReplies` · `streaming` | shown | `false` hides the control; absent keeps it |
| `conversationControls.rating` | shown | `false` hides the rating controls `ratingConfig` enables; it cannot switch ratings on |
| `conversationControls.rawHtml` | **`false`** | The configured default, as the profile reports it: `true` asks clients to render HTML in the agent's replies (through their sanitizer), absent or `false` to show it as text. **The Chat UI widget does not apply it yet** and still renders HTML for every agent; see the upgrade note |

The profile returns `conversationControls` with every default applied
(booleans, never absent), and `appearance` as stored or `null`. These are
presentation switches: hiding undo does not disable the undo endpoint. A save
with an invalid value answers 400 naming the field — on every write path,
including ZIP import and agent sync, which carry both blocks unchanged.

> **Upgrade note — `rawHtml` defaults to off.** From 6.7.0 the profile reports
> `rawHtml: false` for every agent that does not set it. That is the configured
> default, not yet what the widget does: the Chat UI keeps rendering HTML in
> every agent's replies until the release whose widget reads
> `conversationControls`, so leaving `rawHtml` off changes nothing visible today.
> An agent whose replies are meant to contain HTML should get
> `"conversationControls": { "rawHtml": true }` now, so it keeps rendering once
> the widget follows the setting; see
> [chat-ui-embedding.md](chat-ui-embedding.md#upgrading-html-in-replies-is-off-by-default).

## Conversation Titles (`titleGeneration`)

Every conversation gets a title, shown in the owner's conversation list
(`GET /conversationstore/conversations` returns `title`, `titleSource` and
`pinned` on each descriptor). By default it is the **first user message that was
not secret**, whitespace collapsed and cut at a word to
`eddi.conversations.title-max-length` characters (default 80). A turn is never
used when the client flagged its input `secretInput` (a secret `inputField` does
that), when a `scope: "secret"` property vaulted the input, when the input
carries a secret context value, or when an input guardrail withheld it; the next
usable message titles the conversation instead, and with none it stays untitled.

The owner renames or pins a conversation with
`PATCH /conversationstore/conversations/{conversationId}` and a body
`{"title": "…", "pinned": true}` (either field). Owner or `eddi-admin` only; a
title is ≤ 200 characters. **A title the owner set is never replaced** by a
generated one.

`titleGeneration` on the agent opts into a model-written title instead:

```json
"titleGeneration": {
  "enabled": true,
  "llmProvider": "openai",
  "llmModel": "gpt-4o-mini",
  "parameters": { "apiKey": "${vault:openai-key}" },
  "inputPricePer1M": 0.15,
  "outputPricePer1M": 0.60,
  "maxLength": 60
}
```

| Field | Default | Meaning |
| --- | --- | --- |
| `enabled` | `false` | Ask a model for the title after the first exchange |
| `llmProvider`, `llmModel` | — | Required when enabled; a small model is plenty |
| `parameters` | `{}` | Credentials and endpoint. A background call has no task to inherit them from (as for Dream), so set them here — as vault references |
| `inputPricePer1M`, `outputPricePer1M` | catalog price | Prices for the cost charge; absent takes the Model Prices catalog's |
| `maxLength` | `60` | 10–200 characters; a longer answer is cut |
| `instructions` | standard wording | Replaces the instruction to the model, ≤ 2000 characters |

The call runs once per conversation, in the background — it never delays the
turn. It sees the first exchange as stored, secret input already replaced by its
placeholder. It is refused when the tenant's cost budget is spent or the model is
unpriced under a strict pricing policy, and its priced spend is charged to the
tenant budget and reported to spend sinks as `CONVERSATION_TITLE`. If it fails,
the default title stays. Outcomes are counted on `eddi.conversation.titles`.

Titles are conversation content: GDPR export carries each conversation's
`title` and `pinned`, and erasure removes them with the conversation's
descriptor ([gdpr-compliance.md](gdpr-compliance.md)).

## ZIP Structure for Agent Import

Agent ZIP files are imported via `RestImportService`. **All IDs in URIs and filenames must be valid hex identifiers** (24-char hex strings like MongoDB ObjectIds, or UUIDs). The import service extracts each ID with `RestUtilities.extractResourceId()`, which returns no ID unless the id is at least 18 characters long and is either all hex (an ObjectId-style id) or a canonical 8-4-4-4-12 UUID — dashes are accepted nowhere else — and the import then fails further down. Semantic names like `my-agent-wf1` will be rejected.

The file naming convention is `{id}.{type}.json` where `{id}` matches the last path segment of the resource URI:

```
{agentId}.agent.json              → Agent configuration
{agentId}.descriptor.json         → Agent descriptor (name, description, version)
{workflowId}/
  1/
    {workflowId}.workflow.json    → Workflow definition
    {workflowId}.descriptor.json
    {behaviorId}.behavior.json    → Behavior rules (file ext stays "behavior", URI uses "rules")
    {behaviorId}.descriptor.json
    {propertyId}.property.json    → Property setter
    {propertyId}.descriptor.json
    {httpcallsId}.httpcalls.json  → HTTP API calls (file ext stays "httpcalls", URI uses "apicalls")
    {httpcallsId}.descriptor.json
    {outputId}.output.json        → Output messages + quick replies
    {outputId}.descriptor.json
    {llmId}.langchain.json        → LLM configuration (file ext stays "langchain", URI uses "llm")
    {llmId}.descriptor.json
    {dictionaryId}.regulardictionary.json → Regular dictionary (URI uses "dictionary")
    {dictionaryId}.descriptor.json
    {parserId}.parser.json        → Parser document a parser step's config.uri names (optional: an archive without it imports with the reference left as written)
    {parserId}.descriptor.json
    {mcpId}.mcpcalls.json         → MCP tool calls
    {mcpId}.descriptor.json
    {ragId}.rag.json              → RAG retrieval configuration
    {ragId}.descriptor.json
snippets/
  {snippetId}.snippet.json        → Prompt snippets (root, agent, or version level)
schedules/
  {scheduleId}.schedule.json      → Agent schedules
connections/
  {connectionId}.connection.json  → Connections the configs reference as ${connection:name} (references only — never resolved secrets, never grants; skipped on import when the name already exists)
```

> The authoritative list of file extensions is `AbstractBackupService`'s `*_EXT` constants —
> fourteen of them. Check against that file rather than against this block if the two ever disagree.

> **Important**: File extensions use legacy names (`behavior`, `httpcalls`, `langchain`) while URIs use v6 names (`rules`, `apicalls`, `llm`). The import service maps between them via `AbstractBackupService` constants.

> **`documents` in a `langchain.json` task**: only the keys [langchain.md → Documents](langchain.md#documents-documents) lists as available are accepted — today `sharing.delegation`, `sharing.maxFilesPerShare`, `sharing.maxSharesPerTurn` and `sharing.maxDepth`, which let `converse_with_agent` hand files on. Any other key in the block fails the import with "not available in this version".

> **Pipeline step**: If your output texts or quick replies contain `{properties.x}` placeholders, you **must** include `eddi://ai.labs.templating` after every step that produces that output. Without it, Qute expressions in output are not resolved. Prompts, HTTP call bodies and property values need no such step: `LlmTask`, `ApiCallsTask` and `PropertySetterTask` render their own.

### URI format (v6 canonical)

Always use v6 canonical URIs in new configs:

| Resource | URI Pattern |
| --- | --- |
| Agent | `eddi://ai.labs.agent/agentstore/agents/{id}?version=1` |
| Workflow | `eddi://ai.labs.workflow/workflowstore/workflows/{id}?version=1` |
| Rules | `eddi://ai.labs.rules/rulestore/rulesets/{id}?version=1` |
| ApiCalls | `eddi://ai.labs.apicalls/apicallstore/apicalls/{id}?version=1` |
| Property | `eddi://ai.labs.property/propertysetterstore/propertysetters/{id}?version=1` |
| Output | `eddi://ai.labs.output/outputstore/outputsets/{id}?version=1` |
| LLM | `eddi://ai.labs.llm/llmstore/llms/{id}?version=1` |
| MCP calls | `eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/{id}?version=1` |
| RAG | `eddi://ai.labs.rag/ragstore/rags/{id}?version=1` |
| Parser | `eddi://ai.labs.parser/parserstore/parsers/{id}?version=1` |
| Dictionary | `eddi://ai.labs.dictionary/dictionarystore/dictionaries/{id}?version=1` |

> Legacy URIs (e.g. `ai.labs.bot/botstore/bots/`) are auto-normalized by `AbstractBackupService.normalizeLegacyUris()` during import, but new configs should always use v6 format.

### Workflow step types

| Step `type` | Config URI prefix | Required? |
| --- | --- | --- |
| `eddi://ai.labs.parser` | `eddi://ai.labs.parser/...` — optional; when set, names the parser document, whose config and extensions are merged with the step's own (the step's `config` keys win, its extensions are appended) | Yes — always first |
| `eddi://ai.labs.behavior` | `eddi://ai.labs.rules/...` | Yes — the orchestrator |
| `eddi://ai.labs.property` | `eddi://ai.labs.property/...` | Optional — slot-filling |
| `eddi://ai.labs.httpcalls` | `eddi://ai.labs.apicalls/...` | Optional — API calls |
| `eddi://ai.labs.output` | `eddi://ai.labs.output/...` | Usually yes — user messages |
| `eddi://ai.labs.llm` | `eddi://ai.labs.llm/...` | Optional — LLM interaction |
| `eddi://ai.labs.mcpcalls` | `eddi://ai.labs.mcpcalls/...` | Optional — MCP tool calls |
| `eddi://ai.labs.rag` | `eddi://ai.labs.rag/...` | Optional — binds a knowledge base; retrieval itself runs inside the LLM task |
| `eddi://ai.labs.templating`| — (no config URI) | Yes when output texts or quick replies contain `{…}` placeholders — place it after every step that produces output |

`eddi://ai.labs.rules` and `eddi://ai.labs.apicalls` are also registered as step types (aliases of `behavior` and `httpcalls`). Existing configs use the names in the table; write those.

## Reference Implementation

`docs/agent-configs/rule-based-reference/` is a complete, working, rule-based agent config — a conversational wizard that provisions another agent over EDDI's own REST API. It is a **reference and test fixture only**: nothing ships or deploys it, and agents are created in practice through the Manager's Platform Operator, its agent wizard, or the setup API. Use it as the canonical reference for:

- Behavior rule patterns with `actionmatcher` + `inputmatcher`
- Property setter capturing free-text input via `{memory.current.input}` (it uses `scope: "conversation"` throughout and delegates secret vaulting to the receiving `create_agent` HTTP call — the wizard pattern from [Property Setter Patterns](#property-setter-patterns), deliberately **not** `scope: "secret"`)
- HTTP call template syntax. Do not copy its request-body pattern: it splices free-text input such as the system prompt into JSON string literals, which a value like `hi","deploy":true` can break out of. In your own configs serialise values with `{json:serialize(properties.x)}` (see [HTTP Calls](httpcalls.md)). The fixture also uses the legacy key `retryHttpCallInstruction` (a `@JsonAlias`; write `retryApiCallInstruction`) and sets `expressionsAsActions: true` in its behavior config, which is a simplification: keep it off when an action triggers something that matters
- Output with quick replies
- Provider-aware branching (local vs. cloud LLM providers). Its provider chooser is a worked example, not a provider catalogue — [LLM Integration](langchain.md) is the source of truth for what EDDI supports, so don't "complete" the fixture to match it.

`docs/agent-configs/google-workspace-tools/` is the LLM-agent counterpart: a `PER_USER` OAuth connection under `connections/` and two httpcalls configurations used as LLM tools, each with an `argumentSchema`. It is the worked example for `${connection:…}` headers and for building a value Gmail wants base64url-encoded with `{encoder:base64Url(...)}` — see [Google Workspace](google-workspace.md). `docs/agent-configs/onedrive-tools/` is the same shape against Microsoft Graph, with a path-templated OData search call — see [OneDrive tools](onedrive-tools.md).

**For contributors:** two unit tests sweep `docs/agent-configs`, so breaking this config fails the plain unit run — but mind what they actually check. `StrictBoundaryShippedConfigsTest` parses only files whose suffix is in its `BY_SUFFIX` map (descriptors, patches and unmapped names are counted as *skipped*, not passed), and `RuleSetStoreShippedRulesetsTest` validates only documents containing `behaviorGroups`. Neither opens a ZIP. So a green sweep means "the config documents this fixture supplies still parse and still save", not "every file here is valid".
