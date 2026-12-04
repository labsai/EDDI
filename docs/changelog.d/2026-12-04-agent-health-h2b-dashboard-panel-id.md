## 🐛 fix(monitoring): Agent Health rollup panel gets its own Grafana panel id (2026-12-04)

**Repo:** EDDI (`feat/agent-health-h2b`)

### What changed and why

`main` added the Slack "ignored thread replies and late answers" panel to `docs/monitoring/eddi-full-metrics-dashboard.json` with id 470 while this branch had already given the "Agent Health rollup work" panel the same id. Grafana keys panel state by id, so one of the two would have been unreachable, and `MetricsDashboardCoverageTest.panelIdsAreUnique` failed on the merged result. The Agent Health panel was first moved to 472, but `main` has since filled 469 and 471–476 itself (the 2026-12-04 merge brought in a row at 469 and panels up to 476), so after that merge the two Agent Health panels are renumbered once more: "Agent Health rollup backlog" 469 → 477 and "Agent Health rollup work" 472 → 478. The Kubernetes copies are regenerated with `python scripts/sync-monitoring-assets.py`. Nothing else in the dashboard changes.
