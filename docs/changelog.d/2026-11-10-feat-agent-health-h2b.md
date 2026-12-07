## ✨ feat(health): Agent Health series, version compare, change markers and the portfolio — REST, MCP, operator (2026-11-10)

**Repo:** EDDI (`feat/agent-health-h2b`, on top of `feat/agent-health`)

### What changed and why

Phase H2b of [`planning/agent-health-plan.md`](../../planning/agent-health-plan.md): the turn facts of H2a become
views an agent's maintainers can read. Documented in [`docs/agent-health.md`](../agent-health.md); the wire shapes
are [`planning/agent-health-api.md`](../../planning/agent-health-api.md), implemented as written.

- **Daily rollup.** Every turn-row write notes the day the row is *stored* on as dirty (a resumed turn keeps its
  first day; an undo marks the discarded executions' days), flushed every 5 s to `healthdirty` / `health_dirty`
  so a busy agent's entry is not a hot document. The `health-rollup` system schedule (heartbeat,
  `eddi.health.rollup-interval` = 5m, routed by `ScheduleFireExecutor` like `alerts-maintenance`, reserved over
  REST) recomputes each dirty agent-day from its turn rows with `HealthTurnAggregator` and **replaces** its rows in
  `healthdaily` / `health_daily`, clearing the entry only if its token is unchanged — so a write during the
  recompute keeps the day dirty. Days older than the turn retention are dropped from the queue, never recomputed
  (that would wipe rows nothing can rebuild). Daily rows hold no personal data and are kept
  `eddi.health.daily-retention` (730d). `HealthDirtyDays.markRange` is the entry point for later mapping changes.
- **Aggregates** gained the agent/platform failure split, platform-affected turns, token turns, fixed duration
  buckets (approximate p95) and Apdex counts (`eddi.health.apdex-t`, 4s).
- **Change markers** (`healthmarkers` / `health_markers`, append-only, because `DeploymentInfo` has no
  timestamps): written on a deploy that reached READY, on global-variable writes and on snippet saves; plus a
  derived `VERSION_FIRST_TURN` from the daily rows. Marker writes never fail the change.
- **Measures** (`HealthMeasures`, pure): reliability, efficiency, adoption, quality from ratings, effectiveness as
  `value: null` until outcomes (H3), business empty; Wilson intervals, significance against the previous period,
  bands from `HealthDefaults`, `GREY` below the minimum sample. `status` stays null until H4.
- **REST**: `GET /agents/{agentId}/health`, `/health/series`, `/health/compare`, `GET /health/agents`.
  **MCP**: `read_agent_health`, `list_agent_health`, `compare_agent_versions_health` (tier admin/editor/viewer).
- **Platform Operator**: the five reads (including the existing `GET /agents/{agentId}/usage`) are allow-listed
  and a self-contained prompt block teaches how to answer "why is agent X worse?"; revision bumped.
- **Metrics**: `eddi.health.rollup.{duration,days,rows,failures,pending,lag}` and a dashboard row.

### Design decisions

- **People and sessions are counted from the turn rows, in the database** — distinct users and engaged sessions
  cannot be added up across days, and a per-day user-id set in the daily rows would put personal data into rows
  kept two years. So adoption reaches back as far as the turn rows (90 days) and says so beyond; reliability and
  efficiency come from the daily rows and reach two years.
- **Agent vs. platform** (`HealthAttribution`): platform classes are `TRANSIENT`, `RATE_LIMITED`, `TIMEOUT`. A
  failed turn is the platform's when interrupted, stopped by the tenant budget, or ended by unrecovered failures
  that are all of a platform class; everything else (pipeline errors, its own deadline, cost ceiling, auth/quota
  of its key, bad request, context too long, unknown model) is the agent's. The platform rate counts recovered
  failures too.
- **Significance**: pooled two-proportion z-test for rates, Welch z with the exact variance for Apdex, the
  conditional Poisson test for counts; both periods must reach the minimum sample. Percentiles and averages
  without stored variance are never called significant.
- **p95 is approximate** (interpolated in fixed buckets) and labelled so.
- **Portfolio "attention"** until H4: significant worsening of the key measures first, then worst band, then
  traffic. Platform incidents: a failure class hitting ≥ 3 of the listed agents on the same day (≥ 10 turns,
  ≥ 3 failed attempts, ≥ 5 % of turns), consecutive days merged — over the caller's viewable agents only.
- **Permissions** as plan §6.4: VIEW on the agent for everything; the quality section follows the ratings rule
  exactly (admin/editor, EDIT unless seeing everything) and is `restricted` otherwise.
