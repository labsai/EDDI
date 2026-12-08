## 🐛 fix(memory): an owed long-term make-up write no longer overwrites a newer value (2026-11-29)

**Repo:** EDDI (`fix/owed-write-cas`)

### What changed and why

A turn whose long-term write failed leaves the keys it owes on the conversation, and the next completed turn makes
them up — unless the stored value is already newer than the change (F4). That check read the user's entries and then
wrote with a plain `upsert`, so a value another conversation of the same user wrote **between the read and the write**
was overwritten by the older, owed one. CodeRabbit raised it on #1478; it needed a store-contract change, so it was
left for this change.

- **A compare-and-set upsert.** [`IUserMemoryStore#upsertIfUnchanged(entry, expected)`](../../src/main/java/ai/labs/eddi/configs/properties/IUserMemoryStore.java)
  writes `entry` at its upsert identity only if that identity still holds what the caller read: nothing when
  `expected` is `null`, otherwise the same id with the same `updatedAt`. An empty slot is filled through
  `insertIfAbsent`, an occupied one through `replaceIfUnchanged`, both of which MongoDB and PostgreSQL already do in
  one conditional statement, so the method is atomic on both without a store-specific body (on MongoDB the empty-slot
  arm relies on the unique identity indexes of `UserMemoryIdentityIndexes`, as `insertIfAbsent` already did; a
  deployment whose duplicates could not be merged runs without them). Neither store overrides the method: an override
  would only repeat the default. An `expected` entry at
  another identity (another agent's row, the global row for a self write, no id) is refused with
  `IllegalArgumentException`; reserved and engine keys are refused like every ordinary write.
- **Used for make-up writes only.** [`Conversation#storePropertiesPermanently`](../../src/main/java/ai/labs/eddi/engine/runtime/internal/Conversation.java)
  keeps the entry it read for the key's slot (`slotEntry`, the same identity rule `isNewerElsewhere` already used) and
  passes it as the expectation. A lost write is treated like the existing skip: the newer value stands, the marker is
  settled rather than retried, and it is counted as
  `eddi_turn_long_term_writes_total{outcome="skipped_newer"}`. An entry deleted between the read and the write stays
  deleted — a make-up write never brings back an entry that was erased in the meantime. A write that fails (store
  error) keeps the key owed, as before. A key changed in the current turn is still written with a plain `upsert`:
  last writer wins, as before.
- **MongoDB `replaceIfUnchanged` hardening.** An id that is not an `ObjectId` is now a no-match (`false`) instead of
  an exception, and success is judged by the matched count rather than the modified count, so a replacement that
  writes byte-identical content is not reported as lost.
- **Contested marker follows the confirmed outcome.** The contested-memory marker of a key is lifted before the turn is
  saved only for keys this turn changed. A make-up write lifts it when the store accepts the write; a refused one
  (the slot changed or was removed) leaves the key contested, since nothing was accepted. The marker in the stored
  document of a make-up write that does succeed is therefore lifted by the write, in the live conversation.
- **Known residual.** If the process stops after a refusal and before the conversation document drops the owed key,
  the next turn retries the debt; an entry erased in between then looks like an empty slot. That window is the one the
  merge base has on every attempt (it wrote the erased value back at once), and closing it needs a persisted refusal
  record; it is left for a follow-up.
- **Docs.** [`conversation-memory.md`](../conversation-memory.md) and [`metrics.md`](../metrics.md) describe the
  conditional write.

### Tests

- `IUserMemoryStoreUpsertIfUnchangedTest` — the default routes an empty slot to `insertIfAbsent` and an occupied one
  to `replaceIfUnchanged` on the read entry, never to `upsert`; identity mismatches and reserved keys are refused.
- `ConversationLongTermPersistenceTest` — a make-up write whose conditional write loses (occupied and empty slot) is
  skipped and settled; a winning one passes the entry it read; a conditional write that throws stays owed with its
  original time; the existing make-up tests now assert the conditional write. Reverting the call to a plain `upsert` fails eight of them.
- `MongoUserMemoryStoreTest` and `PostgresUserMemoryStoreTest` (Testcontainers) — a `ConditionalUpsert` group each: an
  empty slot filled once, a value written after the read stands, a deleted or deleted-and-recreated entry is not
  written, a legacy row without `updatedAt` matches, a self write's slot is the agent's own row, a self row moves to
  `group` with its groups, and 8 concurrent writers holding the same read (occupied slot, and empty slot) produce
  exactly one write, also for an empty per-agent slot. The value written after the read keeps its
  `lastWriterAgentId`. MongoDB also checks that a non-`ObjectId` id is a no-match.
