## 🐛 fix(operator): the Platform Operator learns what the November fix series changed (2026-12-06)

**Repo / branch:** EDDI, `fix/operator-fix-series-knowledge`

**Why:** the fix series of November 2026 (PRs #1460–#1492) changed codes, statuses and refusals an administrator meets, and collected every Platform Operator change for one dedicated change at the end (see `2026-11-18-schedule-and-alert-defects.md`, "What is left"). That change was never made: the operator's prompt named none of `SCHEDULE_LIMIT`, `no-next-fire`, `reset-conversation`, `TURN_NOT_STORED`, the delete guards, the re-embed, `retryNotSent` or `outcomeReason`, so it answered questions about them from guesswork. Each item below was checked against the code on `main` and against the docs page the prompt now points at.

**Allow-list** (`ui/manager/src/lib/operator/tool-scopes.ts`): one read added, in both scopes: `GET /ragstore/rags/{id}/vector-space` (VIEW, no side effect). It answers "retrieval fails after I changed the embedding model". The fix it points to, `POST …/reembed`, stays excluded: it removes every vector and re-runs every source, like the other ingestion writes. `grantsKnowledgeBaseAuthoring` now counts `reembed` too, so the "you cannot re-embed" sentence would drop on its own if it were ever granted. `reset-conversation` stays off for the reason its fragment gives (a write that needs its own review). The new endpoint raises the Manager's backend floor to a build with #1489, as `email-senders` did for its PR. The Manager ships in the same jar, so this only affects a Manager run against an older backend.

**Prompt** (`system-prompt.ts`). Each item is a short symptom line with a pointer to its docs page and section:

| Topic | Where in the prompt | Detail read from |
| --- | --- | --- |
| `TURN_NOT_STORED` and its `errorType`s; decide by `error.code`, not by status (409 and 503 already meant "drained node" and "refused at the door"); read the conversation before resending after `store_failure` / `outcome_unknown` | Turn capacity; test-drive points there | [`conversation-memory.md`, "When a turn is not stored"](../conversation-memory.md#when-a-turn-is-not-stored) |
| `disabledReason: "no-next-fire"`, `429 SCHEDULE_LIMIT` and its two limits, `POST …/reset-conversation` (a REST call with no Manager button; 409 while a fire may land) | Quick reference, Schedule | [`scheduling.md`](../scheduling.md#limits) |
| Vector-space read (`matches`, `rebuilding`, `action`, `tracked: false`), re-embed as the fix, REEMBED_* codes | Knowledge bases (only when the read is granted) | [`rag.md`, "Changing the embedding model"](../rag.md#changing-the-embedding-model) |
| Tool-argument refusals (reason tags, `escapeToolArguments`, `retryNotSent`) | Quick reference, after argument schemas | [`httpcalls.md`](../httpcalls.md#exception-arguments-the-model-supplies-as-an-llm-tool) |
| Group `outcome` / `outcomeReason` (latest round; COMPLETED is not "answered"), cancel 202 vs 200 | Quick reference, groups | [`group-conversations.md`, "Discussion outcomes"](../group-conversations.md#discussion-outcomes) |
| Delete guards: 409 `RESOURCE_IN_USE` / `AGENT_HAS_OPEN_CONVERSATIONS`, 503 `IN_USE_CHECK_FAILED`, `force` / `endAllActiveConversations` (explained only; the operator holds no DELETE) | Quick reference, after Deployment | [`deployment-management-of-agents.md`, "Delete guards (409)"](../deployment-management-of-agents.md#delete-guards-409) |
| Deployment `failure.code` beyond `VAULT_GRANT_MISSING` (`STEP_TYPE_UNKNOWN`, `CONFIG_INVALID`, `REFERENCE_MISSING`, `DEPLOYMENT_FAILED`; in memory only) | Role section | [`deployment-management-of-agents.md`](../deployment-management-of-agents.md) |
| `422 agent_start_failed` next to `agent_misconfigured` | Test-drive | `RestAgentEngine` |
| `acceptClientProperties` (default false): a client-sent `properties*` context entry is ignored, which is an upgrade break for integrations | Quick reference, property instructions | [`agent-config-authoring.md`](../agent-config-authoring.md#context-entries-that-set-properties-acceptclientproperties) |
| Save-time validation 400s the operator meets on its own writes (LLM parameter ranges, cross-provider cascade step without its own `apiKey`, workflow step without a config uri, rule dependency cycles, undeclared keys): fix what the 400 names, never resend the same body | When you change something | the fragments of #1466, #1488, #1492 |

Left out on purpose, as docs-only detail with no symptom the operator needs to recognise: streaming contract fields, the cascade `judge_model` confidence parsing, parser `preserveInput` / `passThrough`, `property(...)` leaf typing, MCP result bounds, built-in tool answers, the strict `eddi.datastore.type`, Slack thread participation and the HITL cluster timeout re-arm.

**Size** (`buildOperatorSystemPrompt`, longest allowed brand name): read_write 119,428 and read_only 98,527 characters, against `main`'s 114,340 and 94,003 after #1607. That is about 5,100 of the roughly 10,700 characters #1607 freed below the 125,000 cost budget.

**Operator revision:** 93 → 94, fingerprint refreshed. The prompt lineage was regenerated through revision 94 and unioned with the list on `main`. The generator rendered 159 commits in this checkout against the 185 behind `main`'s list, so on its own it would have dropped 70 lines that earlier branches' defaults shipped. The union keeps them counted as shipped, as the revision-92 regeneration did.

**Tests:** `tool-scopes.test.ts` asserts the new read in both scopes, that `reembed` counts as knowledge-base authoring and is never granted; `system-prompt.test.ts` asserts the vector-space line appears only when its endpoint is granted.

**Verification:** `npx vitest run src/lib/operator` plus the activation tests that read the allow-list (`src/lib/api/__tests__/operator.test.ts`, `src/hooks/__tests__/use-operator-activation.test.tsx`) in `ui/manager`.
