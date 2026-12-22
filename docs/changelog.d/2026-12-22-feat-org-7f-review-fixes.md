## 🔒 fix(org): history writes, restricted database roles and refusals across orgs (2026-12-22)

**Repo:** EDDI (`feat/org-7f-ratings-budgets`)

### What changed and why

A review of packages 7a–7f before their PR found gaps in what a write does when its key belongs to
another org, in the upgrade steps for restricted PostgreSQL roles, and in the tests. Multi mode is
refused at startup, so no deployment could meet the cross-org cases. Single mode changes only where
marked below.

- **One rule for a write that hits another org's record.** The unique keys stay global until the
  org-including ones (plan B.2), so a write can meet a record of another org.
  - *Ids and internal keys:* the write fails with the new
    [`OrgCollisionException`](../../src/main/java/ai/labs/eddi/engine/org/OrgCollisionException.java).
    Its message is always "the record could not be written". The refused key goes to the log only, as
    `[SECURITY]`. The import service puts exception messages into its response, so the old messages
    ("… belongs to another org") could have reached a client.
  - *Keys a user chooses* (trigger intent, user conversation): "already exists", word for word the
    answer for a duplicate of their own.
  - The generic storage and the tool journal follow this on both databases, and so do the PostgreSQL
    stores for grants, connection settings, branding, ratings, variables, budgets and workspace
    settings. Those stores on MongoDB still refuse the write with the driver's duplicate-key error,
    which names only the caller's own key.
  - The PostgreSQL budget store no longer says that a month it cannot lock "is another org's". That
    text was in a cause only, never in a response.
- **A history write no longer loses its row silently.** An archived version or tombstone whose key
  another org's row held was taken for "already archived": the update or the delete went through
  without its history.
  - The write now fails as a whole. PostgreSQL rolls back; MongoDB refuses before it touches the live
    document. A row the same org already wrote is accepted as before.
  - On MongoDB, `storeHistoryAndUpdate` and `storeHistoryAndRemove` first check that the resource is
    live in the bound org. Without a transaction, a call for another org's resource changed nothing but
    left a history row on the key the owner needs later. `HistorizedResourceStore` reads the resource
    in the bound org first, so no request could reach this.
- **Tool journal:** `tryClaim` returns `false` only for a claim of the same org. `false` says "this
  tool call was already attempted", which is untrue when another org holds the key.
- **Trigger create (also in single mode):** two concurrent creates of one intent now answer "already
  exists" for the loser, as the check before the insert does. It was a store failure with the
  driver's text.
- **Adding `org_id` on PostgreSQL:**
  - The attempts to get the lock wait 2 seconds instead of 5, with growing, jittered pauses in between.
    Queries that queued behind an attempt run in the pause; before, they waited for up to 25 seconds.
    The worst case is about 16 seconds per table.
  - A role that may not add the column gets an error that names the table, the column and the statement
    to run.
  - The [upgrade guide](../upgrading-from-6.5.md#postgresql-16-tables-get-an-org_id-column-at-the-first-start)
    has the statements for all 16 tables, and [connections.md](../connections.md) and
    [architecture.md](../architecture.md) point to them. `OrgColumnUpgradeDocsTest` compares the
    documented statements with the ones the stores run.
- **Conversation responses leave `orgId` out.** Stamping had added the field to the raw conversation log
  and to the full approval status (REST and MCP), the visible changes in single mode. The stored
  conversation keeps it.
- **`OrgStoreAccessGuardTest`** also sees a class that reaches a database only through a
  `java.sql.Connection`, a `MongoDatabase` or a `MongoClient`, and a planted test covers each way in.
  Six classes came to light and are listed: `PersistenceModule`, `MongoResourceStorageFactory`,
  `BlobBackend`, `PostgresLateIndexes`, `EddiPgVectorEmbeddingStore` and `PgVectorSchema`. A class now
  counts as routed only when it calls a scoping or stamping helper, not when it names a constant of one.
- **The plan** records what the PR that lifts the refusal of multi mode must check first: the guard's
  list of stores that are not routed yet, and every cache of org data, those above the stores included.
  Neither is checked at run time.

### Tests

- `ResourceStorageOrgIsolationTest` (new, both databases) calls every remaining method of the generic
  storage from another org with the owner's real id, version and field values. It compares the owner's
  raw records before and after, then makes the same call as the owner. It also covers history keys held
  by another org, by the same org, and before the marker.
- `WorkStarterOrgIsolationTest` covers the trigger and user conversation creates and `tryClaim`.
  `ConversationMemoryOrgIsolationTest` proves that the owner finds what the other org must not.
- `PostgresOrgColumnPrivilegesTest` (new) runs the upgrade as a role without DDL rights and as one that
  does not own the tables.

### What's next

The guards per statement and per hand-off, then the remaining stores, as separate PRs.