- **Preset auto-selection**: an agent with interactive traffic (or none) is `support`, else `task`, which picks
  the default origins.

### What's next

H3 (sessions and outcomes) fills the effectiveness section and `costPerResolvedSession`; H4 adds profiles,
presets, status and reasons.

## 🐛 fix(health): H2b review — no lost dirty marks, bounded scans, like-for-like significance (2026-11-10)

**Repo:** EDDI (`feat/agent-health-h2b`, after merging the updated `feat/agent-health`)

### What changed and why

- **No lost dirty marks.** `HealthDirtyDays.note` adds inside `ConcurrentHashMap.compute` and the flush takes a set out with
  `remove`, so a day can no longer land in a set the flush already took (a concurrency test proves every noted day is
  marked). The recorder flushes after its worker drained at shutdown, and each rollup pass first **self-heals**: it
  re-marks the (agent, day)s of turn rows written since a durable watermark (`healthrollupstate` / `health_rollup_state`),
  so a node killed before its flush leaves no day stale.
- **Erasures and deletes re-roll.** A GDPR erasure, a conversation delete, the orphan sweep and the recorder's
  post-write cleanup read the (agent, day)s of the rows they delete and mark them dirty.
- **Bounded reads.** The views cache what they read for `eddi.health.cache-ttl` (60 s), per query and agent, never per
  caller; the portfolio counts every agent's traffic of the window and the baseline in one pass
  (`IHealthTurnStore.portfolioSessions`) instead of four.
- **Like-for-like statistics.** A count measure's baseline is scaled to the current period's exposure (today counts its
  elapsed part), and its significance uses the Poisson test at unequal exposure — no "significant drop" every morning.
  The returning-user look-back is a fixed 30 days per window, and the share is never called significant.
- **Rollup robustness.** A failing day is deferred to the back of the queue and dropped after five attempts; the clear of a
  day past the retention is guarded. The backlog gauges read the shared queue when scraped (cached 10 s), so every node
  reports the cluster's backlog. A changed `eddi.health.rollup-interval` updates the schedule at startup.
- **`dataThrough`** ignores days marked less than one rollup interval ago.
- **Markers** are tenant-scoped (a global variable's tenant; agents see `default` and their space's tenant), coalesced per
  kind, tenant and hour, and read newest first with separate limits for the agent's own and deployment-wide ones.
- **Apdex** names its T in the label; a period mixing T values is GREY with a hint.
- **Distinct users** count every user id of the rows in both stores (a conversation with two users counts both).
- Contract notes in `planning/agent-health-api.md` §12 (count baselines, Apdex label, cursor, markers); docs updated.

## 🐛 fix(health): H2b review follow-ups — marker ids, deletion marks, first turns, portfolio retention (2026-11-10)

**Repo:** EDDI (`feat/agent-health-h2b`)

- Coalesced marker ids are `g-` plus 40 hex characters of a SHA-256 of kind, tenant and hour: fixed length, so a long
  tenant id no longer overflows the Postgres id column.
