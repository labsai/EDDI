## ⚡ refactor(engine): optional throttle for the lastModifiedOn stamp (2026-12-16)

**Repo:** EDDI (`refactor/perf-turn-bookkeeping`)

### What changed and why

- **New `eddi.conversations.last-modified-min-interval-seconds`** (default `0` = stamp
  every turn, as before). Every say turn stamps the conversation descriptor's
  `lastModifiedOn`, one database write per turn. Above 0, a conversation this instance
  stamped successfully within the interval is not stamped again: a bounded Caffeine
  record (20,000 conversations; the interval runs from the clock reading taken before the stamp was sent, so a slow write does not stretch it) in
  `ConversationDescriptorStore`, so both backends share it. A failed stamp, or one that
  found no live descriptor, is not recorded, so the next turn retries; the first turn an
  instance runs for a conversation always stamps. Bound: the stored value trails the
  last turn by less than the interval (no trailing stamp). Four readers see the lag: the
  listings that sort on it, the ended-conversation retention sweep
  (`RestConversationStore`), the rating window (`RestConversationRating.requireWithinWindow`,
  which closes up to one interval early) and the `lastInteraction` of a conversation's
  status (`RestConversationStore.lastInteractionOf`). The idle sweep ages conversations
  by their own step timestamps and is not affected.
- **The stamp stays where it was**, in the turn's completion callback before the
  conversation write and the answer, for every delivered outcome. Moving it after the
  answer was tried on this branch and reverted: the Workforce re-reads the chat list as
  soon as a turn finishes and orders it by `lastModifiedOn`, so a later stamp could show
  a stale order, for one descriptor write of latency and no database work saved.

### Tests

`ConversationServiceLastModifiedStampTest` (one stamp, written before the caller is
answered; the conversation write precedes the answer), `ConversationDescriptorStoreTest`
(10 turns a second apart: 10 stamps at interval 0, 3 at interval 4; per conversation;
failed and missing stamps retried; the configured property applied through
`@PostConstruct`). Mutation-checked: throttle check removed, failed stamps recorded,
property ignored — each fails a test.

