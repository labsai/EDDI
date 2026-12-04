## 🐛 fix(streaming): one streaming contract for every LLM path, and a transport that scales (2026-11-18)

**Repo:** EDDI (`fix/streaming-contract`)

Findings B1-B9, B11 and B12 of the November 2026 code review, and the live streaming reproductions S-1 to S-5: a
broken provider stream was stored and shown as a complete answer, the no-tools streaming path retried differently from
every other path, tokens reached the client after an error, `length` / `content_filter` never reached the native
client, `/cancel` and a client disconnect did not stop the provider, and `task_failed` carried an uninformative class
and a message meant for administrators.

### The contract

Every streaming path — a task without tools, the tool loop, and a cascade's live final step — now judges a streamed
model call by the same rules ([`langchain.md` → The streaming contract](../langchain.md#the-streaming-contract)):

- **A stream succeeds only on `onCompleteResponse` with a finish reason and no error.** A stream that just ends (no
  `finish_reason`, no `[DONE]`) is an `IncompleteStreamException`: retried while nothing reached the client, otherwise
  the turn fails — for the providers whose langchain4j model always reports one (OpenAI, Azure OpenAI, Anthropic,
  Bedrock, Gemini, Vertex Gemini, Mistral, jlama) without a custom `baseUrl`. Every other provider, and any task with
  its own `baseUrl`, accepts a completion without one by default, warns once per endpoint and counts it
  (`eddi.llm.stream.no_finish_reason_accepted`). `streaming.requireFinishReason` or
  `eddi.llm.streaming.require-finish-reason` overrides that in either direction.
- **The first terminal callback wins** and ends the call: nothing is forwarded after an error or a completion
  ([`AbandonableStreamCall`](../../src/main/java/ai/labs/eddi/modules/llm/impl/AbandonableStreamCall.java)). A `null`
  partial no longer appends the text "null".
- **Retry parity.** The no-tools streaming path runs through
  [`ToolLoopStreamingChatModel`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ToolLoopStreamingChatModel.java)
  inside [`LegacyChatExecutor`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LegacyChatExecutor.java), so it
  inherits `RetryConfiguration.executeWithRetry`: three attempts by default (it made one), only classes
  `LlmFailureClassifier` calls retryable (it retried a 401), `Retry-After`, jitter and the turn deadline
  (`X-EDDI-Turn-Deadline-Ms` was ignored on this path). Retries happen only before the first forwarded token.
  [`StreamingLegacyChatExecutor`](../../src/main/java/ai/labs/eddi/modules/llm/impl/StreamingLegacyChatExecutor.java)
  lost its own retry loop.
- **A failure after text was sent fails the turn.** The partial text is kept as error detail under
  `llm:partial_output:<taskId>`, never stored as an answer later turns replay. The old salvage stays available per
  task: `streaming.onFailureAfterText: "keepPartial"`. A timed-out partial still goes to an active
  `responseValidation.onStreamingTimeout` policy.
- **`length` / `content_filter` reach the client**: `done` carries `finishReason`, and the turn's conversation output
  keeps it under `finishReason` (the non-detailed snapshot passes it). The tool loop's streamed final round records it
  too. An empty answer is no longer silent: `finishReason: "empty"`.
- **Cancel stops the provider.** A cancel wakes the waiting call at once (a listener on the turn's cancel flag; a 1 s
  poll remains for the cluster lease, which nothing signals), and the provider's stream is cancelled through
  langchain4j's `StreamingHandle` (1.23 hands it out with the first partial, in `PartialResponseContext`) — also when
  the call was given up on before its first partial: the handle is cancelled the moment it arrives. A cancel is typed
  (`CallCancelledException`), so no retry, no JSON-format fallback request and no cascade escalation follows it, and
  the retry loop checks the flag before every attempt and while it waits out a backoff or a `Retry-After`; `ObservableStreamingChatModel` now forwards that context — and tool-call and thinking
  deltas — when response logging is on. The agent stream ends a cancelled turn with a `cancelled` event, and its
  `done` no longer carries the discarded outputs.
- **Idle-gap timeout**: `streaming.idleTimeoutSeconds` / `eddi.llm.streaming.idle-timeout-seconds` (default 30 s,
  `0` = off), counted from the first stream event, besides the wall-clock backstop.
- **`task_failed`** carries the `LlmFailureClassifier` class (`RATE_LIMITED`, `TRANSIENT`, …) as `errorType` and the
  redacted digest the REST `error.message` carries — not the audit summary (URLs, class names). It is not sent for a
  cancelled turn. The `eddi.pipeline.task.errors` metric keeps its old `error.type` values.
- `RetryConfiguration.backoff` no longer swallows an interrupt (it returns `-1`, "stop").

### Disconnect policy (B8)

A new agent field `streamingClientDisconnect` (`cancel` | `finish`) overrides `eddi.streaming.cancel-on-client-disconnect`
for the agent's `/stream` turns; the global default is unchanged (`true`). The resume stream keeps its own switch. The
cancel no longer runs on the provider's callback thread under the stream lock: it is handed to a bounded executor
(`eddi.streaming.disconnect-concurrency`, 16) — the turn's in-memory cancel flag is raised first, on the thread
that noticed the disconnect, so the turn stops spending at once while the store work waits its turn — and the agent's
policy arrives with the turn, so a disconnect reads
nothing from a store. A client that leaves after the turn finished generating no longer cancels it — the answer is
stored.

**Not persisted on a cancelling disconnect:** the turn is discarded as before — the user's input, the partial answer
and the step are not stored. Keeping the input needs a persisted turn journal, a separate planned branch.

**Not charged either:** a streamed call that was cancelled, timed out or abandoned never delivered its usage (that
arrives with the completion), so the tokens the provider billed for it are in neither the tenant ledger nor
`maxCostPerRun`. Both undercount by those calls; see "Left open".

### A transport that scales (B7, B11)

The agent turn stream, its resume and the group discussion streams now write through one transport,
[`SseChannel`](../../src/main/java/ai/labs/eddi/engine/internal/SseChannel.java) on the registry
[`SseStreams`](../../src/main/java/ai/labs/eddi/engine/internal/SseStreams.java):

- **No thread per stream.** Writes never wait for the client; keep-alive, the silence backstop and disconnect
  detection are one fixed-rate entry per stream on one process-wide daemon scheduler thread; disconnect handling (a
  store read and compare-and-set) runs on a virtual thread started only when a client actually leaves.
- **Bounded buffering.** Each write is counted until its `CompletionStage` completes; a client more than
  `eddi.streaming.max-pending-events` (512) events or `eddi.streaming.max-pending-bytes` (1 MiB) behind is
  disconnected (reason `backpressure`, the stream's disconnect policy applies) instead of being buffered for.
- **No head-of-line coupling.** The write lock is held only for the non-blocking hand-over; the shared tick only
  `tryLock`s it, so a stalled stream never delays another stream's heartbeat or end.
- **Capacity.** `eddi.streaming.max-concurrent-streams` (5000, `0` = unlimited) open streams per node; the next is
  refused `503` + `Retry-After` (3 to 8 s, spread so refused clients do not return together) +
  `{"code":"streams_at_capacity","retryable":true}` before its turn starts and before its access check reads the
  store. `/v1/chat/completions` with `stream: true` and A2A `message/stream` take a slot of the same cap
  (`kind` `openai` / `a2a`); the user-event and admin streams do not.
- **A node-wide buffer budget**, `eddi.streaming.max-pending-bytes-total` (268,435,456 bytes): when it is spent,
  the stream holding the most unsent data is closed (`backpressure`) without cancelling its turn, and the write that
  hit the limit goes through — soft by the writes in flight. Keep-alive frames are reserved in the budget like every
  other write (they were released without being reserved, so the counter drifted below zero). "Bytes" in the
  streaming settings are bytes on the wire (UTF-8 plus SSE framing; see the third review round below). `/v1` and A2A streams hold a thread each while
  they run and are outside the buffer bounds; they count against the stream cap.
- **Certain cleanup.** Every terminal path releases the registry slot, the tick and the sink exactly once.
- **Meters:** `eddi.streaming.active{kind}`, `eddi.streaming.closed{kind,reason}`, `eddi.streaming.refused{kind}`,
  `eddi.streaming.first_token{kind}`.
- **Errors carry `code` and `retryable`** on every `error` event (opaque failures: `internal_error`, not retryable).
- **The group stream** gets keep-alive and disconnect detection (a leaving client releases the stream; the
  discussion continues and persists). No silence backstop: a member turn may legitimately run far longer than the
  agent timeout (a nested group, a human member), so the discussion ends its own stream.
- **Shutdown** sends every open stream a last `error` `server_shutdown` before closing it: `retryable: false` on a turn
  stream (the runtime lets running and queued turns finish, so the turn may still be stored; read the conversation
  first), and `retryable: false` on a group discussion stream too (it is the request that started the discussion;
  see the 2026-12-04 entry below).
- **Exactly one terminal event per stream**: the turn, the silence backstop and the shutdown claim it by
  compare-and-set (`SseChannel.tryMarkTerminal`); a loser only closes.
- **A lost cluster lease** ends the stream with `turn_timeout`, `retryable: true` (the turn was discarded and is never
  stored), logged at WARN — not an opaque `internal_error`.
- **A silent stream whose client stopped reading** is closed by the tick once its keep-alive frames reach
  `eddi.streaming.max-pending-events`, instead of holding its slot indefinitely.
- **The tick cannot be killed by one stream**: a sink that throws ends its own stream (`failed`), and an `Error` while
  starting a turn still frees the stream's slot.
- **Proxy headers (B7):** [`SseResponseHeadersFilter`](../../src/main/java/ai/labs/eddi/engine/internal/SseResponseHeadersFilter.java)
  adds `Cache-Control: no-cache` and `X-Accel-Buffering: no` to every `text/event-stream` response that did not set
  them.

### Upgrade notes

- Only the strict configurations need an opt-out: a task of a strict type (OpenAI, Azure OpenAI, Anthropic, Bedrock,
  Gemini, Vertex Gemini, Mistral, jlama) **without** a custom `baseUrl` whose endpoint never sends a finish reason now
  fails every streamed turn until the task sets `streaming.requireFinishReason: false` (or the deployment sets
  `eddi.llm.streaming.require-finish-reason=false`). Every other provider (Ollama, the OpenAI-compatible endpoint and
  catalog presets, Hugging Face, OCI) and any task with its own `baseUrl` already accepts a completion without one by
  default, so do not disable the check for those. A deployment that sets `require-finish-reason=true` makes every task
  strict.
- A no-tools streaming task without a `retry` block now makes up to three attempts on a 429/5xx/timeout before the first
  token (it made one).
- A mid-stream error, a malformed frame or a timeout after the first token now fails the turn (`ERROR`, `task_failed`,
  `done` with `error`) instead of storing the fragment. Set `streaming.onFailureAfterText: "keepPartial"` for the old
  behaviour.
- A JSON-formatted (`convertToObject`) no-tools streaming turn — and a cascade's live final step — still streams token by
  token, as before. Only the tool loop's JSON rounds are buffered: such a round may turn out to be a tool call.
- `task_failed.errorType` values change from `timeout`/`transport`/`rate_limit`/`content_filter`/`unknown` to the
  `FailureClass` names; `task_failed.error` is the client-facing digest.
- New `done` field `finishReason`; new `cancelled` event; new conversation-output key `finishReason`. Clients ignore
  unknown events and fields.
- `cancelled` is sent only for a turn somebody stopped (`/cancel`, a cancelling disconnect, a GDPR stop) — recorded on
  the memory before the cancel flag goes up and read again at completion, so a user's stop never reads as a timeout. A turn the
  agent-timeout watchdog or a lost cluster lease interrupted ends with `error` `{"code":"turn_timeout","retryable":true}`
  and no `done`; it was not stored. The stream's own silence backstop also sends `turn_timeout`, but with
  `retryable: false` — that layer cannot know whether the turn was stored, so the client reads the conversation first.
- `finishReason: "empty"` is reported only when the whole turn shows nothing; a turn whose output another task filled
  carries none.

### Decisions

- **Route the no-tools path through the bridge inside `LegacyChatExecutor`** (the review's suggestion) rather than
  teaching the old loop the classifier: one retry loop, one bridge, one set of rules. The cascade's live step keeps one
  attempt and never salvages a partial.
- **`OTHER` counts as a finish reason**; only a missing one is incomplete. langchain4j maps Gemini's
  `MALFORMED_FUNCTION_CALL` and `RECITATION` to `OTHER` too, indistinguishable from a provider's benign unknown
  reason; failing on `OTHER` would fail healthy turns of every provider that adds a reason langchain4j does not know.
- **Empty answers are a flagged `done`, not an error**: thinking-only and tool-only turns are legitimate, and
  `responseValidation.onEmpty` already lets a designer make it an error.
- **The idle limit starts with the first stream event** so a reasoning model's long silence before its first token is
  not cut off.

**Files:** `modules/llm/impl/{AbandonableStreamCall, ToolLoopStreamingChatModel, StreamingLegacyChatExecutor,
StreamPolicy, StreamingSettings, ObservableStreamingChatModel, LlmTask}.java`, `modules/llm/model/{StreamingConfig,
LlmConfiguration}.java`, `engine/lifecycle/internal/LifecycleManager.java`, `engine/internal/RestAgentEngineStreaming.java`,
`engine/internal/{SseChannel, SseStreams, SseResponseHeadersFilter, RestGroupConversation, ConversationService,
ConversationStepRunner}.java`, `engine/memory/{ConversationMemory, IConversationMemory, TurnFinishReason}.java`,
`engine/runtime/{IAgent, internal/Agent, internal/Conversation}.java`, `integrations/openai/RestOpenAiAdapter.java`,
`engine/a2a/RestA2AEndpoint.java`, `configs/shared/CallCancelledException.java`, `modules/llm/impl/{CascadingModelExecutor,
LegacyChatExecutor, AgentExecutionHelper, ToolLoopRunner}.java`, `engine/memory/{MemoryKeys, ConversationMemoryUtilities}.java`, `configs/agents/model/AgentConfiguration.java`,
`configs/shared/RetryConfiguration.java`; docs: `langchain.md`, `llm-resilience.md`, `rest-api-reference.md`,
`conversations.md`, `configuration-reference.md`, `metrics.md`.

**Tests:** `StreamingContractParityTest` (the same scripted provider behaviours through the non-streaming, plain
streaming and tool-loop streaming paths), `AbandonableStreamCallTest`, `ToolLoopStreamingChatModelTest`,
`StreamingLegacyChatExecutorRetryTest` (rewritten: it pinned the salvage and the single attempt),
`LifecycleManagerTaskFailedEventTest`, `ConversationMemoryUtilitiesFinishReasonTest`, `SseChannelLoadTest` (4,000 simulated streams: healthy, stalled, leaving, never reading — bounded buffers, no cross-stream delay, full cleanup), `RestAgentEngineStreamingContractTest`, `RestGroupConversationStreamTransportTest`, `SseResponseHeadersFilterTest`; after
review: `StreamPolicyTest` (provider defaults, overrides both ways, the lenient meter, JSON forwarding, no credentials in
the warning), `CascadingModelExecutorCancelTest`, `LegacyChatExecutorCancelTest`, the late-handle and event-driven-wake
cases in `AbandonableStreamCallTest`, cancel before an attempt / during a backoff / during a `Retry-After` in
`RetryConfigurationTest` (whose `canBeSwitchedOff` no longer races a 200 ms hint against a 150 ms bound),
`ConversationMemoryTest` (cancel versus abandon), and in `SseChannelLoadTest` a throwing sink, the shutdown event,
`/v1` and A2A slots and concurrent senders whose writes complete on other threads, some exceptionally; a mass disconnect
through the bounded pool in `RestAgentEngineStreamingContractTest`. Adjusted where tests pinned the old outcome.

### Review follow-up (same branch, 2026-11-28)

- **Model paths.** `maxAttempts <= 0` makes one attempt again; a JSON-format stream that failed after its first token is
  not re-sent without the format; a timeout before any text reaches an active `onStreamingTimeout` policy once the
  retries are spent; the cascade's buffered calls honour the turn's cancel; a cancel's wake is no longer reported as a
  completed provider call; `onCancel` runs each registration once; a streamed resumed answer records its finish
  reason; both snapshot projections normalise `finishReason`.
- **Transport.** A2A maps the shared stream cap's 503 to its busy answer (with the cap's `Retry-After`) and counts a
  drain that timed out or was interrupted as failed; group streams start keep-alive only after admission, end a
  continuation whose worker threw an `Error`, and get `group_error` on shutdown; a disconnect is signalled only by
  the path that won the close; a client gone before the first event releases its slot at once (its turn is still
  cancelled by its own first event); the backstop waits for the next tick instead of blocking the shared ticker on a
  producer's write lock; the node byte reservation is a compare-and-set; `resume()` reports generation finished; a
  resume admission ended by an `Error` releases its slot.
- **Second round (2026-11-29).** A zero-backoff retry wait no longer retries on an interrupted thread: the sliced
  wait returned before any sleep, so it never saw the interrupt that `main`'s plain `Thread.sleep(0)` still threw
  on; a turn cancelled while it waits to retry a timed-out stream propagates the
  cancel instead of being handed to `onStreamingTimeout` as an empty timeout; a stream closed at its pending-event
  bound by stalled keep-alives before its first event signals the disconnect on its turn's first send, as a client
  gone before the first event already did.
- **Third round (2026-12-01).** The review findings the earlier rounds had left open:
  - **Bytes on the wire.** `max-pending-bytes` and `max-pending-bytes-total` count each event at its UTF-8 size plus
    its SSE framing (`SseChannel.frameBytes`, an upper bound), not its `String` length: 400,000 CJK characters are
    1.2 MB on the wire and no longer pass a 1 MiB stream bound. Keep-alive comments are counted the same way.
  - **One atomic reservation.** The per-stream byte check and the reservation are one compare-and-set
    (`SseChannel.reserve`), after the node budget, so two concurrent writes cannot both pass against the same count,
    and keep-alive frames take the per-stream limit too (a stalled silent stream is closed at its byte bound).
  - **The terminal claimant owns the close.** A path that loses `tryMarkTerminal` (shutdown, the silence backstop,
    a completion or error that came second) neither writes nor closes, so it can no longer cut off the claimant
    between its claim and its frame; every claimant closes in a `finally` that starts at the claim. A transport
    failure still closes an unusable sink.
  - **Slot start and expiry compete.** `SseStreams.Slot.bodyStarted()` is a compare-and-set against the leak
    guard's expiry: a `/v1` or A2A body that starts after its slot expired writes nothing, and the endpoint's
    `onExpired` cleanup runs once, off the shared ticker (`/v1` abandons the prepared turn, ending a stateless
    turn's conversation; an A2A task was already submitted and settles itself).
  - **A bounded disconnect queue.** `eddi.streaming.disconnect-queue-capacity` (10,000) bounds the queued store work
    behind `disconnect-concurrency`. A cancel that finds it full is dropped and counted
    (`eddi.streaming.disconnect_dropped`); its turn's cancel flag was already raised, so the turn still stops and
    settles its own state. Never run on the caller, which is a provider callback or the shared ticker.
    The counter is charted on the Full Metrics Reference dashboard (Streaming transport row, "Disconnect
    cancels dropped"); the configuration reference names it by its Prometheus series,
    `eddi_streaming_disconnect_dropped_total`, since a dotted `eddi.…` name there reads as a property.
  - **The disconnect cancel is bound to its turn.** The service reports each streamed turn's memory to its stream
    (`onTurnBound`, also on a resume); the immediate signal (`signalLocalTurn`) and the queued store work
    (`cancelLocalTurn`) act on that turn only and do nothing once it no longer runs, so a cancel that waited in the
    queue can no longer stop the conversation's next turn or take its pause. The queued part writes no conversation
    state at all: a flag-cancelled resume now settles its own `IN_PROGRESS` to `EXECUTION_INTERRUPTED` by
    compare-and-set, as a say turn already did, instead of leaving it to its canceller. A stream with no bound turn
    cancels nothing.
  - **A duplicate learns its turn was cancelled.** The idempotency outcome carries `cancelRequested`, so a request
    waiting on the same key as a cancelled turn gets `cancelled`, like the owner, not a retryable `turn_timeout`.
    The plain (non-streaming) owner reports it too.
  - **The effective provider decides the finish-reason default.** `StreamPolicy` takes the provider type after
    global-variable resolution and the templated parameters the stream was built with: the no-tools path, the tool
    loop's bridge, a cascade's live final step and a resumed cascade step. An explicit `requireFinishReason` still
    wins.
  - **A live final cascade step that fails after text fails the turn.** The earlier step's answer used to be
    returned instead, but a `/v1` client had already appended the failed step's deltas and gets no snapshot, so it
    saw one answer and the conversation stored another. A failure before any text still falls back.
  - Also: the cascade's live stream is bounded by the turn deadline minus its reserve; `/v1` slots are released as
    failed unless the turn ended with its answer or pause; the Full Metrics dashboard shows per-node stream totals
    next to the per-kind deployment totals; four test-hygiene nitpicks.

### Left open

- **Abandoned calls are not charged** (see above). Charging them needs the usage of a stream that never completed —
  an estimate from the forwarded text, or a provider usage API — and a decision on whether an estimate may count
  against a tenant budget.
- **Input loss on a cancelling disconnect** stays until the turn journal lands.
- **Merging with `fix/turn-not-stored-reported-done`.** Both branches touch `RestAgentEngineStreaming`. When the second
  one merges:
  - keep this branch's opaque error shape (`{"message":"Internal server error","code":"internal_error","retryable":false,"correlationId":…}`)
    and its `typedError(message, code, retryable)`;
  - keep that branch's per-reason `retryable` for `turn_not_stored`, passed explicitly through
    `typedError(…, retryable)` — do not add `turn_not_stored` to `RETRYABLE_ERROR_CODES`, which is for codes whose
    answer never depends on the turn;
  - close such a stream as `SseChannel.CloseReason.FAILED` (or add a `NOT_STORED` reason, with its `reason` tag in
    `docs/metrics.md`), never `COMPLETED`;
  - a deferred `done` or `turn_not_stored` must claim the terminal through `SseChannel.tryMarkTerminal` like every
    other terminal event;
  - this branch decides `turn_timeout` `retryable: true` from the turn's cancel flag read at snapshot conversion, before
    the persist decision; if that branch moves conversion or delivery after the write, `retryable` must come from the
    write outcome instead (its per-reason value). `server_shutdown` (may be stored) and lease loss (certainly not
    stored) are the two cases its per-reason `retryable` should own;
  - this branch already guarantees the two things that branch relies on: a disconnect after `onGenerationFinished`
    neither cancels nor discards the turn, and the silence backstop never announces `turn_timeout` as retryable.

## 🐛 fix(streaming): four follow-up races from review (2026-12-02)

Repo: EDDI, branch `fix/streaming-contract`. Merged `origin/main` (its by-value credential scrubber now also applies to
`LifecycleManager.clientFailureDigest`, so the stream's `task_failed` text and the turn's `error.message` are scrubbed
alike), then closed four races CodeRabbit found in the earlier fixes.

- **A disconnect cancel's continuation withdrawal is fenced against a later turn.** `ConversationHitlService.cancelLocalTurn`
  checks the turn's identity, raises its flag and withdraws continuations inside `inFlightConversations.computeIfPresent`.
  A later turn registers before its body runs, so it cannot register, run and arm a continuation between the check and
  the delete. A cancelled turn never arms one itself.
- **A write refused by its own stream never sheds another.** `SseChannel.send` takes the per-stream byte limit
  atomically before the node budget; a refused node reservation undoes it (`unreserve`, which puts back bytes a
  concurrent close returned). `SseStreams.makeRoomFor` compares the requester by what it held before the write.
- **Group terminal frames use the terminal claim.** Every group callback and refusal path that writes a terminal frame
  goes through `RestGroupConversation.endStream`: it claims `SseChannel.tryMarkTerminal`, writes and closes in a
  `finally`; a loser neither writes nor closes. A node shutdown can no longer add a `group_error` after a
  `group_complete`, nor have its own frame cut off.
- **A live final cascade step that times out after text fails the turn.** A provider that forwards text and then blocks
  never reaches the bridge's await, so only the cascade's step timeout ends it, and that path returned the earlier best
  answer. The live step's sink is wrapped in `TextObservingEventSink`; when it forwarded text, the timeout fails the
  turn as the post-text failure path does. [model-cascade.md](../model-cascade.md) says so.

## 🐛 fix(streaming): three more review races, and a dashboard id clash with main (2026-12-03)

Repo: EDDI, branch `fix/streaming-contract`. Merged `origin/main`, whose Slack panel took Grafana id 470 in
`eddi-full-metrics-dashboard.json`; this branch's "Open SSE streams by kind" panel moves to 476 (source and the k8s
copy, via `scripts/sync-monitoring-assets.py`), which `MetricsDashboardCoverageTest.panelIdsAreUnique` failed on.

- **A close never returns bytes that have not reached the node budget.** `SseChannel` packs two counts into one
  atomic word: the bytes counted against the stream's own limit, and which of those are not yet reserved in the node
  budget. A close returns only the budgeted part; a write that finds the stream closed at its `commit` gives its own
  bytes back, and one whose node reservation is refused after a close sheds nobody. `SseStreams.makeRoomFor` compares
  streams by `budgetedBytes()`; `restorePendingBytes` is gone. Heartbeats take the same reserve/commit path.
- **A late token of an abandoned cascade step is fenced.** `TextObservingEventSink.fence()` stops all forwarding
  under a per-sink lock and reports whether text went out; the cascade's timeout and failure paths fence the live
  step's sink before choosing between failing the turn and the earlier answer, so a provider that ignores the cancel
  cannot send its first token next to that answer.
- **The disconnect cancel's withdrawal is fenced across nodes.** `cancelLocalTurn` withdraws the shared continuation
  schedules only while the bound turn's lease is not lost; a lease-lost turn only gets its flag, since another node may
  already have armed a later turn's continuation.
- `CascadingModelExecutorCoverageTest.durationCeiling_returnsBest` gets wider margins (300 ms budget, 200 ms step 0).


## 🐛 fix(streaming): no fallback after streamed text, a fence that never waits on the client, a lease-lost resume restores its pause (2026-12-04)

Repo: EDDI, branch `fix/streaming-contract`. CodeRabbit's review of `6c66711b63`.

- **A failure after text reached the client fails the turn, `onError: fallback` included.** `LlmTask` wraps the
  memory's event sink in a `TextObservingEventSink` for each task's model phase (and for the resumed one), so it
  knows whether text went out through any path — its own emission, the streaming bridges, the tool loop or a
  cascade's live step. A failure after that is no longer absorbed by the fallback, which used to be appended to the
  partial tokens while the stored answer held only the fallback. The sink is put back when the task ends.
- **The cascade's fence never waits on a blocked client write.** `TextObservingEventSink` decides each forward under
  its lock (fenced or not, text or not) and calls the delegate after releasing it; the `/v1` delegate flushes every
  frame to the socket, so a client that stopped reading used to hold the fence past the step's deadline. A fence
  that returns `false` means no text was or ever will be forwarded; `true` means text was admitted, and the turn
  fails.
- **A lease-lost resume is not settled as a cancel.** Its lease callback abandons the memory (as the say path does)
  instead of raising a caller cancel, and the completion leaves the state alone when the lease is lost, so the
  fenced restore of the pause still finds `IN_PROGRESS` and re-arms the timeout. A caller's cancel of a leased resume
  settles `IN_PROGRESS` with the fenced compare-and-set, so it never ends a successor's turn.
- **The `/v1` stream-cap refusal is an OpenAI error.** `503` with `capacity_exceeded` and the cap's own jittered
  `Retry-After`, instead of EDDI's native body that OpenAI SDKs and Open WebUI cannot parse.
- **A keyed duplicate of a cancelled turn hears the cancel.** The plain path's `SnapshotSink` forwards
  `onCancelRequested` before `onComplete`, as the owner and the streaming duplicate already did.
- Docs: `done` is the terminal event of a turn that ran to its end, `error` that of the watchdog, lease, backstop and
  shutdown paths ([langchain](../langchain.md#the-streaming-contract)); the per-stream buffer settings name the
  streams they bound ([configuration reference](../configuration-reference.md)); a stalled `/v1` or A2A client holds
  its slot until the HTTP idle timeout; the cascade's live-step bounds are rewritten from the code
  ([model cascade](../model-cascade.md)). Two cascade tests are renamed to what they assert.

## 🐛 fix(streaming): a validation fallback never replaces streamed text, a cancelled resume says interrupted, A2A streams capped (2026-12-04)

Repo: EDDI, branch `fix/streaming-contract`. CodeRabbit's review of `277ff99e99`.

- **A `responseValidation` policy that can replace the answer buffers it.** `fallback` on `onTruncation`,
  `onContentFilter` or `onRefusal` (under `convertToObject` also `onInvalidJson` / `onSchemaMismatch`), or `error`
  on one of them with `onError: fallback`, now buffers the task in `LlmTask` (live path, HITL resume and the
  cascade's live final step) like a task that may re-ask. Before, the tool loop's new `warning: truncated` made such
  a fallback reachable after streamed text: the client kept the model's text while the fallback was stored.
  `onEmpty` and `onStreamingTimeout` do not buffer (the replaced answer is empty, and only a streamed call can time
  out that way; a timeout fallback after a streamed partial still leaves the partial on screen, documented). A validation `error` after text reached the client is no longer absorbed by `onError: fallback` either; it
  fails the turn as a model failure after streamed text does
  ([the streaming contract](../langchain.md#the-streaming-contract)).
- **A resume cancelled between its tasks is delivered as `EXECUTION_INTERRUPTED`.** `ConversationHitlService`'s
  resume callback calls `reportCancelledTurnAsInterrupted` before delivering, as the say path does, so the client
  and the state cache no longer hear `ENDED` while the store records `EXECUTION_INTERRUPTED`; a conversation
  another caller really ended keeps `ENDED`.
- **The group stream's shutdown event is `retryable: false`.** The stream is the POST that started the discussion
  (or queued a continuation); closing it withdraws nothing, so resending could start a second discussion. The
  message now says to read the group conversation first
  ([REST API reference](../rest-api-reference.md)).
- **A2A streams have a cap of their own.** `SseStreams.acquireSlot` takes an optional per-kind limit, and an A2A
  `message/stream` holds at most `eddi.a2a.max-concurrent-requests` slots: its body writes through a blocking
  response, so a peer that stopped reading kept its slot and a thread after the task released its in-flight permit,
  and enough of them could take the node's whole stream capacity for the HTTP idle timeout
  ([A2A protocol](../a2a-protocol.md#the-in-flight-bound)). `/v1` was already bounded by its permit.
- Docs: the node-wide byte budget is described as soft (writes in flight can pass it), and the resilience page's
  "a failure after text fails the turn" names the `keepPartial` exception ([LLM resilience](../llm-resilience.md)).
