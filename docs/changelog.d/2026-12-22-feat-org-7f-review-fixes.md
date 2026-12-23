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
  - The columns `connection_grants` and `connection_name_claims` gained earlier are added in the same way.
    Their `ALTER TABLE` ran at every start, with a wait of up to 60 seconds, even when the column was there.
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
  - *The client is answered even when the database is gone.* The answer used to need a read of the
    conversation; when that failed, the client waited for the agent timeout. It now comes from memory, about
    5 seconds after the failure, and holds nothing of the discarded resume. The journal is asked before
    anything else, so an outage costs one driver timeout (30 seconds with MongoDB) and not several, which
    used up the turn's time limit and lost the approval. A resume dropped before it
    ran, or one that lost its cluster lease, answers in the same way.
  - *A cancel is not undone.* A conversation cancelled while the journal failed could get its pause back,
    timeout included, so an `AUTO_APPROVE` could have run the cancelled tool. The cancel is now read again
    around every write that restores the pause, and is retried until it is stored. It also counts
    when the service could not read the conversation's state; the caller still gets the error. A REST
    cancel whose owner check cannot reach the database is refused and changes nothing. It is kept in memory only:
    if the process dies first, recovery restores the pause.
  - *An outage at the final write no longer strands the conversation.* When the approved tool had run and the
    database failed during the model call, the write of the finished turn failed, and so did recording
    `ERROR`: the conversation stayed `IN_PROGRESS`, on a single node until the next restart. The pause
    is now restored as after a journal failure, with the same retries, back-off, metric and audit entry, also
    when the time limit runs out during that write. An `ERROR` that was recorded stays, a cancel
    wins, and a write that landed after all is not touched. The caller may already have seen the
    answer of the turn that was not stored: making it wait for the write would delay every resume, so
    this is documented instead.
  - *A repeated cancel settles the first one.* After an outage, a second cancel that was stored left the first
    one marked as outstanding until its next retry, up to a minute later, and a decision on a new pause
    got a 409 meanwhile.
  - *A new org observer starts without known call sites.* The list of unbound callers is capped at 200 per
    process, and in a long test run an earlier test could fill it, so that `OrgQuotaKeysTest` heard only of
    an overflow. `OrgContext.configure`, called once at startup, now clears the list.
  - *Recording a result is retried* for up to about 5 seconds. A call whose result still cannot be recorded
    is reported as "outcome unknown" at the next decision.
  - *The journal is asked before any check that can refuse an approved call.* A call that ran before the pause was
    restored could be reported as not executed when its request had changed since, and the model could
    have issued it again.
  - *A spending limit reached meanwhile* still stops the approved calls that have not run. The reply
    now names them, and those that ran, before the fallback answer. The message for a changed configuration no longer says
    that nothing was executed when something was.
  - *Automatic decisions back off* from 2 minutes to an hour. After eight in a row that could not be applied,
    the timeout is switched off and the pause waits for a person. New: the counter
    `eddi_hitl_decision_not_applied_total`, its dashboard series, and the audit entry `hitl.decision.not_applied`.
  - *The reply waits until the resumed pipeline has returned.* A step that ended the conversation and then failed
    on the journal was reported as ended, and an `Error` could be answered as success.
    Streamed tokens are not delayed.
  - The REST, stream and Discord texts say that the decision was not applied "or only in part".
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
  cluster lease. One test runs the whole chain with a real tool loop, LLM task, pipeline and conversation.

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
- **`main` was merged once more on 2026-12-23.** Four files conflicted. Two sat only side by side: a helper
  each in `PostgresConversationMemoryStore`, and in `DataLayoutGuard` the check of the
  datastore type, which now runs before the layout is read and published. The new writes were scoped:
  - The conditional replaces of a live and of an archived row, which the erasure of an owner uses,
    on both databases (`replaceIfUnchanged`, `replaceHistoryIfUnchanged`). On MongoDB they stamp the row too.
  - The mark for a conversation with an A2A peer: setting it, reading it, and the full write that must
    not drop it.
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

