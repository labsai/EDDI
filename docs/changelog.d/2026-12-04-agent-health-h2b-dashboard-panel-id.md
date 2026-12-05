## 🐛 fix(monitoring): Agent Health rollup panel gets its own Grafana panel id (2026-12-04)

**Repo:** EDDI (`feat/agent-health-h2b`)

### What changed and why

`main` added the Slack "ignored thread replies and late answers" panel to `docs/monitoring/eddi-full-metrics-dashboard.json` with id 470 while this branch had already given the "Agent Health rollup work" panel the same id. Grafana keys panel state by id, so one of the two would have been unreachable, and `MetricsDashboardCoverageTest.panelIdsAreUnique` failed on the merged result. The Agent Health panel was first moved to 472, but `main` has since filled 469 and 471–476 itself (the 2026-12-04 merge brought in a row at 469 and panels up to 476), so after that merge the two Agent Health panels are renumbered once more, and a third time to 480 and 481 because other open PRs (#1489, #1492) claim 477 and 478 and `main` took 479: "Agent Health rollup backlog" 469 → 480 and "Agent Health rollup work" 472 → 481. The Kubernetes copies are regenerated with `python scripts/sync-monitoring-assets.py`. Nothing else in the dashboard changes.

`main` also added `McpToolAuditCoverageTest`, which requires every MCP tool to carry `@McpAudited` or be classified. This branch's three health tools (`read_agent_health`, `list_agent_health`, `compare_agent_versions_health`) only call the GET endpoints of `IRestAgentHealth` and `IRestHealthPortfolio`, which read the daily rollups and write nothing, so they are listed as `READ_ONLY` there.
