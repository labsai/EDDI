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