## ✨ feat(org): stamp and scope conversation ratings and team budgets by org (organizations Phase 1, package 7f) (2026-12-07)

**Repo:** EDDI (`feat/org-7f-ratings-budgets`, stacked on `feat/org-7e-workspace-config`)

### What changed and why

Phase 1 task 5 (plan §6.4, §8.1–§8.3), sixth slice. This package routes the conversation
rating store and the team budget store on MongoDB and PostgreSQL.

- **MongoDB (`ConversationRatingStore`, `MongoTeamBudgetStore`).**
  - Every filter passes through `OrgCollections.filter`, including:
    - the rating listings, counts, streams, review updates and bulk triage;
    - the budget's conditional adjustments and the reads that explain a refusal.
  - Both rating summaries are aggregations. Each one is written with the scoped
    `$match` inline as its first stage, which is the form the store guard checks.
  - The rating upsert, the spend upsert and the month the adjustments create first are
    stamped with `OrgCollections.stampUpdate`.
- **PostgreSQL (`PostgresConversationRatingStore`, `PostgresTeamBudgetStore`).**
  - Adds `org_id` to `conversation_ratings` and `team_budget_months` at startup.
  - The rating store builds each WHERE clause from a filter, as a list of parameters. A
    new helper, `scoped(where, org)`, puts the org condition first in that clause, so it
    binds at a fixed index ahead of the filter's own parameters. `markReviewed` binds its
    SET values, then the org, then the filter.
  - The rating reads with a fixed WHERE clause (by conversation, user or id) also go
    through `scoped`. The other statements with a fixed clause append the predicate and
    bind it after their own parameters. In the budget `history`, the `LIMIT` placeholder
    moves after the org.
  - Each insert binds the org: the rating upsert, the spend upsert, and the empty month
    that `lockMonth` creates.
- **Upserts no longer change another org's row.** The rating upsert and the spend upsert
  end in `RETURNING`, so `conflictGuard` goes between the update list and the
  `RETURNING`. When the guard refuses, no row comes back.
  - Each store turns that into an `OrgCollisionException` and a `[SECURITY]` log line. Before
    this, the spend upsert would have reported the caller's own amount as the month's
    total.
  - On MongoDB, the upserts hit the unique key instead. The spend upsert then reports
    the accounting as unavailable.
  - The two backends' refusals reach `TeamSpendMeter.charge` differently:
    - on PostgreSQL the `OrgCollisionException` drops the charge;
    - on MongoDB the unavailable error keeps the charge pending and retries it.
    Either way the owner's month is untouched. A legitimate group id never collides
    across orgs, so this happens only when an org guesses another org's id.
  - **Adjustments.**
    - On MongoDB, a refused adjustment answers `REFUSED`.
    - On PostgreSQL, `lockMonth` first inserts the month if absent, then locks it. When
      it cannot see the row, it fails with the same "unavailable" error an outage gives.
      A missing row means one of two things: another org holds the month, or the
      expiry sweep deleted it between the two statements. The store cannot tell these
      apart, so it raises no security alarm.
- **The two expiry sweeps stay platform-wide.** `deleteExpired` on both budget stores is
  a retention sweep: it applies the same rule to every org and reads nothing back. Each
  carries an `// org-scoped:` marker that says so, like the HITL journal's cleanup in
  package 7c.
- **GDPR operations by user are scoped,** as in 7b–7d. These are `readByUserId`,
  `deleteByUserId`, and `clearReviewer`, which runs when a reviewer is erased.
- **Fallback attribution.** The four stores join `OrgContext.STORAGE_CLASSES`.

**Not covered here:**

- **Keys stay global (plan B.2).** A rating is keyed by conversation and step, and a
  budget month by group and month. Conversation and group ids are globally unique, so
  another org reaching one of these keys means it guessed an id.
- **Cross-org GDPR erasure** is still open, as recorded for package 7d.

### Guards

- A `DO UPDATE` that only appears in a comment no longer counts toward the
  conflict-guard rule. Before this, Javadoc that described an upsert demanded a guard
  for it.
