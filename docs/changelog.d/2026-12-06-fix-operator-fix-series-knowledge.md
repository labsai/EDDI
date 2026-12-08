## 🐛 fix(operator): the Platform Operator learns what the November fix series changed (2026-12-06)

**Repo / branch:** EDDI, `fix/operator-fix-series-knowledge`

**Why:** the fix series of November 2026 (PRs #1460–#1492) changed codes, statuses and refusals an administrator meets, and collected every Platform Operator change for one dedicated change at the end (see `2026-11-18-schedule-and-alert-defects.md`, "What is left"). That change was never made: the operator's prompt named none of `SCHEDULE_LIMIT`, `no-next-fire`, `reset-conversation`, `TURN_NOT_STORED`, the delete guards, the re-embed, `retryNotSent` or `outcomeReason`, so it answered questions about them from guesswork. Each item below was checked against the code on `main` and against the docs page the prompt now points at.

**Allow-list** (`ui/manager/src/lib/operator/tool-scopes.ts`): one read added, in both scopes: `GET /ragstore/rags/{id}/vector-space` (VIEW, no side effect). It answers "retrieval fails after I changed the embedding model". The fix it points to, `POST …/reembed`, stays excluded: it removes every vector and re-runs every source, like the other ingestion writes. A new `grantsReembed` predicate decides both sentences that say the operator cannot re-embed: the read-only knowledge-base line (through `grantsKnowledgeBaseAuthoring`, which now counts `reembed`) and the re-embed line next to the vector-space text. Each drops on its own if the endpoint is ever granted. `reset-conversation` stays off for the reason its fragment gives (a write that needs its own review). The new endpoint raises the Manager's backend floor to a build with #1489, as `email-senders` did for its PR. The Manager ships in the same jar, so this only affects a Manager run against an older backend.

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

**Size** (`buildOperatorSystemPrompt`, longest allowed brand name): read_write 119,926 and read_only 99,023 characters after the review round, against `main`'s 114,340 and 94,003 after #1607. That is about 5,600 of the roughly 10,700 characters #1607 freed below the 125,000 cost budget.

**Operator revision:** 93 → 94, fingerprint refreshed. The prompt lineage was regenerated through revision 94 and unioned with the list on `main`. The generator rendered 159 commits in this checkout against the 185 behind `main`'s list, so on its own it would have dropped 70 lines that earlier branches' defaults shipped. The union keeps them counted as shipped, as the revision-92 regeneration did.

**Tests:** `tool-scopes.test.ts` asserts the new read in both scopes, that `reembed` counts as knowledge-base authoring and is never granted; `system-prompt.test.ts` asserts the vector-space line appears only when its endpoint is granted.

**Verification:** `npx vitest run src/lib/operator` plus the activation tests that read the allow-list (`src/lib/api/__tests__/operator.test.ts`, `src/hooks/__tests__/use-operator-activation.test.tsx`) in `ui/manager`.

### Review round (same branch, 2026-12-07)

Every finding was checked against `src/main/java` before it was changed.

- **Retrieval symptom.** The vector-space text claimed retrieval is refused with an error naming two models. It is not: an agent just gets no context from that knowledge base, and only a `rag:trace:*` entry, which is withheld from snapshots, says why (`RagContextProvider`). The visible symptoms are now named: `409 VECTOR_SPACE_MISMATCH` (`VectorSpaceMismatchException.CODE`) on search, `/ingest` and source runs; a failed run's error; and an ingestion status `failed: …`.
- **The fix is not always a re-embed.** The read has a branch with a different `action`: when the location already holds vectors of another size, the fix is to configure that size or give the knowledge base its own location (`RestRagIngestion.readVectorSpace`). The operator is now told to quote `action`. A re-embed needs the latest version, or it answers `409 NOT_LATEST_VERSION`. It re-runs only enabled sources (`KnowledgeBaseReembedService`).
- **"You cannot start it" was hard-coded.** The sentence is now its own constant (`BODY_KNOWLEDGE_BASES_NO_REEMBED`), added only while `POST …/reembed` is not granted (`grantsReembed`). `system-prompt.test.ts` grants the endpoint and asserts that both sentences are gone.
- **`TURN_NOT_STORED`.**
  - A stream's `error` event carries the kind in `reason`, where the REST body uses `errorType` (`RestAgentEngineStreaming.notStoredErrorEvent`).
  - `CONVERSATION_TOO_LARGE` (also 507) is told apart from `conversation_too_large`: the stored conversation is already over the limit, the turn was refused at admission and never ran (`TurnNotStored.conversationFull`, `RestAgentEngine`).
  - The status-by-status list was cut to what the operator acts on: `retryable`, the two 503 kinds that may have been stored, and the two 507s. The rest stays in `conversation-memory.md`.
- **Delete guards.** Reworded so the 503 `IN_USE_CHECK_FAILED` no longer reads as a 409, with "retry after Retry-After".
- **Deployment failure reasons.** "Kept in memory only, gone after a restart" now covers every code, `VAULT_GRANT_MISSING` included, and says a deploy recomputes them.
- **Schedule caps.** The per-owner cap is not applied with authorization off (`RestScheduleStore.requireWithinScheduleCaps`). The defaults 200 and 10000 were dropped; they are on `scheduling.md`.
- **Tool-argument refusals.** The seven reason tags and the metric name moved out of the prompt; `httpcalls.md` has them.
- **Backend floor.** The new allow-list entry's comment now says it raises the floor to the first release carrying #1489, which no release has yet (newest tag 6.7.1).
- **Tests and wrapping.** The vector-space test asserts the read_write scope too. Prompt lines this branch added that ran past the template's width were re-wrapped.

Operator revision stays 94 (`main` is at 93); the fingerprint was refreshed, and the lineage regenerated and unioned with this branch's list as before.

### Second review round (same branch, 2026-12-07)

- **`retryable` is not "safe to resend".** The prompt said `retryable` tells whether resending a `TURN_NOT_STORED` turn is safe. Every kind is answered after the turn ran (`TurnNotStored`: "a turn that ran but whose conversation write failed"), so any tool call it made already happened and a resend repeats it. `retryable` is true only for `conflict` and `fenced` (409), and only means the turn is certainly not stored. The operator is now told to resend only when repeating the turn's tool calls is harmless, and otherwise to check their effects first; the 503 kinds keep "read the conversation first". The body grows by 261 characters in both scopes, well inside the 125,000 cost budget.

Operator revision stays 94; the fingerprint was refreshed and the lineage regenerated and unioned with this branch's list.

### Third review round (same branch, 2026-12-08)

- **A missing turn is not a rollback.** The prompt applied "check the effects before resending" to the 409 kinds only. It said "nothing changed" for `conversation_too_large` (507) and, for the 503 kinds, only "read the conversation first". Every `TURN_NOT_STORED` kind is answered after the turn ran (`TurnNotStored`), so a message or record its tool calls made already exists. For `conversation_too_large` only the stored conversation is unchanged (`TurnNotStored.Reason.CONVERSATION_TOO_LARGE`). For `store_failure` / `outcome_unknown`, a first read that shows the turn missing does not rule out a late commit ([`conversation-memory.md`, "When a turn is not stored"](../conversation-memory.md#when-a-turn-is-not-stored): a fence that fails to rise lets a late write land; a turn the watchdog abandoned races its write). The operator is now told to check the affected system before advising a resend for every kind, and that only an admission refusal means "never ran": `CONVERSATION_TOO_LARGE` (`TurnNotStored.conversationFull`, refused before the turn runs) and the 503 / 409 capacity and drain refusals.

Operator revision stays 94; the fingerprint was refreshed and the lineage regenerated and unioned with this branch's list.
