## Agent Health h3: merged main a third time (#1528, #1591, #1641) (2026-12-09)

**Repo:** EDDI · **Branch:** `feat/agent-health-h3`

`main` took #1528 (org binding on REST and MCP), #1591 and #1641 (review follow-ups on the Agent Health code of #1388). This branch merged them and keeps both sides.

- **Measures**: `PeriodData` carries this branch's `outcomes` and main's `noTurns`; a period without turns (a compare side whose version has none) is all `null`, and `costPerSession` says "Not rolled up yet" when sessions are counted but no turn is rolled up, whichever store counted the sessions.
- **Portfolio**: the shared batch read publishes each agent's entry before it is released (main's fix), reading the outcome store when there is one; the cache key includes `readFrom`.
- **Erasure and purge**: a delete that fails partway marks the days of the rows it may have removed (`HealthStoreException.mayHaveDeleted`) in the erasure writer, the purge and the orphan sweep, next to this branch's session-outcome deletes.
- **PostgreSQL**: the schema step keeps the catalog-checked `ADD COLUMN` of this branch, bounded by main's DDL budget on ingestion writes.
- **Docs**: the rollup-safety paragraph of `docs/agent-health.md` no longer says overlapping passes can overwrite newer counts or that MongoDB replaces a day non-atomically (CodeRabbit); it describes the generation fence.
- **Operator**: revision 101 (main 100 + 1) with a refreshed fingerprint, and the prompt lineage regenerated through revision 101 (the CI failure: `expected 99 to be greater than or equal to 100`).
