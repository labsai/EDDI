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
  - Archiving and updating another org's resource answers "modified concurrently" on both databases, as
    for a missing id. PostgreSQL reported a collision when the owner's history row was there already.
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
  - The attempts to get the lock wait 1 second instead of 5, four times instead of five, with growing,
    jittered pauses in between. Queries that queued behind an attempt run in the pause; before, they
    waited for up to 25 seconds. The worst case is about 7 seconds per table and 13 for a schema step
    with two tables. Replicas that start together take the step's advisory lock one after another and
    wait for it at most a minute, so up to five of them each get to try while a table stays locked.
  - An interrupted thread stops retrying. Its pauses returned at once, so the attempts followed each
    other without one.
  - A role that may not add the column gets an error that names the table, the columns and the
    statement to run for each of them. An error that says so already is not repeated inside another.
  - The [upgrade guide](../upgrading-from-6.5.md#postgresql-16-tables-get-an-org_id-column-at-the-first-start)
    has the statements for all 16 tables. For a role without DDL rights it also has the other five
    columns that `connection_grants` and `connection_name_claims` gained since 6.7.1: with `org_id`
    alone, those two stores would still have refused to work. [connections.md](../connections.md) has
    the same statements, and [architecture.md](../architecture.md) points to the guide.
    `OrgColumnUpgradeDocsTest` compares the documented statements with the ones the stores run.
- **PostgreSQL roles that do not own the tables (also in single mode).** `CREATE INDEX IF NOT EXISTS`
  is refused for such a role even when the index exists, so the conversation, checkpoint, rating, team
  budget and user conversation stores did not start after the owner had added the column. After
  such a refusal they look the index up and accept one that is there (`PostgresSchema.ensureIndex`). A
  missing one is logged with its statement, and the store works without it. In 6.7.1 only the user conversation store went on after
  such a failure.
- **A resume whose execution journal fails keeps the approval (also in single mode).** When the claim for
  an approved tool failed, in a database outage for example, a task with `onError: fallback` took that for
  a failed model call: the user got the fallback answer, and the approved tool never ran. Under
  `continueOnFailure` the next tasks ran as if it had. Without either, the conversation ended in `ERROR`
  and the approval was gone.
  - Every failure of the journal is now a `JournalFailedException`, which neither setting absorbs. The
    resume stores nothing, the pause is restored with its timeout, and the decision can be given again.
    A caller that waits for the reply gets a 409. A plain resume, Slack and MCP have already been told
    that the decision was accepted; the approval status shows the pause again.
  - No tool runs twice. A claim that was written although the call failed is reported as "outcome unknown"
    at the next decision.
  - A claim refused because another org's entry holds the key cannot succeed later. That resume ends in
    `ERROR`, as before without a fallback.
  - No `OrgSecurityException` is answered with a fallback any more, on a live turn either.
- **Conversation responses leave `orgId` out.** Stamping had added the field to the raw conversation log
  and to the full approval status (REST and MCP), the visible changes in single mode. The stored
  conversation keeps it.
- **`OrgStoreAccessGuardTest`** also sees a class that reaches a database only through a
  `java.sql.Connection`, a `MongoDatabase` or a `MongoClient`, and a planted test covers each way in.
  Six classes came to light and are listed: `PersistenceModule`, `MongoResourceStorageFactory`,
  `BlobBackend`, `PostgresLateIndexes`, `EddiPgVectorEmbeddingStore` and `PgVectorSchema`. A class now
  counts as routed only when it calls a scoping or stamping helper, not when it names a constant of one or
  mentions it in a comment. Planted tests cover that, and a helper with a new public method fails the test
  until the guard knows it.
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
- `PostgresOrgColumnPrivilegesTest` (new) creates the tables of 6.7.1 from that release's DDL and runs the
  documented statements as their owner. Then it starts the stores as a role without DDL rights and as one
  that does not own the tables.
- Resumes with a failing journal are tested in the tool loop, in the LLM task with `onError: fallback`, in
  the pipeline with `continueOnFailure`, and in the service that restores the pause, with and without a
  cluster lease.

### What's next

The guards per statement and per hand-off, then the remaining stores, as separate PRs.

## 🔀 merge(org): bring packages 7a-7f up to current main (2026-12-22)

**Repo:** EDDI (`feat/org-7f-ratings-budgets`)

### What changed and why

Packages 7a–7f stamp and scope the first 14 stores (28 classes) by org. They go to `main` as one PR. They
were stacked on `feat/org-6-quota-keys`, which `main` received as a squash merge (#1708).

- **The final head of #1708 was merged first, then `main`.** The tree #1708 was squashed to is
  the merge of that head with the `main` it landed on, so the second merge had no conflicts.
- **Schema creation.** `main` moved every PostgreSQL store to `PostgresSchema.runOnce`, which
  runs the DDL once per deployment under a lock. It now has overloads that also pass the
  connection, so the stores add `org_id` in the same step (`OrgSql.ensureOrgColumn`).
  - The connection grant and name-claim stores can run with a role that may not run DDL, if the
    table already has the columns they need. `org_id` is now one of those columns.
- **Store methods `main` added merged without a conflict and were not scoped.** They now stay in
  the bound org like the methods around them, on MongoDB and PostgreSQL:
  - Conversation memory: the state swap, ending a conversation that is not paused, the state and
    pause read, the existence check, the bounded listing by state, raising and lifting the
    fence, and every read and write of a pending continuation.
  - Connections: renewing, storing and completing a token refresh, deleting a claimed grant, and
    the reliance and withdrawal steps of a name claim.
  - Configuration storage: reads from the primary, lookups of documents that contain one of
    several values, and the removal of history without a current version.
  - The clearing of a user conversation's silent-observer mark.
- **`OrgStoreAccessGuardTest`** lists the 45 classes with direct database access that `main`
  added meanwhile, grouped by the stores they belong to. They are routed with the later packages.
  The guard now matches `javax.sql.DataSource` only. A mail attachment's
  `jakarta.activation.DataSource` reaches no database.
  Six more classes that only take a connection or the MongoDB database were found later and are
  listed too.
- **The org isolation tests call each of these methods from another org**, with the owner's own
  version, token and claimant, so that only the org scope can refuse the call.

Single mode adds no predicate and behaves as before. Multi mode is still refused at startup.

### What's next

The guards per statement and per hand-off, then the remaining stores (schedules, user memory,
secrets and the ones the guard lists), as separate PRs.