**Files:** [`ConversationDescriptorStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationDescriptorStore.java),
[`configuration-reference.md`](../configuration-reference.md)

## ⚡ refactor(engine): ending a conversation reads the previous state in its own write (2026-12-16)

**Repo:** EDDI (`refactor/perf-turn-bookkeeping`)

### What changed and why

- `ConversationService.endConversation` read the stored state (`getConversationState`)
  and then wrote `ENDED` (`setConversationState`): two round trips, and a pause that
  committed between them was missed, so its approval was not audited, its observers
  not told and its bookmark not cleared. The new `IConversationMemoryStore.swapConversationState`
  writes the state and returns the one it replaced in one operation: MongoDB
  `findOneAndUpdate` (returning the document before, projected to the state), PostgreSQL
  one `UPDATE … FROM (SELECT … FOR UPDATE) … RETURNING` that also patches the JSONB copy.
  Narrow like `setConversationState`: no revision bump, no descriptor change. The
  interface default keeps the old read-then-write for any other store.
- Per end of a plain conversation, measured against real databases on the conversation
  collection: MongoDB `find` + `update` become one `findAndModify`, PostgreSQL `SELECT`
  + `UPDATE` become one statement. The other stores the end touches (schedules,
  descriptors, agents, deployments) are unchanged. REST's own existence read before
  the end (the 404) is unchanged too.
- **Not done: skipping the schedule clean-up for conversations that never armed
  anything.** Two blocking paths. (1) A cancelled turn that is never stored can create a
  standalone sub-agent that only its discarded memory names (`ConversationService.tearDownSubAgentsOfCommittedEnd`
  Javadoc), so no flag written with the conversation can record it. (2) During a
  rolling deploy an N-1 node keeps an unknown top-level field on a MongoDB append (the
  mapper ignores unknown properties, `SerializationCustomizer`, and the append unsets
  only `TOP_LEVEL_KEYS`, `ConversationMemoryStore.appendConversationSteps`) and then arms
  a continuation after that commit (`armIfDecided`) without writing the flag: "tracking
  present, flag absent" would skip a delete that is needed. (The PostgreSQL append
  rewrites the top-level fields and would drop the field, the safe direction.)
  `compatibilityGeneration` is about agent versions, not node software, and cannot serve.

### Investigated, not changed

- **Exact sizes for the size guard** — a semantics change, left for a decision. Each walk
  costs 71–111 µs at an 88 KB document and 545–626 µs at 646 KB (6 alternating rounds
  each), twice per turn; an exact length already known costs nothing. The estimate runs
  5–7% above the BSON size of a loaded document, but at store time it walks the
  snapshot rebuilt from memory, whose history has lost `originWorkflowId` on load
  (`ConversationMemoryUtilities.convertConversationMemorySnapshot` builds `Data` without
  it, and `ConversationStep.storeData` stamps the null current workflow id): at 140 steps
  the store-time estimate (645,335 B) is below the document a MongoDB append actually
  leaves (650,566 B). Exact "loaded size + tail" would therefore refuse some writes
  today's guard admits on long conversations and admit some it refuses on short ones.
  Both stores already compare an exact size plus the tail on a merged append retry.
- **The walk when there is no limit.** `eddi.conversations.max-document-bytes` defaults to
  14,680,064 (`@ConfigProperty` default in `ConversationService`; no other source sets
  it). Set to `0` or below, both walks are already skipped: admission checks
  `maxConversationDocumentBytes > 0` before calling, and
  `ConversationStepRunner.requireWithinDocumentLimit` returns on `limit <= 0` before
  estimating. With a limit far above the document the walk still runs, twice per turn,
  since only the walk says how far below the limit the document is.
- **Possible data bug, not fixed:** a full-document replace (undo, redo, rerun, a HITL
  commit) writes the rebuilt history and so drops `originWorkflowId` from every earlier
  step (the BSON of the replaced 140-step document is 568,057 B against 645,662 B
  loaded). Verified at converter level only.
- **The per-turn access-guard descriptor find** stays: ownership is decided on the
  descriptor's `userId`, a soft delete is known only from where the descriptor is found
  (`ConversationDescriptorMemo.Resolved.archived`, read by `refuseIfSoftDeleted` on every
  non-ENDED turn), the agent `USE` check reads its `agentResource`, and a store failure
  fails closed (403). With auth off the same find would only move to the soft-delete
  check.

### Tests

`ConversationServiceEndedConversationTest.endReadsThePreviousStateInItsWrite` (one
conversation-store call to end a plain conversation; mutation back to read-then-write
fails it); the end tests that stubbed the read now stub the swap. Against real
databases (`MongoConversationEndTest`, `PostgresConversationEndIT`, built on
`ConversationEndHarness`: a `ConversationService` over the real conversation store):
ending a paused conversation returns `AWAITING_HUMAN` from the swap, audits the
terminated approval and clears its bookmark; a pause committed while the end runs is
cleaned up, while the old read-then-write order, replayed over the same store, leaves
the bookmark and audits nothing; and the statements an end of a plain conversation
sends to the conversation collection go from `find` + `update` (MongoDB) /
`SELECT` + `UPDATE` (PostgreSQL) to one `findAndModify` / one `WITH … UPDATE … RETURNING`.
`MongoConversationTurnConcurrencyTest.swapReturnsThePreviousState` and
`PostgresConversationStateSwapIT` (which also reads the JSONB copy) check the store
method itself; `HitlPauseResumeIT.pauseThenEndTerminatesTheApproval` ends a paused
conversation through REST, and the new `PostgresHitlPauseResumeIT` runs that class on
PostgreSQL. Mutations on the real stores, each caught: MongoDB returning the state after
the write (`swapReturnsThePreviousState`, `MongoConversationEndTest` x2), PostgreSQL
returning the new state (`PostgresConversationStateSwapIT`, `PostgresConversationEndIT`
x2), PostgreSQL not patching the JSONB copy (`PostgresConversationStateSwapIT`).

**Files:** [`IConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/IConversationMemoryStore.java),
[`ConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationMemoryStore.java),
[`PostgresConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresConversationMemoryStore.java),
[`ConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java)

## 🐛 fix(engine): review follow-ups to the end-state swap and the stamp throttle (2026-12-16)

**Repo:** EDDI (`refactor/perf-turn-bookkeeping`)

### What changed and why

- **An unknown previous state no longer fails the end after the write.** The swap
  parsed the replaced state with `ConversationState.valueOf` after ENDED was stored, so a
  state this build does not know (one a newer version wrote during a rolling deploy)
  threw out of `endConversationMarked` and skipped the cache update, `markEndedStored`,
  the HITL timeout delete, the continuation disarm and the audit. Both stores now hand the
  raw value to `PreviousConversationState.parse`, which returns `null` for an unknown value
  and logs it at WARN with the raw string; the interface default catches the same failure
  from its separate read and still writes. The caller treats `null` as not awaiting
  approval. An unknown value could be a newer pause-like state, but this version cannot
  tell what its approval looks like, and ENDED is stored either way, so no approval can be
  acted on afterwards; auditing a cancellation of a state it cannot read would write a
  record it cannot vouch for, so the WARN with the raw value is the record.
- **The `lastModifiedOn` stamp is monotonic.** `IResourceStorage.setNumberField` became
  `raiseNumberField`: MongoDB uses a pipeline update that keeps a larger stored number
  (not `$max`, which orders by BSON type and would never raise a stored date or string),
  PostgreSQL a `CASE WHEN jsonb_typeof(...) = 'number' AND ... > ?`. Two stamps that land
  out of order (a turn that moved to another node, a slow write) can no longer move the
  value backwards, at interval 0 as well; with the throttle on, the bound of less than one
  interval behind the last turn now holds across nodes, up to clock differences. Nothing
  reads the field expecting it to fall. Two caveats: a node whose clock runs ahead writes a
  stamp that later, correct stamps no longer lower, so the retention sweep and the rating
  window are off by that skew until real time catches up; and "never backwards" belongs to
  the per-turn stamp, not to the field, since a full descriptor write can still lower it.
- **Dead code:** `ConversationStepRunner.setConversationState` lost its last caller with the
  swap and is removed.

### Tests

On both databases (`MongoConversationEndTest`, `PostgresConversationEndIT`): an unknown
stored state goes through the end (ENDED stored, cache updated, timeout schedule deleted,
nothing audited, nothing thrown) and through the swap (`null`); a pause that tries to
commit after ENDED is stored is refused by the full replace and by the append; a pause
commit and an end released together on two threads, 20 rounds, leave ENDED, no bookmark,
and an audit exactly when the pause landed first (the order of each round is forced
by a latch; see the second review entry below). `DescriptorTouchParityTest.aTouchNeverMovesTheStampBackwards`
on both databases. The PostgreSQL swap with a NULL `conversation_state` or NULL `data` is
not tested because the schema declares both `NOT NULL`.

**Files:** [`PreviousConversationState.java`](../../src/main/java/ai/labs/eddi/engine/memory/PreviousConversationState.java),
[`IResourceStorage.java`](../../src/main/java/ai/labs/eddi/datastore/IResourceStorage.java),
[`MongoResourceStorage.java`](../../src/main/java/ai/labs/eddi/datastore/mongo/MongoResourceStorage.java),
[`PostgresResourceStorage.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresResourceStorage.java)