- Deletion marks (erasure, conversation delete, orphan sweep, the recorder's post-write cleanup) are written to the dirty
  store at once (`HealthDirtyDays.markDeleted`), falling back to the debounced queue only when that write fails: the
  self-heal pass cannot find deleted rows.
- The days of a conversation's rows are read best effort; a failed lookup never skips the delete.
- A version's first turn (markers, compare windows) ignores `agent-test` rows unless they are asked for.
- Portfolio: sessions are `null` with a hint when the period reaches past the turn-row retention, and `sessionsDelta`
  when the baseline does; `sort=traffic` falls back to daily-row turns.

## 🐛 fix(health): deleted rows' days come with the delete; unknown days re-roll the agent (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `IHealthTurnStore.deleteConversationReturningDays` deletes a conversation's rows and answers their (agent, day)s:
  PostgreSQL `DELETE ... RETURNING agent_id, day`; MongoDB reads the pairs just before the delete and deletes even when
  that read fails (`HealthDeletedRows.agentDays` is then `null`).
- Unknown days (`HealthDirtyDays.markDeletedRows`): every retained day of the conversation's agent is marked dirty, with
  a WARN. The purge reads the agent from the conversation before deleting its snapshot; the recorder uses the row's agent.
- Orphan sweep: the candidate read returns each conversation's agent ids; an orphan whose rows name no agent is kept for
  the next sweep (WARN with the count) rather than deleted blind.
- Deletion marks retry the write once before falling back to the in-memory queue, and WARN when they do. The residual
  (both attempts fail, then the node stops before the next successful flush) is documented: those days keep the deleted
  counts until re-rolled for another reason or `eddi.health.daily-retention`.

## 🐛 fix(health): a GDPR erasure re-rolls the user's days even when they cannot be read (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `IHealthTurnStore.deleteByUserIdReturningDays` deletes a user's rows and returns their (agent, day)s
  (PostgreSQL `DELETE ... WHERE user_id = ? RETURNING agent_id, day`; MongoDB reads the pairs, then `deleteMany`, and
  returns `null` days if that read fails). `HealthTurnGdprParticipant.erase` uses it instead of a separate lookup.
- Unknown days: every retained day of the user's agents is re-rolled (`HealthDirtyDays.markErasedRows`). The agents
  come from the conversation store. `HealthErasureFence` notes them at step 0, before the cascade deletes the
  conversations; this is best effort and never fails the step, and the noted agents expire with the fence. If nothing
  was noted, the participant reads the conversation store again.
- Nothing known: a WARN, and the daily rows keep the counts until `eddi.health.daily-retention`. This is not a failed
  step, which would hold back the participants that run last although the personal data is gone.

## 🐛 fix(health): self-heal finds discards of old rows; the re-roll limit of old daily rows is stated (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- An undo that discards an existing row from an earlier day now sets that row's discard time once, when it flips
  (`discardedAt` / `discarded_at_ms`, the field markers already use). `updatedAt`, the write-ordering guard, is
  untouched. The self-heal read (`forEachAgentDayUpdatedSince`) matches rows written **or** discarded in its window,
  so a lost in-memory dirty mark for that day is recovered. PostgreSQL has a new partial index
  `idx_health_turns_discarded_rows` (`discarded_at_ms` where `day IS NOT NULL`); the column already existed. MongoDB
  sets the field with a pipeline update and uses its existing sparse index.
- Docs (`agent-health.md`, `gdpr-compliance.md`): daily rows older than `eddi.health.facts-retention` can no longer
  be recomputed, so an erased user's or deleted conversation's contribution stays in those aggregates until
  `eddi.health.daily-retention`. Those rows hold no user id or content.

## 🐛 fix(health): a purge that knows neither agent nor days keeps the rows for the orphan sweep (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `IHealthTurnStore.deleteConversationIfDaysKnown` deletes nothing, and returns `null`, when the days cannot be read.
  That happens only on MongoDB; PostgreSQL's `DELETE ... RETURNING` always has them.
  `ConversationPurgeService.deleteHealthTurns` uses it when the conversation's agent lookup failed. Without either,
  the rows are kept with a WARN. The next orphan sweep, whose candidate read names the agent, deletes them and
  re-rolls that agent's retained days. Kept rows outside `eddi.health.orphan-sweep-window` expire with
  `eddi.health.facts-retention`.
- Docs and the `HealthDirtyDays` comment now name the in-memory retry window as the one remaining limit: both writes
  of a deletion mark fail, then the node stops before the next successful flush.

## 🐛 fix(health): no rollup day is dropped or skipped by the self-heal (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- A day whose rollup keeps failing stays in the dirty queue, retried every pass (a WARN past five failures), instead
  of being dropped after five. A historical day may have no later write to mark it again, and the self-heal is
  already past its rows, so a dropped day kept stale counts until `eddi.health.daily-retention`.
- The self-heal no longer moves its watermark past pairs it did not mark. A window with more than 10,000 (agent, day)
  pairs is halved until one fits (down to one second), and the watermark moves only to the end of that part; the
  rest is the next pass's. A one-second window still holding more than 10,000 pairs (many rows sharing a timestamp)
  is not cut either: all of its pairs are streamed and marked in chunks of 10,000, with a WARN, and only then does the
  watermark pass it. Re-marking a pair is idempotent (it only gives the dirty entry a new token). Test:
  `selfHealNeverSkipsPastATruncatedScan` (10,500 pairs at one instant: all marked once, a second pass marks none).
- A turn row that reaches the store more than 30 seconds (half the self-heal grace) after its capture time marks its
  day in the dirty store at once (`HealthDirtyDays.markLateWrite`, with the deletion marks' retry and fallback),
  not on the five-second flush. The self-heal finds rows by capture time and may already be past such a row, so a
  mark lost with the node could not be found again.

## 🐛 fix(health): a late row's day is marked before the row is written (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `HealthTurnRecorder.write` marks a late row's days (its capture day, and the stored days of the execution it
  replaces and the ones it discards, read before the write) in the dirty store before the row is written, not after.
  A node stopping between the two can no longer lose the mark; a mark whose row then fails to write only costs a
  recompute. After the write, every day of the row is marked at once again, pre-marked ones included: a rollup that
  ran between the pre-mark and the write recomputed the day without the row and cleared its mark, and the second mark
  gives it a new token. It is also a second durable attempt when the pre-mark could not reach the store. Two windows remain
  in which the mark can be lost, both ending in the node stopping. The first: a rollup clears the pre-mark between
  the pre-mark and the write, and the node stops between the write and the re-mark. That is a rollup pass and a stop
  inside the same few milliseconds of one late row. The second is the limit deletion marks have, now after four failed
  writes: the dirty store refuses both marks, twice each, and the node stops before the next flush. Closing the first
  would need the rollup to leave a mark alone while its row is still being written: a lease on the entry, a cost on
  every pass, for a window this small. The row is still written then rather than dropped. A row whose day is
  never rolled up stays in the turn store, so the agent-day's next write repairs it; a dropped row could not be
  recovered. Tests: `lateWriteMarksBeforeTheWrite` (pre-mark, write, re-mark in that order) and
  `lateWriteMarkSurvivesARollupAndAFailedPreMark` (a real `HealthDirtyDays` whose store refuses the pre-mark: the
  day still reaches the store after the row).

## 🐛 fix(health): single-flight health cache and a bounded portfolio (2026-11-12)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `HealthQueryCache` loads are single-flight per key. It is now a Caffeine `AsyncCache`: the first caller of a missing
  or expired key inserts a future and runs the query on its own thread, and concurrent callers of the same key wait for
  that future instead of running the query again. The map is only touched to insert the future, so a slow query never
  holds a lock other keys need. A failed or `null` load removes its entry: the callers already waiting see that one
  outcome, and the next caller retries. The portfolio's batch reads (`dailyRows`, `portfolioSessions`) go through a new
  `HealthQueryCache.shared`, single-flight without keeping the result, since their per-agent parts are cached
  separately. Tests: `HealthQueryCacheTest` (8 concurrent callers on a cold key run the loader once; a failure is shared
  by its waiters only and not cached; a `null` is not cached).
- `GET /health/agents` was already paged (`limit` default 100, at most 500, `nextCursor` `null` on the last page) and
  bounded in time (`7d`/`30d`/`90d`); the agents it aggregates were capped at 5,000, but silently and loosely — a page
  of 200 descriptors could take it past the cap, and nothing told the caller agents were left out.
  `HealthAccess.viewableAgents` now stops at exactly 5,000 and reports `truncated` only when a further viewable agent
  exists (it reads one past the cap), and the portfolio carries it as the new field `agentsTruncated` (existing fields
  unchanged). Tests: `HealthAccessTest.viewableAgentsCap` (exactly 5,000 is not truncated, 5,001 is),
  `RestAgentHealthTest.portfolioTruncated`.

## 🔀 merge(health): H2b on the GDPR erasure guarantee of the merged Agent Health 1/N (2026-11-27)

**Repo:** EDDI (`feat/agent-health-h2b`)

The final #1386 replaced `HealthErasureFence` with `HealthErasureWriter`, an `AsyncErasureWriter` of the GDPR erasure
guarantee. H2b's dirty-day marking moves onto that design; the fence (and the step-0 agent noting H2b had added to it,
see the 2026-11-11 entry above) is gone.

