## 🐛 fix(health): review follow-ups on the Agent Health code of #1388 (2026-12-08)

**Repo:** EDDI (`fix/health-1388-review-followups`)

CodeRabbit raised these on PR #1593 while that PR's diff briefly showed all of
#1388 (now on `main` as ee6bfbcb8e). They were resolved there as "belongs to
`main`"; this branch fixes them on `main`.

### What changed and why

- **Security — an oversized `from`/`to` range is refused before anything is
  allocated.** `HealthPeriods.window` checked the range length through
  `Window.days()`, which narrowed `ChronoUnit.DAYS.between` to an `int`:
  `from=-11757195-11-13&to=2026-12-03` spans 2³² + 1 days, read as 1, passed
  the 90-day check, and `/health/series` then built one point per day until
  the heap ran out — open to any caller with `VIEW`. The length is now
  measured as a `long` before a window exists, `from` may not be before
  2000-01-01 (a date near `LocalDate.MIN` also made the baseline throw a 500),
  and `Window.days()` uses `Math.toIntExact`, so a window built anywhere else
  throws rather than wraps. `RestAgentHealth` (and through it the MCP health
  tools) and `RestHealthPortfolio` are the only callers; compare windows are
  built from bounded values.
- **`costPerSession` is unknown, not `$0`, before the first rollup.** The spend
  comes from the daily rows, the sessions from the turn rows; with sessions
  counted and no turn rolled up, the measure now answers `null` with the hint
  "Not rolled up yet" (report, series and portfolio alike — the rule sits in
  `HealthMeasures.stat`). A rolled-up zero stays `0`.
- **Golden suite filters before the limit.** `goldenSuite` read one page of 50
  runs and filtered it by deployed version and status, so 50 newer runs of
  another version (possible when `eddi.agent-tests.max-runs-per-agent` is
  raised) hid the deployed version's. It now pages newest first until a run
  qualifies (at most 1,000 runs).
- **A failed deployment lookup is `UNKNOWN`.** `deployedVersion` answered
  `null` on a failure, which meant "nothing deployed" and let any version's
  last run count — a `PASS` of v9 while v8 is live. It now throws and the
  check is `UNKNOWN`.
- **Compare: a version without turns is all null.** Its side now has every
  measure `value: null` ("This version has no turns in this window") instead
  of `sessions: 0` and a −100 % delta; a version whose turns are counted but
  not rolled up yet keeps its values.
- **Compare deltas of counts at equal exposure.** `deltas` subtracted raw
  counts of windows of different length; a count's delta is now taken at
  equal exposure, as the report's baseline already is. `from`/`to` stay each
  side's own value.
- **Apdex is not compared across thresholds.** A period and its baseline (or
  two compared versions) rolled up with different `eddi.health.apdex-t` keep
  their scores but get no `baseline`, `delta` or `significant` (hint says
  why), and no compare delta.
- **Portfolio cache: entries published before the shared read is released.**
  `dailyRows` and `portfolioSessions` released the shared batch before they
  put each agent's entry, so a request in that gap read the store again, and a
  waiter could overwrite a newer entry with an older answer. The entries are
  now put inside the shared loader; a failed read publishes nothing. The
  `portfolioSessions` key also carries its read range, which moves with the
  turn-row cutoff.
- **The rollup schedule is retried after a failed start.** A store outage at
  startup left `health-rollup` uninstalled until the next restart;
  `HealthRollupSchedule.reconcile` now retries every minute until one attempt
  succeeds (each attempt looks for an installed schedule first).
- **MongoDB distinct users without the 16 MB array.** `dailyUsage` pushed every
  session's user set into one array per day and unioned them with `$reduce` —
  quadratic, and capped at 16 MB. Distinct users are now a second
  aggregation grouped by (day, group, user) and counted.
- **MongoDB deletes answer exactly the days they deleted.** The
  read-then-delete could remove a row written between the read and the delete
  whose day the read had not seen, so nobody re-rolled it. Each round now
  deletes only the rows on the (agent, day)s it read (plus rows without a day
  or an agent) and repeats while rows remain, at most three rounds.
- **A partial MongoDB delete keeps its days.** `deleteMany` can remove part of
  what it matched before failing; the `HealthStoreException` now carries the
  days read so far (`mayHaveDeleted`), and the four callers
  (`HealthErasureWriter`, `HealthTurnGdprParticipant`, `HealthTurnRetention`'s
  orphan sweep, `ConversationPurgeService`) mark them before failing.
  PostgreSQL's `DELETE … RETURNING` is atomic and needs neither change.
- **PostgreSQL turn-row writes are bounded.** A write waiting on a row lock
  could commit after the self-heal had scanned past its time; every turn-row
  write and discard batch now has a 15-second query timeout, so such a write
  fails (and is counted as dropped) instead of committing invisibly.
- **Smaller review-body items:** a non-agent resource id is `404` on the health
  endpoints rather than a health view named after a workflow; the portfolio's
  orderings end with the agent id, so ties keep one order across pages; the
  agent's and the deployment-wide change markers are read independently, so
  one failing read does not drop the other's.

### Design decisions

- **404 vs 403 stays as it is.** `ResourceAccessGuard` answers `403` to a
  caller it refuses whether or not the id exists; splitting that into
  `404`/`403` would answer "does this id exist" to anyone. Documented instead.
- **The late-write fix is a timeout, not a dirty mark in the same
  transaction.** Writing the dirty mark with the fact would couple the turn
  store to the dirty-day store's schema; bounding the write keeps the existing
  invariant ("a row commits within the grace of its time, or not at all").
- Files kept minimal where #1593 and #1389 are in flight: no change to
  `HealthRollupService`, `PostgresHealthDailyStore` or the Mongo daily store.

**Files:** [`HealthPeriods.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthPeriods.java),
[`HealthMeasures.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthMeasures.java),
[`HealthReportService.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthReportService.java),
[`HealthPortfolioService.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthPortfolioService.java),
[`HealthAccess.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthAccess.java),
[`HealthRollupSchedule.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthRollupSchedule.java),
[`HealthStoreException.java`](../../src/main/java/ai/labs/eddi/engine/health/HealthStoreException.java),
[`MongoHealthTurnStore.java`](../../src/main/java/ai/labs/eddi/engine/health/mongo/MongoHealthTurnStore.java),
[`PostgresHealthTurnStore.java`](../../src/main/java/ai/labs/eddi/engine/health/postgres/PostgresHealthTurnStore.java),
the four delete callers, [`agent-health.md`](../agent-health.md).

```decision-log
| 2026-12-08 | Agent Health keeps 403 for a refused caller even when the agent id does not exist | CodeRabbit asked for 404 on unknown agents (#1593 review body) | A 404/403 split, which would reveal which ids exist |
```

**Review round 2 (PR #1641):** the golden-suite scan stops on an empty page, not a short one (the run store omits unreadable runs); the portfolio traffic batch key carries the read range, so a request after UTC midnight does not reuse a batch whose baseline was still countable; `PostgresHealthTurnStore` bounds its first-write schema DDL with its own 15 s budget, for ingestion writes (turn rows, discard batches) only — reads, deletes and the erasure verification counts wait for the DDL unbounded, so a slow index build on a replica cannot stop an erasure from reaching its delete or count; the timeout test asserts the value instead of an always-true comparison.

Test fix: `portfolioSessionsBatchKeyCarriesTheReadRange` used a window whose baseline stayed inside the retention the next day too (an off-by-one), so it could not observe the batch key changing at UTC midnight; the window is now `[TODAY-45, TODAY-1]`, whose baseline starts exactly on today's retention cutoff.
