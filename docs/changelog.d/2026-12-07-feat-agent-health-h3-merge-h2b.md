## Agent Health h3: merged the latest h2b, outcome table on the protected list (2026-12-07)

**Repo:** EDDI · **Branch:** `feat/agent-health-h3`

Merged `feat/agent-health-h2b` at `fcce508f45` (health purge always deletes, GREY wording, operator revision 94, `EDDI_TABLES`, dashboards and docs).

- `AgentStore.create`/`update` canonicalise the workflow URIs (from the base) and then run this branch's `validateSettings`. `RestImportService` runs this branch's `validateAgentFiles` and then the base's pre-scan for missing references, both before the first write.
- The `read_agent_health` tool description, the `eddi-admin` skill and the operator's health section keep the base's GREY wording (informational measure, or a scored one without enough data) and this branch's outcome measures. The operator section stays in the base's short form, plus the outcome lines, for the prompt cost budget.
- Operator revision 95 (base 94 + 1) with a refreshed fingerprint; the prompt lineage is the union of both sides.
- `health_outcomes`, which this branch creates, was missing from `StoreParameterChecks.EDDI_TABLES`; it is listed now, so a knowledge base pointed at EDDI's own PostgreSQL cannot delete from or drop it.
- [`agent-health.md`](../agent-health.md), "Diagnosing a worse agent": null effectiveness rates are expected while the outcome coverage is below its minimum, rather than "until outcomes exist".
- The base removed `IHealthTurnStore.deleteConversationIfDaysKnown` (the purge now always deletes). This branch's orphan sweep used it for an orphan found only by its sessions, with no agent known: `HealthTurnRetention.deleteIfDaysKnown` now reads the days with `agentDaysOfConversation` first and deletes only when they could be read, so the sweep still never deletes rows it could not re-roll. `HealthOutcomeGdprParticipantTest` and `HealthTurnRetentionTest.orphanWithoutAgentIsKept` stub the read instead of the removed method.
- MCP tool count 126 → 128 (main's `list_email_senders`/`update_email_senders` plus this branch's health tools, across the same 20 tool classes): `McpToolContractTest`, [`README.md`](../../README.md), [`docs/README.md`](../README.md), [`mcp-client.md`](../mcp-client.md) and [`mcp-server.md`](../mcp-server.md) ("Available Tools" and the whitelist paragraph).
- `McpToolAuditCoverageTest` classifies `list_agent_health_sessions` and `suggest_outcome_mappings` as read-only: both call `GET` resources of `IRestAgentHealth` (`/sessions`, `/outcome-suggestions`) whose views write nothing.
