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