- The four stores join the routed floor. The pinned list is down to 71 classes.

### Tests

- **`RatingBudgetOrgIsolationTest`** (new, MongoDB and PostgreSQL, Testcontainers,
  multi mode). Each test writes as one org, checks the stamp on the raw record, then
  calls every method from another org:
  - for ratings: the reads, counts, streams, summaries, the review update, the bulk
    triage, clearing a reviewer, the upsert and both deletes;
  - for budgets: the reads, the spend, and both adjustments.
  Finally it proves the owner's record is unchanged. The other org's adjustments would
  pass the cap check, and its expected adjustment is the owner's, so only the org scope
  can refuse them. Its `count(all)` must be 0, so the test also checks scoping when the
  filter has no conditions.
- **Mutation check.** 56 mutants. Each one drops one MongoDB scope or stamp, neutralizes
  one PostgreSQL org condition (`org_id = ?` becomes `?::text IS NOT NULL`, so the bind
  still lines up), replaces one bound stamp, removes one conflict guard or removes one
  column migration.
  - The first run killed 42. Seven of the survivors were gaps in the test, and the test
    now covers each one:
    - **Bulk triage.** It had nothing NEW to mark, because the owner's only rating was
      already reviewed. The owner now keeps a second rating NEW.
    - **Tag summary.** Another org's top tags were never checked. On MongoDB the leak
      also needs a bucket to land in, because a `$group` over no documents returns
      none. So another org now writes a rating of its own and summarizes without a
      filter. It must see its own tag only.
    - **The reads after a refused adjustment.** Unscoped, they answer `DUPLICATE` for
      the owner's transfer id and `CONFLICT` for a stale expectation, which tells
      another org that the month exists. Another org now replays the owner's transfer
      and a stale adjustment, and must get `REFUSED`.
    - **The stamp of a month an adjustment creates.** It was never the first write.
      Now it is.
  - Five survivors drop a `stampUpdate` from a MongoDB upsert. They were **not**
    equivalent, although the first version of this entry, and package 7d's, said so:
    - An inserting upsert copies `orgId` from the scoped filter only after the marker.
      Before it, the filter is unchanged and the stamp is the only thing that writes
      `orgId`. The isolation tests run in multi mode, so they could not see a dropped
      stamp.
    - **`MongoUpsertStampSingleModeTest`** (new) runs each inserting upsert with the
      marker absent and reads the raw document. That covers the grant and name-claim
      upserts from 7d, the rating upsert, the spend upsert, and the month an adjustment
      creates.
    - The store guard missed the rating upsert, because it passes its options as a
      variable. The guard now treats variable options, and any `upsert(...)` other
      than an inline `upsert(false)`, as a possible upsert that must be stamped.
    - Seven stamp mutants (these five plus the two from 7d) were rerun. All seven
      were killed: five by the new test, and two, on the duplicate-key retry paths
      the test never reaches, by the guard.
  - Two survivors are equivalent: the predicates on the two PostgreSQL adjustment
    UPDATEs. Those run only after the scoped `lockMonth` has found and locked the row.
    They stay as defense in depth.

**Next:** schedules, then user memory, then secrets, each on its own.

## ✨ feat(org): stamp and scope workspace settings, branding and global variables by org (organizations Phase 1, package 7e) (2026-12-06)

**Repo:** EDDI (`feat/org-7e-workspace-config`, stacked on `feat/org-7d-connections`)

### What changed and why

Phase 1 task 5 (plan §6.4, §8.1–§8.3), fifth slice. Plan §9.7 lists variables and
branding as per-org data, with platform catalog defaults to follow (§10.1). This package
routes three stores on MongoDB and PostgreSQL:

- the per-tenant workspace settings;
- the brand and its images;
- the global variables.

- **MongoDB (`MongoWorkspaceSettingsStore`, `BrandingStore`, `GlobalVariableStore`).**
  - Every filter passes through `OrgCollections.filter`, including the brand's
    compare-and-set replacement.
  - Every write is stamped with `OrgCollections.stamp`: the brand's first insert, its
    replacements, the image upserts, the settings replacement and the variable upsert.
    A replacement document has to carry the org, because it replaces the whole stored
    document.
