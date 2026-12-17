## feat(documents): ordered merge, unit failure policy, maxCostPerUnit, SUMMARY cache (2026-12-07)

**Repo:** EDDI (`feat/doc-ordered-merge`, into `main`). Work package WP-3.3 of the PDF documents plan; it builds on WP-3.2 (`documentSplit`, the chapter task source).

### What changed and why

A `documentSplit` run now ends in one answer that follows the document, survives a member that fails, cannot let one chapter run away with the budget, and costs nothing the second time.

- **Ordered merge** ([group-conversations.md](../group-conversations.md#merging-the-chapters-and-when-one-fails)). The new pure **`DocumentMergeBuilder`** puts the chapter results in document order whatever order the members finished in, each headed `[u3 'Market', p.12–19]`, a chapter without a result named in place `[u7 'Risks', p.80–91: not summarized — <reason>]`. Under `merge.strategy: MODERATOR_SYNTHESIS` (default) the moderator's SYNTHESIS prompt is the ordered merge (`ChapterResults.synthesisInput`, called from `PhaseExecutionEngine` for a sequential and a parallel SYNTHESIS turn and for a HUMAN synthesizer's prompt), replacing the default prompt that would quote the results a second time in completion order; an author's own `inputTemplate` is kept with the ordered results after it. Under `CONCATENATE` the ordered results are the answer — an engine `SYNTHESIS` entry (`TaskForceEngine.concatenateChapters`, dispatched from `GroupConversationService.executeDiscussion`) with no model call and no dissent round.
- **Chapter records** on the task list: `SharedTaskList.ChapterTask` (batch, order, label, title, pages, split hash, retried, spent, capped, gap reason) in a persisted side map, the `reworkCounts`/`awardedBids` pattern. Each PLAN that runs the split files a new batch; the merge reads only the latest. `DocumentSplitSource.Outcome` now carries each task's `Chapter`, and `TaskForceEngine.plannedTasks` / `materializeTasks` record them.
- **Unit failure policy.** A chapter whose turn produced nothing or threw is handed once to the next taker (`SharedTaskList.reassignFailed`, not counted as a rework), then is a named gap (`onUnitFailure: NOTE_GAP`) or fails the discussion (`FAIL`, whatever `onAgentFailure` says). Chapter tasks no longer follow `onAgentFailure: ABORT`. Gap reasons are the engine's own strings, never exception text.
- **`maxCostPerUnit`**: after each chapter turn, what the member's ledger entries grew by is added to the chapter; at the bound the chapter gets no further attempt (no retry, no VERIFY rework) and a `PLAN` note says so. A result already paid for is kept.
- **`SUMMARY` cache**: `SummaryCacheKey` (`engine/documents`) is the plan's key `sum:<splitHash>:<pages>:<instrHash>:member:<agentId>@<agentVersion>:<model>` (`service:<llmConfigId>` for WP-4b.2), every free-form part with `:` and `%` percent-encoded. `ChapterSummaryCache` looks it up with `findDerived(root, SUMMARY, key)` before a chapter task runs — a hit completes the task as the member's own (signed) entry with a note and no turn — and stores a completed result with `storeDerived`. The producer (latest ready version, `<type>/<model>` of the first LLM task) comes from `GroupConversationService.memberProducer` over `AgentModelPrices`.
- **Review follow-up (cache key and spend):** the `SUMMARY` key's instruction hash now covers the member's whole task input (question, dependency results and the task text), so a second discussion with another question is a miss instead of getting the first one's chapter text. A turn that recorded its cost and then threw (`onAgentFailure: ABORT`) is now charged to its chapter before the retry is decided, so a capped chapter gets no second paid attempt. New counters `eddi.group.chapter.cache.hit`, `.cache.miss`, `.retried`, `.capped` and `.gap`. The shuffled-completion test is forced with a latch, not timing.
- **Config**: `DocumentSplitConfigValidator.LIVE_KEYS` gains `merge.strategy=MODERATOR_SYNTHESIS|CONCATENATE`, `maxCostPerUnit` (must be above 0), `onUnitFailure`, `retryOnOtherMember`. `merge.strategy: HIERARCHICAL` and `merge.maxInputTokens` stay refused at save. `EffectiveDocumentSplit` resolves a stored `maxCostPerUnit` of 0 or less to the default with a warning.

### Design decisions

- **The owner is in the root, not the key** (I4): a derived blob belongs to its root, and the lookup is on the root the discussion holds, so two users with the same bytes never share an entry; a team-library document shares it with the team.
- **The cache serves a first attempt only.** A VERIFY rework or a rejected approval carries feedback; the cache would return the rejected text. A rework's new result replaces the stored one. Results submitted for HITL approval are not stored.
- **A cached result is the member's entry**, signed as the engine signs any entry of that member: it is that agent version's text for the same instruction, pages and model. Without a member-attributed contribution a fully cached run would settle with no answer.
- **`maxCostPerUnit` bounds a chapter's total over its attempts**, checked after each turn (the engine has no mid-turn cost stop, as for `protocol.maxCostPerDiscussion`); a paid result is kept rather than discarded.
- **Results are read through `TaskRecordView`**, so a member that requires peer verification sees an unverifiable result as a gap; the `CONCATENATE` entry is built from the records as every reader of the discussion may count them.
- **Every chapter keeps its place in the synthesis prompt**: past the synthesis quoting bound (96,000 characters) each result is cut to an equal share instead of dropping the last chapters. `HIERARCHICAL` is the real answer and stays a follow-up.
- **Platform Operator:** no change here. WP-3.5 writes the phase-3 operator text; it needs `merge.strategy` (`MODERATOR_SYNTHESIS`/`CONCATENATE`), `maxCostPerUnit`, `onUnitFailure`, `retryOnOtherMember`, the gap wording and the `SUMMARY` cache (a repeat run is free; any change of split, pages, instruction, agent version or model is a miss).

### What's next

WP-3.4 (`shareWithGroup`) and WP-3.5 (the Manager panel and operator text). `merge.strategy: HIERARCHICAL` with `merge.maxInputTokens`, and `assign: BID`, are the P2 follow-ups. WP-4b.2 uses `SummaryCacheKey.forService`.

```decision-log
| 2026-12-07 | The SUMMARY cache key carries no owner; the lookup is on the document's root, which carries it | WP-3.3, I4 | An owner key in the unitId |
| 2026-12-07 | maxCostPerUnit bounds a chapter's spend over all attempts, checked after each turn; a paid result is kept and gets no retry or rework | WP-3.3 | Discarding an over-budget result; a mid-turn cost stop |
| 2026-12-07 | Chapter tasks follow onUnitFailure (retry once elsewhere, then NOTE_GAP or FAIL), not onAgentFailure | WP-3.3 | Letting onAgentFailure: ABORT end a split run on the first chapter failure |
```
