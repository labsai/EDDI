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

## ⚡ perf(memory): a fast path for the stored dates the BSON mapper reads (2026-12-16)

**Repo:** EDDI (`refactor/perf-conversation-store`)

### What changed and why

Every stored step result carries a `Date timestamp`, which the MongoDB codec's mapper writes as an ISO-8601 string (`WRITE_DATES_AS_TIMESTAMPS` off) and read back through `StdDateFormat`'s regex and calendar — about 2 % of server CPU while loading conversations in a profile. `StoredDateDeserializer` (registered on the BSON mapper by `PersistenceModule.storedDateModule()`) reads exactly the written shape, `yyyy-MM-ddTHH:mm:ss.SSS+00:00`, with fixed-position arithmetic, and only when it denotes a valid Gregorian instant from year 1600 on. Every other form — other ISO shapes and offsets, numbers, BSON datetimes, padded, empty or lenient-only values, garbage — goes to Jackson's `DateDeserializer` unchanged, and a `@JsonFormat` pattern still contextualises to it. Nothing written changes.

The PostgreSQL store's mapper writes `Date` as epoch milliseconds (`{"d":1795002439620}`), so there is no string to parse there and it is left alone.

**Measured** (`ai.labs.eddi.perf.DecodeBenchmark`, decode of the whole document, 7 alternated rounds): 56 KB 204.7–241.3 µs → 128.3–179.3 µs (22–47 % less); 398 KB 1163.8–1573.9 µs → 925.8–1162.2 µs (16–38 % less). The machine was shared and noisy; the ranges are per round.

### Tests

`StoredDateDeserializerTest` (2050 cases): the mapper writes the fast shape (with and without millis, before 1970) and writing is byte-identical with and without the module; strings decode to the same instant or the same exception type as the standard deserializer — the written shape, 2000 random written dates from 1653 to 9900, other ISO forms, `Z`, `+0000`, other offsets, two- and four-digit fractions, Feb 29 in leap and common years, Feb 30, month 0/13, day 0, hour 24, minute and second 60, 1582 and 1500 and year 1, empty, blank, padded, non-digit and full-width digits; numbers, BSON datetimes, null and documents; a `@JsonFormat` property; and that the production mapper resolves `Date` to the new deserializer. Mutation-checked: dropping the module registration fails 1 case, accepting any offset fails 3.

**Files:** [`StoredDateDeserializer.java`](../../src/main/java/ai/labs/eddi/datastore/mongo/codec/StoredDateDeserializer.java), [`PersistenceModule.java`](../../src/main/java/ai/labs/eddi/datastore/bootstrap/PersistenceModule.java), [`StoredDateDeserializerTest.java`](../../src/test/java/ai/labs/eddi/datastore/mongo/codec/StoredDateDeserializerTest.java), [`DecodeBenchmark.java`](../../src/test/java/ai/labs/eddi/perf/DecodeBenchmark.java)

## 🛡️ perf(memory): review follow-ups to the raw MongoDB append (2026-12-16)

**Repo:** EDDI (`refactor/perf-conversation-store`)

### What changed and why

- **Malformed tails fail as before.** `rawAppendUpdate` checks that `conversationSteps` and `conversationOutputs` are present and of BSON type array and otherwise throws the `BsonInvalidOperationException` (same message) that `BsonDocument.getArray` threw on the tree. Without the check a `null` element would have produced an array type byte with no value, a malformed `$each`.
- **A duplicate top-level key fails in the store.** The tree kept the last of two equal keys; copied verbatim both would reach `$set` and the server would refuse the update. The raw path now throws an `IllegalStateException` naming the key before anything is sent. The snapshot class cannot produce one today.
- **End-to-end benchmark.** `AppendEncodingBenchmark` also encodes the update object as the sync driver 5.14 encodes the `u` field of an update statement (`codecRegistry.get(update.getClass())` into a `FieldTrackingBsonWriter` around a `BsonBinaryWriter` with the update field-name validator), so the raw update goes through the `pipe(BsonBinaryReader)` path the driver takes. 7 alternated rounds, tree → raw: 56 KB 96.4–110.5 µs → 44.0–65.0 µs (41–56 % less); 398 KB 87.8–93.7 µs → 36.3–39.8 µs (56–60 % less).

### Tests

- `ConversationMemoryStoreRawAppendTest` (16): adds non-ASCII field names and values with supplementary characters to the byte comparison, missing and non-array tails (same exception type and message as the tree), and the duplicate-key case on a hand-built raw document. Mutation-checked: dropping either array check, or the duplicate check, fails its test.
- `StoredDateDeserializerTest` (2051): the written-shape test now asserts the fast path for its ~1621 instant too, and a boundary test pins the first milliseconds of 1600 (fast path) and the last of 1599 (delegated), both equal to Jackson's result. Mutation-checked: a bound of 1700 fails 2 tests, 1500 fails 4.
- `MongoConversationMemoryStoreTest`: `rawAppendMatchesTreeAppendAndFullReplace` now runs on the production mapper and codec registry (`PersistenceModule`), and `mergedRawAppendRechecksTheSizeWithTailBytes` covers a merged retry: at exactly stored size + `tailBytes` it lands and forgets the baseline, one byte less is refused. Neither has run yet (Docker unavailable locally); CI runs them.

## 🧪 test(memory): the raw append against a real MongoDB (2026-12-16)

**Repo:** EDDI (`refactor/perf-conversation-store`)

### What changed and why

The container tests of the raw append ran for the first time once Docker was back, and two of them failed for a reason in the test corpus, not in the append: `ConversationProperties.put` mirrors each property into the current step as `properties:<key>` stamped with the current time, so two conversations built from `ConversationCorpus` minutes apart were not byte-for-byte alike. `ConversationCorpus.putProperty` stamps that entry with a fixed date.

- `MongoConversationMemoryStoreTest#threeAppendsAndARerunMatchTheTreePath` (new): three turns in a row, each re-loaded from the stored document and appended, then a rerun (full replace), once through the raw append and once through the old tree-built update, without and with a fence token, starting from a stored HITL bookmark the first turn clears. After every append the two documents are byte-for-byte the same.
- `mergedRawAppendRechecksTheSizeWithTailBytes` now takes its expected tail size from the tree path's `bsonSize`, so it checks the raw arithmetic instead of repeating it.

Mutations against the real server: dropping the `$unset` of the cleared HITL fields fails `threeAppendsAndARerunMatchTheTreePath`; computing `tailBytes` one byte short fails `mergedRawAppendRechecksTheSizeWithTailBytes`. Writing `$inc _rev` as int32 is caught only by the unit byte comparison: the server adds an int32 1 to the stored int64 and leaves an int64, so the stored document is identical.

**Found, not changed (pre-existing on `main`):** loading a conversation restores its properties with `putAll` while step 0 is current, which mirrors every property into step 0 as a `properties:<key>` entry stamped with the load time — including properties that only appeared later. An append never writes step 0, so this stays in memory; a full-document replace (rerun, undo, redo, HITL commit) persists those entries into step 0 of the stored document. The rerun comparison above ignores exactly those timestamps.