- `HealthTurnRecorder` keeps the guard's `DrainBarrier` and `beforeWrite`/`afterWrite`, with H2b's late-write stamp,
  stored-day and discard-day notes and the shutdown flush layered on. A row the guard removes again after its write
  has its days marked dirty at once (`HealthDirtyDays.markDeletedRows`).
- `HealthErasureWriter.eraseConversation` (guarded purge, retention sweep, the user erasure's conversation step) deletes
  with `deleteConversationReturningDays` and marks the days; unknown days fall back to the conversation's agent, read
  from the conversation store while the conversation still exists. Unlike the unguarded agent-test purge, it deletes
  even when neither is known (the guarantee verifies that no row is left) and `markDeletedRows` warns. `removeRow` (a
  pending removal's retry) reads the conversation's (agent, day)s before the delete and marks them.
- `HealthTurnGdprParticipant` keeps `deleteByUserIdReturningDays` + `markErasedRows`, then `verifyUserErased`. The
  user's own conversations are erased (and their days marked, agent known) in the cascade's conversation step before
  the participant runs. Unknown days of what is left are not re-rolled (the conversations are gone by then): a WARN.
- The daily, dirty-day and change-marker stores hold counts, (agent, day) pairs and agent/version labels — no user or
  conversation id — so they take no part in erasure.
- MCP: the three health tools join `McpToolTiers` (tier `HEALTH_READ`); 123 tools. Dashboard panels "Agent Health rollup
  backlog/work" are 469/470 inside the Agent Health row (466). Operator revision 84.

## 🐛 fix(health): erasure-relevant MongoDB reads go to the primary; a failed write's removal marks its day (2026-11-27)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `MongoHealthTurnStore` reads the rows the rollup recomputes a day from (`forEachByAgentAndDay`) and the (agent, day)s
  read before a delete (`agentDays`) from the primary at majority read concern, like the erasure counts. On the client
  default (`nearest`), a lagging secondary could hand the rollup rows an erasure had just deleted — the day's dirty mark
  then cleared with the erased counts in it — or an incomplete day set that looked known, so the fallback never ran.
  The same applies to `daysOf` (the days a write touched, which the guard's removal marks) and to the self-heal and
  orphan-sweep window scans. PostgreSQL has one datasource and deletes with `RETURNING`: no equivalent. Test:
  `MongoHealthTurnStoreTest.erasureRelevantReadsAreCommitted`.
- `HealthTurnRecorder`: a write that threw before its days were read (an upsert that committed, then timed out) and
  whose row the erasure guard removes now marks the turn's own day. Test: `failedWriteRemovalMarksTheTurnsDay`.
- `HealthTurnGdprParticipant` drops its conversation-store agent fallback: it runs after the cascade deleted the
  user's conversations, so the lookup could only ever find nothing.

## 🐛 fix(health): review follow-ups — removal days, series preset and ratings, docs (2026-11-27)

**Repo:** EDDI (`feat/agent-health-h2b`)

- `HealthErasureWriter.removeRow` (a pending removal's retry): when the conversation's days cannot be read, the delete
  still marks the conversation's agent's retained days (read from the conversation store, as `eraseConversation`
  does), or warns when neither is known. It used to mark nothing. Test: `removeRowWithUnreadableDays`.
- `HealthTurnRecorder`: the erasure guard's removal reads the day the row is stored on just before deleting it, so a
  resumed row whose upsert committed and then threw has its first day marked, not only the turn's. Test:
  `failedWriteRemovalMarksTheStoredDay`.
- `HealthReportService.series` picks the default-origin preset from the same rows as the report (window and
  baseline), so one window gets one origin set on every endpoint; the points still come from the window. A failed
  daily rating read is now unavailable (`null`) rather than an empty map that read as zero ratings. Tests:
  `seriesPresetMatchesTheReport`, `seriesRatingReadFailure`.
- Docs: the rollup interval is the normal cadence, not a bound on how far today's numbers lag; the erasure has no
  agent fallback for days it cannot read (stale text from before the merge); the admin skill attributes failures by
  the agent's own failure classes, an incident day being supporting context only.
- `HealthRollupService`'s comment states the remaining race: `replaceDay` is not fenced, so a rollup stalled past the
  schedule lease can overwrite a newer rollup of the same day. A fence in both stores is a follow-up.
- Tests: `HealthDirtyDaysTest` stops its flusher in a `finally`; `HealthQueryCacheTest` waits until every caller is
  parked in the cache instead of sleeping 500 ms.
- Operator prompt (`system-prompt.ts`) matches the docs: the rollup interval is the cadence, not a lag bound, and
  failures are attributed by the agent's own failure classes, an incident day being supporting context only. The
  revision stays 84 (this PR's bump); only its fingerprint changes.

## 🐛 fix(operator): `platformFailureRate` is the provider or the platform, not only the provider (2026-12-05)

Repo EDDI, branch `feat/agent-health-h2b` (#1388). Review follow-up.

- `ui/manager/src/lib/operator/system-prompt.ts`: the "why is agent X worse" guidance called a rise in
  `platformFailureRate` "provider trouble". The measure also counts turns the platform itself ended — interrupted
  (lost lease, cancel, stop) or stopped by the tenant budget — as [agent-health.md](../agent-health.md) defines it.
  The operator now names both causes and points at `breakdown` (TRANSIENT, RATE_LIMITED, TIMEOUT) for the provider
  side. The revision stays 89 (this PR's bump over main's 88); only the fingerprint and lineage change.
