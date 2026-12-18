## RAG Phase F on top of the work table: cursors with queued downloads (2026-12-17)

**Repo:** EDDI · **Branch:** `feat/rag-phase-f-cursors` (merge of `origin/main`)

Phase F (stored change cursors, multi-partition runs, sitemap source, embedding cost) was written
while a run still downloaded and embedded every document where it was listed. Main has since taken
phase Q's work table (#1674): a listing queues each document fetched on demand, a drain downloads
and embeds it under a claim, a throttle defers a row to `notBefore`, and continuations wake the drain.
Two ingestion models side by side would be the duplication AGENTS.md rules out, so main's queue and
drain are the base and Phase F is re-applied onto them. The pre-merge tips stay reachable as
`backup/rag-phase-f-cursors-premerge` and `backup/sharepoint-s1-premerge`.

**How the two fit**

- **A checkpoint writes the queued work first.** `Discovery.checkpoint` calls `flushQueue()` before
  `saveCursor`. The listing buffers up to 1,000 queued documents before writing them; a cursor saved
  ahead of that write, then a crash, would point past documents nobody recorded, and a change feed
  never reports them again. Once written, a queued document no longer holds the cursor: its download
  and embedding belong to the drain, which retries a failure with a backoff, poisons it after
  `eddi.rag.ingestion.work.max-attempts`, and shows it in `GET …/work`.
- **The held cursor stays for documents processed where they were found** — a crawled page, a
  preview, an item too large to queue: a transient failure or a segment-budget deferral there still
  holds the partition's cursor for the rest of the run.
- **A throttled download.** In the drain, main's `deferSourceThrottled` defers the row and stops the
  drain. Phase F's `throttledFetch` (stop the run, hold the cursor) now applies only outside the
  drain.
- **`discover` runs every partition again** (main refused more than one, "until cursors arrive"),
  with main's summary and scope signature carried through; the scope signature is kept only for a
  single-partition source. A connector failure is an `OperatorFailureException`, as on main.
- **Stop reasons.** One `THROTTLED` (a listing a provider throttled, or an embedding/source throttle
  in the drain) plus Phase F's `BUDGET_EXHAUSTED`. The Manager keeps main's `THROTTLED` text (with
  `resumeAfter`) and Phase F's budget text; the duplicated `stopThrottled` key Phase F had added to
  every locale is gone.
- **Meters.** `eddi.ingestion.throttled` counts both main's deferred documents and Phase F's
  throttled listings, under Phase F's tag set (`knowledgeBase`, `source`, `sourceType`), which every
  `eddi.ingestion.*` meter shares. Phase F's "runs throttled" panel is dropped in favour of main's
  panel 490 on the same meter; the cursor and budget panels moved from ids 471/472/474, which main
  gave to the streaming panels, to 492/493/494. The Kubernetes split was regenerated with a Node port
  of `scripts/sync-monitoring-assets.py` that reproduces main's three parts byte for byte (no Python on
  this machine).

**Fixed while merging**

- **A generation purge forgets the cursors** (`purgeSourceGeneration`, #1179, newer than Phase F):
  PostgreSQL deletes `rag_ingestion_cursors` in the same transaction, the in-memory double drops them;
  MongoDB already did, the cursors living on the source row it deletes. A cursor kept would resume a
  change feed over a source whose documents were just forgotten. Contract test
  `clearedByAGenerationPurge`, on all three stores.
- **MongoDB cursor writes set the row's ownership token** (`rev`), as main's contract asks of every
  write to the per-source row.
- `StoreParameterChecks.EDDI_TABLES` lists `rag_ingestion_cursors` and `rag_ingestion_spend`.
- Main's `IngestionWorkTableTest` fake passed `"stopped early"` as the next cursor instead of the
  incomplete reason; harmless while nothing stored cursors, it now made the next run resume and skip
  reconciliation. Arguments swapped.
- The source panel's robots/subdomain toggles, exclude patterns and sitemap list took main's
  `isWeb` condition and vanished from sitemap sources; they render for `isWeb || isSitemap` again
  (Phase F's sitemap panel test caught it).
- The operator prompt names `sitemap` next to main's Drive wording and keeps main's `THROTTLED`
  bullet plus Phase F's `BUDGET_EXHAUSTED` one: revision 128 (main is at 127).

**Tests.** Phase F's three cursor-hold tests run with `queueWork = false` (the path they are about);
new: `checkpointWritesQueuedWorkFirst`, `queuedTransientFailureLeavesTheCursorToTheWorkTable`,
`queuedThrottledDownloadIsDeferred`, and a contract test that a generation purge clears the cursors.
Mutation check re-run on the merged code: 11 of 12 mutants killed (flush-before-checkpoint and the
cursor purge on both stores among them). The survivor removes `!draining` from the guard that sets
`throttledFetch`; it is equivalent: in the drain `onFailure` has already deferred the document and set
`sourceThrottledUntil`, which stops the drain, and `throttledFetch` is read only while listing. The
guard stays as a statement of which mechanism owns the drain. Not covered by a test: the MongoDB store
refreshing its row revision token on a cursor write.

**Next.** Merge this branch into `feat/sharepoint-s1`; SharePoint files then go through the queue
like Drive files, keyed by S1's `versionOf`.

**2026-12-18: origin/main merged again** (4d2afaacd4, ten commits) so the PR opens without conflicts.
Only generated files conflicted. Dashboard: main's Discord panels took 492/493, so Phase F's
"Change cursor resets" and "Change cursor held" moved to 501/502 (494 stays). The k8s parts were
regenerated with main's new dense part format, and only part 3 changed. Operator: revision 131 (main
is at 130); the lineage is the union of both sides. With main's additions the read_write prompt went
over its 125,000-character cost budget, so Phase F's own sentences were shortened: the THROTTLED cause,
the sitemap clause, and BUDGET_EXHAUSTED down to one line. The detail stays in docs/rag.md
(`maxCostPerMonthUsd`).
