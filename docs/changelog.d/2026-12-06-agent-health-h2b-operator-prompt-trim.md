## 📝 docs(operator): Agent Health prompt section trimmed to the cost budget, routine moved to the docs (2026-12-06)

**Repo:** EDDI (`feat/agent-health-h2b`)

### What changed and why

Merging `main` (#1566, #1567 added prompt text there) took the `read_write` Platform Operator prompt to 125,683 characters against the 125,000-character cost budget of `operator-prompt-size.test.ts`. The budget is not raised and `main`'s text is untouched: this branch's own `BODY_HEALTH` section in `ui/manager/src/lib/operator/system-prompt.ts` is cut to the five health reads, what `GREY` means, the expected nulls (`status`, effectiveness) and the agent-versus-platform rule (`platformFailureRate` versus `agentFailureRate`), with a pointer to the docs. The `read_write` prompt is now 124,737 characters; `main` alone is 124,364, so the headroom left is small.

The step-by-step routine for "why is agent X red?" (the `period` values, bands and `significant` changes, series and change markers, `platformFailureRate` versus `agentFailureRate` with the provider `breakdown` classes, `platformIncidents` as corroboration only, the version compare, `dataThrough`, thresholds being the administrator's) now lives in the new section "Diagnosing a worse agent" of [`docs/agent-health.md`](../agent-health.md#diagnosing-a-worse-agent), which the prompt names. The operator revision stays at 91 (this branch's, above `main`'s 90) with a refreshed fingerprint.

Merging `main` again (#1498, #1393, #1400, #1566): `main` had also reached operator revision 91, so the merged revision is 92 with a refreshed fingerprint, and the prompt lineage is regenerated through revision 92. `main`'s two email-sender tools and this branch's three health tools bring the MCP server to 126 tools across 20 tool classes (`McpToolContractTest`, `README.md`, `docs/README.md`, `docs/mcp-server.md`, `docs/mcp-client.md`).

Review follow-up (CodeRabbit on `51e91000d9`): `GREY` has two causes, not one — an `INFORMATIONAL` measure (`platformFailureRate`, `turnDurationP95`, …) has no thresholds and stays `GREY` at any `n`, while a scored measure is `GREY` without a value or below its minimum sample, with a `hint`. The diagnosis routine in [`docs/agent-health.md`](../agent-health.md#diagnosing-a-worse-agent), the `eddi-admin` skill and the `read_agent_health` MCP tool description now say so; the operator prompt's one-line `GREY` summary is left for a separate change because it is at its cost budget. The routine also uses the full `/agents/{agentId}/health/series` and `/agents/{agentId}/health/compare` paths; the `delta` description states that rates and their deltas are fractions on the wire (`0.02` = 2 percentage points); and the rollup's idempotence is limited to passes that run one after another — an overlapping pass is not fenced and can leave a day with older counts, and on MongoDB a day's replacement is not atomic for readers.

Merging `main` again (#1606, #1607 and the operator revision 93 it reached): the merged revision is 94 with a refreshed fingerprint, and the prompt lineage is regenerated through revision 94 and unioned with both sides' existing lines. #1607's prompt trim leaves this branch's `BODY_HEALTH` section untouched. The operator prompt's `GREY` line now matches `HealthMeasures.measure` too: "GREY = informational (no thresholds) or too little data".

## 🐛 fix(health): an agent-test purge deletes its health rows even when neither agent nor days can be read (2026-12-06)

**Repo:** EDDI (`feat/agent-health-h2b`)

Review follow-up (CodeRabbit on `f9802926fb`): the unguarded agent-test purge used to keep a conversation's Agent Health rows when MongoDB could read neither the conversation's agent nor the rows' days, and leave them to the orphan sweep. The sweep only scans `eddi.health.orphan-sweep-window` and at most `eddi.health.orphan-sweep-max` conversations, so rows it missed stayed, with their ids, until `eddi.health.facts-retention`.

- `ConversationPurgeService.deleteHealthTurns` now always deletes with `deleteConversationReturningDays`, as the guarded delete (`HealthErasureWriter`) and the pre-H2b purge did. Known days are marked dirty; with only the agent known, its retained days are re-rolled; with neither, `HealthDirtyDays.markDeletedRows` WARNs and those `agent-test` daily rows keep the counts until `eddi.health.daily-retention`. They hold counts only, and no default report origin includes `agent-test`. A delete that removed nothing marks nothing.
- `IHealthTurnStore.deleteConversationIfDaysKnown` is removed from the interface and both stores, so MongoDB and PostgreSQL take the same path. The orphan sweep still removes rows a queue writes after the purge.
- Docs: [`docs/agent-health.md`](../agent-health.md) and the `HealthDirtyDays` / `HealthErasureWriter` comments are updated to match.
