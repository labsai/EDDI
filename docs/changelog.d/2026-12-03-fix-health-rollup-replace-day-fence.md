## 🐛 fix(health): fence the daily rollup's replaceDay so a stalled rollup cannot overwrite a newer one (2026-12-03)

**Repo:** EDDI (`fix/health-rollup-replace-day-fence`, on top of `feat/agent-health-h2b`)

### What changed and why

The Agent Health rollup recomputes a dirty agent-day from its turn rows and replaces the day's daily rows. The
replace was not fenced: a rollup that stalled past the schedule's lease (a wedged store call, a paused node) and
finished after a newer rollup of the same day overwrote the newer rows with what it had read earlier. The newer
rollup had already cleared the dirty entry, so the day kept the older counts until it was next marked. PR #1388
stated this limit in `HealthRollupService`'s Javadoc; this closes it.

- **Claim, then read, then fenced replace.** `IHealthDailyStore.claimDay` atomically advances a per-agent-day
  generation and returns it. The rollup claims the day *before* it reads the turn rows, and
  `replaceDay(agentId, day, generation, rows)` applies only while that generation is still the day's latest, so
  of two overlapping rollups only the one that read the rows last can store its result. `replaceDay` now returns
  whether it stored.
- **The loser leaves the dirty entry alone.** A superseded rollup neither clears nor defers the entry: the newer
  rollup clears it, or, if that one fails, it stays queued for the next pass. `HealthRollupService.Result` gained
  `superseded`, which the `health-rollup` fire log prints.
- **MongoDB — one document per agent-day.** `healthdaily` now holds `{_id: agent|day, agentId, day, generation,
  rows[]}`. MongoDB updates one document atomically and needs a transaction for more, so per-row fences could not
  stop a stale rollup from inserting a row the newer one never had (or had just deleted, as after an erasure).
  The replace is now a single `updateOne` filtered on the generation. `find`, `findForAgents`,
  `firstDayByVersion` (`$unwind`) and `deleteOlderThan` read the new shape. The collection ships in #1388 and
  has not been released, so no migration is needed.
- **PostgreSQL — a claim table.** `health_daily_fence (agent_id, day, generation)`; the claim is
  `INSERT … ON CONFLICT DO UPDATE SET generation = generation + 1 RETURNING generation`, and `replaceDay` locks the
  claim row with `SELECT … WHERE generation = ? FOR UPDATE` in the transaction that replaces the rows. A newer
  claim waits for that commit. `health_daily` itself is unchanged.
- **Retention** deletes the claim with the day (`deleteOlderThan`), and still returns the number of daily rows.

Documented in [`docs/agent-health.md`](../agent-health.md) (the drain step and the datastore table).

### Tests

- `HealthRollupServiceTest`: a superseded rollup neither clears nor defers; a rollup that stalls while another
  node rolls the same day up (an in-memory fenced store) cannot overwrite the newer count.
- `MongoHealthDailyStoreTest`, `PostgresHealthDailyStoreTest` (new): the replace is filtered on / locks the claimed
  generation, and a superseded claim writes nothing.
- `HealthRollupStoresContract.dailyFence` (both `*HealthRollupStoresIT`): a stale claim cannot overwrite, add a row,
  or restore rows after a newer empty result; a retry under the same claim is idempotent; the claim outlives an
  empty day.
- Mutation-checked: removing the generation filter (MongoDB), the claim lock (PostgreSQL), claiming after the read,
  or clearing a superseded entry each fails a test.

### Design decisions

- **A fresh claim per rollup, not the dirty entry's token.** The token is a random UUID and orders nothing, and the
  dirty entry is deleted on clear; the generation lives with the daily data, where it outlives an empty day.
- **Equal claims cannot happen**: each rollup takes its own claim, so there is no tie to break.
