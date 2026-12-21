## feat(documents): SUMMARY stage (map-reduce) and summarizeDocument (WP-4b.2) (2026-12-21)

**Repo:** EDDI (`feat/doc-summarize`, stacked on WP-4.4b / PR #1738, which sits on `origin/main` after WP-4.4a #1697)

### What changed and why

An agent whose LLM task names a summary model (`documents.large.summary.llm`) gets
`summarizeDocument(file, instruction?, units?)`: a map-reduce summary of a PDF, or of some of its
units, made by a background document job and cached on the document. It is the last piece of
phase 4b (D§13.4): the job runs `OUTLINE`, `STRUCTURE` (skipping what a reading job stored) and the
new stage 3 `SUMMARY`, which works only from the stored text.

- **One plan for everything.** `SummaryTreePlanner` (pure) decides the calls: one per leaf unit of
  the task's split, then reduces by parent, in document order, never more than `reduceFanIn` inputs
  per call (a large parent's children are combined in groups first) and at most `maxLevels` levels
  (the deepest outline level is dropped until the plan fits; refused, with the numbers, when even a
  flat tree does not). The estimate, the stage and the tests all use it: 42 leaves under one parent
  at fan-in 12 make 42 leaf calls, 4 reduces of 12/12/12/6 and 1 root call.
- **The engine is the existing `SummarizationService`**, with the first task of the named LLM
  configuration (`eddi://ai.labs.llm/llmstore/llms/<id>` or a bare id; syntax checked at save,
  existence when a summary is asked for). Vault references resolve with `SecretAccess.agent(<the
  requesting agent>)`, so the summary model can use only secrets granted to that agent. Not a new
  orchestrator, not TASK_FORCE. The tool pins the request to the configuration version it read, so a
  new version of the configuration is a new request and a new job — never a finished job whose cache
  entries no longer match.
- **Cache and resume.** Every call's result is a `SUMMARY` derived file of the root under
  `SummaryCacheKey.forService(splitHash, pages, <exact instructions + a reduce's input pages>,
  <llmConfigId>@<version>, <provider>/<model>)`. A cached call is never made again, so a stopped job
  resumes with zero repeated leaf calls, and a member turn's `member:` entries never mix with these.
  Entries belong to the root: another owner's copy of the same bytes, or a conversation that may not
  read the root, finds nothing.
- **Cost.** Before the structure exists the tool's estimate is rough (pages ×
  `eddi.documents.estimate.tokens-per-page`, 500) and says so; after, it uses the units' sizes and
  counts only uncached calls. Over `large.summary.maxCostPerDocument` (bounded by
  `eddi.documents.summary.max-cost-per-document.max`, $5.00) nothing is started and no model call is
  made (checked in the tool and again in the stage). The stage admits the whole remaining estimate
  through `DocumentSpendGate` (tenant budget, daily user/team ceilings) before the first call, then
  each call, and charges each through `SystemSpendMeter.charge(SpendOwner, …)`.
- **Stopped midway → partial.** When the next call would pass the per-document ceiling, the gate
  refuses it, the job runs out of time or a call fails, the stage stops: finished parts stay cached
  and the job ends `FAILED` with "The summary stopped after N of M model calls: …". The tool then
  shows the largest cached parts in page order as a partial summary with the pages covered and not
  covered; asking again re-opens the job, which resumes.
- **Limits.** `eddi.documents.summary.max-calls-per-turn` (1) through a `TurnCounter`;
  `eddi.documents.summary.max-calls-per-document-per-day` (3) through the spend ledger's day buckets
  (new subject kind `DOCUMENT`, which counts calls only, holds no user id and is not erased with a
  user). A job already queued or running is not counted again.
- **Unread pages are named.** A window `STRUCTURE` stored as unread is not summarized as "no text":
  the leaf's text carries a line naming the pages, a leaf with nothing readable is stored as such
  without a call, and the tool's answer names the unread pages.
- **Prompts are a fixed frame (I11).** The model-supplied focus goes into the instructions slot as
  delimited data; the document text (or the input summaries) into the content slot between markers;
  any marker inside the data is broken up. A test asserts the exact prompt sent to a fake model for a
  PDF and a focus that both carry injection text. The tool's answer breaks up markers in the summary
  text too, so a summary that repeats one cannot close its own data section. A partial summary is cut at 50,000
  characters, saying so.
- **Settings.** Live keys `large.summary.llm`, `.leafOutputTokens`, `.reduceFanIn`, `.maxLevels`,
  `.maxParallelUnits`, `.maxCostPerDocument`, `.images=CAPTIONS` (`KEY` and `ALL` stay refused until
  the modality bridge). Operator bounds for the five numbers (`eddi.documents.summary.*`), which are
  also what a task that sets none gets (as for the 4.4a thresholds), plus the per-turn and per-day
  call limits and `eddi.documents.estimate.tokens-per-page`.
- **Metrics.** `eddi.document.summary.cost` (dollars) and `eddi.document.summary.partial`, in
  `metrics.md` and both dashboards' Attachments panel.

### Design decisions and deviations from the plan

- **The job's parameters travel as a request file.** A job carries only a 128-character
  `configHash`, and the free-text focus cannot be recovered from a hash. The `SummaryRequest` (model
  reference, agent id, split, limits, focus, units) is stored as an immutable derived file of the
  root (`SUMMARY`, unit `sumreq:<hash>`), and the job's hash is the reading hash plus
  `;summary-v1:req=<hash>`. No job-store schema change.
- **`summarizeDocument` is its own tool object** (`DocumentSummaryTools`, like `DocumentImageTools`),
  not a method on `DocumentTools` as the plan's file list says: a `@Tool` method on `DocumentTools`
  would be offered to every task, and the plan wants it absent without a summary model.
- **A stopped summary ends `FAILED`, not `PARTIAL`.** `DocumentJobService.request` re-opens only
  `FAILED`/`CANCELLED` jobs; a `PARTIAL` summary job could never resume. The partial summary is
  assembled from the cache by the tool, so nothing is lost.
- **A daily ceiling mid-run stops the run** (partial result), where `IndexStage` postpones: a summary
  is useful in part, an index is not.
- `DocumentProcessing` no longer takes a summary job (which also contains `STRUCTURE`) for the
  document's reading job — the same one-line change WP-6.2 makes for `INDEX` on its branch; expect a
  trivial conflict when both land.
- Every call is asked for at most `leafOutputTokens`, the root included; it is an instruction in the
  prompt, not a cap on the model's output.
- All five summary numbers are operator bounds (a designer may only lower them); the design marks only
  the cost as lower-only. Raising a bound raises the default too.
- The heartbeat and the job's time check run between batches of calls, not during one. A batch of
  `maxParallelUnits` calls that retries for longer than `eddi.documents.processing.heartbeat-stale-seconds`
  (300) would be re-queued by the sweeper; not tested.
- The request file is a `SUMMARY` derived file (unit `sumreq:<hash>`), so anything that lists a
  root's `SUMMARY` files sees it next to the summaries.
- The first task of the named LLM configuration is used. A configuration that takes its credentials
  through a connection rather than parameters is not verified (no live run).
- `DOCUMENT` spend buckets hold a storage reference and outlive the document for up to
  `eddi.documents.spend.retention-days` (35); `gdpr-compliance.md` now says so.

### Merge of `origin/main`

The branch carried the pre-squash WP-4.3b commits that main holds as `9c3f54b` plus later review
fixes. The merge was made against `6e555f0` (the branch's last pre-4.4a commit) as the base, so main's
later 4.3b fixes and 4.4a/4.4b combine instead of conflicting line by line. Twelve files conflicted
(4.4a/4.4b next to WP-2b.4, 5a.3, 8.1 and the file hand-on of #1732); both sides were kept. The k8s
dashboard was rebuilt from main's reformatted file with the `searchDocument` target re-added.

### Rebase onto #1738

After WP-4.4a (#1697), WP-8.3 (#1723) and WP-7.5 (#1703) merged, WP-4.4b was rebased onto main as
#1738 and this branch's four commits were replayed onto it (the merge commit above was dropped).
Three conflicts: the `DocumentToolsProvider` imports (both `DocumentTableTools` and
`DocumentSummaryTools` kept); `EffectiveDocumentsConfigTest.everythingIgnored`, where WP-8.3 made the
`tables` keys live and this branch makes `large.summary.*` live (four warnings remain); and
`DocumentParts.unreadWindows`, which 4.4a added as a ranged lookup that answers "unknown" while a
window is unfinished. The summary stage keeps its own whole-document overload, which lists every
unread window recorded so far.

**Files:** [`SummaryTreePlanner.java`](../../src/main/java/ai/labs/eddi/engine/documents/summary/SummaryTreePlanner.java),
[`SummaryRequest.java`](../../src/main/java/ai/labs/eddi/engine/documents/summary/SummaryRequest.java),
[`SummaryPrompts.java`](../../src/main/java/ai/labs/eddi/engine/documents/summary/SummaryPrompts.java),
[`SummaryModel.java`](../../src/main/java/ai/labs/eddi/engine/documents/summary/SummaryModel.java),
[`DocumentSummaryService.java`](../../src/main/java/ai/labs/eddi/engine/documents/summary/DocumentSummaryService.java),
[`SummaryStage.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/SummaryStage.java),
[`DocumentSummaryTools.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/impl/DocumentSummaryTools.java);
docs: [`document-handover.md`](../document-handover.md#summarizedocumentfile-instruction-units),
[`langchain.md`](../langchain.md), [`configuration-reference.md`](../configuration-reference.md),
[`metrics.md`](../metrics.md#document-job-metrics).

### Not done / next

- The Manager does not offer the `large.summary.*` fields yet, and the Platform Operator prompt does
  not mention `summarizeDocument` (out of scope for this package).
- Library documents are not summarized (as for every background job in this version).
- No live run against a real model; the stage is tested with a fake caller, and end to end through
  the real job service, sweeper, runner, `OUTLINE` and `STRUCTURE` stages over a real PDF
  (`SummaryJobRunTest`: READY with the planned calls; stopped, re-opened and resumed without reading a
  page or repeating a call again).
