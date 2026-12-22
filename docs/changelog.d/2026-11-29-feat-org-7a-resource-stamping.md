## ✨ feat(org): stamp every configuration write with the org, through OrgCollections and OrgSql (organizations Phase 1, package 7a) (2026-11-29)

**Repo:** EDDI (`feat/org-7a-resource-stamping`, stacked on `feat/org-6-quota-keys`)

### What changed and why

Phase 1 task 5 (plan §5.2, §8.1–§8.3), first slice. The task routes every store's database
access through two org helpers and stamps every write. It touches about 380 sites, so it
ships in packages. This one adds the helpers and routes the generic resource storage, which
every configuration store writes through: agents, workflows, rules, LLM, API calls, MCP
calls, outputs, parsers, dictionaries, property setters, RAG, snippets, groups, channels,
connections, agent tests, descriptors, and the group conversation, workspace, artifact and
test-run stores built on it. The direct stores of plan A.2 and A.3 follow in later packages.

- **`OrgCollections`** (MongoDB):
  - `filter(Bson)` returns its argument unchanged, the same instance, before the marker. From
    the marker on it adds `orgId = <bound org>`.
  - `stamp(Document)` sets `orgId` to the bound org, overwriting any value the document
    carries, so a caller-supplied org never survives (plan §8.1).
- **`OrgSql`** (PostgreSQL):
  - `predicate()` captures the marker state once per statement. Its `sql()` is empty and its
    `bind` binds nothing before the marker; from the marker on they are `AND org_id = ?` and
    the org. One object per statement, so the fragment and its bind position always agree.
  - `stampValue()` is the org every `INSERT` binds for `org_id`.
  - `ensureOrgColumn(connection, table)` adds `org_id TEXT NOT NULL DEFAULT 'default'`. It
    reads the catalog first, because `ADD COLUMN IF NOT EXISTS` takes the `ACCESS EXCLUSIVE`
    lock even when the column exists. The probe resolves the table with `to_regclass`, through
    the `search_path` as the `ALTER` does, so a table in a later schema is not re-altered on
    every start. Each attempt runs in its own transaction under
    `SET LOCAL lock_timeout = '2s'`, so the timeout does not stay on the pooled connection,
    and a lock timeout is retried, 5 attempts in all, after a growing pause. Any other failure
    is thrown: every insert names the column, so starting without it would only fail every
    write later.
    A rollback or autocommit restore that fails as well is attached to the cause as a
    suppressed exception rather than replacing it.
- All of them read the binding with `OrgContext.require()`, even when no predicate is added.
  An unbound caller is counted and named as a fallback in single mode and refused in multi
  mode, for reads as well as writes.
- **`OrgLayout`** holds the marker state the helpers shape themselves by. `DataLayoutGuard`
  publishes the marker it read at startup.
  - In multi mode the predicates are always strict, so an unread marker fails closed. No
    release can start in multi mode yet: `OrgConfig` refuses it whatever the marker says.
  - In single mode an unread marker counts as `ABSENT`. Only `default` can be bound there, and
    a strict predicate would hide every document written before Phase 1.
  - It is not polled yet. No binary can move the marker until the enablement (Phase 3), which
    brings the 10 s poller of plan §5.3.
- **`MongoResourceStorage`** passes all 25 of its filters through `OrgCollections.filter` and
  stamps all 11 of its inserts and replaces, current and history rows alike. A history row is
  stamped where it is written, not where it is copied: a document written before Phase 1 has
  no `orgId` to copy.
- **`PostgresResourceStorage`**:
  - adds the column to `resources` and `resources_history` at startup. It is a metadata-only
    change on PostgreSQL 11 and later, and old nodes in a rolling upgrade get the default;
  - names `org_id` in every insert, current and history;
  - appends the predicate to the `WHERE` clause of all 19 of its reads, updates and deletes;
  - from the marker on, adds `WHERE <table>.org_id = EXCLUDED.org_id` to its two
    `ON CONFLICT ... DO UPDATE` clauses. An upsert that collides with another org's row then
    updates nothing, and `store` refuses it instead of overwriting it, on both databases with
    `OrgCollisionException` and a `[SECURITY]` log line.
