## 🐛 fix(engine): a turn is never reported done unless it was stored (2026-11-18)

**Repo:** EDDI (`fix/turn-not-stored-reported-done`)

### What changed and why

The November 2026 review (findings A1, A2, A5, A6, A9, A11, A12, A13; live L1, L6, L10, P2, P3, M1) showed that a
say turn was answered **before** it was written. When the write then failed — a MongoDB document over 16 MB, a
PostgreSQL data error, a cluster fence, a revision conflict, any unchecked driver exception — the caller had a `200`
with the answer and `READY`, the step did not exist, and an unchecked exception even bypassed the "forget this turn"
handling. Six turns in a row were lost this way in the live test.

- **Reply after the write.** `ConversationService#completeTurn` now defers the delivery of every say turn (it did so
  for pauses only) through [`DeferredDelivery`](../../src/main/java/ai/labs/eddi/engine/internal/DeferredDelivery.java);
  `ConversationStepRunner` delivers it once the write's outcome is known. Every exception of the write — checked or
  unchecked — forgets the turn for `Idempotency-Key` replays, marks the conversation `ERROR` (except after a conflict or
  a fence, whose winner owns the document), is counted as `eddi_turn_not_stored_total{reason}` and logged with the
  conversation, agent and reason. A streamed pipeline failure is still reported after the final snapshot.
- **The caller is told.** [`TurnNotStored`](../../src/main/java/ai/labs/eddi/engine/internal/TurnNotStored.java)
  classifies the failure (`conversation_too_large` for MongoDB codes 10334/17419, `BsonMaximumSizeExceededException`,
  PostgreSQL SQLSTATE class 54 and the size guard; `data_rejected` for SQLSTATE class 22; `conflict`; `fenced`;
  `store_failure`) into `error.code` `TURN_NOT_STORED` with a fixed message — no driver text. The REST say/rerun
  answers `507`/`422`/`409`/`503` (with `Retry-After` when retrying helps) and never `200`; a stream ends with an
  `error` event `{"code":"turn_not_stored","reason":…}` instead of `done`; every other surface gets the turn as `ERROR`
  with that error.
- **Size guard (A2).** `eddi.conversations.max-document-bytes` (default 14 MiB) is checked before every conversation
  write on both backends by [`ConversationDocumentSize`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationDocumentSize.java),
  an estimate that walks the snapshot (UTF-8 lengths, per-field overhead) instead of serialising it; over it, the write
  is refused with `ConversationTooLargeException` and reported as above. What is stored is unchanged.
- **Long-term memories after the write (A5).** `Conversation` no longer upserts changed `longTerm` properties inside the
  pipeline: it hands the write to the committer (`IConversationMemory#deferUntilCommitted`), which runs it right after a
  successful store (say, start and resume). A turn that is not stored writes no user memories; a failed upsert is made up by the next
  turn (see the follow-up entry below).
- **Engine keys are not memories (A6).** `IUserMemoryStore.isEngineKey` (`conversation:*`) joins the GDPR prefix in
  `rejectReservedKey`, so both stores, REST, MCP, the `rememberFact` tool, the property setter's write-back, Dream and
  the legacy migration refuse or skip them; an entry stored earlier is ignored when memories are loaded.
- **Smaller state fixes.** Undo/redo on an `ENDED` conversation change nothing and answer `410` (A9);
  `endConversation` on an unknown id answers `404`, and the sync timeout's `408` carries a JSON body (A11); a turn on an
  agent whose deployment failed answers instead of a `500` from the placeholder (A12): `503` `agent_deployment_failed`
  for a failure on the server (a store error, a deleted agent or configuration), `404` "Agent is not deployed or not
  ready" for a refused vault grant (see the third review entry below); the "Error while processing user input" log line names the state the conversation really
  has (A13).

### Behaviour an upgrader notices

- Every say answer waits for its write (one store round trip of latency).
- A failed write is a non-`200` answer (REST) or an `error` stream event — clients that treated every `200` as stored
  were wrong before; now they are told.
- A conversation over 14 MiB refuses further turns (`507`); raise or disable the property if needed.
- `conversation:*` user memories can no longer be written; existing ones are ignored.

