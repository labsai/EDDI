## feat(documents): document job runner — stages 0 and 1, structure from parts, backpressure (2026-12-05)

**Repo:** EDDI (`feat/doc-job-runner`, into `integration/pdf-documents-wave5`). Work package WP-4.3b of the PDF documents plan; depends on WP-4.3a (the job store and sweeper) and WP-2a.5a (`DocumentStructureService`). Nothing user-visible yet: no code path requests a job until card-only forwarding and the status surfaces land (WP-4.4a).

### What changed and why

A large document is processed by a background job, never inside a turn, and never held in a `byte[]`. This package makes the jobs of WP-4.3a do real work.

- **`DocumentJobRunner`** (`engine/documents/job`): one virtual thread per claimed job, under a per-node `Semaphore` of `eddi.documents.processing.max-concurrent` permits — its own, not the one RAG crawls run under. The sweeper takes a permit before it claims and the run gives it back however it ends. The root is copied once per run into the node's work directory (`DocumentWorkDir`) and read a window at a time through `PdfWindowReader`, on the job's own thread, so each window's decode budget is armed where PDFBox runs. A stage ends a run by returning (next stage; after the last, `READY` or `PARTIAL`), by throwing `DocumentJobStage.Postponed` (back to the queue, progress kept, the attempt given back unless the cause is an unreachable store), by throwing `DocumentJobStage.Refused` (`FAILED`, the reason naming the limit), or by failing (`FAILED`, "The … stage failed."). It replaces the inline runner of WP-4.3a.
- **`OutlineStage`** (stage 0): page count, SHA-256 and outline in seconds, no page content read; stored as the `outline` `MANIFEST_PART`, and the page count recorded on the root (`setPageCount`).
- **`StructureStage`** (stage 1): per window of `eddi.documents.structure.window-pages` pages, a `TEXT_PART` (the window's text as blocks in reading order) and a `MANIFEST_PART` (page estimates, headings, column pages), keyed `w<first>-<last>`, the text written first. A window whose two parts exist is skipped, so a resumed job ends with exactly the parts an uninterrupted run stores. A window that fails twice is stored as unread, named in `failedWindows`, and the job ends `PARTIAL`. Heartbeat after every window.
- **Structure from parts** (`DocumentParts`, `PdfStructureExtractor.outline` / `window` / `assemble` / `blocksFromText`): `DocumentStructureService` assembles a manifest from a job's parts once they cover every page — under **any** split, since the cut is decided at assembly — and takes a text-only unit read from the `TEXT_PART`s; neither opens the PDF. The assembled manifest equals a single read's for the same bytes, except that every page is measured rather than the first 500. A read with images still opens the file.
- **Backpressure**, every refusal naming its property: `eddi.documents.processing.max-pages` (5000) — the job ends `FAILED` before any window is read; `.max-pages-per-user-per-day` (20000) — a per-user, per-day (UTC) page count in the job store, charged atomically per window; a job that reaches it goes back to the queue and the sweeper leaves it queued until the next day; `.max-job-minutes` (120) — the run ends `FAILED`, the stored windows stay for a resume. A full work directory postpones the job; a file that could never fit (`eddi.attachments.large.work-dir-max-bytes`) fails it.
- **Job store** (`IDocumentJobStore`, MongoDB and PostgreSQL): `postpone` (a conditional `RUNNING → QUEUED` for the claim holder), `chargePages` / `pagesCharged` / `prunePageCounts` / `pageCountsOfUser` over a new `document_job_pages` collection / table keyed `(user, day)`. `deleteByUser` deletes the user's page counts too, and `DocumentJobGdprParticipant` exports them (`pagesProcessedPerDay`). The sweeper prunes counts older than 7 days.
- **Nudge**: `DocumentJobService.request` fires `DocumentJobRequested` for a queued job; the sweeper observes it and offers that one job to this node's runner through the same checks and the same claim. Correctness rests on the sweep.
- **Meter** `eddi.document.job.duration{stage}`.

### Design decisions

- **The manifest part holds measurements, not a manifest.** A window stores per-page token estimates, headings with their font sizes and column pages; the cut (outline, headings, page windows, budget fitting) is applied when the manifest is assembled. One job therefore serves every agent's split, and a changed window size between runs still assembles (each page is taken from the first window that covers it).
- **Every part carries its unit id in its payload**: the attachment store de-duplicates identical bytes per root, and a de-duplicated blob is not found under a second key (two empty windows would otherwise collide).
- **An unread window is stored too**, as an unread marker with no text, so a resume does not retry it forever and the assembled manifest can name its pages. A re-request of a `PARTIAL` job does not re-read it.
- **A job reads a conversation-owned root as its owning conversation.** A library root has no conversation a job could read it as without a store change, and this package may not edit the attachment stores (hot-spot rule); such a job ends `FAILED` ("not available in this version"). A root promoted to a library while its job runs stops that run: before every part it stores, the runner (`DocumentJobService.mayPublish`) re-reads the job and the root's owner and stops when the claim, the job's owner or the root's owner changed; the job is re-keyed to the library and later ends `FAILED` ("not available in this version").
- **The per-day page count is checked twice**: by the sweeper before claiming (so a job does not claim and postpone in a loop all day) and atomically per window by the runner (so concurrent jobs of one user on several nodes never both pass a full count). It may end one window above the limit.
- **A charge is verified, and taken back if its run lost the job.** Erasure deletes the user's jobs before the user's counts; after each charge the runner checks that its job still exists with its claim and otherwise calls `refundPages`, which never creates a row. An in-flight worker therefore cannot recreate an erased user's count (one row can exist for the moment between charge and refund). The ledger rows carry their day and are pruned after 7 days; a rollback to a release without the ledger leaves them unpruned and outside erasure (documented in `gdpr-compliance.md`), which a TTL could not cover on PostgreSQL.
- **A run cancels only its own claim.** `DocumentJobService` cancels a job a runner found disallowed through `cancelClaimed` (state `RUNNING`, same instance and `claims` counter), so a stalled run cannot cancel the successor claim or a re-opened job.
- **No part larger than the store accepts.** `storeDerived` refuses anything above `eddi.attachments.max-size-bytes`; a window whose text part would exceed it is recorded as unread (the job ends `PARTIAL`) rather than retried. Found by the recovery IT on both databases.
- **A postponement that counts as an attempt is bounded**: nothing else fails a queued job, so once such a run has used `eddi.documents.processing.max-attempts` claims the job ends `FAILED`, naming the property.
- **A postponement gives the attempt back**, so a job waiting for the next day is never failed by `max-attempts`; an unreachable attachment store does not give it back, so a cause that never goes away ends in `FAILED`.

### Org binding

`DocumentJobRunner` wraps its launcher with `OrgPropagation`, so a run started on a virtual thread keeps the org binding of whoever started it (`OrgHandOffGuardTest`); `DocumentJobRunnerTest` checks that the binding reaches the launched work.

### Plan deviations

- The plan names `DocumentJobRunnerTest` and `DocumentJobRecoveryIT`; besides those, `PdfStructureExtractorPartsTest` checks the assembled manifest and stored text against a single read of the same bytes, for the fixture set the windowed tests use.
- `DocumentStructureService` is joined by `DocumentParts` (the part codec shared with the stages) rather than growing the encoding itself.

### Next

WP-4.4a requests jobs (card-only forwarding, `attachments:processing`, the structure endpoint, the SSE progress event) and reads their state through `DocumentJobService.statusOfRoot`.

Review round (2026-12-17): `max-job-minutes` is capped at one year so an absurd value cannot overflow `Duration`; the parts-based read keeps the caller's extraction limits; the window cursor of the structure stage cannot wrap; resumed runs never lower persisted progress; a reused outline repairs a missing root page count; the outline read checks its deadline after hashing.


The sweeper's admission cancel (restricted actor, deleted root) now binds to the QUEUED row it evaluated (`cancelQueued`, compare on `updatedAt`), so a cancel and reopen under another actor in between is not cancelled by a stale decision.