## 🐛 fix(engine): second review follow-ups to the end-state swap and the stamp (2026-12-17)

**Repo:** EDDI (`refactor/perf-turn-bookkeeping`)

### What changed and why

- **The PostgreSQL stamp never casts a non-number.** The keep-the-larger test is now a
  `CASE` whose first branch takes every value that is not a JSON number
  (`jsonb_typeof(...) IS DISTINCT FROM 'number'`) and whose second, reached only for a
  number, does the `::numeric` cast. `CASE` evaluates its branches in order; the former
  `AND` relied on an evaluation order PostgreSQL does not promise.
- **The descriptor-stamp fallback keeps a later stored value**
  (`ConversationDescriptorStore.updateTimeStampByRewrite`): it skips the rewrite when the
  stored value is not earlier. Neither shipped storage takes this path, and as a
  read-modify-write it is not atomic, which the Javadoc of `raiseNumberField` now says.
- **The default `swapConversationState` absorbs only an unknown state.** It recognises
  `ConversationState.valueOf`'s refusal (`PreviousConversationState.unknownStateIn`), logs
  the raw value through the same sanitiser the stores use, and rethrows every other
  `IllegalArgumentException` before writing, as before.
- **The pause-versus-end race is ordered by latches, not sleeps.** Half the rounds the
  pause waits until the end's swap has stored ENDED (and must be refused), half the end
  waits until the pause's write returned (and must terminate it, audited). The "both
  orders occurred" assertion is gone, since the orders are forced; so are the tests'
  `System.out` lines.
- A stale `{@link #setNumberField}` in `IResourceStorage` and the import order in
  `PostgresConversationMemoryStore` are fixed.

### Tests

`DescriptorTouchParityTest` on both databases: a stored string and a stored date (BSON
date on MongoDB, ISO string on PostgreSQL) are replaced by the stamp, as a number;
two concurrent stamps end at the later one (20 rounds). `PreviousConversationStateTest`:
`parse` with null, empty, lower-case, padded and unknown input; `unknownStateIn`; the
interface default writes past an unknown state and propagates any other failure without
writing. `ConversationDescriptorStoreTest`: the fallback keeps a later value and raises an
earlier one.
