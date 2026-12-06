## 📝 docs(operator): Agent Health prompt section trimmed to the cost budget, routine moved to the docs (2026-12-06)

**Repo:** EDDI (`feat/agent-health-h2b`)

### What changed and why

Merging `main` (#1566, #1567 added prompt text there) took the `read_write` Platform Operator prompt to 125,683 characters against the 125,000-character cost budget of `operator-prompt-size.test.ts`. The budget is not raised and `main`'s text is untouched: this branch's own `BODY_HEALTH` section in `ui/manager/src/lib/operator/system-prompt.ts` is cut to the five health reads, what `GREY` means, the expected nulls (`status`, effectiveness) and the agent-versus-platform rule (`platformFailureRate` versus `agentFailureRate`), with a pointer to the docs. The `read_write` prompt is now 124,737 characters; `main` alone is 124,364, so the headroom left is small.

The step-by-step routine for "why is agent X red?" (the `period` values, bands and `significant` changes, series and change markers, `platformFailureRate` versus `agentFailureRate` with the provider `breakdown` classes, `platformIncidents` as corroboration only, the version compare, `dataThrough`, thresholds being the administrator's) now lives in the new section "Diagnosing a worse agent" of [`docs/agent-health.md`](../agent-health.md#diagnosing-a-worse-agent), which the prompt names. The operator revision stays at 91 (this branch's, above `main`'s 90) with a refreshed fingerprint.

Merging `main` again (#1498, #1393, #1400, #1566): `main` had also reached operator revision 91, so the merged revision is 92 with a refreshed fingerprint, and the prompt lineage is regenerated through revision 92. `main`'s two email-sender tools and this branch's three health tools bring the MCP server to 126 tools across 20 tool classes (`McpToolContractTest`, `README.md`, `docs/README.md`, `docs/mcp-server.md`, `docs/mcp-client.md`).
