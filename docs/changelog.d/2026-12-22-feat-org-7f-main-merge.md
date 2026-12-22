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
