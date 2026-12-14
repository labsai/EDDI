## ✨ feat(llm): stream one field of a JSON answer (`streamTextField`) and let output guardrails stream, then retract (2026-11-30)

**Repo:** EDDI (`feat/stream-text-field`)

### What changed and why

A `convertToObject` task never streamed its user-facing text: the whole answer
reached the SSE client in one block at the end, while tool events streamed live.
A customer's model returns `{"answer": "...", "analysis": {...}, "quickReplies": [...]}`
and wanted the answer to appear as it is written.

- **`streamTextField`** (task field, next to `nonBlankFields`): EDDI forwards
  only the decoded string value of that top-level field as `token` events;
  everything else is held back, and the complete reply still runs through the
  unchanged parse / validation / `postResponse` flow. New
  `StreamTextFieldExtractor` (pure, incremental: depth, strings, escapes,
  `\uXXXX` with surrogate pairs split across chunks, fence and prose before the
  object) and `LiveAnswerStream` (one per task and turn: the filter, what is on
  screen, retraction, metrics), hooked into every streaming path — legacy
  streaming, the tool loop's bridge (`ToolLoopStreamingChatModel` now forwards a
  JSON-format round as its field), a cascade's live last step, the HITL resume.
  Save-time validation in `StreamTextFieldValidator` (plain top-level name,
  `convertToObject`, not `answerMode: "tool"`).
- **One retraction signal**, the new SSE event **`stream_retracted`**
  `{reason: retry|guardrail|fallback, taskId, chars}`. `chars` is what that task
  streamed for the withdrawn answer, separators included, in UTF-16 code units,
  so the client removes only that from the reply: an earlier task of the same
  turn may have streamed into the same bubble. A `streamTextField` task that may
  be re-asked now streams each attempt and retracts it before the re-ask; a
  fallback after streamed text retracts it too.
- **`streaming: "buffer" | "retract"` on output guardrails** (scope addition):
  `retract` lets the answer stream and, if that guardrail then changes or blocks
  it, sends `stream_retracted` (reason `guardrail`) before the replacement. The
  task buffers only while some changing output guardrail is not `retract`
  (`GuardrailService.requiresBuffering`). `retract` on an input guardrail, an
  unknown value, or `retract` on `classifier`, `pii-redaction` or
  `prompt-injection` fails the deploy (the last after review: a retraction
  cannot recall text the user already read).
- **Opt-in per client** (after review). The native SSE endpoints
  (`/stream`, `/resume/stream`) send `stream_retracted` only to a client that
  passes the query parameter `retractable=true`. In the UIs this is the
  `retractable` option of `@eddi/core`'s `sendMessageStreaming`, off by default:
  only the transports that feed the `AgentConversation` controller (Manager
  chat, Workforce, Chat UI) set it; the Platform Operator chat, which only
  appends tokens, does not. Any other client keeps the old behaviour: an answer that may still be
  replaced is buffered, so a client that ignores unknown events never shows a
  withdrawn attempt with its replacement appended.
- **Sink capability.** `ConversationEventSink` / `StreamingResponseHandler` gained
  `canRetractStreamedText()` (default `false`) and `onStreamRetracted`. Only the
  EDDI SSE endpoints (`RestAgentEngineStreaming`) can retract; the OpenAI `/v1`
  adapter and A2A keep getting such answers buffered.
- **UI.** `@eddi/conversation` removes the last `chars` code units of the
  streaming bubble on `stream_retracted` (`CLEAR_LAST_AGENT_TEXT`; all of it when
  `chars` is absent; a bubble left empty counts as token-less again so `done`
  rebuilds it); `@eddi/core` declares the event. The Manager's guardrail sheet
  gets a "While the answer streams" select (all 11 locales) and the LLM task
  types `streamTextField` / `streaming`. Platform Operator prompt updated,
  revision 84.
- **Metrics.** `eddi.llm.stream.text_field{outcome=streamed|single_chunk|not_found}`
  and `eddi.llm.stream.retracted{reason, cause}`.
