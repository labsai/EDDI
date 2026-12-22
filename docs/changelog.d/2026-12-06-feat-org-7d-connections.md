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