- **PostgreSQL (`PostgresWorkspaceSettingsStore`, `PostgresBrandingStore`,
  `PostgresGlobalVariableStore`).**
  - Adds `org_id` to `workspace_settings`, `branding`, `branding_assets` and
    `global_variables` at startup.
  - Each insert binds the org.
  - Every read, update and delete appends the predicate and binds it. The two variable
    listings end in `ORDER BY`, so there the predicate goes before that clause.
- **Upserts no longer overwrite another org's row.** The settings write, the image
  upsert and the variable upsert use `ON CONFLICT ... DO UPDATE` on keys that are still
  global, so each one carries `conflictGuard`, as in package 7d. A refused update
  throws an `OrgCollisionException` and logs the refused key as `[SECURITY]`. On MongoDB the scoped upsert
  runs into the unique `_id` instead and throws a raw duplicate-key
  `MongoWriteException`.
- **The brand's compare-and-set reports a lost race.** Another org's first write
  collides with the owner's brand and inserts nothing (`ON CONFLICT DO NOTHING` on
  PostgreSQL, a duplicate key on MongoDB). Its replacement matches no row. Both return
  `false`, the answer a lost race in the same org already gets.
- **Fallback attribution.** The six stores join `OrgContext.STORAGE_CLASSES`.

**Not covered here:**

- **Keys stay global (plan B.2).** The brand is one record under the fixed id
  `brand`, and each image is one record per slot. Workspace settings are one row per
  tenant, and variables are keyed by tenant and key. Until B.2 adds the org to these
  keys, a second org cannot hold its own brand, images, settings for the same tenant,
  or a variable under the same tenant and key.
  - `BrandingService` sees the second org's first write as a lost race, so that org is
    told its brand changed concurrently, not that the brand belongs to another org.
  - As in package 7d, ADR 0001 forbids rewriting primary keys, so per-org settings and
    variables come from the tenant becoming per-org.
- **The service caches in front of these stores are not keyed by org yet.** Plan §8.6
  covers caches as their own step, after the direct stores. Until that step, in multi
  mode, the first org to load a value would serve it to every other org until the cache
  entry expires. The caches are:
  - `BrandingService`: one `State` under a fixed key;
  - `GlobalVariableResolver`: keyed by tenant only;
  - `WorkspaceSettings`: one snapshot for the tenant.

  All three need `OrgKey` keys in the cache step. The variable values also feed model
  configuration, and so the `ChatModelRegistry` caches, which §8.6 already lists as
  credential-bearing. Multi mode must stay refused until that step lands; the plan lists it as a
  precondition (§5.3), and nothing at run time checks it.
- **A refused write reaches the API untyped.** On PostgreSQL it is the
  `OrgCollisionException`; on MongoDB it is the duplicate-key `MongoWriteException`.
  Either way, `RestGlobalVariableStore` and `BrandingService.putAsset` most likely
  answer 500. A refused brand write is retried `ASSET_WRITE_ATTEMPTS` times before the
  service reports the conflict.
- **Unauthenticated callers.** `IRestBranding` is `@PermitAll`. Variables are also
  resolved on background paths such as schedules. Both reach these stores with no org
  bound unless the entry point binds one (plan §7.1, which binds branding by host, and
  §7.3 for background calls). In multi mode, `OrgContext.require()` refuses them.
- **Platform defaults (§10.1)** are not part of this package. A store returns only the
  bound org's own records.

### Guards

The six stores join the routed floor in `OrgStoreAccessGuardTest`. The pinned list is
down to 75 classes.

### Tests

- **`WorkspaceConfigOrgIsolationTest`** (new, MongoDB and PostgreSQL, Testcontainers,
  multi mode). For each store, the test:
  1. writes as one org;
  2. checks the org on the raw document or row;
  3. calls every method once from another org;
  4. proves the owner's record is unchanged.
  The branding test clears the fixed-id records before and after it runs. The other
  org's brand replacement uses the owner's current revision, so only the org scope can
  refuse it.