**Files:** `ConversationService`, `ConversationStepRunner`, `ConversationHitlService`, `DeferredDelivery`,
`TurnNotStored`, `RestAgentEngine`, `RestAgentEngineStreaming`, `Conversation`, `ConversationMemory`,
`IConversationMemory`, `ConversationDocumentSize`, `ConversationTooLargeException`, `IUserMemoryStore`,
`UserMemoryTool`, `RestUserMemoryStore`, `RestPropertiesStore`, `McpMemoryTools`, `DreamService`,
`PropertiesMigrationService`; docs [conversation-memory](../conversation-memory.md#when-a-turn-is-not-stored),
[configuration-reference](../configuration-reference.md), [metrics](../metrics.md),
[rest-api-reference](../rest-api-reference.md), [user-memory](../user-memory.md), `AGENTS.md`.

### Left open

- The HITL resume path still answers before its write (its long-term writes now wait for it).
- `/status` during a running turn (A10), the storage diet (A3/A4), NUL stripping on PostgreSQL and streaming
  finish-reason semantics are separate branches.

## 🐛 fix(engine): review follow-up — start-turn memories, no "done" without a confirmed write (2026-11-18)

**Repo:** EDDI (`fix/turn-not-stored-reported-done`)

### What changed and why

An independent review of the branch found one regression and eight gaps.

- **Start-turn memories (M1).** Long-term properties set by the `CONVERSATION_START` turn were never written: the
  start path stores the conversation but did not run the deferred write. The deferred write now runs inside the
  runner's store methods (`ConversationStepRunner#commitDeferredWork`), so every path that stores a turn — say, start,
  resume — runs it. A write dropped with an unstored turn is counted
  (`eddi_turn_long_term_writes_total{outcome="discarded"}`).
- **Durable owed markers (S5).** The stored document keeps `pendingLongTermWrites` until the user-memory write has
  succeeded; then a second, conditional write clears them. A failed write no longer marks a stored turn `ERROR` (that
  made schedules, A2A and `/v1` retry a stored turn); it is counted (`outcome="failed"`) and the next turn makes it up.
- **Never "done" without a confirmed write (S1, S2).** The backstop delivery (watchdog gave up during the write, a
  failure after the answer, a dropped turn) now reports `outcome_unknown` or `fenced`, never the answer; a turn whose
  lease was lost reports `fenced`.
- **Dead letters (S3).** Lease-lost, fenced and conflict dead letters are marked `answeredRetry` (not replayable):
  their callers were told to send the turn again.
- **No answer on any surface (S4).** A not-stored snapshot carries no outputs, steps or properties
  (`TurnNotStored.withoutAnswer`), so MCP, Slack, the sub-agent tools and group members cannot present it as a reply;
  Slack posts the error text, MCP adds the `error`.
- **Size limit at admission (S6).** A conversation already over `eddi.conversations.max-document-bytes` is refused
  before the pipeline runs (507 `CONVERSATION_TOO_LARGE`; stream code `conversation_too_large`, added to the UI's
  pre-turn refusal codes). Undo/redo and the resume of a pending approval are no longer size-guarded.
  **PostgreSQL:** conversations there had no size limit before; one over 14 MiB now refuses new turns.
- **Size estimate calibrated (S7)** against the BSON the MongoDB store writes (field names, ISO timestamps): never
  below it, at most 35% above, in a test.
- **Wording (S8).** `store_failure` (database did not confirm) and `outcome_unknown` say the turn *may* not have been
  stored and are not retryable; a conflict with an end answers 410 `conversation_ended`.

### Left open

- The HITL resume path still answers before its own write (documented in conversation-memory.md).
- UI: a "not saved — retry" affordance for `turn_not_stored` (the error is shown; the partial answer stays on screen).

## 🐛 fix(engine): second review — no stale long-term writes, late writes fenced (2026-11-18)

**Repo:** EDDI (`fix/turn-not-stored-reported-done`)

### What changed and why

- **Start turn (F1).** The store's id is put on the memory of a new conversation, so the start turn's owed markers are
  cleared like any turn's (before, its first say turn re-wrote them and could overwrite a newer value).
- **Make-up writes yield (F4).** An owed key now carries the time this conversation changed it
  (`pendingLongTermWritesSince`, a new field of the stored conversation; older documents read it as empty). A write
  that makes up for an earlier turn reads the user memory store first and leaves a value that is already equal, or
  newer than that time, alone (`eddi_turn_long_term_writes_total{outcome="skipped_newer"}`). A key changed in the
  current turn keeps last-writer-wins.
- **Late writes are fenced (F2).** On a single node every turn now writes with the fencing token of the document it
  loaded; when the watchdog gives up on a turn whose write is still running, the document's fence is raised above
  that token (one write, on that path only), so the late write is refused instead of landing next to the caller's
  retry. The next turn on the node writes with the raised token.
- **Marker clean-up after the answer (F3).** The conditional clearing write runs after the caller has its answer; a
  miss is benign (no WARN, not counted as a conflict).
- **One claim per delivery (F5).** A not-stored delivery claims the turn's answer with one compare-and-set, and only
  the claimant counts it.
- **Channel-neutral texts (F9)** for Slack and tool results; the REST messages are unchanged.
- **Calibration (F13)** also covers non-ASCII text, numbers, nested values, properties and a redo cache.

### Behaviour an upgrader notices

- A say turn's answer waits for the conversation write and, when long-term properties changed, for the user-memory
  write.
- Single-node conversations get a `_fence` field: 0, raised by one for each write the watchdog abandons. When such a
  deployment later switches to cluster mode, a turn writes with its lease's fencing token, which is the NATS KV
  revision of the lease bucket (its stream sequence: it starts at 1 on a fresh bucket and grows with every lease
  write, heartbeat and release of any conversation). A conversation whose stored fence is above that token (it had
  two or more abandoned writes and its turn takes one of the very first leases) is answered `fenced` (retryable) until
  the bucket's revision passes it — normally within the first few lease operations, i.e. seconds.

### Left open

- In a cluster the late write of an abandoned turn is fenced only when the conversation's next turn starts (that turn
  raises the fence); between the two it can still land.
