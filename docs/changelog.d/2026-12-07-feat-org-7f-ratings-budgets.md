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