- **Mutation check.** 36 mutants, all killed. Each one drops one MongoDB scope or
  stamp, one PostgreSQL predicate together with its bind, one bound stamp, one conflict
  guard or one column migration. Unlike package 7d's upserts, the MongoDB writes here
  are whole-document replacements, and an upsert's replacement does not inherit the
  filter's `orgId`. So every stamp matters, and every stamp is killed.
- `PostgresGlobalVariableStoreTest` answers the column probe. Tests that stub
  `prepareStatement(anyString())` answer it again afterwards, because a later stub
  outranks the probe's.

**Next:** ratings and team budgets (7f), then schedules, user memory and secrets one at
a time.

## ✨ feat(org): stamp and scope connection grants, name claims and settings by org (organizations Phase 1, package 7d) (2026-12-06)

**Repo:** EDDI (`feat/org-7d-connections`, stacked on `feat/org-7c-work-starters`)

### What changed and why

Phase 1 task 5 (plan §6.4, §8.1–§8.3), fourth slice. This package routes the three
connection stores on MongoDB and PostgreSQL:

- the OAuth grant store, which holds each user's sealed tokens and refresh lease;
- the connection name claims, which reserve a connection's name while it is created;
- the per-tenant connection settings.

- **MongoDB (`MongoConnectionGrantStore`, `MongoConnectionNameClaimStore`,
  `MongoConnectionSettingsStore`).**
  - Every filter passes through `OrgCollections.filter`. That includes the refresh
    claim and the compare-and-set writes (`completeRefresh`, `updateSealedTokens`,
    `takeOver`), so another org's call matches nothing.
  - Every upsert is stamped: `OrgCollections.stampUpdate` for the grant and claim
    upserts, and `OrgCollections.stamp` for the settings replacement.
- **PostgreSQL (`PostgresConnectionGrantStore`, `PostgresConnectionNameClaimStore`,
  `PostgresConnectionSettingsStore`).**
  - Adds `org_id` to `connection_grants`, `connection_name_claims` and
    `connection_settings` at startup.
  - Each insert binds the org.
  - Every read, update and delete appends the predicate and binds it last.
- **Upserts no longer overwrite another org's row.** The grant upsert and the settings
  write use `ON CONFLICT ... DO UPDATE` on keys that are still global: `(tenant_id,
  connection_name, principal)` for grants and `tenant_id` for settings. Unguarded, a
  second org writing the same key would have overwritten the first org's sealed tokens
  or settings.
  - The new `OrgSql.Predicate.conflictGuard(table)` appends `WHERE <table>.org_id =
    EXCLUDED.org_id` from the marker on. A collision with another org's row then
    updates nothing.
  - The store turns those zero rows into an `OrgCollisionException`, whose message is
    generic, and logs the refused key as `[SECURITY]`. MongoDB also refuses the write, but differently: its scoped upsert
    runs into the unique index and throws a raw duplicate-key `MongoWriteException`,
    without the security log marker.
  - Before the marker the statement is unchanged.
  - `PostgresResourceStorage` had the same helper privately (package 7a). It now uses
    the shared one.
- **GDPR export and erasure by principal are scoped too.** `findAllByPrincipal` and
  `deleteAllByPrincipal` cover every tenant, as before, but only within the bound org.
  This matches how package 7b scoped user deletion in conversation memory.
- **Fallback attribution.** The six stores join `OrgContext.STORAGE_CLASSES`.

**Not covered here:**

- **Keys stay global (plan B.2).** The B.2 step replaces them with org-including keys.
  Until then:
  - a second org cannot use a connection name another org has claimed in the same
    tenant. `claim` reports it as held, but the second org's `find` cannot see the
    holder, so `RestConnectionStore.claimName` answers "a create is in progress"
    instead of "name taken", and keeps answering that;
  - a second org cannot hold a grant on the same tenant, connection and principal;
  - a second org cannot hold its own settings row for the same tenant.