- In NATS degraded mode (several nodes, no leases) a fence raised on one node is not known to another: that node's next
  turn of the conversation is refused as `fenced` once and succeeds after a reload.
- The size check at admission walks the stored snapshot once more per turn (an estimate walk, no serialisation): about 95 ms for a 16 MB document of 2,000 steps x 30 results on a desktop JVM, so roughly 190 ms per turn at that size with the write-time check; small conversations cost well under a millisecond.
- The scheduler and continuations still treat a refused over-limit conversation like any failure (retry); that is
  another branch.

## 🧪 test(engine): delivery-order tests pin "answered after the write" (2026-11-18)

**Repo:** EDDI (`fix/turn-not-stored-reported-done`)

### What changed and why

Three tests of `PausedTurnDeliveryOrderTest` failed on this branch. They pinned what the branch removes on purpose,
so the tests were rewritten, not the engine:

- `nonPause_deliveredBeforePersist_unchanged` and `nonPause_doneBeforePersist_unchanged` required a turn that does not
  pause to be answered from the pipeline callback, before its write. Now `nonPause_deliveredAfterPersist` and
  `nonPause_doneAfterPersist` pin the opposite: the write first, then one `READY` answer with no error (one `done`, no
  `error` event on a stream).
- `pause_runtimeFailure_flushesOnce` expected a paused turn that the runtime routed to `onFailure` to be answered with
  the stored `READY`. That path never reaches its write (BaseRuntime fires `onComplete` or `onFailure`, never both),
  so the turn is not stored and answering `READY` would report it as done. `pause_runtimeFailure_reportsNotStoredOnce`
  pins the answer: once, `ERROR` with `TURN_NOT_STORED` / `outcome_unknown`, no outputs, nothing written, no
  `AWAITING_HUMAN` cached, counted once. A new streaming twin (`pause_runtimeFailure_errorEventOnce`) pins one `error`
  event, no `done` and `ERROR` recorded for a failure that is not an abandonment.

### Design decisions

