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
  claim waits for that commit. `health_daily` itself is unchanged.
- **Retention** deletes the claim with the day (`deleteOlderThan`), and still returns the number of daily rows.

Documented in [`docs/agent-health.md`](../agent-health.md) (the drain step, the datastore table and the upgrade steps for an earlier `main` build).

### Tests

- `HealthRollupServiceTest`: a superseded rollup neither clears nor defers; a rollup that stalls while another
  node rolls the same day up (an in-memory fenced store) cannot overwrite the newer count.
- `MongoHealthDailyStoreTest`, `PostgresHealthDailyStoreTest` (new): the replace is filtered on / locks the claimed
  generation, and a superseded claim writes nothing.
- `HealthRollupStoresContract.dailyFence` (both `*HealthRollupStoresIT`): a stale claim cannot overwrite, add a row,
  or restore rows after a newer empty result; a retry under the same claim is idempotent; the claim outlives an
  empty day.
- `PostgresHealthRollupStoresIT.claimWaitsForReplace`: two connections. While a replace is in flight past its claim
  check, a new claim of the same day waits for its commit.
- Mutation-checked: removing the generation filter (MongoDB), the claim check or its `FOR UPDATE` lock
  (PostgreSQL), claiming after the read, or clearing a superseded entry each fails a test.

### Design decisions

- **A fresh claim per rollup, not the dirty entry's token.** The token is a random UUID and orders nothing, and the
  dirty entry is deleted on clear; the generation lives with the daily data, where it outlives an empty day.
- **Each rollup takes its own claim**, so two live rollups never hold the same one. The exception is a day whose
  claim retention deletes while it is still being rolled up: the next claim starts again at 1, and an older
  in-flight rollup holding generation 1 can then store too. That needs `eddi.health.daily-retention` shorter than
  `eddi.health.facts-retention`, or the two equal and a pass that stalls across the UTC midnight that moves the
  cutoff. The defaults (730 and 90 days) rule both out. Where it happens, what is stored is rows of a day already
  past the daily retention — a rollup could recreate those before this change too — and the next daily retention
  sweep deletes them again. A clock-seeded generation would close it, at the price of trusting node clocks; not
  worth it for rows that expire on the next sweep.