- **GDPR erasure and export reach only the bound org.** `GdprComplianceService` calls
  the by-principal methods once, in whatever org it runs in. Before the marker that is
  every grant. In multi mode, erasing a user in one org leaves their sealed grants in
  another org, and the export leaves those out. Packages 7b and 7c behave the same way.
  A cross-org erasure path is needed before multi mode ships.
- **Settings are one row per tenant**, keyed by `_id` on MongoDB and by primary key on
  PostgreSQL. Today the tenant is always `"default"`, and ADR 0001 forbids rewriting
  primary keys. So per-org settings come from the tenant itself becoming per-org, which
  `ConnectionConfiguration.tenantId` already anticipates, not from a key change.

### Guards

`OrgStoreAccessGuardTest` gains a rule for upserts. A routed class needs one
`conflictGuard(...)` for each `ON CONFLICT ... DO UPDATE` that has no `// org-scoped:`
marker. The rule counts per file, because the SQL often sits in a constant away from the
method that runs it. Comments are stripped before the guards are counted, so a Javadoc
that names `conflictGuard(...)` does not count as one; a mutant that swaps the real guard
for such a comment fails the rule. The six stores join the routed floor, and the pinned list is down to
81 classes.

### Tests

- **`ConnectionOrgIsolationTest`** (new, MongoDB and PostgreSQL, Testcontainers, multi
  mode). For each store, the test:
  1. writes as one org;
  2. checks the org on the raw document or row;
  3. calls every method once from another org;
  4. proves the owner's record is unchanged: the same sealed token, the same refresh
     lease, the same claim holder, the same settings.
  Another org's upsert on the same grant key, and its settings write on the same
  tenant, are refused.
- `OrgSqlTest` covers `conflictGuard`.
- `OrgSqlMocks.answerOrgColumnPresent` is a public test helper that answers the column
  probe for mocked JDBC tests outside `datastore.postgres`. The mocked grant and name
  claim tests count the statements they prepare, and that count now leaves out the
  probe's statement. `MongoConnectionSettingsStoreTest` expects the stamped `orgId`.
- **Mutation check.** 53 mutants. Each one drops one MongoDB scope or stamp, one
  PostgreSQL predicate together with its bind, one bound stamp, one conflict guard or
  one column migration. 51 were killed.
  - The first run left three more alive, all gaps in the test:
    - another org's `claimRefresh` ran only while the owner held the lease, so the
      lease condition refused it whether or not the store was scoped. The test now
      also tries it before any lease is held;
    - another org never retried `claim` with the owner's token. The test now does.
  - The two survivors remove the explicit `stampUpdate` from the grant upsert and the
    claim upsert. This entry first called them equivalent, which holds only after the
    marker: an inserting upsert copies `orgId` from the scoped filter, but before the
    marker the filter is unchanged and the stamp is the only thing that writes `orgId`.
    Package 7f adds the single-mode test that kills both
    (`MongoUpsertStampSingleModeTest`).

**Next:** workspace settings, branding and global variables (7e), then ratings and team
budgets (7f), then schedules, user memory and secrets one at a time.

## ✨ feat(org): stamp and scope agent triggers, user conversations and the HITL tool journal by org (organizations Phase 1, package 7c) (2026-12-05)

**Repo:** EDDI (`feat/org-7c-work-starters`, stacked on `feat/org-7b-conversation-memory`)

### What changed and why

Phase 1 task 5 (plan §6.4, §8.1–§8.3), third slice. This package routes three
request-thread stores on MongoDB and PostgreSQL. Each one starts work or records it for
a conversation: the agent trigger store, the user conversation store, and the HITL
tool-call journal.

- **MongoDB (`AgentTriggerStore`, `UserConversationStore`, `HitlToolJournalStore`).**
  - Every filter passes through `OrgCollections.filter`. That includes the full listing
    of triggers, which now reads `find(scoped(new Document()))`.
  - Every insert and replacement is stamped through `OrgCollections.stamp`, which
    overwrites any org the caller supplied.
  - The conditional update and delete of a trigger keep their compare-and-set shape: the
    filter is the scoped current document, so another org's call matches nothing.
