## Agent Health h3: merged main again (rollup fence from #1593) (2026-12-09)

**Repo:** EDDI · **Branch:** `feat/agent-health-h3`

`main` took #1593 (the fenced `replaceDay` of the daily rollup), #1509 and #1459. This branch merged it and keeps both sides.

- **Rollup**: `HealthRollupService.Result` carries main's `superseded` count next to this branch's `sessions`. A day superseded by a newer claim counts as `superseded`, not as a failure, in both drains of a pass. The time-budget and fire-timeout mechanics of this branch stay on top of the claim and fence of #1593. `docs/agent-health.md` describes both, and `StoreParameterChecks` lists `health_daily_fence` as well as `health_outcomes` and `health_pending_marks`.
- **Operator**: revision 100 (main 99 + 1, since this branch's prompt differs) with a refreshed fingerprint; the prompt lineage is the union of both sides.
