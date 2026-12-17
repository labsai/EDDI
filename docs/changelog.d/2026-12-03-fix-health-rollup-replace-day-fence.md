## 🐛 fix(health): fence the daily rollup's replaceDay so a stalled rollup cannot overwrite a newer one (2026-12-03)

**Repo:** EDDI (`fix/health-rollup-replace-day-fence`, into `main` after #1388)

### What changed and why

The Agent Health rollup recomputes a dirty agent-day from its turn rows and replaces the day's daily rows. The
replace was not fenced: a rollup that stalled past the schedule's lease (a wedged store call, a paused node) and
finished after a newer rollup of the same day overwrote the newer rows with what it had read earlier. The newer
rollup had already cleared the dirty entry, so the day kept the older counts until it was next marked. PR #1388
stated this limit in `HealthRollupService`'s Javadoc; this closes it.

- **Claim, then read, then fenced replace.** `IHealthDailyStore.claimDay` atomically advances a per-agent-day
  generation and returns it. The rollup claims the day *before* it reads the turn rows, and
  `replaceDay(agentId, day, generation, rows)` applies only while that generation is still the day's latest, so
  of two overlapping rollups only the one that claimed last can store its result. Its result may miss a turn the
  other rollup saw, but that turn was written after the dirty entry was read, and its own mark (or the self-heal, if the mark is lost) keeps the day dirty
  for the next pass. `replaceDay` now returns whether it stored.
- **The loser leaves the dirty entry alone.** A superseded rollup neither clears nor defers the entry: the newer
  rollup clears it, or, if that one fails, it stays queued for the next pass. `HealthRollupService.Result` gained
  `superseded`, which the `health-rollup` fire log prints.
- **MongoDB — one document per agent-day.** `healthdaily` now holds `{_id: agent|day, agentId, day, generation,
  rows[]}`. MongoDB updates one document atomically and needs a transaction for more, so per-row fences could not
  stop a stale rollup from inserting a row the newer one never had (or had just deleted, as after an erasure).
  The replace is now a single `updateOne` filtered on the generation. `find`, `findForAgents`,
  `firstDayByVersion` (`$unwind`) and `deleteOlderThan` read the new shape.
- **Upgrading from an earlier `main` build (MongoDB only).** No release carries #1388's per-row `healthdaily`
  documents, but a deployment that ran a `main` build between #1388 and this change has them. The new build reads
  one as a day without rows (the day looks empty until it is rolled up again) and retention removes it with its
  day; it cannot collide with an agent-day `_id`. To rebuild those days: stop every old node before the first new
  one starts (an old node's rollup deletes an agent-day document, claim included, and the old build cannot read
  the new documents, so neither a mixed cluster nor a rollback works), `db.healthdaily.drop()`, then move the
  `healthrollupstate` `self-heal` watermark's `at` back to before the first old build started, so the self-heal
  re-marks every day with turn rows written since. Days past `eddi.health.facts-retention` cannot be rebuilt.
  PostgreSQL needs nothing. The steps are in `docs/agent-health.md` and `MongoHealthDailyStore`'s Javadoc points
  to them. `HealthDirtyDays.markRange` has no operator entry point, so the watermark is the way to re-mark.
- **PostgreSQL — a claim table.** `health_daily_fence (agent_id, day, generation)`; the claim is
  `INSERT … ON CONFLICT DO UPDATE SET generation = generation + 1 RETURNING generation`, and `replaceDay` locks the
  claim row with `SELECT … WHERE generation = ? FOR UPDATE` in the transaction that replaces the rows. A newer
  claim waits for that commit. `health_daily` itself is unchanged; `health_daily_fence` is listed in
  `StoreParameterChecks.EDDI_TABLES`, so a knowledge base can never be pointed at it.
- **A day without a claim starts at a random generation** (`IHealthDailyStore.newGeneration`, in `[1, 2^62)`), not
  at 1. Retention deletes a day's claim with its rows; a claim made after that would otherwise restart at 1 and
  equal a generation a stalled rollup may still hold, so the stalled rollup could overwrite the newer rows.
  PostgreSQL inserts the seed; MongoDB claims with an update pipeline (`$cond` on a missing `generation`, the ids
  as `$literal`s) instead of `$inc`.
- **Retention is serialized with the replace (PostgreSQL).** `deleteOlderThan` deletes the claims and then the rows
  in one transaction, the order `replaceDay` locks them in: a replace that holds a claim the delete reaches commits
  first and its rows are deleted with the rest, and one that comes after waits, finds no claim and stores nothing.
  Before, the two deletes committed separately and a replace between them left expired rows behind. (MongoDB keeps
  a day in one document, so its delete and the fenced update are already atomic against each other.) It still
  returns the number of daily rows.
- **A day whose turn rows expire while they are read is not stored.** The turn-row retention runs on its own
  schedule; a rollup that admitted the oldest retained day before UTC midnight and read it after the sweep would
  have replaced the day's counts with an empty or partial result that nothing can rebuild. `rollUp` checks the
  day's age again after the read and stores nothing for an expired day; the pass clears the entry as `skipped`.

Documented in [`docs/agent-health.md`](../agent-health.md) (the drain step, the datastore table, retention and the upgrade steps for an earlier `main` build).

### Tests

- `HealthRollupServiceTest`: a superseded rollup neither clears nor defers; a rollup that stalls while another
  node rolls the same day up (an in-memory fenced store) cannot overwrite the newer count; a day whose turn rows
  expire during the read keeps its daily rows (`expiresDuringRead`).
- `MongoHealthDailyStoreTest`, `PostgresHealthDailyStoreTest` (new): the replace is filtered on / locks the claimed
  generation, and a superseded claim writes nothing; a new day's claim starts at the random seed; PostgreSQL
  retention deletes claims before rows in one transaction and rolls back on failure; the hold's `ResultSet` is
  closed before the rows are written.
- `HealthRollupStoresContract.dailyFenceAcrossRetention` (both `*HealthRollupStoresIT`): a claim recreated after
  retention differs from the stalled one, and the stalled replace stores nothing before or after it.
- `HealthRollupStoresContract.dailyFence` (both `*HealthRollupStoresIT`): a stale claim cannot overwrite, add a row,
  or restore rows after a newer empty result; a retry under the same claim is idempotent; the claim outlives an
  empty day.
- `PostgresHealthRollupStoresIT.claimWaitsForReplace`: two connections. While a replace is in flight past its claim
  check, a new claim of the same day waits for its commit. The test watches `pg_stat_activity` until the claim's
  `INSERT INTO health_daily_fence` is seen waiting on a lock, so a slow worker cannot pass it without the lock.
- Mutation-checked: removing the generation filter (MongoDB), the claim check or its `FOR UPDATE` lock
  (PostgreSQL), claiming after the read, or clearing a superseded entry each fails a test.

### Design decisions

- **A fresh claim per rollup, not the dirty entry's token.** The token is a random UUID and orders nothing, and the
  dirty entry is deleted on clear; the generation lives with the daily data, where it outlives an empty day.
- **Each rollup takes its own claim**, so two live rollups never hold the same one — also across retention,
  because a recreated claim starts at a random generation. The fence compares generations for equality only, so a
  random seed needs no clock: two seeds of the same day collide with a chance of about 2^-62.
- **The expiry recheck relies on ordering, not a lock.** A retention sweep that deleted any of the rows a rollup
  read computed its cutoff before that delete, so before the rollup's recheck, which therefore sees the day
  expired too, up to the clock skew between nodes around UTC midnight. If the recheck finds the day retained, the
  read finished before any sweep could start deleting it.
- **What remains.** With `eddi.health.daily-retention` set shorter than `eddi.health.facts-retention` (not the
  defaults, 730 and 90 days), a day past the daily retention but inside the turn-row retention is still rolled
  up, so a new claim made after the daily sweep writes that day's rows again until the next sweep deletes them.
  That is a configuration that contradicts itself, not a fencing gap: no stale rollup is involved.
- **Review follow-up.** The MongoDB upgrade step that moves the self-heal watermark back now upserts it, so a
  deployment whose old build never stored one still rebuilds its days. `PostgresHealthDailyStoreTest` now verifies
  that the store closes the statements and result sets it opens in `claimDay` and `deleteOlderThan`.