- **PostgreSQL (`PostgresAgentTriggerStore`, `PostgresUserConversationStore`,
  `PostgresHitlToolJournalStore`).**
  - Adds `org_id` to `agent_triggers`, `user_conversations` and
    `hitl_tool_execution_journal` at startup (`OrgSql.ensureOrgColumn`).
  - Each insert binds the bound org to `org_id`.
  - Every read, update and delete appends the predicate to its `WHERE`, before `LIMIT`
    where the statement has one, and binds it last.
  - The full listing of triggers has no `WHERE`, so it takes the new `OrgSql.Predicate.where()`.
- **The journal's retention cleanup stays a platform sweep.** It deletes completed rows past
  retention for every org under one rule and reads nothing back, so it keeps no org. It is
  marked `// org-scoped:` with that reason.
- **Fallback attribution.** The six stores join `OrgContext.STORAGE_CLASSES`.
- **New helpers.** `OrgSql.Predicate.where()` is the leading form, for a statement
  without `WHERE`; the trigger listing above uses it. Two more are added and unit-tested
  for the packages still to come, but no store calls them yet:
  - `OrgSql.Predicate.sql(alias)`: the predicate on a qualified column, for joins;
  - `OrgCollections.stampUpdate(Bson)`: an upsert's update with the org `$set` alongside
    it. Several of the stores still to come (settings, budgets, quotas) write by upsert.

**Not covered here:**

- `RestAgentTriggerStore` caches triggers by intent above the store. In multi mode, a
  trigger cached for one org would still be served to another. Caches are re-keyed by org
  in their own step (plan §8.6), not per store.
- **Unique keys stay global (plan B.2).** `agent_triggers` is unique on `intent` and
  `user_conversations` on `intent` + `userId`, across all orgs. So a second org that
  creates a trigger under an intent another org already uses gets "already exists", the
  same answer as for an intent of its own: the key collides, and the error tells it that the
  intent is taken, not by whom. The create paths' existence
  checks are scoped, but the unique index answers regardless, so dropping their scope
  changes no outcome. That is also why those three mutants survive (below). Moving the
  keys to `(org, key)` is the B.2 step, not this package.

### Guards

`OrgStoreAccessGuardTest` gains `everyCallInARoutedClassIsScopedAndStamped`. Before this
package, one mention of a helper was enough for a class to count as routed. Now each
call in a routed class is checked:

- every filtering MongoDB call (`find`, `update*`, `delete*`, `countDocuments`,
  `replaceOne`, `findOneAnd*`) passes its filter through `scoped(...)` or
  `OrgCollections.filter`;
- every `distinct` filter and the leading stage of every `aggregate` is scoped;
- every insert, replacement and upsert writes a stamped document;
- every method that prepares SQL binds the org: it binds a predicate, binds
  `OrgSql.stampValue()` on insert, or adds the column. Naming the helper is not enough. A
  predicate appended but never bound passes every single-mode test and fails only in
  multi mode, on a missing parameter, so a method that appends one without binding it
  fails the guard.
  - This check runs per method, so it is still coarse. It catches a method that forgot
    the org, but not a second statement inside a method whose first statement is bound.
  - It finds methods by their indentation, so code outside a matched method is not
    checked.
  - The isolation tests in multi mode are what catch the rest.
- every routed class is listed in `STORAGE_CLASSES`.

A call the syntax cannot judge carries `// org-scoped:` or `// org-stamped:` with its
reason. The guard found six such calls in code routed earlier, and they now carry the
marker:

- in `MongoResourceStorage`, the calls that filter or write through the scoped
  `historyRow`: the history upsert and the two untombstones;
- in `ConversationMemoryStore`, the insert and the fenced replace, whose snapshots are
  stamped before the call, and the tail `aggregate`, whose pipeline opens with a scoped
  `$match` built outside the call.

