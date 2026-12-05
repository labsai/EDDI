## ✨ feat(org): stamp and scope conversation memory and checkpoints by org (organizations Phase 1, package 7b) (2026-12-05)

**Repo:** EDDI (`feat/org-7b-conversation-memory`, stacked on `feat/org-7a-resource-stamping`)

### What changed and why

Phase 1 task 5 (plan §5.2, §6.4, §8.1–§8.3), second slice. 7a routed the generic resource
storage; this package routes the conversation memory store and the conversation checkpoint
store, on MongoDB and PostgreSQL. The descriptor store needed nothing of its own: it reads
and writes through the resource storage 7a routed, `findByOriginId` included.

- **The snapshot carries its org.** `ConversationMemorySnapshot` gains `orgId`, the
  work-starter field of plan §6.4. The stores set it from the bound org at the top of both
  write methods, overwriting whatever the snapshot carried, so a caller cannot choose it
  (plan §8.1).
  - A separate stamp would not hold: a full replace rewrites the whole document, and a
    follow-up `$set` would be a second write outside the revision and fence checks.
  - Because `orgId` is one of `TOP_LEVEL_KEYS`, an append that carried no org would
    `$unset` it. Setting it before every write is what keeps it.
  - A conversation written before Phase 1 is stamped on its next write, whichever path that
    write takes.
- **MongoDB (`ConversationMemoryStore`).** All 35 collection calls, the 3 leading `$match`
  stages (the tail read and the two grouped counts) and the `distinct` of user ids pass
  their filter through `OrgCollections.filter`. That includes the re-reads that explain a
  missed write: another org's conversation reads as gone, not as a concurrent modification.
- **PostgreSQL (`PostgresConversationMemoryStore`).**
  - adds `org_id` to `conversation_memories` at startup (`OrgSql.ensureOrgColumn`);
  - the insert binds the snapshot's org to `org_id`; the org is also in `data`, and the two
    always agree;
  - every read, update and delete appends the predicate at the end of its `WHERE`, after
    the fence clause where there is one, and binds it last. Statements with `GROUP BY`,
    `ORDER BY` or `LIMIT` put it before those. `endIdleConversations` uses one predicate
    string three times (the count, the batch selection and the re-check) and binds the org
    after each cutoff;
  - the re-reads after a missed write (`readMarkers`, the `conversationNotWritten` probe,
    the generation-upgrade probe) take the predicate of the write they explain.
- **Checkpoints.** `MemoryCheckpoint` is a record with 21 constructor call sites, so it
  gets no field. `MongoConversationCheckpointStore` encodes it with the collection's codec
  and stamps the document (new `OrgCollections.stamp(BsonDocument)`); the PostgreSQL store
  adds `org_id` to `conversation_checkpoints` and binds it on insert. Every filter and
  statement is scoped; the prune scopes both the delete and the kept set.
- **Cluster-wide sweeps stay scoped.** Ended ids, ids by state, pending approvals and idle
  ending run from scheduled jobs. In single mode those bind the default org, so nothing
  changes. In multi mode they run in the platform scope, where `require()` refuses, so an
  unconverted sweep fails closed instead of reading every org's conversations (package
  5b). The `platform*` variants and per-item binding come with the job conversion, which
  needs the org this package now persists.
- **Fallback attribution.** `OrgContext.STORAGE_CLASSES` now also names `DescriptorStore`
  and the four conversation stores: they read the binding and never make one, so an
  unbound call is named after their caller.

### Guards

`OrgStoreAccessGuardTest`: the four conversation stores join the routed floor and leave
the pinned list, which is down to 93 classes.

### Tests

- **`ConversationMemoryOrgIsolationTest`** (new, MongoDB and PostgreSQL, Testcontainers):
  - every write path stamps the bound org on the raw record: insert, append, full replace,
    conditional store; a snapshot carrying another org, or none, is overwritten; on
    PostgreSQL the column and `data` agree;
  - before the marker, a conversation without an org is still found and is stamped on its
    next write;
  - in multi mode, every method of `IConversationMemoryStore` is called once from another
    org and finds, counts, changes and deletes nothing. The fixture's steps carry old
    timestamps, and the owning org's own idle sweep counts its conversation first, so the
    other org's empty sweep is not empty by construction. A forged full replace and append
    with the other org's id are reported as gone, and a forged conditional store returns
    false; Multi
    mode on purpose: a wrong bind index or misplaced fragment is valid SQL before the
    marker and only breaks after it;
  - checkpoints are stamped, and another org finds, prunes and deletes none of them. The
    other org owns a checkpoint of the same conversation, so its prune keeps one and runs
    the delete, which must not reach the first org's.
- The mocked `PostgresConversationMemoryStoreUnitTest` and
  `PostgresConversationCheckpointStoreTest` answer the column probe;
  `MongoConversationCheckpointStoreTest` checks the stamped document; `OrgCollectionsTest`
  and `OrgSqlTest` clear the static warned-site set first, since more code now reaches
  `require()` in the same test JVM; `OrgContextTest` checks the new skip-list entries.
- **Mutation checks.** Removing any of these fails a test: both stamps in each store, the
  PostgreSQL insert column and the column migration, the filters of load, tail, full
  replace, the missed-write re-reads, state change, distinct users, pending approvals and
  the by-user read and delete, the predicates of load, compare-and-set, usage, the
  owner's pending approvals, the by-user delete and both re-reads after a missed write, the idle count and the idle end on both
  databases, both checkpoint stamps, the checkpoint lookup and prune, and the
  `BsonDocument` stamp.

**Next:** the remaining direct stores, starting with the HITL tool journal, schedules and
triggers (work-starters of plan §6.4), then the job conversion that binds each item's org.
