## 🐛 fix(llm): maxToolsInContext is a real ceiling, and a forced tool call no longer fails Gemini on large surfaces (2026-12-01)

**Repo:** EDDI (`fix/lazy-tool-ceiling-gemini-states`)

### What was wrong

A customer agent with about 80 OpenAPI-generated HTTP tools under `toolLoadingStrategy: LAZY`
(`maxToolsInContext: 20`, `lazyRetention: conversation`) and `answerMode: "tool"` with
`answerToolChoice: "required"` failed some turns on Gemini with a 400: *"The specified schema produces a
constraint that has too many states for serving"*. Two causes:

1. **`maxToolsInContext` capped each `discover_tools` call and the carry-over from earlier turns, but not
   the turn.** Repeated discoveries in one turn added up; the failing turns had 60 and 73 tools loaded.
   The first requests of the turn succeeded and the 400 came once the surface had grown. The cascade
   fallback model then failed identically.
2. **A forced tool call maps to Gemini function-calling mode `ANY`**, in which Gemini compiles every
   declared function into one constrained-decoding grammar. Its limit follows the literal text of function
   names, property names and enum values (measured: passes up to about 6,350 characters, fails from about
   7,240). Descriptions and schema keywords do not matter; the same 80 tools pass with `auto`.

### What changed

- **`LazyToolCeiling`** (new): the lazily loaded tools of a request never exceed `maxToolsInContext`.
  A discovery that would exceed it unloads the least recently activated tools, never the ones it returned,
  `discover_tools`, the reply tool or tools that are not lazily managed, and its result starts with a note
  naming them (`note`, `unloaded`). The ceiling is also applied to the surface a run starts from (carry-over,
  HITL resume, cascade step). Metric `eddi.llm.lazy_tools.unloaded`.
- **Recency**: a re-discovered tool becomes the most recent; `LazyToolCatalog.reactivate` restores tools in
  their recorded order (it used catalog order), and trims any record over the ceiling to its most recent.
  `ToolLoopResumer.restoreActiveSpecs` likewise restores a paused batch in its recorded order, and a run
  trimmed at its start records the trimmed set at once.
- **`ToolRepeatGuard`**: `discover_tools` is exempt from `maxIdenticalCalls`, since an identical discovery
  is how the model reloads unloaded tools.
- **`ToolGrammarEstimator`** counts a definition once per `$ref` that uses it, and reads a raw schema by
  keyword, so a property named `properties` or `enum` is not mistaken for one. Each definition is sized once
  per tool and reused for every use (a self-referencing one counts once), so a deep reference fan-out is
  linear work, and the guard stops summing once the total is over the budget.
- **`LazyToolCatalog.reactivate`**: a carried record trimmed to the ceiling is stored trimmed, and a tool
  already active from a frozen snapshot takes its position from the newer record, so a resume does not
  unload a tool rediscovered after the pause.
- **`ToolLoopRunner`**: activation moved ahead of redaction and truncation, so the note is part of what the
  model is sent. Both `discover_tools` descriptions now say how many tools stay loaded and how to reload.
- **`ToolGrammarEstimator`** (new): the sum of function-name, property-name (nested) and enum-value
  characters of a tool surface.
- **`GeminiToolChoiceGuard`** (new), used by the tool loop and the final-answer re-ask:
  - proactive: on `gemini`, `REQUIRED` is sent only while the request's surface is under the new task field
    **`toolChoiceGrammarBudget`** (default 5000, a heuristic margin below the smallest surface measured to fail;
    `0` or negative disables this proactive step only), else `auto`. Counted once per run;
  - reactive: a forced Gemini request refused with the "too many states" 400 is sent once more with `auto`
    inside the model call, before the retry/cascade machinery, so tools are not re-run by a cascade fallback.
    The rest of the run stays on `auto`, including a resend by the outer retry after a 429 or 5xx, so the
    refused forced request goes out at most once per run.
  - metrics `eddi.llm.answer_tool{outcome="choice_downgraded"|"choice_downgrade_retry"}`.
- Docs: [`docs/langchain.md`](../langchain.md) (lazy tool loading and the reply-tool section), [`docs/metrics.md`](../metrics.md) and the full metrics dashboard (panel 325) for the new meters.

### Behaviour change

Existing LAZY configs now have their `maxToolsInContext` enforced per request: an agent that used to
accumulate more tools over several discoveries in a turn now holds at most that many, and the model is
told which ones were unloaded. A single discovery result listing more than the ceiling now activates
only the first `maxToolsInContext` of them (`ToolLoopRunnerToolPolicyTest` expects 20 of 30, not 30).
No config change is needed.

On Gemini with a forced reply tool, a surface over 5,000 grammar characters is now sent with `auto`, so the
model may answer in plain text, which goes through `onInvalidJson` as with `answerToolChoice: "auto"`.
This applies to **EAGER** configs as well: an EAGER Gemini agent whose tool surface sat between the new
budget and Gemini's real limit used to get `REQUIRED` and now gets `auto`. Set `toolChoiceGrammarBudget` to
`-1` to disable proactive downgrading (the refusal fallback still applies).

### Design decisions

- The ceiling counts lazily managed tools only; the reply tool and eagerly loaded sources are always sent
  and stay outside it.
- The proactive budget is a default, not a switch; the reactive retry is narrow (Gemini provider, a 400
  whose message says "too many states", a request that actually carried `REQUIRED`), once per run.
- `gemini-vertex` never receives a per-request forced mode, so it is unaffected.

### Open

- The final-answer re-ask still sends the task's whole tool list (a LAZY catalog included); the guard
  makes it safe on Gemini, but narrowing it to the reply tool would be cheaper.
- The Manager's Operator system prompt does not mention the new field (changing it bumps the operator
  revision).
