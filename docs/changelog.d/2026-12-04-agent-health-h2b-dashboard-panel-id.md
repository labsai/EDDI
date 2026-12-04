## 🐛 fix(monitoring): Agent Health rollup panel gets its own Grafana panel id (2026-12-04)

**Repo:** EDDI (`feat/agent-health-h2b`)

### What changed and why

`main` added the Slack "ignored thread replies and late answers" panel to `docs/monitoring/eddi-full-metrics-dashboard.json` with id 470 while this branch had already given the "Agent Health rollup work" panel the same id. Grafana keys panel state by id, so one of the two would have been unreachable, and `MetricsDashboardCoverageTest.panelIdsAreUnique` failed on the merged result. The Agent Health panel is now id 471; nothing else in the dashboard changes.
