## 🐛 fix(memory): `most_accessed` recall no longer comes back short (2026-12-23)

**Repo:** EDDI (`fix/most-accessed-recall-refill`)

### What changed and why

A `most_accessed` recall fills four fifths of its window by access count and the rest by recency. The two were separate limited queries, and an entry found by both was dropped from the second one after its limit had been applied. Each such entry left a slot empty, so an agent with `recallOrder: most_accessed` was given fewer memories than `maxRecallEntries` allows although more were stored. The entries most likely to be in both rankings are the ones in active use.

The recency query now leaves out the entries the access query already recalled, in the MongoDB and the PostgreSQL store alike, so its limit counts only entries that are added. The split of the window, the order of the result, the unlimited recall (`maxEntries <= 0`) and the single batched access-count update are unchanged.

This was also the cause of a test that failed now and then: `recallWindow` (`DocumentCardStoreChecks.cardsTakeNoPlaceInTheRecallWindow`) got 49 of 50 entries. Its 50 entries all have an access count of 0, so the database is free to choose which 40 the access query returns; when one of those was also among the 10 most recent, the recall was one short.

### Tests

One test per database with entries that top both rankings; it got 8 of 10 entries before the fix. It checks the exact order, the access counts, a window larger than the store and the unlimited recall, and on PostgreSQL also the recall with groups and a verifying reader, which binds the most parameters.

**Files:** [`MongoUserMemoryStore.java`](../../src/main/java/ai/labs/eddi/configs/properties/mongo/MongoUserMemoryStore.java), [`PostgresUserMemoryStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresUserMemoryStore.java)