- **In-place updates do not stamp.** `setNumberField` and `setFieldsIf` (`$set`, `jsonb_set`)
  leave `orgId` as it is. A Mongo document written before Phase 1 and only updated in place
  since keeps no org until the enablement backfill (plan §5.3 step 1), which exists for
  exactly that. A Postgres row has the column default.
- **No behaviour change before the marker.** Every Mongo filter is the same instance and every
  SQL statement the same string, except the insert column lists. The `ON CONFLICT` targets are
  unchanged. Their org-including forms (plan B.2) come with the marker switch.
- **Fallback attribution.** `OrgContext` now also skips the frames of the generic storage
  path (`IResourceStorage`, `AbstractResourceStore`, `HistorizedResourceStore`,
  `ModifiableHistorizedResourceStore`, `MongoResourceStorage`, `PostgresResourceStorage`) and
  the client proxies and interceptor subclasses ArC generates. They are named one by one, not
  by package: the direct stores that share `ai.labs.eddi.datastore` are the code to fix when
  they run unbound. An unbound configuration write is then named after the code that called the
  store, not after the storage. Otherwise every unbound write would report as one site inside
  the storage, and the WARN-once-per-site rule would hide all but the first.

### Guards

**`OrgStoreAccessGuardTest`** (new) is a ratchet over every class that reaches MongoDB or
PostgreSQL directly (`MongoCollection<`, `GridFSBucket`, `DataSource`).
- `MongoResourceStorage` and `PostgresResourceStorage` must stay routed.
- The 97 classes that are not routed yet are pinned: the direct stores of plan A.2 and A.3,
  plus the platform and infrastructure classes (migrations, schema locks, health), which the
  `OrgDataCatalog` classification (task 8) moves to a list of their own.
- A new class with direct access fails. A routed class must leave the list.

### Tests

- **`OrgCollectionsTest`**, **`OrgSqlTest`**, **`OrgLayoutTest`**:
  - before the marker: the same filter instance, an empty fragment and an unchanged bind index;
  - from the marker on: strict predicates;
  - multi mode is strict with an unread marker;
  - a predicate keeps the state it was taken in;
  - a stamp overwrites a supplied org;
  - unbound callers are named as fallbacks, as the caller rather than the helper; multi mode
    refuses them, and so does the platform scope;
  - `ensureOrgColumn`: probe first and through `to_regclass`, `SET LOCAL` in a transaction,
    retry on `55P03` then give up, other failures at once, a failing rollback or restore kept
    as suppressed, plain table names only;
  - the startup check publishes the marker it read, and a refused layout publishes nothing.
- **`MongoResourceStorageOrgStampTest`** and **`PostgresResourceStorageOrgStampTest`**, both
  against real databases (Testcontainers):
  - every write path names the bound org in the raw document or row: create, store, replace,
    history, and the history copy and the tombstone of a document written without an org;
  - a typed read of a stamped document still works, and the Postgres `data` carries no org;
  - before the marker an unstamped document stays visible;
  - from the marker on, in multi mode, another org's record cannot be read, versioned, listed,
    changed, removed or overwritten;
  - a pre-Phase-1 Postgres table, in a schema of its own, gets the column, and its rows read as
    `default`;
  - a bound write is no fallback.
- **`OrgContextTest`**: the storage path and generated proxies are skipped, so the store's
  caller is named; the direct stores in the same package are not; every skipped name still
  resolves to a class, so a rename cannot silently end the skip.
- The mocked `PostgresResourceStorageTest`, `PostgresResourceStorageFactoryTest` and
  `MalformedIdContractTest` answer the
  column probe and no longer count the schema checks made at construction.
- **Mutation checks.** Removing any of these fails a test:
  - each Mongo stamp: insert, replace, create, durable history, tombstone, stored history;
  - the Mongo filters of read, find, remove, set-field and current-version;
  - each Postgres stamp, replaced by a constant `default`: store, create, history, tombstone;
  - the conflict guard;
  - the read, find and set-field predicates;
  - the column migration;
  - in the helpers: the predicate switch, the `require()` calls, the overwrite in `stamp`, the
    multi-mode rule, the frame skip, the startup publish, the column probe, `SET LOCAL` and
    the retry rule.

**Next:** the direct stores, one package per group, starting with the conversation memory
and descriptors stores.