- `outcome_unknown` stays the reason of the `onFailure` backstop although that turn is certainly not stored: for a
  turn the watchdog abandoned, that backstop races the task's own one, which cannot know whether the write landed, so
  a more precise reason would depend on which one wins. The `Reason` Javadoc and
  [conversation-memory](../conversation-memory.md#when-a-turn-is-not-stored) now say so.
- [hitl.md](../hitl.md) no longer says ordinary turns are answered before their write, and says what the caller of a
  paused turn that was not stored receives.

### Review follow-ups (CodeRabbit)

- A pause commit refused by the conditional store (a concurrent end, cancel or rewrite) is now reported as not stored
  (`conversation_ended` when the stored state is `ENDED`, otherwise `conflict`) instead of a completed turn carrying
  the winner's state; its idempotency entry is forgotten like any other unstored turn.
- A turn the runtime refuses no longer consumes the remembered raised fence: a queued turn that was loaded before the
  raise still writes with it. The entry is dropped only once the runtime accepted the turn, and only if it is still
  the value that turn used.
- `DeferredDelivery.runAfterDelivery` queues behind the whole claimed delivery, callback included, not only behind the
  pending claim; a failure report can no longer overtake the terminal `turn_not_stored` event.
- `ConversationDocumentSize` no longer counts a subtree below its depth cutoff as one scalar: a snapshot nested deeper
  than 64 containers is estimated as `Long.MAX_VALUE`, so both backends refuse it while the limit is enabled.
- Owed long-term writes are checked against a newer stored value in every recovery state (a paused or errored
  conversation had an empty baseline, which made every owed key look changed in the current turn); the comparison uses
  the decoded values, not their text, so `["a, b"]` and `["a", "b"]` differ.
- The sub-agent tool no longer says an initial message "was not stored" when storage was not confirmed; the docs for
  the not-stored reasons, the SSE error event and a paused turn say that `store_failure` and `outcome_unknown` may
  have been stored and must be read before retrying.

### Second review round

- The remembered raised fence is no longer dropped when the runtime accepts a turn; it expires by retention, so a
  queued turn behind a turn that wrote nothing still writes with it.
- A turn abandoned by the watchdog is reported as abandoned even when the state read after the cancel throws, so the
  late-write fence still runs.
- A cancelled or abandoned turn whose interrupt state did not land (the store still shows `READY`) is answered
  `turn_not_stored` / `outcome_unknown`, not as a finished turn. A turn that was not stored no longer feeds the
  `OUTPUT_MATCH` clean-turn hook.
- The size estimate counts depth through nested properties; an owed marker saved without a time stays "old".
- Docs: the size estimate is calibrated on fixtures, the single-node fence holds only when the store confirms it, a
  cancel racing the write does not remove a committed turn, and a resume that does not re-pause is answered before its
  write.

## 🐛 fix(engine): third review — a stored turn is never marked interrupted, start memories wait for the descriptor (2026-11-27)

**Repo:** EDDI (`fix/turn-not-stored-reported-done`)

### What changed and why

- **A deadline that runs out after the write.** The agent timeout can expire in a turn's completion callback, after the
  snapshot was stored, while the deferred long-term memory write runs. The watchdog then wrote `EXECUTION_INTERRUPTED`
  over the `READY` the turn had stored. `ConversationStepRunner#awaitTurn` now takes the turn's `committed` flag and
  leaves a stored turn's state alone; the cancel still goes out, so an interrupted long-term write is owed and made up
  by the next turn. A HITL resume records its commit through a new `onStored` hook of
  `storeConversationMemoryIfState`, which runs after the write and before the deferred writes.
- **Start-turn memories wait for the descriptor.** A greeting's long-term memories used to be written right after
  the snapshot insert; when the descriptor write then failed, the conversation was discarded but the memories stayed.
  `startConversation` now stores the snapshot without them (`storeOnly`), runs them
  (`ConversationStepRunner#commitDeferredWork`) once the descriptor exists, and drops them
  (`discardDeferredWork`, counted as `discarded`) when it does not.
- **"Already stored" means the same destination.** An owed make-up write is skipped only when the stored row has the
  same value **and** the same visibility, and for `group` the same groups (`Conversation#isNewerElsewhere`). A row with
  the right value at `self` no longer cancels an owed move to `group`. The timestamp check is unchanged.
- **A failed deployment is a server fault.** A turn on an `ERROR` deployment placeholder answers `503`
  `agent_deployment_failed` (`IConversationService.AgentDeploymentFailedException`, a subclass of
  `AgentNotReadyException`, so MCP, email, webhooks and the OpenAI bridge still handle it as not-ready). A deployment
  refused for a missing vault grant keeps the `404`. A stream keeps the code `agent_not_ready`.
- **End and undo/redo read the store.** `IConversationService#getStoredConversationState` bypasses the node's state
  cache. `POST /agents/{conversationId}/endConversation` answers `404` for a conversation another
  node deleted, and a refused undo/redo answers `410` for a conversation another node ended, instead of `200`/`409`
  from a stale cached state.

### Not changed

- A contested-memory marker is still lifted when the long-term write is handed off, not per key as each upsert
  succeeds; a write that fails halfway leaves the unwritten key owed but no longer marked contested.

## 🧪 test(engine): review follow-up — the diagnostic-read test proves it reached the read (2026-12-01)

Repo: EDDI, branch `fix/turn-not-stored-reported-done`.

- `ConversationServiceTurnNotStoredTest.conditionalStoreMissSurvivesAFailedDiagnosticRead` now verifies the throwing
  `getConversationState` stub was called, so the test cannot pass on an early `false` that never reaches the failure it
  is about (CodeRabbit nitpick).
- Unused Mockito lambda parameters in `ConversationServiceTurnNotStoredTest` and `PausedTurnDeliveryOrderTest` are
  the unnamed `_` (GitHub Code Quality). Test-only; no behaviour change.

## 🐛 fix(engine): a stored turn is never answered `fenced` by the backstop (2026-12-02)

Repo: EDDI, branch `fix/turn-not-stored-reported-done`.

- **The backstop delivery checks whether the turn was stored, not only the lease.** When the agent timeout ran out
  during a stored turn's long-term memory writes and the lease was lost before the turn task's `finally`,
  `ConversationStepRunner#flushDeferredDelivery` claimed the delivery and answered `409` `fenced` (or `503`
  `outcome_unknown`) for a turn that is in the conversation; a client that retried sent it twice. The completion
  callback now records the commit on the turn's `DeferredDelivery` (`markStored`) right after the write, with
  `AWAITING_HUMAN` for a committed pause, and the backstop uses `deliverUnlessStored`, which reads that flag under the
  same lock as the claim and delivers the stored state instead (CodeRabbit).
- `docs/metrics.md` lists `410` (`conversation_ended`) among the REST statuses of a not-stored turn;
  `docs/rest-api-reference.md` says a turn whose write was confirmed before the timeout ran out is answered with its
  stored state.
- Tests: `DeferredDeliveryTest` (stored, stored without a state, never stored) and
  `ConversationServiceTurnNotStoredTest.timeoutAfterTheWriteDeliversTheStoredTurn` (the race end to end: the long-term
  write outlasts the agent timeout and swallows its interrupt; it failed with `outcome_unknown` before the fix).

## 🐛 fix(engine): a stored pause is recorded before its long-term writes (2026-12-02)

Repo: EDDI, branch `fix/turn-not-stored-reported-done`.

- **The pause commit is recorded the moment the write lands.** The say path's pause store
  (`storeConversationMemoryIfState`) runs the turn's deferred long-term writes before it returns, and the commit was
  only recorded (`committed`, `DeferredDelivery#markStored`) afterwards. A write that outlasted the watchdog left the
  backstop answering `outcome_unknown` for a stored pause. Both are now recorded in the helper's `onStored` hook, which
  runs before the deferred work (CodeRabbit).
- **The M2 cancel re-check samples the flag at the commit.** A cancel that raced the commit still converts the pause
  to `EXECUTION_INTERRUPTED`, as before. The watchdog's own abandonment during the deferred writes no longer does: the
  watchdog leaves a committed pause alone (`ABANDONED_WHILE_PAUSED`), and the backstop has delivered it as
  `AWAITING_HUMAN`. A `/cancel` during the deferred writes converts the stored pause itself (its compare-and-set on
  `AWAITING_HUMAN`); the turn then reads the store and arms nothing, and an answer not yet delivered carries that state.
- The non-pause path did not have the problem: `storeOnly` does not run the deferred work, and the commit is recorded
  before `runDeferredWork`.
- `docs/rest-api-reference.md`: `507` `TURN_NOT_STORED` means storing the turn would have pushed the conversation over
  `eddi.conversations.max-document-bytes` (a smaller turn may still fit), distinct from the admission refusal row.
- Test: `ConversationServiceTurnNotStoredTest.timeoutAfterThePauseWriteDeliversTheStoredPause`.

## 🐛 fix(engine): an unreadable state does not settle a stored pause (2026-12-02)

Repo: EDDI, branch `fix/turn-not-stored-reported-done`.

- When the turn is cancelled during a stored pause's deferred writes, it reads the store to tell the watchdog's cancel
  (the pause stands) from a `/cancel` (the pause was converted). That read used `committedStateOrError`, which turns
  a failed read into `ERROR`; the pause was then taken as settled, and its timeout, counter and commit event were
  skipped while the store may still hold `AWAITING_HUMAN`. It now uses `committedStateOrNull`: only a state the store
  confirms other than `AWAITING_HUMAN` suppresses the setup, and an unreadable one completes it (a timeout armed for a
  pause that is gone finds nothing to decide) (CodeRabbit).
- Test: `ConversationServiceTurnNotStoredTest.unreadableStateAfterTheWatchdogCancelCompletesThePauseSetup`.

## 🐛 fix(engine): turn-not-stored races closed after the main merge review (2026-12-05)

Repo: EDDI, branch `fix/turn-not-stored-reported-done`. Findings of CodeRabbit's review of the merge of `main`.

- **Keyed streams.** A streamed owner whose turn was not stored used to *abandon* its idempotency key, which made every
  request waiting on that key run the input again, although a `store_failure` or `outcome_unknown` write may have
  landed. The owner now completes the key with its answer-less snapshot (carried on `TurnNotStoredException`); a
  waiting stream ends with the same `turn_not_stored` error event, and `RestAgentEngineStreaming` never turns a
  not-stored snapshot into `done`. The snapshot is `ERROR`, so it is not kept for replay.
- **Store-call gate** (`DeferredDelivery#beginWrite`). The backstop answers `fenced` only while no store call of the
  turn has started, decided under its claim lock, and refuses any store call from then on; a store call in flight is
  answered `outcome_unknown`. The watchdog marks a turn `EXECUTION_INTERRUPTED` only when it kept the store call from
  starting (`refuseWriteUnlessStarted`); a write in flight decides the state itself, so a commit after the watchdog's
  state read is never overwritten.
- **Fence read with the state.** `StateAndRevision` carries the stored `_fence` (both stores project it), and a
  single-node turn writes with the largest of its loaded, remembered and stored fence, so an evicted or expired
  `raisedFences` entry no longer makes a queued turn's write fail after its model work.
- **Merged appends re-check the size limit.** A size-guarded append that is re-applied on top of another turn's append
  checks the stored document plus its tail (BSON size on MongoDB, JSON text on PostgreSQL) against the limit, bound to
  the revision it measured; over it, `ConversationTooLargeException`.
- **Start endpoint.** A greeting over `eddi.conversations.max-document-bytes` answers `507`
  `{"error":"conversation_too_large",…,"limitBytes":…}` instead of a `500`.
- **Owed writes and contested rows.** `Conversation.isNewerElsewhere` treats a matching row as already written only
  when it is `ACCEPTED`; an older `CONTESTED` row is rewritten, which accepts it.
- Docs: AGENTS.md scopes the "no user memories" guarantee to deferred property writes (tool writes are immediate) and
  names the HITL resume exception; the make-up write is an attempt; `skipped_newer` also counts an already-matching
  value; the size estimate is described as best effort; a `done` after `cancelled` is no proof of storage.
- Not changed: the descriptor's agent version is still moved before the write (ordering from `main`, same exposure for
  every failed write), and an owed write can recreate an entry the user deleted (needs a deletion tombstone) — both
  answered on the PR as follow-ups.
- Tests: `ConversationServiceTurnNotStoredTest` (keyed stream waiter, timeout during the write),
  `DeferredDeliveryTest` (gate), `ConversationStepRunnerLeaseTest.storedFenceIsUsedWithoutARememberedRaise`,
  `MongoConversationMemoryStoreTest` / `PostgresConversationMemoryStoreTest` (merged append re-check, fence read),
  `RestAgentEngineConfigurationRefusalTest` (507 start), `ConversationLongTermPersistenceTest` (contested row).
