## LLM tasks can see their earlier tool calls: `toolContext` (2026-11-30)

**Repo:** EDDI · **Branch:** `feat/llm-tool-context`

**Problem.** Across turns the model saw only each turn's user input and reply text. The tool calls
of a turn (arguments, results, ids) were stored on the step (`langchain:trace:<type>:<taskId>`)
but never reached the model again, so agents lost the ids of records they had just created and
reported them as "not found". Planning item D6, history half.

**What changed.**

- **`LlmConfiguration.Task.toolContext`** (new `ToolContextConfig`, model package): opt-in by
  absence. Null is off and the block adds nothing (apart from the recall-advert fix below, which changes the prompt of a rolling-summary task not offered `conversationRecall` whether or not `toolContext` is set); a present object is on unless
  `enabled: false`, every field a default (`maxTurns` 6, `maxTokens` 1500, `exclude`
  `["discover_tools"]`, `argumentsOnly`, `pin` = the http mutations, `maxPinned` 20,
  `includeFailed`, and `result` caps and field globs). `ToolContextConfigValidator` refuses
  values below a minimum and malformed patterns at save time (wired into `LlmStore`); values
  above a maximum are clamped at run time.
- **`ToolContextBuilder`** (new, `modules/llm/impl`, static and stateless): reads this task's
  traces from the previous steps, pairs `tool_call`/`tool_result` by `callId` (earliest open
  call of the same tool for legacy traces), reports failed / not executed / declined / withheld
  outcomes, shows a call a HITL resume re-traced once (same turn, call id, tool and arguments; an id
  reused in another turn is another call), keeps pinned calls beyond `maxTurns`, packs
  pinned-first then newest-first to `maxTokens` with the task's token estimator, and renders one
  line per call plus one indented result line. Only calls in the window or pinned are classified
  (classifying parses the result), so the cost does not grow with the conversation. A turn whose
  data strict write discipline / `onError: fallback` marked uncommitted is left out, except a
  pinned write whose own outcome was ok, shown marked "(the turn failed afterwards)". Results a
  tool-result guardrail warned about or redacted, and `argumentsOnly` tools, are shown without
  their result; a failed one shows its HTTP status only. The guidance line names the current
  turn. The block is always wrapped with
  `ToolResultProvenance.markRetrieved` (source `tool-activity`), even with
  `markRagProvenance: false`, and every line passes `SecretRedactionFilter` again.
- **`ToolResultDigester`** (new): a deterministic JSON-aware reducer — scalars kept, array items
  projected to `itemFields` with an explicit `"+N more"`, strings / depth / length capped, an
  http envelope's JSON body unwrapped, non-JSON cut at the head, redaction markers never cut in
  half, always one line (LINE SEPARATOR, PARAGRAPH SEPARATOR and NEXT LINE included). `headers`
  is a default `dropFields` entry (an httpcall's saved response headers).
- **`LlmTask`**: builds the block before history assembly and folds it into the summary prefix,
  so the history builders, the agent path's system message and the context shrinker carry the
  same text; its tokens are taken from `maxContextTokens`, and under token-aware windowing the
  block is capped at half of it (a larger `maxTokens` saves with a WARN). The `onContextTooLong`
  retry rebuilds without the block. Records `llm:toolContext:<taskId>`
  (counts only) and `eddi.llm.tool_context.{entries,tokens,dropped}`.
- **Trace enrichment**: `AgentOrchestrator` now records `source` and, for httpcall tools,
  `endpoint` on each `tool_call` trace entry after a run (`ToolTraceAddresses`), so `pin` /
  `exclude` / `argumentsOnly` use the `toolApprovals` address grammar. Older traces are matched
  by name; an endpoint-generated name (`post_api_items`) also reads as `http.post:/api_items`.
- **Fix: the recall advert.** The rolling summary's `[You can use the recallConversationDetail
  tool …]` line was added for every task; it is now added only when the task is offered the
  tool (`ContextualToolsProvider.offersRecallTool`: built-in tools on, no whitelist or one naming
  `conversationRecall`). This changes the system message of a task with a rolling summary and
  built-in tools off (or a whitelist without `conversationRecall`); every other prompt is
  unchanged. The token-aware windowing gap marker ("… can be recalled if needed …") names no
  tool and is left as it is.
- **Manager**: a "Tool Context (earlier turns)" section in the LLM editor's memory settings
  (`task-tool-context-section.tsx`), types in `@eddi/app-kit`, the MSW LLM fixture and schema,
  and 19 `llmEditor.*` keys in all 11 locales. Unchecking sets `enabled: false` and keeps the
  settings; the number fields carry the backend's limits.
- **Docs**: [`langchain.md`](../langchain.md#tool-activity-from-earlier-turns-toolcontext) (including
  the known limit that a vault-resolved value echoed in an innocuous result field is not recognised
  by the pattern-based redaction), [`conversation-memory.md`](../conversation-memory.md),
  [`memory-policy.md`](../memory-policy.md) (the pinned-write exception), and the D6 status in
  `planning/langchain4j-recommendations.md` (history half only).

**Design decisions.** A deterministic digest rather than full result replay (25–33 KB per turn),
native tool-message replay (lazy loading can replay a call to an undeclared tool; Gemini's handling
unverified), an LLM-extracted ledger (an extra call that can drop or invent ids) or summary-only
(lossy, lags). The builder is a static utility, not a CDI bean, so `LlmTask` gains no constructor
parameter. Identity masking only prepends a rules header to the system message, so there is nothing
to apply to the block itself; it sits inside the already masked system message.

**Tests.** `ToolResultDigesterTest`, `ToolContextBuilderTest`, `ToolContextScenarioTest` (sanitized
create-then-lookup trace), `LlmTaskToolContextTest` (golden prompts when off, exactly-once on the
plain, streaming, agent and cascade-agent paths, the shared history budget, the
`onContextTooLong` retry without the block, provenance, recall advert), `ContextualToolsProviderRecallAdvertTest`,
`LlmStoreToolContextValidationTest`, `ToolTraceAddressesTest`, `ToolContextPersistenceTest`
(MongoDB and PostgreSQL round trip), and the Manager's `task-tool-context-section.test.tsx`.

**Next.** Out of scope and tracked separately: MongoDB document growth from tool payloads stored
several times per step; prompt and model evaluation on staging; the in-turn half of D6.

```decision-log
| 2026-11-30 | Cross-turn tool context is an opt-in, deterministic digest of the task's stored traces in the system message (`toolContext`) | Agents lost ids from earlier tool calls and reported created records as not found (planning D6) | Full result replay (25–33 KB per turn), native tool-message replay (undeclared tools under lazy loading; Gemini unverified), an LLM-extracted ledger, summary-only |
```
