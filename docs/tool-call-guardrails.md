# Tool-Call Guardrails

`toolCallGuardrails` screens the **arguments** of the tool calls a model asks for — the body of a GitHub comment it is about to post, the text of an e-mail, the brief of a handoff — before anyone approves the call and before it runs. It uses the same guardrail types, actions and outcomes as the [input and output guardrails](guardrails.md), with two extra fields that say which calls and which parts of their arguments an entry applies to.

Available since EDDI 6.7. Absent or empty, nothing runs: the tool loop is exactly what it was without the field.

## Configuration

`toolCallGuardrails` is a list on an LLM task (`langchain.json`, next to `toolApprovals`). Each entry is a guardrail — `type`, `action`, `maxRetries`, `blockMessage`, `parameters` — plus:

| Field | Required | Meaning |
| --- | --- | --- |
| `tools` | yes | The calls the entry applies to, in the [tool-approval pattern language](hitl.md#pattern-language): `mcp:add_issue_comment`, `http.post:/issues/*`, `builtin:*`, a bare tool name. The same matcher as `toolApprovals`, so a pattern means the same thing in both places. While EDDI versions are mixed (rolling upgrade or rollback), do not rely on `mcp.readonly:` here: a version without that selector never applies the entry, so the arguments go unscreened there. Name the tools as `mcp:<tool>`. |
| `fields` | no | JSON pointers (RFC 6901) into the arguments: `/body`, `/items/0/text`. A segment that is exactly `*` means every element of an array or member of an object (`/items/*/text`). `""` is the whole arguments document as JSON — for `expression` and `json-object`. **Absent: every string in the arguments**, with the JSON inside them [decoded](#json-inside-a-string) for the pattern types. |

**A pointer that matches nothing screens nothing.** A pointer the arguments do not contain selects no field, so the entry has nothing to run on for that call: it does not run, and `failMode` does not apply (it only covers a check that ran and could not decide). A pointer that does not fit a tool's argument shape therefore leaves that call unscreened by the entry (except where a pattern type's pointer meets a text it cannot go into, see below). Check each pointer against the tool's argument schema, and for a tool whose shape you are unsure of, leave `fields` out so every string is screened.

**A pointer follows an argument sent as a JSON string.** A tool whose argument schema declares an object or array accepts that argument JSON-encoded as a string, and sends it decoded; a tool whose schema holds a free-form object is even offered such a parameter as a string. A pointer that reaches that string and goes on (`/requestBody/comment` when `requestBody` arrived as `"{\"comment\": ...}"`) continues into the decoded object, so the field is screened like any other, and a redaction is encoded back into the string. A pointer that ends at the string screens the string itself, and for the pattern types what it decodes to. When the string is not exactly one JSON document, a pointer cannot go into it. Text that starts like an object or array (malformed, a repeated member name, text after it, but also prose such as `[1] see ...`) is then "could not decide" for every type. Any other text (plain text, a document with something in front of it) the pattern types screen as a whole, so an entry shared by several tools also applies to a tool whose argument is plain text; the other types would misjudge it and do not screen it.

### JSON inside a string

Many tools take a whole JSON document as one string: every OpenAPI-generated API tool (`requestBody`), a typed tool's object or array, many MCP tools. Whoever receives the document decodes it, so a word written with a JSON escape (`\u0061cme`) arrives as plain text. The pattern types — `regex-filter`, `pii-redaction`, `prompt-injection` — therefore screen such a string in both forms:

- **What it decodes to**: every string value in the document, and every member name, each as a text of its own. JSON inside that JSON is decoded too, three levels in all.
- **The string as it is written**, and again with its unicode escapes written out, so a pattern for the JSON text itself (`"amount":\s*9999`), or for a number in it, works however the model spells the word. White space stays as it is, and quotes, backslashes and line breaks are in their short form (`\"`, `\\`, `\n`). Prefer a pointer where you can: `/requestBody/amount` finds the value however the document is spaced, while `{"amount" : 9999}` does not match that pattern.

This holds without `fields`, and for a pointer that ends at the string, at an object or array around it, or at `""`. A call is screened the same way before the approval and after it.

- **`redact` rewrites the value inside the document** and encodes the document again, so the call still sends valid JSON. The approver sees the rewritten document, and that is what runs.
- **A member name is never renamed.** A `redact` finding on a name, or one whose rewrite would leave broken JSON (an unquoted number), blocks the call (`rewrite_not_applicable`). In the transcript of the refused call the whole argument it was found in is replaced. Screening stops at the first finding that refuses a call, so the same text elsewhere in the arguments stays, and a `prompt-injection` finding offers no rewrite, so its text stays too.
- **Names in object arguments are screened too** when `fields` is absent. Of the top-level names, only those the tool's specification does not declare: a parameter called `email` is the tool's own word, an argument the model made up is not. `fields: [""]` sees all of them.
- **Text that is not exactly one JSON document** may still be read as one by a receiver whose parser takes what EDDI's refuses: `NaN`, comments, single quotes, a trailing comma, a code fence, two documents. So EDDI screens it as text, then every string a JSON parser finds in it, and then the whole text with every JSON escape in it decoded (`\u0061` and `\" \\ \/ \b \f \n \r \t`), wherever it stands and up to three times over. Text that still hides letters after that is "could not decide". A finding only these readings show cannot be rewritten, so `redact` refuses the call. A backslash that starts no JSON escape (`C:\Users`, `\d+`) is left alone; `C:\new` is read a second time with a line break in it, so a pattern can match `ew` there.
- **Numbers, `true` and `false` are not strings**, in an object argument as little as before: name the field (`/amount`) or use `""` to screen them.

The other types read the argument as a whole and get the string as it is; a `judge` or `classifier` sees the escapes, and whether it understands them depends on its model. A custom guardrail type gets the decoded texts when it overrides `screensDecodedText()`.

**What a pattern cannot see.** It matches what EDDI sends, with its JSON escapes decoded. None of these match:

- any other encoding the remote side undoes: base64, percent-encoding, HTML entities, the `\x61` and `\u{61}` of JavaScript or YAML;
- look-alikes: zero-width characters inside a word, full-width letters, letters of another alphabet;
- a value split over two fields, a number spelled another way (`9.999e3`), a paraphrase;
- for a pointer, a member name in another case (`Comment` for `/requestBody/comment`), which some receivers accept: leave `fields` out for those;
- without `fields`, or in text with something in front of the document: a value in a document EDDI cannot parse, for a pattern anchored with `^` or `$`;
- a punctuation mark or slash escaped more than three times over (`etc`, eight backslashes, `/passwd`).

Entries run in the order written. For each call, every entry whose `tools` match it screens each of its `fields`; a redaction by one entry is what the next entry sees.

### Example: a DevRel desk that answers GitHub issues

```json
"toolApprovals": { "requireApproval": ["mcp:add_issue_comment"] },
"toolCallGuardrails": [
  { "tools": ["mcp:add_issue_comment", "mcp:create_issue"], "fields": ["/body"],
    "type": "regex-filter", "action": "block",
    "blockMessage": "The reply names a customer, pilot or prospect. Rewrite it without naming any organisation.",
    "parameters": { "patterns": "\\b(acme|globex|initech)\\b\n\\bpilot (customer|partner)s?\\b" } },
  { "tools": ["mcp:add_issue_comment", "mcp:create_issue"], "fields": ["/body"],
    "type": "pii-redaction", "action": "redact",
    "parameters": { "patterns": "email,phone", "failMode": "closed" } },
  { "tools": ["mcp:add_issue_comment"], "fields": ["/body"],
    "type": "judge", "action": "reprompt", "maxRetries": 1,
    "parameters": {
      "provider": "openai", "modelName": "gpt-6-luna", "apiKey": "${vault:openai-key}",
      "promptTemplate": "Approved product claims:\n1. ...\n2. ...\n\nA public GitHub comment about to be posted:\n{output}\n\nCheck the comment only against the approved claims.",
      "issues": "{\"UNAPPROVED_CLAIM\": \"Remove every product claim that is not in the approved list.\", \"NAMES_CUSTOMER\": \"Do not name any customer, pilot or prospect.\"}",
      "timeoutMs": "8000", "failMode": "closed" } },
  { "tools": ["mcp:add_issue_comment"], "fields": ["/body"],
    "type": "disclosure", "action": "redact",
    "parameters": { "text": "— AI-assisted reply", "position": "append" } }
]
```

What it does, for a comment the model wants to post:

1. A named prospect is **blocked** deterministically; the model is told why and the call never reaches the approver.
2. E-mail addresses and phone numbers are **redacted** in place; the approver sees the redacted comment.
3. The judge checks the comment against the approved claims. An unapproved claim is sent back to the model once, with the author's fix text (`reprompt`); a second offence blocks the call.
4. The disclosure label is appended — once, however often the comment is screened.
5. Only then does the call reach the human approval gate.

MCP tools are registered under the server's own tool name, without a server prefix — GitHub's official MCP server calls its comment tool `add_issue_comment`, so the pattern is `mcp:add_issue_comment`. A cross-team handoff is a tool call too: once the team handoff tool (`team:handoff_to_team`) is available, an entry with `"tools": ["team:handoff_to_team"]` and `"fields": ["/brief"]` keeps untrusted issue text — an injection attempt, a customer's e-mail address — from crossing teams in a brief.

**Be honest about what is deterministic.** "Never name a prospect" is a denylist, and a `regex-filter` enforces it. "Make no claim outside the approved list" is an allowlist of meaning, which no pattern can check: only a model can, and a model can be talked into the wrong answer — including by text the reply quotes from an issue. The judge narrows its answer to the issue codes you declare, but it can still be persuaded to report none. Put the hard guarantees on the deterministic types and on the human approval gate; treat the judge as defence in depth.

## Types and actions

Every built-in type runs on tool-call arguments: `regex-filter`, `pii-redaction`, `max-length`, `prompt-injection` (catches an injection payload echoed into a post), `judge`, `classifier`, `expression`, `json-object`, `near-copy`, and `disclosure`. In the judge's and the classifier's `promptTemplate`, `{output}` is the screened field and `{input}` the user's last message; put the tool's name in the prompt text yourself. Without a `promptTemplate` the classifier receives the same pair as a conversation — the user's last message, then the screened field as the assistant's turn — exactly as in the output phase.

| Action | On the live path |
| --- | --- |
| `block` (default) | The call does not run. The model gets a `NOT_EXECUTED` result with the block message. |
| `redact` | The field is rewritten in place with the guardrail's rewrite (a type without one substitutes the block message). A rewrite that cannot be applied — its target is a number, an object or a member name — blocks the call instead. |
| `reprompt` | The call does not run. The model gets a `NOT_EXECUTED` result carrying your fix text (`repromptMessage`, else the judge's issue fix texts) and `retryAllowed: true`. At most `maxRetries` (default 2, at most 5) per entry per turn — a HITL pause does not reset the count — then the call is blocked. `onExhausted: deliver-best` is refused: there is no best call to deliver. |
| `require_approval` | The call waits for a human, whatever `toolApprovals` says about the tool. See [below](#require_approval). |
| `warn` | Recorded only. |

A guardrail that cannot decide — its model is unreachable, its spend is refused — follows `failMode` as everywhere else: by default `block` and `reprompt` fail **closed** (the call is refused), so does `require_approval` (a human decides), `redact` and `warn` fail open. For `redact` on a tool that publishes, set `"failMode": "closed"`: an unreachable PII check should not let an e-mail address into a public comment.

**Arguments nobody can read are refused.** Arguments that are not JSON, that are past a [limit](#limits-and-cost), too deeply nested, or not readable where a pointer leads are "could not decide" as well, and so is text on which the patterns run out of time (`pattern_timeout`, 250 ms per text). But `failMode` does not apply: the model wrote that text, and the tool may still run what EDDI could not check. `block`, `redact` and `reprompt` refuse the call, `require_approval` asks a person, `warn` records it. The model can send the call again, well formed or in smaller parts. An overloaded server can, rarely, run out of time on a harmless text and refuse its call.

`failMode` still decides when the check itself fails: a model or a spend, an argument an `expression` cannot read (`expression_unparseable`), a text too large for `near-copy`, an exception in a custom type.

### `require_approval`

`toolApprovals` decides by the tool's **name**. `require_approval` decides by the **arguments**: a refund tool can run on its own up to an amount and wait for a person above it.

```json
"toolApprovals": { "requireApproval": ["mcp:delete_*"] },
"toolCallGuardrails": [
  { "tools": ["mcp:create_refund"], "fields": [""],
    "type": "expression", "action": "require_approval",
    "blockMessage": "Refunds above 100 need a person.",
    "parameters": { "expr": "amount <= 100", "issue": "REFUND_TOO_HIGH", "fix": "Refund at most 100." } }
]
```

- The approver reads `blockMessage` as the reason (its first 500 characters); without one, a sentence that names the guardrail and the field. Neither quotes the arguments.
- It is a [mandatory approval](hitl.md#mandatory-approvals): an `exempt` pattern does not release the call, a timeout never approves it, and the approver can approve or reject it but **not edit its arguments** (`400`).
- **It needs an active approval gate**: at least one `requireApproval` pattern on the agent or the task, for any tool. Without one there is nobody to ask, and the call is refused (`NOT_EXECUTED`). The same happens in a group member's turn, which cannot pause.
- An entry later in the list still runs. If it blocks the call, nobody is asked.
- After the approval the entry is recorded only, because the human it asks for has decided. That holds too when a person approves a call another pattern paused and edits its arguments into ones the entry would flag. The other actions still refuse, as described [below](#where-it-runs).
- With `"failMode": "open"`, a check that fails lets the call run without asking; unreadable arguments still wait for a person.

On input and output guardrails there is no call to pause: `require_approval` behaves as `block` there, with a warning in the log.

### `disclosure`

Adds a fixed label to a text that does not carry it yet. Parameters: `text` (required, at most 500 characters), `position` (`append`, the default, or `prepend`), `separator` (default a blank line). It only works with `redact`, which is enforced when the configuration is saved. A text that already ends (or, for `prepend`, starts) with the label, ignoring surrounding whitespace, is left alone, so the label is added once however often the text is screened — through a reprompt, a resume, a cascade step. It runs on output too, to label a chat answer.

## Where it runs

```
model response
 └ call caps (maxToolCallsPerIteration, maxToolCallsPerTurn)
 └ toolCallGuardrails over the admitted calls
      block / reprompt → NOT_EXECUTED result; the call leaves the batch
      redact / disclosure → the arguments are rewritten in the model's own message
      require_approval → the call goes to the gate marked as needing a human
 └ tool-approval gate → quota pre-check → credential-reference refusal
 └ pause (the approval card shows the redacted arguments)  or  execute

approved call, on resume
 └ request pinning, self-conversation and self-ungating checks
 └ toolCallGuardrails again, block-only           (before the journal claim)
 └ journal claim → execute
```

**Before the gate**, because [a call that is certain to be refused is never put in front of a human](hitl.md#request-pinning--approval-binds-to-a-request-not-a-tool-name). A redaction rewrites the call in the model's own message, so the transcript, the trace, the pending approval, the exchange a cascade hands on and the tool all see the same request — and a blocked call whose guardrail found something to rewrite keeps the rewritten arguments in the transcript, so what was found does not stay in conversation memory.

**After approval, block-only.** Every approval surface — the REST resume endpoint, Slack, the MCP `resume_conversation` tool — executes through one path, and there an approved call is screened again before it is claimed and run:

- Nothing is rewritten after approval. Approval binds to the request that runs; rewriting an approved text would send something nobody approved. So any `block`, `reprompt` or `redact` finding, and any check that cannot decide and fails closed, **refuses** the call with `NOT_EXECUTED`; a `warn` or `require_approval` finding is recorded.
- A call the approver **edited** is new text and gets every entry. A call approved as it was already passed the live screen, so it is re-checked only with the cheap, deterministic types — a judge or classifier would add cost and could flip at random.
- A `disclosure` entry on an edited call passes when the label was kept and refuses the call when the edit dropped it (reason `disclosure_added`, read "label missing").
- The refusal comes before the journal claim, so it consumes nothing and the call can be approved again. A call the journal already ran (a replay) or lost mid-tool is never executed again, so it is not screened.

Streaming needs nothing: tool-call arguments are never streamed to a client. Cascade steps, group-member turns and agent test runs all use the same tool loop.

## What a refused call returns

```json
{"status":"NOT_EXECUTED","reason":"tool_call_guardrail","guardrail":"judge","field":"/body",
 "issues":["UNAPPROVED_CLAIM"],"message":"Remove every product claim that is not in the approved list.","retryAllowed":true}
```

When the call was refused because of the shape of its arguments, `code` says what to change: `arguments_unparseable`, `arguments_too_large`, `pattern_timeout`, or `rewrite_not_applicable` (a redaction that could not be made in place).

Only configuration and EDDI vocabulary: your block message or fix text, the issue codes you declared, the configured field pointer (`*` when the entry screens every string). Reasons and issue codes are filtered to a short token shape (lower-case letters, digits and `_:,.-`, at most 120 characters), which keeps free text and long excerpts out. That is a shape check, not a vocabulary: a custom guardrail that returned the screened value itself as its reason, in token shape, would be recorded. The built-in types never do. **The built-in types never echo the screened arguments** — not to the model, the audit ledger, the event stream or the log — and a custom guardrail type is responsible for the same.

## Limits and cost

- At most 256 fields and 256 KiB of text are screened per call and entry, for the pattern types 10,000 fields and 1 MiB; past that the call is "could not decide" and `failMode` does not apply.
- Of the [JSON inside strings](#json-inside-a-string), at most three levels, 10,000 texts (a repeated member name counts once), 4,194,304 characters. The pattern types get five seconds per call and entry. Past that the call is "could not decide" as well (`arguments_too_large`), and `failMode` does not apply.
- At most 20 model-backed checks (judge, classifier) per tool-loop run; past that, "could not decide" (`tool_guardrail_model_cap`). `expression` and the other deterministic types make no model call and do not count. After a human approves, the limit applies to each approved call that was amended (only an amended call gets the model-backed types again), so a batch with two edited calls can make up to 40 checks in total.
- A model-backed check is one model call per call, entry and field — and without `fields`, per string in the arguments, which a deploy-time warning points out. Name the field.
- Every model-backed check is admitted against the conversation's cost ceiling and the tenant budget first, with the run's unrecorded spend counted; a refusal is "could not decide". Its cost is charged to the conversation as a priced tool call (`toolCallGuardrail`), so it is part of the run's tool cost, the cost ceiling between rounds, `maxBudgetPerConversation` and the turn's audit cost. It is priced like the judge or classifier everywhere else, which means **you must set `inputPricePer1M` and `outputPricePer1M` in the entry's `parameters`**: without them its checks add nothing to the tracked cost or the ceilings (the deploy-time warning says so), and so does a deployment that has cost tracking turned off. The example above leaves them out for brevity; add them for a real agent.

## Validation

When the configuration is **saved** (HTTP 400): at most 32 entries; `type` present, at most 64 characters; `tools` non-empty, at most 32 valid patterns; at most 16 `fields`, each a valid pointer; `action` exactly one of `block`, `redact`, `reprompt`, `require_approval`, `warn` (a typo in a hard block is an error, not a silent block); `disclosure` only with `redact`; `maxRetries` 0–5; `onExhausted` absent or `block`; `blockMessage` at most 1,000 characters.

When the agent is **deployed**: each entry's parameters are checked by its type, and an unknown type, or one that does not run on tool-call arguments, refuses the deploy. (Input and output guardrails refuse an unknown type the same way, at save and at deploy.)

An agent cannot remove its own guardrails: an approved call that writes an LLM configuration carrying `toolCallGuardrails` is refused, exactly like one carrying `toolApprovals` ([self-ungating](hitl.md#request-pinning--approval-binds-to-a-request-not-a-tool-name)). Editing them is a human's job, in the Manager.

## Observability

Every finding is recorded like any other guardrail outcome, with phase `tool_call`:

- an audit record under `audit:guardrail:tool_call:<type>`, with `tool`, `field` and `stage` (`live` or `resume`) next to the usual `phase`, `type`, `action`, `reason`;
- a `guardrail_triggered` event on the conversation's event stream. For a `require_approval` finding it is sent once the gate has decided: `require_approval` when the call waits for a human, `block` when it is refused instead (a later entry blocks it, no active gate, a group member's turn, the pause limit);
- `eddi_guardrail_triggered_total{phase="tool_call"}`;
- a `tool_call_guardrail` step in the tool trace.

Findings of an entry with the same field label and reason are one record, event and step: one per pointer, and without `fields` (label `*`) one for the whole call. The record and the step carry `count`, the total, when several values were redacted.

Per screened call, `eddi_guardrail_toolcall_decisions_total{stage, outcome}` counts `allowed`, `rewritten`, `blocked`, `reprompted`, `approval_required` and `undecided` — `stage="live"` counts every screened call before the approval gate, gated or not, and `stage="resume"` counts approved calls as they are re-screened, edited or not (an unchanged one with the deterministic types only). So `live/blocked` also includes calls that would never have needed approval, and `resume/blocked` can include an approved call whose arguments were not changed. The labels do not tell those cases apart. No tool tag: tool names are unbounded.

## Copied text: `near-copy`

[`near-copy`](guardrails.md#the-near-copy-type-text-that-repeats-its-sources) stops a call that would store or post text copied from a page or retrieved document of the turn, for example a draft saved as an artifact. Name the fields that hold the prose:

```json
{ "tools": ["createArtifact", "proposeArtifactUpdate"], "fields": ["/content"], "type": "near-copy",
  "action": "require_approval", "parameters": { "excludeTools": "readArtifact" } }
```

Without `excludeTools` an agent that reads a draft with `readArtifact` and proposes a new version of it is flagged for repeating that draft.

`redact` fails the deploy. It finds copying, not paraphrase or translation.

## Tool results

`toolCallGuardrails` checks what goes **into** a tool. What comes **out** is governed by [`toolResultGuardrails`](mcp-client.md), on by default for every source: a provenance envelope that tells the model the result is data, not instructions, and redaction of directive-shaped text. Configurable checks on results (regex, PII) are a planned follow-up, in this shape: `toolResultGuardrails.rules: [{tools, type, action, parameters}]`, deterministic types only (`prompt-injection`, `regex-filter`, `pii-redaction`, `max-length`) and actions `redact`, `block`, `warn` — no judge or classifier on bulk third-party text, which would both cost a model call per result and make the judge itself an injection target.

## Compatibility

An EDDI older than 6.7 ignores the field and runs the tools unscreened. One without the `require_approval` action refuses to save a configuration that uses it. Agent-level and group-level `toolCallGuardrails` (inherited by every task, merged strictly like `toolApprovals`) do not exist yet; the list is per task.
