## ⚡ perf(memory): the MongoDB append encodes the turn once (2026-12-16)

**Repo:** EDDI (`refactor/perf-conversation-store`)

### What changed and why

A pure-append turn (`ConversationMemoryStore.appendConversationSteps`) encoded the snapshot through the Jackson codec into a `BsonDocument` tree, built `$set`/`$unset`/`$push $each`/`$inc`/`$max` from that tree with `Updates.combine`, and the driver then walked and serialised the tree a second time. The codec produces BSON bytes anyway, so the append now encodes once to a `RawBsonDocument` and cuts the update out of those bytes (`rawAppendUpdate`): every `$set` element and both `$each` arrays are copied verbatim, never decoded, and the driver pipes the finished update as one byte copy.

**The guarantee:** the server receives the same update as before — same operators in the same order, same field order, same BSON types (`$inc _rev` stays int64, `$unset` values stay `""`) — so the stored document is byte-for-byte what it was. `tailBytes`, which the merged retry adds to the stored size, is computed from the copied array lengths and equals the old `bsonSize` of the two tails. The retry loop, the preconditions and `markMerged` are unchanged.

**Measured** (`ai.labs.eddi.perf.AppendEncodingBenchmark`, update from snapshot to wire bytes, 7 alternated rounds after warm-up): 56 KB document 92.6–119.0 µs → 44.2–55.4 µs (45–54 % less); 398 KB document 88.9–104.5 µs → 37.5–49.6 µs (50–63 % less). The cost depends on the tail, not the document, because only the tail was ever encoded.

### Tests

- `ConversationMemoryStoreRawAppendTest` — the raw update's bytes equal the tree-built update's bytes (rendered and encoded as the driver encodes it), and `tailBytes` equals the old computation, for one and three new steps, 10 and 80 steps, a fenced write, a HITL bookmark and cleared fields (`$unset`). Mutation-checked: writing `$inc _rev` as int32 fails 6 of its 12 cases.
- `MongoConversationMemoryStoreTest#rawAppendMatchesTreeAppendAndFullReplace` (Testcontainers) — the same turn written as raw append, as the tree-built update and as a full replace: raw and tree leave byte-identical documents; append and replace hold the same bytes under every key. Written, but not run locally: Docker's image store failed with I/O errors while the disk was full (see below).

### Supporting changes

- `PersistenceModule.createBsonObjectMapper()` / `createCodecRegistry(…)` — the BSON mapper and the codec registry are built by public static factories, so tests and benchmarks use the production configuration instead of a copy.
- `ConversationCorpus` (test sources) — realistic conversations at ~5 KB per step for the microbenchmarks; `ConversationMemoryStoreTestAccess` exposes the package-private store internals to tests and benchmarks in other packages.

**Files:** [`ConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationMemoryStore.java), [`PersistenceModule.java`](../../src/main/java/ai/labs/eddi/datastore/bootstrap/PersistenceModule.java), [`ConversationMemoryStoreRawAppendTest.java`](../../src/test/java/ai/labs/eddi/engine/memory/ConversationMemoryStoreRawAppendTest.java), [`AppendEncodingBenchmark.java`](../../src/test/java/ai/labs/eddi/perf/AppendEncodingBenchmark.java)

### Open

The Testcontainers test above, and the existing append/retry ITs (`MongoConversationMemoryStoreTest`, `MongoConversationTurnConcurrencyTest`), still have to run against a real MongoDB; CI runs them.
