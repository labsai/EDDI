## fix(documents): team library review follow-up (2026-12-19)

**Repo:** EDDI (`feat/doc-team-library-core`)

### What changed and why

- **Postgres `storeDerived` reads a team's limits before it borrows a pooled connection.** It used to
  read them while holding one, which could exhaust a small pool on its own concurrent writes. The
  limits are read again on each owner-change retry.
- **A team's quota check no longer charges the media view a write replaces** (GridFS, as the
  conversation and user quotas already did). Replacing an image with different content of the same
  size fits when the original did.
- **A team listing also matches the team-qualified name** (`team:engineering/handbook`), as the
  personal listing matches its own.
- **Docs:** a lowered per-team `retentionDays` is shown in `expiresAt` but not enforced yet, and
  removed team documents are visible to their contributor and administrators only.
- **Merged main:** `DocumentJobSweeper` keeps main's runner and `Pass` structure; the team's lowered
  concurrency is applied inside it.
- **A move or a promote into a library refuses to write once its locks have lapsed.** GridFS moveOwner/promote read the team's limits before taking the locks, and check they still hold both locks before the lineage rekey and again before the root update (equireHolding), so a mover that stalled past its lease cannot commit on stale usage. A unit test covers the lost lease.
