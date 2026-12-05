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
  (classifying parses the result): the block itself is bounded, but building it reads every
  earlier step's trace and classifies every pinned call, so that cost grows with the conversation
  (by default every successful write is pinned). A turn whose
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

**A failed model phase keeps its tool calls (review follow-up).** A turn whose model phase failed
after a tool call succeeded used to store no trace at all — the trace was a local list of the tool
loop, returned only on success — so the next turn's block could not show a pinned write that had
really been made, and the model might repeat it. The loop now attaches its trace to the failure
(`UnrecordedToolTrace`, a suppressed-throwable carrier built like `UnrecordedSpend` and drained at
most once); `CascadingModelExecutor` drains a failed step's trace into the run's trace and attaches
the run's trace wherever the cascade finally throws (`failRun`); and `LlmTask.recordFailedPhase`
stores what reaches it under the task's `langchain:trace:` key, **uncommitted**, on the rethrow path
as well as the `onError` fallback path, live and resumed. A rejected answer (response validation or a
failed guardrail reprompt) has its trace in hand: rethrown, it is stored uncommitted before the
throw; absorbed by the fallback, the trace stored with the turn is now uncommitted too. The builder's
existing rule then shows only a pinned call whose own outcome was ok. The one case left is a cascade
step that *times out* (its loop is abandoned and returns nothing; its completed exchange is still
carried to the next step) — documented in [`langchain.md`](../langchain.md#tool-activity-from-earlier-turns-toolcontext).
Tests: `LlmTaskFailedPhaseTraceTest`, `ToolLoopRunnerRunSpendTest.failureCarriesTheToolTrace`,
`CascadingModelExecutorPartialExchangeTest` (failed step's call in the run trace; an exhausted cascade
carries every step's calls), `ToolContextBuilderTest.uncommittedCallWithoutResult`.

**Second review round (2026-12-05).** `onContextTooLong` with a history window of one (or a token
budget too small to halve) returned no retry even when the tool block could still be dropped; all
three "nothing to halve" exits now rebuild without history and without the block when there is a
block (`LlmTask.rebuildWithoutHistory`; `LlmTaskToolContextTest.shrinkDropsTheBlockWithAWindowOfOne`).
The docs no longer claim building the block costs the same on any conversation length: the block is
bounded, but every earlier trace is read and every pinned call classified before `maxPinned`
applies. Panel 484 ("Tool-context block size"; id 469 until main gave that id to the SSE row)
overlapped panels 153 and 154; it now sits below the
row's other panels, in the source dashboard and in the split Kubernetes part. In the Manager, a
pattern half-typed into one of the tool-context lists was lost by Ctrl/Cmd+S (the shortcut neither
blurs nor waits); the list now commits it first and sends the shortcut on once the draft holds it.
`EditorSection` takes an optional `testId` for its header button, and the section's tests select by
test id and check accessible names without English text.

**After merging main (#1409's random envelope id).** `ToolResultProvenance.markRetrieved` now draws a
fresh random id for every retrieved-context envelope, so two builds of the same traces differ in that id
and nothing else. `ToolContextScenarioTest.defaultsKeepTheCreatedId` and
`ToolContextPersistenceTest.sameBlockAfterTheStore` compared whole blocks and failed; they now compare
with the ids masked (`ToolContextProbe.withoutEnvelopeIds`), as `LlmTaskToolContextTest` already did.
The builder is unchanged: the random id is main's intended defence. The block example and the security
note in `langchain.md` show the envelope with its id. The dashboard panel moved from id 469 to 484 (above).

**Next.** Out of scope and tracked separately: MongoDB document growth from tool payloads stored
several times per step; prompt and model evaluation on staging; the in-turn half of D6.

```decision-log
| 2026-11-30 | Cross-turn tool context is an opt-in, deterministic digest of the task's stored traces in the system message (`toolContext`) | Agents lost ids from earlier tool calls and reported created records as not found (planning D6) | Full result replay (25–33 KB per turn), native tool-message replay (undeclared tools under lazy loading; Gemini unverified), an LLM-extracted ledger, summary-only |
```
