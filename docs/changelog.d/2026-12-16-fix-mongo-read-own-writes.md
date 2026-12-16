## 🐛 fix(datastore): MongoDB reads go to the primary — live conversations ended as "soft-deleted", vault start-up failed (2026-12-16)

**Repo / branch:** EDDI, `fix/mongo-read-own-writes`

### What broke

The MongoDB client read with `ReadPreference.nearest()`. On a replica set with readable secondaries — the production topology — about a third of all reads went to a member that may not yet have applied a write made milliseconds earlier. A local load test on a three-member set found:

- **Live conversations ended with HTTP 410.** `ConversationDescriptorMemo.read` asks for the live descriptor and, when that misses, for the descriptor including deleted versions. Two reads, each free to pick a member: the first landed on a secondary that had not yet seen a conversation created a moment earlier, the second on one that had and returned the live row — so a live conversation resolved as *archived*. `ConversationService.refuseIfSoftDeleted` then took it for one soft-deleted by an old release, ended it ("was deleted before soft delete ended conversations — ending it now") and answered 410. 70 turns failed in a 40-second hold at 24 virtual users.
- **The vault failed to start on a fresh database.** `MongoSecretPersistence.setMetaValueIfAbsent` upserts and reads the value back through `getMetaValue`; on a secondary the read came back empty, and `VaultSaltManager` refused to start ("The secret persistence layer has no metadata store").

### What changed

- [`PersistenceModule`](../../src/main/java/ai/labs/eddi/datastore/bootstrap/PersistenceModule.java) builds the client with `ReadPreference.primary()`. It is applied after the connection string, so a `readPreference=` there does not move reads off the primary.
- [`MongoReadPreferenceGuardTest`](../../src/test/java/ai/labs/eddi/datastore/bootstrap/MongoReadPreferenceGuardTest.java) (unit, repo-wide guard) fails when the client default is not primary, and when any main source names a non-primary `ReadPreference` without an entry, with its reason, in the allow-list (empty).
- [`ReplicaSetReadYourOwnWritesIT`](../../src/test/java/ai/labs/eddi/datastore/bootstrap/ReplicaSetReadYourOwnWritesIT.java) runs three `mongod` members with replication frozen on one readable secondary (`stopReplProducer` failpoint) and checks, 40 times each, through the client `PersistenceModule` builds: a document is found right after its insert; the vault meta upsert is read back; a conversation created a moment ago is never resolved as archived. All three failed on `nearest()` (the archived case at attempt 8) and pass on `primary()`.
- Javadoc that stated the old `nearest()` default as current fact now says why the explicit primary reads stay explicit. [`architecture.md`](../architecture.md) says where MongoDB reads go and why; [`gdpr-compliance.md`](../gdpr-compliance.md) no longer mentions the old default.

### Design decisions

- **Primary as the default, not more per-store opt-ins.** Of the 69 classes that touch MongoDB, 50 have at least one read that must see a write made moments earlier (read-back after upsert, check-then-act, quotas and counters, idempotency, erasure and consent checks), and 42 of those still had such a read on `nearest()` after dozens of one-at-a-time opt-ins. Whether a read depends on its own writes cannot be decided by a source scan, so the guard is turned around: primary everywhere, and a read that is provably staleness-tolerant opts out explicitly.
- **Cost.** Reads no longer spread across the secondaries, so the primary serves all of them. In the harness runs on hidden secondaries (all reads on the primary, as now), the primary used 8.4 ms of database CPU per turn out of 16.2 ms in all (the rest is the secondaries applying the oplog) at 175 turns/s, with no errors. Many hot reads (conversation memory, deployments, schedules) were already on the primary. A same-build A/B against visible secondaries was not run. While a set has no primary (an election, typically seconds), reads fail instead of being served stale.
- Existing explicit `withReadPreference(ReadPreference.primary())` calls stay: they document which reads must see their own writes.
- PostgreSQL is untouched: one database answers every read.

### What's next

- Candidates for an explicit, allow-listed secondary read, should the primary become the bottleneck: the Agent Health dashboard aggregates (`MongoHealthTurnStore.usage/dailyUsage/portfolioSessions`, `MongoHealthOutcomeStore.counts/sessions/portfolioSessions`, `MongoHealthEventStore.counts`), rating summaries, `DatabaseLogs.getLogs` and the audit viewer queries.
- The erasure "tombstone key (vault) is not the one the stored tombstones were written with (vault)" failure seen in the same campaign is **not** a read-preference bug: it also occurred in a run with hidden secondaries, and `ErasureTombstoneStore` already reads primary with linearizable point reads. Still open.

```regression-note
| 2026-12-16 | Live conversations ended with 410 "Conversation has ended"; vault start-up "no metadata store" on fresh MongoDB replica sets | Client-wide `ReadPreference.nearest()`: read-your-own-write paths (`ConversationDescriptorMemo.read`, `MongoSecretPersistence.setMetaValueIfAbsent`) answered by a lagging secondary | Client default `ReadPreference.primary()`, guard test with allow-list | fix/mongo-read-own-writes |
```

```decision-log
| 2026-12-16 | MongoDB client reads from the primary by default; secondary reads only explicit and allow-listed | Three read-your-own-write failures under `nearest()` despite ~30 per-store primary opt-ins; 42 of 69 Mongo classes still had a must-see-own-writes read on `nearest()` | Keep `nearest()` and add more per-store opt-ins (not enforceable by a guard); causally consistent sessions (do not span requests or nodes) |
```
