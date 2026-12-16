## ⚡ refactor(engine): lastModifiedOn stamp off the reply path, optional stamp throttle (2026-12-16)

**Repo:** EDDI (`refactor/perf-turn-bookkeeping`)

### What changed and why

- **The descriptor stamp no longer delays the reply.** Every say turn stamped the
  conversation descriptor's `lastModifiedOn` in the pipeline's completion callback,
  before the conversation write and therefore before the answer: one synchronous
  database write on every reply. The stamp now runs inside the turn's deferred
  delivery, in a `finally` after the client completion (`ConversationService.completeTurn`),
  for every delivered outcome — stored, not stored, discarded — exactly the turns that
  stamped before. The bookkeeping that stays in the callback does not read
  `lastModifiedOn`: `ConversationTitleService.afterTurn` writes only title fields, and
  `recordAgentVersionMove` rewrites the whole descriptor (`ConversationSetup.updateConversationAgentVersion`)
  from a fresh read, so the stamp now lands after that rewrite instead of being read
  back and rewritten by it. The listings and the ended-conversation retention sweep
  (`RestConversationStore`) read the stamp; the idle sweep ages conversations by their
  own step timestamps and is not affected.
- **What a client can now observe.** A conversation listing read immediately after the
  reply (the Workforce sidebar refetches when a turn finishes and orders by
  `lastModifiedOn`) can still see the previous turn's stamp if it reaches the server
  before the stamp lands (one descriptor update after the answer is handed over). The
  next listing read shows it. Nothing else reads the value on the turn path.
- **New `eddi.conversations.last-modified-min-interval-seconds`** (default `0` = stamp
  every turn, as before). Above 0, a conversation this instance stamped successfully
  within the interval is not stamped again: a bounded Caffeine record (20,000
  conversations, entries expire after the interval) in `ConversationDescriptorStore`,
  so both backends share it. A failed stamp, or one that found no live descriptor, is
  not recorded, so the next turn retries; the first turn an instance runs for a
  conversation always stamps. Bound: the stored value trails the last turn by less than
  the interval (no trailing stamp).

### Tests

`ConversationServiceLastModifiedStampTest` (0 stamps when the caller is answered, 1
after; the conversation write precedes the answer), `ConversationDescriptorStoreTest`
(10 turns a second apart: 10 stamps at interval 0, 3 at interval 4; per conversation;
failed and missing stamps retried; the configured property applied through
`@PostConstruct`). Mutation-checked: stamp back on the reply path, throttle check
removed, failed stamps recorded, property ignored — each fails a test.

**Files:** [`ConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java),
[`ConversationDescriptorStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationDescriptorStore.java),
[`configuration-reference.md`](../configuration-reference.md)
