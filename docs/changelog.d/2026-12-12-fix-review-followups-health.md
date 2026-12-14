## 🐛 fix(health): Agent Health review follow-ups for #1388, #1389, #1451 and #1452 (2026-12-12)

**Repo:** EDDI · **Branch:** `fix/review-followups-health`

Review fixes for the Agent Health pull requests #1388, #1389, #1451 and #1452,
adapted to `main` as it is now (#1593's replace-day fence, #1641's compare
fixes). Fixes that `main` already carries are not repeated.

### Rollup and dirty days (#1388)

- **`dataThrough`, the rollup lag gauge and the HEALTH alerts' pending check
  count from when a day first became dirty.** They read `markedAt`, which every
  re-mark and every deferral of a failed rollup moves to now, so a failing day
  or a busy agent's today never counted as behind. Both dirty-day stores keep
  `dirtySince` / `dirty_since_ms`, written on insert only (MongoDB
  `$setOnInsert`; on PostgreSQL the column is added in the store's `runOnce`
  schema step, only when missing). `earliestPending`, the new
  `oldestDirtySince` and `earliestPendingFrom` (which keeps its `attempts > 0`
  arm) read it, falling back to `markedAt` for an entry written before.
- **A day marked again during its rollup is dirty only since that rollup.** Such
  an entry cannot be cleared by token and stays queued; when the rollup's
  replace was stored (not superseded under #1593's fence), `rolledUpFrom` moves
  its `dirtySince` up to the rollup's start, never back.
- **A failed rollup pass is re-armed, not dead-lettered.** `SchedulePollerService`
  re-arms the `health-rollup` schedule at its next heartbeat, as it does a HITL
  timeout, and `HealthRollupSchedule.ensure` re-enables one an earlier version
  dead-lettered or that was disabled.
- **Backlog gauges on every node:** `HealthRollupService` is `@Startup`.
- **DEPLOYMENT markers only for production changes:** agent-test runs (`test`)
  and a node loading a version the deployment store already lists as deployed
  write none.
- **A refused `health-rollup` (or HITL autonomy) schedule names itself** in the
  400 and the 409, instead of the alert-maintenance text.
- **The portfolio is judged once per agent set and period.** The computed rows
  and platform incidents are kept for `eddi.health.cache-ttl`, bounded by rows
  over all kept portfolios (50,000, ten portfolios of the 5,000-agent maximum)
  rather than by portfolios, since the window is the caller's choice. Another
  page, sort or status filter orders them instead of judging every agent again;
  the per-agent read cache (5,000 entries) could not hold one portfolio of more
  than about 2,500 agents. A portfolio judged on inputs that could not all be
  read is shown but not kept. The key carries the node's profile generation
  (`HealthProfiles.generation`), so a profile saved on this node shows on the
  next page; another node sees it within the TTL, as with the profile cache.
  The HEALTH alerts still call `assess` uncached.
- **Docs: turn rows recorded before the rollup existed are never rolled up**,
  and [`agent-health.md`](../agent-health.md) says how to move the self-heal
  watermark back on MongoDB and PostgreSQL to roll them up.
- Not ported: the compare's equal-exposure counts and the Apdex threshold check,
  which `main` has from #1641.

### Outcomes and import (#1389)

- **ZIP import refuses an invalid `ratingConfig` on a merge before the first
  write.** `main` already runs `AgentStore.validateSettings` for every agent the
  import writes; the merge path's `RatingConfigValidator` was still only reached
  at the agent write, after snippets and connections.
- **Late-written turn rows reach the outcome feed.**
  `conversationsUpdatedBetween` orders and filters by the later of a row's
  capture and its late-write stamp, in both stores, each arm of the OR bounded
  on its own index.
- **The backfill reads one day per query** (`BACKFILL_WINDOW`), window by window
  within a pass while time and budget last.
- **An over-long due session is put back** `DUE_RETRY_MAX` with a daily WARN.

### Status, alerts and the owner report (#1451)

- **The owner report page**, outside the sign-in, at
  `<base>/manage/health-report#<token>` (token in the fragment), served with
  `Referrer-Policy: no-referrer` and `X-Robots-Tag: noindex`.
- **A store failure on `GET /health/reports/{token}` is a 503** answered by the
  resource itself, with the no-store and no-referrer headers.
- **Negative cache of missed token hashes** (10 minutes, at most 50,000 per
  node); the MongoDB token lookup reads the primary, now for both reasons.
- **HEALTH alerts act only on complete inputs**; while outcomes are pending only
  `BURN_RATE` is judged; one rule's state-store failure no longer stops the
  others; no page for an improvement within the watched statuses; an ongoing
  burn does not page again after midnight UTC. Merged with `main`'s transition
  identity (`from`, `unrecorded`).
- **Ratios between 99 % and 100 % keep their digits.**

### Business join (#1452)

- **The `hashRefs` salt is sealed** in the secrets vault
  (`pinSystemValue("health-ref-salt")`), fail closed without a vault. It is a
  new salt; once a node has it, it deletes the salt row of earlier builds from
  the vault metadata (`health-ref-salt`), once per node, on MongoDB and
  PostgreSQL alike. A failed delete is a WARN and retried on the next start; it
  never stops hashing.
- **More identifier-like reference names are refused** without `hashRefs`
  (`userId`, `customer_no`, `accountNumber`, `cardNo`, `customerName`, …).
  `name`, `card` and `account` match only as the whole name, so `productName`,
  `planName`, `cardType` and `accountId` stay allowed. The docs say what
  switching `hashRefs` on changes.
- **The daily export leaves sessions and events empty** before the first kept
  day.
- **Pending events are indexed per agent** for the ingest cap; on PostgreSQL the
  index is built `CONCURRENTLY` in the background, the way the audit store and
  the email ledger build their late indexes (`PostgresLateIndexes`, now public),
  and the event store's other indexes are created only when missing.

### Upgrade notes

These concern deployments that ran a `main` build with Agent Health; no release
contains the earlier behaviour.

- **`hashRefs` needs an available secrets vault.** Without a vault master key,
  or while the vault is unavailable, agents with `hashRefs` record no references
  on their turn rows, and their `health-outcomes` events are refused
  (`hashing_unavailable`). It fails closed: nothing is stored in plain.
- **The reference salt changes once.** References hashed before the upgrade no
  longer match events sent after it; such events expire unmatched after
  `eddi.health.event-match-window`. The old salt row is deleted from the vault
  metadata.
- **Roll out `hashRefs` deployments without overlap.** An earlier-build and a
  new-build replica hash under different salts, and an earlier replica can
  recreate the plaintext salt row; the new nodes delete that row every ten
  minutes, and `agent-health.md` says to stop every earlier replica first and
  verify the row is gone.
- **Owner links handed out before the fragment form** still carry the token in
  `/manage/health-report/<token>`: `security.md` keeps the proxy-log redaction
  of that path until those links expire or are revoked.
- **Wider identifier list.** An agent whose `externalRefs` name, for example,
  `userId`, `customer_no`, `accountNumber` or `customerName` without `hashRefs`
  is refused on its next save, and an export carrying it is refused on import.
  Only deployments on a `main` build with `externalRefs` are affected.
- **`STATUS_CHANGE` alerts no longer fire on a recovery within the watched
  statuses** (`NEEDS_ATTENTION` to `WATCH`); the recovery is still recorded.
- **Daily export:** the session and event columns of days before
  `eddi.health.facts-retention` are empty (`null`) instead of `0`.
- **PostgreSQL index `idx_health_events_pending_agent`** is built with
  `CREATE INDEX CONCURRENTLY` in the background on first use, so it does not
  block event ingest; until it exists the per-agent pending-event cap scans the
  pending events. An interrupted build is dropped and rebuilt on a later start.
  To have it in place beforehand, run
  `CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_health_events_pending_agent ON health_events (agent_id) WHERE state = 'PENDING'`.

### Design decisions

- Where `main` fixed the same defect, `main`'s version was kept: the import's
  `validateSettings` scope, the compare fixes of #1641, the primary read of the
  report token.
- The dirty-day `dirtySince` also feeds `earliestPendingFrom`, which `main`
  added for the HEALTH alerts after the fix was written: it had the same
  re-mark blind spot.
- The portfolio cache keys on the viewable agents with their names and the
  window, never on the caller: two callers who may view the same agents share
  one entry, and nobody reads an entry for agents they may not view. It is
  bounded by weight (rows), the way `BrandingService` bounds its asset cache.
- An outcome watermark that cannot be read is reported as unknown ("Outcome
  evaluation progress could not be read"), not as caught up. The owner report
  ignores completions of cancelled reads and marks a stale check result.
- **An alerted burn no longer lingers.** It is carried forward only while today lacks turns and the long window is decided and still burning; a recovered long window, or one below the volume floor, ends it, so a later real burn pages again.
- **Unused weigher key.** The weighted `HealthQueryCache` weigher no longer names the key it does not use.