The six stores join the routed floor, and the pinned list is down to 87 classes. The
guard has known gaps that this package does not hit:

- the `aggregate` check accepts `scoped(` anywhere in the pipeline, not only in the
  leading stage;
- an upsert is recognised only as the literal `upsert(true)`;
- `bulkWrite` models and `estimatedDocumentCount` are not inspected.

These are tightened as the stores that use them are routed.

### Tests

- **`WorkStarterOrgIsolationTest`** (new, MongoDB and PostgreSQL, Testcontainers, multi
  mode). For each store, the test:
  1. writes as one org;
  2. checks the org on the raw document or row;
  3. proves the owner's own reads find the record;
  4. calls every method from another org, the creates and the claim included, which finds,
     changes and deletes nothing:
     another org's `markExecuted` leaves the journal entry `EXECUTING` with no result;
  5. lets the owning org delete the record.
- The mocked `PostgresAgentTriggerStoreUnitTest`, `PostgresUserConversationStoreUnitTest`,
  `PostgresHitlToolJournalStoreUnitTest` and `PostgresJournalExtraCoverageTest` now
  answer the column probe. `AgentTriggerStoreTest` stubs the scoped `find(Bson)`.
- `OrgSqlTest` covers the leading and qualified predicate forms. `OrgCollectionsTest`
  covers the upsert stamp.
- **Mutation check.** Each scope, stamp, predicate and column probe was removed one at a
  time, and `WorkStarterOrgIsolationTest` was rerun after each removal. 40 mutants were
  killed. The conditional update and delete of a trigger read scoped and then write
  scoped, so removing a single scope is masked. Those were checked in pairs, and every
  pair was killed. The three survivors are the scoped existence checks on create, which
  the global unique index makes redundant (see B.2 above).

**Next:** the remaining request-thread stores (connection grants, name claims and
settings; workspace settings, branding, global variables, ratings, budgets), then
schedules, user memory and secrets one at a time, then the asynchronously written stores,
which capture the org when the write is queued.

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
    `SET LOCAL lock_timeout = '1s'`, so the timeout does not stay on the pooled connection,
    and a lock timeout is retried, 4 attempts in all, after a growing pause. Any other failure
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

## Approval resume: six findings of the review of f99773cb (2026-12-23)

`labsai/EDDI`, branch `feat/org-7f-ratings-budgets`. Both databases behave the same.

- **A cancel against a claim.** The check for an owed cancel now runs under the pause lock,
  and a cancel raises its flag under it. Before, a cancel that landed between the check and
  the claim was confirmed and the decision ran anyway. A cancel now waits for a settlement
  attempt in progress (up to one store timeout in an outage).
- **A refused resume and its successor.** `notRun()` gives the settlement the refused
  lease's fence before the first attempt, so it cannot end or reopen the `IN_PROGRESS` of
  the node that took the conversation over.
- **A refused call is not "already carried out".** The loop gives up the claim of a call it
  refused before the tool ran (`releaseClaim`) instead of recording the refusal as its
  result. A later decision may run it. A new journal status was not used: older nodes could
  not read it.
- **Cost of a resume that stored nothing.** The tool cost of the calls that ran rides on the
  journal failure, is metered to the tenant and is named on the
  `hitl.decision.not_applied` audit entry. Still not covered: when the tenant's quota
  accounting is unavailable in the same outage, the charge is carried on the discarded step
  and lost.
- **Journal retention.** A completed entry no longer gets `claimedAt` at its claim
  (PostgreSQL: the largest value, the column is `NOT NULL`); `startRetention` sets it once
  the resume of that pause is stored. Before, a restored pause that stayed open past the
  retention could run an approved call a second time. No new column or index, and older
  nodes read the new rows. Alternatives not taken: a periodic refresh of the entries of open
  pauses (polls every paused conversation), no expiry at all (unbounded growth).
- **Guard.** `// org-scoped:` excuses the filter only; a replace or upsert under it is still
  checked for the stamp. No existing write failed the tightened check.