- Docs: [`langchain.md`](../langchain.md#streaming-one-field-of-a-json-answer-streamtextfield)
  (new section, guardrail streaming, recovery policies),
  [`rest-api-reference.md`](../rest-api-reference.md) (SSE table),
  [`metrics.md`](../metrics.md).

### Design decisions

- **Never raw JSON on the stream.** With `streamTextField` set, the single-chunk
  fallbacks of every path send nothing; once the reply is parsed, the field is
  sent once from the parsed (rescued, alias-renamed) object if it did not stream.
  A field that is absent or not a string sends nothing; `done` carries the answer.
- **`addToOutput: "false"` does not suppress a field stream**: the streamed text
  is a live preview the client reconciles with `done`; `postResponse` still owns
  the output.
- **Rescue does not force buffering** in field mode (`wrap` / `recoverFields`
  rewrite the stored reply, not the streamed field).
- **Retries stream only to a client that can retract**: a client that treats
  every token as final gets the previous behaviour (buffered). The same rule for
  `retract` guardrails. A buffering guardrail always wins — streaming never shows
  text a `buffer` guardrail exists to stop.
- **Plain-text tasks keep every previous buffering rule** (re-ask policy,
  rewriting rescue, `addToOutput: "false"`); only a `retract` guardrail is new
  for them.
- **A guardrail's replacement is sent as one chunk** (block message, redacted
  text, reprompt's answer), not re-streamed.
- One event for all retractions instead of extending `llm_retry`: a guardrail
  rewrite and a fallback are not re-asks.

- Review round 1: a client that cannot retract (`/v1`, A2A) never gets a
  fallback appended to text that already streamed; prose a tool round streamed
  and `wrap` then put into the field is not sent twice; a guardrail change outside
  the field retracts nothing in field mode; the extractor keeps scanning after an
  object without the field (and re-shows key-less braces of commentary); a lone
  surrogate is dropped; the retraction metric's `cause` maps an unregistered
  guardrail type to `other`.
- CodeRabbit review: a field preview streams only to a client that can retract
  (an opted-in `/stream` client). Any other client (`/v1`, A2A, a `/stream`
  client without `retractable=true`) gets the field once, when the reply is
  final: a fallback can replace a preview even without a re-ask policy, and such
  a client would keep the abandoned preview as its answer.

### Known limitations / next

- The cascade keeps its own rule: only a last step without a re-ask policy streams
  live; a live step that fails mid-stream and falls back to an earlier step's
  answer is not retracted (`done` reconciles).
- An answer revised by a human (`onRejection: REVISE`) is emitted as before.
- Merged with `main` after #1487 (one streaming contract) landed. How the two fit:
  - The plain path now streams through the streaming bridge inside
    `StreamingLegacyChatExecutor`. The live answer's filtered sink is handed to it,
    and the truncation re-ask passes its raised output cap through a new overload.
  - In the tool-loop bridge, the `streamTextField` filter wins over
    `forwardJsonRounds`, so raw JSON never reaches the client of a field answer.
    For a failure, a cancel or the error detail of the partial text, "forwarded"
    means the text the filter showed, not the raw text it held back.
  - A `responseValidation` policy that can serve the fallback buffers a task with
    no live answer, as on `main`. A live answer streams only to a client that can
    retract, and it retracts for the fallback.
  - A live answer that validation rejects afterwards (`error` with `onError:
    fallback`) is retracted and the fallback is served; on the merged code it
    failed the turn. `textStuckOnClient` exempts only an answer the client can
    take back. A test with the turn's text observer really in the sink chain covers
    it, and it fails without the fix.
  - A failure after streamed text still fails the turn (#1487). Text that was
    later retracted still counts as streamed for that rule. Retraction covers only
    a re-ask, a guardrail change and a fallback; a stream that breaks off, an idle
    timeout or a cancel follow #1487.
  - `TextObservingEventSink` forwards `canRetractStreamedText` and
    `stream_retracted`. Without that, the per-task observer would have switched
    retraction off. The cascade's live step counts only text its filter showed as
    having reached the client.
  - The two dashboard panels this branch added were renumbered to ids 482 and
    483, because `main` had taken 469 and 470 in the meantime and the open
    Agent Health PR (#1388) uses 480 and 481. The Kubernetes copies were
    regenerated.
  - Known limitation (fixed 2026-12-05, see the entry below): on the plain path
    the bridge saw the raw tokens before the filter. A provider failure after
    held-back JSON, with no field text shown, was therefore not retried.

```decision-log
| 2026-11-30 | One `stream_retracted` event for re-asks, guardrail rewrites and fallbacks; streamed text that may be replaced goes only to sinks that declare they can retract | A guardrail retraction is not a re-ask, so `llm_retry` did not fit; the OpenAI `/v1` and A2A clients treat tokens as final | Extending `llm_retry` with a discard flag; streaming to every sink and relying on `done` |
```

## 🐛 fix(llm): `streamTextField` previews follow the answer that is kept — CodeRabbit round on 1cdb0cb (2026-12-05)

**Repo:** EDDI (`feat/stream-text-field`)

### What changed and why

- **A field an earlier round showed no longer stands for the final one.**
  `LiveAnswerStream.startRound` resets `fieldShown`: a tool round's field (a JSON
  round that then calls a tool) is interim text like a plain round's commentary,
  and a final round that streams no partials still gets its field sent once,
  after a separator. Before, the earlier preview suppressed it.
- **A streamed field the parsed object does not hold is withdrawn.** The
  extractor keeps the decoded field text it returned (`fieldText()`); once the
  reply is parsed, `emitFieldOf` compares it with the parsed field and, when the
  field is absent, not a string or different (the parser kept an earlier object
  of `{"analysis":"first"}\n{"answer":"discarded"}`, or a later duplicate key),
  sends `stream_retracted` with the new reason **`replaced`** and then the parsed
  field. A reply that did not parse into an object is stored as its raw text,
  which holds the preview, so that preview stays.
- **No-tools streaming retries a transient failure that showed no field text.**
  The legacy bridge writes to the live answer's filtering sink; it now finds that
  answer (`LiveAnswerStream.owning`), judges a failure by what the filter showed
  and restarts the filter on every call, so a retry is not read as the failed
  attempt's continuation. This removes the known limitation of the first entry.
- **Cascade, last step timed out or failed:** `shownBeforeFence` fences the live
  answer's filter too (`LiveAnswerStream.fence()`), so a raw token admitted
  before the sink's fence cannot show text after an earlier answer was chosen;
  neither fence waits on client I/O.
- **Cascade, `returnBestAcrossSteps`:** a live-streamed last step can now give
  way to an earlier, better step when its preview is retractable: it is withdrawn
  (`replaced`) and the earlier answer is shown instead. A plain stream keeps the
  old rule (never superseded).
- **Plain-text task with a `retract` guardrail:** a `responseValidation` policy
  that can serve the fallback buffers it again, as the docs and `main` say.
- **Guardrail on a tool round without a JSON format:** the "did the visible text
  change" check reads the reply as that round streamed it (prose included), so a
  guardrail that rewrites the commentary retracts it.
- **Save-time check:** an import, sync, upgrade or copy (`LenientConfigWrite`)
  of a task whose `streamTextField` it cannot use logs a WARN and keeps the key,
  which is inert at run time; an interactive save still refuses it.
- **Chat clients (`AgentConversation`):** a stream whose text was all
  retracted and that then closed without `done` is no longer reported as sent
  when the client has no reconnect delays: what decides is the text still on
  screen (`tokenCount`), while `tokensReceived` still marks the message consumed.
- **Manager guardrail editor:** `streaming` is read as the engine reads it
  (trimmed, any case) by the selector, the safety warning and the buffering
  note (`retractsWhenStreamed`).
- **Docs:** the REST reference's `token` row names the tool-round commentary
  exception, `guardrail_triggered` precedes the `stream_retracted` it causes,
  `replaced` is documented, and `model-cascade.md` describes the retractable
  `returnBestAcrossSteps` case. The `streamTextField` Javadoc names the
  commentary exception. `metrics.md` and the Full Metrics dashboard (and its
  Kubernetes copy, regenerated with `scripts/sync-monitoring-assets.py`) list
  `replaced` among the `eddi.llm.stream.retracted` reasons, with its causes
  `parse` and `best_across_steps`.

### Design decisions

- A JSON tool round's field preview is not retracted when the round calls a
  tool: it is the same kind of interim text as a plain round's commentary, which
  streams by design, and the `done` snapshot carries only the final answer.
- One new reason, `replaced`, rather than stretching `fallback`; the clients
  ignore the reason and remove `chars` whatever it is.


## 🐛 fix(llm): retraction ordering, cascade retries and held-back commentary — CodeRabbit round on da180b0 (2026-12-05)

Repo `labsai/EDDI`, branch `feat/stream-text-field` (PR #1566).

### What changed and why

- **A preview token can no longer arrive after its `stream_retracted`.**
  `LiveAnswerStream` delivers a filtered token and sends `stream_retracted`
  under one delivery lock, separate from its state monitor. A token admitted
  before a retraction reaches the client before it; `fence()` and every state
  read still never wait on a client write.
- **Cascade, live last step: hidden JSON keeps a transient failure
  retryable.** The cascade wraps the live answer's filtering sink in a
  `TextObservingEventSink`; `LiveAnswerStream.owning` now looks through that
  wrapper, so the bridge judges a failure by what the filter showed (as on the
  no-tools path), not by the raw JSON it forwarded.
- **`addToOutput: "false"` with `streamTextField`: only the field streams.** A
  tool round's interim commentary never streamed on such a task; the field
  opt-in no longer starts streaming it (`LiveAnswerStream.holdingProse()`).
  Tasks with `addToOutput` true keep the commentary, as before.
- **Docs:** the REST reference's `stream_retracted` row says that any
  `streamTextField` preview can be retracted (re-ask or not), and that a
  replacement does not always follow — `done` is what to render.

### Design decisions

- Retracting waits for a token write that is already in flight, because both
  go to the same client; fencing never does.
- `retract` stays eligible for `judge` and `regex-filter` guardrails: the type
  does not say whether a rule protects or polishes, `buffer` is the default,
  and the editor warns that a retracting guardrail's preview reaches the
  client first. The always-protective types (`pii-redaction`,
  `prompt-injection`, `classifier`) are still refused at deploy time.

## 🐛 fix(llm): a live preview gives way to the `onError` fallback; a rejected one is withdrawn — CodeRabbit round on 7f862d9 (2026-12-05)

Repo `labsai/EDDI`, branch `feat/stream-text-field` (PR #1566).

### What changed and why

- **`onError: fallback` after a live preview streamed.** A model call that
  failed after a live answer's preview reached the client used to fail the
  turn, as for any streamed text. A live answer only streams to a client that
  can take it back, so both model-phase catches (live path and HITL resume)
  now treat it like a rejected answer (`textStuckOnClient`): the fallback is
  served and `emitFinalAnswer` retracts the preview first (`fallback`). Text
  outside a live answer still fails the turn.
- **A rejected preview is not left on screen.** When validation rejects a live
  answer and no fallback absorbs it, the preview is withdrawn
  (`stream_retracted`, reason `replaced`, cause `rejected`) before the turn
  fails, so the client does not keep a rejected answer above the error notice.
  A pause or a cancel leaves it as it is.
- **Docs:** the REST reference's `replaced` reason names the rejected case;
  `metrics.md` and the Full Metrics dashboard (and its Kubernetes copy) list
  the `rejected` cause.

### Design decisions

- The cascade's last step timing out after text was shown still fails the
  cascade (and now, under `onError: fallback`, the fallback retracts the
  preview); it never silently returns an earlier step's answer, so no extra
  `stream_retracted` case needs documenting there.

## 🐛 fix(llm): a failed model call without a fallback withdraws its preview — CodeRabbit round on f19e772 (2026-12-05)

**Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`

### What changed

- **A failed model call does not leave its preview on screen.** When the model
  call fails after a live answer's preview streamed and no `onError` fallback
  serves the turn, both model-phase catches (live path and HITL resume) now
  withdraw the preview (`stream_retracted`, reason `replaced`, cause `failed`)
  before the turn fails, as a rejected answer already was. The helper
  (`LlmTask.withdrawPreviewOfFailedTurn`) takes the cause; `LiveAnswerStream`
  gains `CAUSE_FAILED`. Test:
  `LlmTaskStreamTextFieldTest.ReviewRound5.providerFailureWithoutFallbackWithdrawsPreview`.
- **Docs:** the REST reference now says a client waits for the stream's
  terminal event (`done` or `error`) after a retraction, and that a rejected
  answer or a failed model call without a fallback leaves nothing to replace
  the withdrawn text: the turn fails as any task failure does (`task_failed`,
  then usually `done` with `conversationState: ERROR`).
  `metrics.md` and the Full Metrics dashboard (and its Kubernetes copy) list
  the `failed` cause.

## 🐛 fix(llm): a failing `postResponse` withdraws the field preview — CodeRabbit round on 1998535 (2026-12-05)

**Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`

### What changed

- **`postResponse` failing after the preview no longer leaves it on screen.**
  A structured task with `addToOutput: false` shows its `streamTextField`
  before `postResponse` builds the turn's real output. If `postResponse` throws,
  nothing replaces that preview. Both paths, the live one and the HITL resume,
  now withdraw the preview before the turn fails (`stream_retracted`, reason
  `replaced`, cause `failed`). They reuse `withdrawPreviewOfFailedTurn`, which
  skips cancellation and control flow. Test:
  `LlmTaskStreamTextFieldTest.ReviewRound5.postResponseFailureWithdrawsPreview`.

## 🐛 fix(llm): a preview is withdrawn for an approval pause and an array root — CodeRabbit round on 4c69e60 (2026-12-05)

**Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`

### What changed

- **An approval pause withdraws the preview.** A tool round can stream its
  `streamTextField` and also ask for a tool call that needs approval. The turn
  then pauses, and the resumed turn streams its answer on a new stream that
  does not know what the paused one showed. `withdrawPreviewOfFailedTurn` now
  retracts the preview on a pause (`stream_retracted`, reason `replaced`, new
  cause `paused`, `LiveAnswerStream.CAUSE_PAUSED`), on the live path and when a
  resume pauses again. A cancel and other control flow still leave it. Test:
  `LlmTaskStreamTextFieldTest.ReviewRound5.approvalPauseWithdrawsPreview`.
- **A parsed root array withdraws the preview.** An array has no top-level
  field, so `LiveAnswerStream.emitFieldOf` treats it like a missing field and
  retracts what streamed. A raw reply that did not parse (a `String`) still
  keeps its preview. Test: `LiveAnswerStreamTest`.
- **Docs:** `langchain.md` says `chars` counts UTF-16 code units (an emoji
  counts 2), as the REST reference already did. The REST reference, `metrics.md`
  and the Full Metrics dashboard (and its Kubernetes copy) list the `paused`
  cause.

## 🐛 fix(llm): no field streams from a root array, and the one-chunk field waits for postResponse — CodeRabbit round on 6e92751 (2026-12-05)

**Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`

### What changed

- **No field streams from inside an array.** `StreamTextFieldExtractor`
  skipped a `[` and read the first object inside the array as the root, so
  `[{"answer":"nested"}]` streamed `nested`. When the reply was
  `Here: [1, {...}]`, which the parser leaves unparsed, that preview was never
  retracted. Outside the root object a `[` now opens an array that is skipped
  as one unit until its brackets balance, strings inside it included. This is
  the rule `ModelOutputParser`'s extraction follows: it never takes a root
  object from inside a top-level array, takes an object after one
  (`[1] {...}`), and stops at an array that never closes. In pass mode a
  bracket without a brace (`[1]`, `[note]`) is shown as prose once it closes.
  Like the parser's bracket scan, the extractor now matches every closer to its
  opener, in an array and inside the root object. A mismatch such as
  `[1, } {...}]` or `{"a": [1}, "answer": ...}` stops the scan, because the
  parser takes no object from that point on either. Test:
  `StreamTextFieldExtractorTest.RootArray`, which checks every two-way split in
  both modes and checks each reply against the parser.
- **The one-chunk field waits for `postResponse`.** `finishFieldStream` now runs
  after `postResponse`, on the live path and the resume path. A client that
  cannot take text back gets the field as one chunk, and before this it got
  that chunk before `postResponse` ran, so a `postResponse` that aborted the
  turn left it holding a field it could not be told to drop. A live preview is
  still withdrawn on that failure, as before. A turn that fails there records
  no `eddi.llm.stream.text_field` outcome. Tests:
  `LlmTaskStreamTextFieldTest.ReviewRound6`.
- **Docs:** `langchain.md` separates the guardrail condition for streaming
  from the other buffering rules (client opt-in, re-ask policy, rewriting
  rescue, validation fallback, `addToOutput: "false"`, a cascade's earlier
  steps). It also says when the one-chunk field is sent. `metrics.md`, the Full
  Metrics dashboard and its Kubernetes copy describe
  `eddi.llm.stream.text_field` as counted once per task execution, not per turn.

### Design decisions

- `addToOutput: "false"` still streams the field. That is documented
  behaviour: naming `streamTextField` declares the field user-facing. What
  changed is only when a buffered client receives it.

## 🐛 fix(llm): arrays inside a fence stay silent; docs qualified — CodeRabbit round on b7b3f24 (2026-12-05)

**Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`

### What changed

- **An array inside a fence is never commentary.** In pass mode, a fenced
  JSON reply holding `[1]` and then `{"answer":"hi"}` returned `[1]\nhi`. A closing
  array went back to prose even when it had started inside the fence. The
  extractor now remembers where an array began: inside a fence it is skipped
  silently and scanning returns to the fence. Unfenced `[note]` commentary
  still shows. Test: `StreamTextFieldExtractorTest.RootArray.objectsStillStream`.
- **Docs (`langchain.md`, `metrics.md`, the Full Metrics dashboard and its
  Kubernetes copy):**
  - A guardrail retraction on an `addToOutput: "false"` task sends no
    replacement chunk, so the client waits for the terminal event.
  - The "after `postResponse`" guarantee covers the field. It does not cover
    an `onError` fallback, which is sent when it is served.
  - `eddi.llm.stream.text_field` counts only task executions that stream to a
    client and complete `postResponse`. It is not a task count.
  - New bullet, "The field is user-facing": the field streams before
    `postResponse`, so never name one that carries a credential, for example a
    field `postResponse` vaults as a `secret` property.

## 🐛 fix(llm): the field scan follows the parser on invalid objects and escapes — CodeRabbit round on 883e1e4 (2026-12-05)

**Repo:** EDDI (`feat/stream-text-field`)

- **What:** `{"answer" ] : "nested"}` streamed `nested`. The extractor ignored
  any character where the root object expected a colon, a key, or a comma or
  brace, but the parser rejects that reply. Fixing each such shape as
  CodeRabbit found it had not converged, so the extractor now follows the
  parser's own rules:
  - A closer that does not match its opener ends the scan (unchanged).
  - Any other character JSON does not allow at those positions makes the
    object invalid. The extractor skips the rest of it to its balanced end and
    takes no field from it. The parser does the same: it skips a balanced
    candidate that fails to parse and tries the next one.
  - An escape JSON does not have (`\e`, `\u` without four hex digits) ends
    what is shown. `\'` stays, because the parser repairs it.
- **Why the rest is not retracted:** a reply that does not parse is stored as
  its raw text, which holds whatever streamed. `LiveAnswerStream.emitFieldOf`
  keeps that preview on purpose. A validating JSON parser in the extractor is
  the only way to show nothing in that case, and it is not worth it.
- **Test:** `StreamTextFieldExtractorTest.RootArray.strayCharacters` inserts a
  stray character, alone or followed by a bracket, at every position of seven
  replies, in both modes. Whenever field text is shown, it is either the field
  the parser takes, or a part of the raw reply the parser keeps. The test also
  checks that a two-way split gives the same output. Regressions were added to
  `nestedFieldNotStreamed` and `objectsStillStream`.
- **Docs:** the `streamTextField` section of `langchain.md` describes how the
  scan treats invalid objects and escapes, and why the preview of a reply that
  does not parse stays.

## 📝 docs(llm): only a block on an `addToOutput: "false"` task sends no replacement (2026-12-05)

**Repo:** EDDI (`feat/stream-text-field`)

- `langchain.md`, guardrail streaming paragraph: the "sends none" wording
  from the previous round was too broad. It now covers only a **block** on a
  task with `addToOutput: "false"`. A redaction still sends the redacted answer
  (its field, with `streamTextField`). Test:
  `LlmTaskStreamTextFieldTest.fieldRedactRetracts`.

## 🐛 fix(llm): stricter field scan, honest outcome metric, credential advice — CodeRabbit round on f957f2c (2026-12-06)

**Repo:** EDDI (`feat/stream-text-field`)

- **`StreamTextFieldExtractor`:**
  - A missing value (`{"answer":,}`) makes the object invalid before the
    matching key is checked. Previously it ended extraction, so a later valid
    object did not stream.
  - A scalar other than the target is read to its end and checked. It must be
    a JSON number, `true`, `false` or `null`. `{"x": true false, ...}` is
    skipped, so its field no longer streams.
  - A root object remembers whether it began in prose. One that began inside
    a fence returns to the fence when it closes (valid or skipped), so a
    following `[1]` is no longer shown as commentary.
- **`LiveAnswerStream`:** `single_chunk` is counted only while a field stands
  on the client. Before, a field streamed live, retracted by a re-ask, and
  never replaced counted as `single_chunk`; it now counts as `not_found`.
  The `fieldShownOnce` flag is gone.
- **Docs (`langchain.md`):** the "field is user-facing" bullet now says that
  moving a credential to another field does not protect it while the reply is
  stored as output, and how to avoid that.
- **Tests:**
  - `StreamTextFieldExtractorTest`: the stray-character test now asserts that
    an object without the field shows nothing, and it fuzzes a reply with a
    scalar. New regression cases for each extractor fix.
  - `LiveAnswerStreamTest.retractedFieldNotReplacedIsNotFound`.

## 📝 docs(llm): an empty final output leaves the streamed field standing (2026-12-06)

- **Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`
- **What changed:** `docs/langchain.md` (`streamTextField`, the `addToOutput: "false"` bullet) now says that the clients replace a streamed bubble only with non-empty final text. A turn whose `addToOutput: "false"` task stores no output text therefore keeps the streamed field as its reply in a streaming client, while the stored conversation has none; build the output from the field to keep both the same.
- **Decision:** documented rather than retracted server-side. `LlmTask` cannot know whether a later task (an output template reading `{properties.…}`) will publish the text, so retracting at the end of the task would make the common configuration flicker. Treating an empty `done` as "clear the bubble" in the clients would also change turns that never used this option. Answers CodeRabbit's architecture note in review 6207100952.

## 🐛 fix(llm): long scalars checked in full; a retracted live field no longer counts as streamed (2026-12-06)

- **Repo / branch:** `labsai/EDDI`, `feat/stream-text-field`
- **What changed:**
  - `StreamTextFieldExtractor` checks a scalar value character by character against the JSON number grammar (a small state machine). Only a prefix of up to six characters is kept, for the `true`/`false`/`null` check. The 64-character cap that let any longer token through is gone, so `{"x": xxx…(65), "answer": "discard"} {"answer": "hi"}` streams `hi`, as the parser picks it.
  - `LiveAnswerStream.retract` clears `fieldShownLive`. A preview that `emitFieldOf` retracts as stale is now counted as `not_found` when nothing replaces it, and as `single_chunk` when the parsed field replaces it, instead of `streamed`.
  - Tests: long and malformed scalars, checked against `ModelOutputParser`, and the metric outcomes in `staleFieldPreviewRetracted`.
- **Why:** answers CodeRabbit's follow-ups on 5cecca6.
