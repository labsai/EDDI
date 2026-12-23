## feat(documents): SUMMARY stage (map-reduce) and summarizeDocument (WP-4b.2) (2026-12-21)

**Repo:** EDDI (`feat/doc-summarize`)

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
  `.maxParallelUnits`, `.maxCostPerDocument`, `.images=CAPTIONS` (`KEY` and `ALL` stay refused in
  this version). Operator bounds for the five numbers (`eddi.documents.summary.*`), which are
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
  document's reading job — WP-6.2 excludes `INDEX` jobs in the same filter; when both land, the
  filter excludes both stages. The library's `processingState` skips summary jobs for the same reason: a
  failed summary does not make the document look failed.
- Every call is asked for at most `leafOutputTokens`, the root included; it is an instruction in the
  prompt, not a cap on the model's output.
- All five summary numbers are operator bounds (a designer may only lower them); the design marks only
  the cost as lower-only. Raising a bound raises the default too.
- While model calls run, the job's own thread renews the claim every 30 seconds, so slow calls do not let
  the sweeper (`eddi.documents.processing.heartbeat-stale-seconds`, 300) re-queue the job and pay for
  the same calls twice. The job's time check runs between batches of calls, not during one.
- The stage asks `mayPublish()` before it hands text to a model and before every write. Calls already
  made when the claim is lost (the document moved to a library, the user was erased) are charged to the
  tenant but not to the user, so an erased user gets no new daily bucket.
- The request file is a `SUMMARY` derived file (unit `sumreq:<hash>`), so anything that lists a
  root's `SUMMARY` files sees it next to the summaries.
- The first task of the named LLM configuration is used. A configuration that takes its credentials
  through a connection rather than parameters is not verified (no live run).
- `DOCUMENT` spend buckets hold a storage reference and outlive the document for up to
  `eddi.documents.spend.retention-days` (35); `gdpr-compliance.md` now says so.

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

### Review follow-up

- A combining call's cache key now names every unit it covers: the page ranges of its inputs are the
  same for some unit selections as for the whole document, so a summary of a selection could be
  returned as the document's.
- A cached summary file starts with a line naming its key. The attachment stores keep identical bytes
  on one root once, so two keys with the same text (every leaf without text) left one unfindable.
- A re-opened job keeps its spent dollars (`reopen` no longer resets `costUsd`), and the stage and the
  tool count them against `maxCostPerDocument`.
- The daily slot is taken with the atomic increment before the job is queued, and given back when no
  job comes of it (`IDocumentSpendStore.removeCall`); a count that cannot be written refuses.
- Reading and index status are looked up with the stage filter inside the store query
  (`findByRootWithout`), so newer summary jobs cannot push them out of the newest 50.
- A `${vars:}` `type` goes through `ProviderTypes` (restricted providers stay literal-only); a
  `${vars:}` model name is resolved for pricing, while cache keys keep what the configuration writes.
- Each batch of calls holds its estimate against the tenant's hard ceiling when cost reservations are
  on. The index stage still uses the read-only check.
- An unread-window lookup that fails postpones the job instead of caching "no text"; a selection that
  names no unit is refused; a finished job with missing parts no longer promises a retry; the three
  summary settings of explicit settings are the defaults; a bound above `double` range no longer
  breaks resolution.
- **Rolling back** to a build without this stage (none is released: the latest release has no document
  jobs) leaves queued summary jobs waiting, counted against the queue limits, and lets a stored
  summary job stand for the document's reading status.

### Second review follow-up

- A scan part that cannot be decoded, or holds other pages than its name says, now fails the strict
  unread-window lookup, so the summary job postpones. The lenient lookup is unchanged.
- A batch's spend is saved on the job before its results are published, so a crash or takeover during
  publishing keeps it. A claim lost while the calls run still leaves that batch out of the job's spend.
- An active job is answered as read, without calling the job service: it could otherwise re-open a
  job that had just failed without taking a daily slot.
- Documented, not built: tenant holds expire after the reservation TTL, daily ceilings are not
  reserved, and cancelling does not stop the retries of a submitted call.

### Not done / next

- The Manager does not offer the `large.summary.*` fields yet, and the Platform Operator prompt does
  not mention `summarizeDocument` (out of scope for this package).
- Library documents are not summarized (as for every background job in this version).
- No live run against a real model; the stage is tested with a fake caller, and end to end through
  the real job service, sweeper, runner, `OUTLINE` and `STRUCTURE` stages over a real PDF
  (`SummaryJobRunTest`: READY with the planned calls; stopped, re-opened and resumed without reading a
  page or repeating a call again).
