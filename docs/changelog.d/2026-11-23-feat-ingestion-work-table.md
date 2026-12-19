## feat(ingestion): a durable per-document work table, drained in slices, with a shared provider cooldown and Drive's quota in units, phase Q (2026-11-23)

**Repo:** EDDI (`feat/ingestion-work-table`, on `feat/ingestion-folder-scoping` with `feat/ingestion-throttle` merged in)

### What changed and why

Phase Q (§4, §3.3, §5.5) of `planning/rag-large-scale-multimodal-ingestion-plan.md` (branch
`docs/rag-scale-multimodal-plan`). Until now a run listed a source and fetched and embedded each
document the moment it was listed, so a throttle part-way cut the listing short, and a crash or a
deploy lost everything the run had not finished.

- **The work table** (`IngestionWorkQueue`, extended by `IIngestionStateStore`). It lives on the
  document-state rows of both datastores: `rag_ingestion_documents` on PostgreSQL gains `work_state`,
  `work_version`, `work_token`, `work_payload`, `not_before`, `attempts`, `last_error`, `claimed_by` and
  `claim_until` (added with `ADD COLUMN IF NOT EXISTS`, all nullable or defaulted, plus a partial index
  over pending and claimed rows); the MongoDB twin gains the same fields and an index. Rows written
  before read as "no work". A document the source never held gets a row with no vectors
  (`tombstoned`, no content hash), which every reader already treats as "embed me".
- **Discovery only lists.** `IngestionPipeline` queues each new or changed document that is fetched on
  demand (Google Drive, uploads) instead of fetching it; queueing stamps the row with the listing run,
  so a queued document is never missed, and never touches its content hash or tombstone. A crawled
  page, which arrives with its content, and a preview are processed as before. Queueing is idempotent:
  equal work under the same version token keeps its `not_before` and attempts.
- **The drain.** After the listing and its reconciliation, the run claims due rows in batches
  (`eddi.rag.ingestion.work.claim-batch`, default 20) — one atomic statement per row, `FOR UPDATE SKIP
  LOCKED` on PostgreSQL and `findOneAndUpdate` on MongoDB, fenced on the run that owns the source — and
  processes each with the existing collector. Each claim is settled by an explicit outcome: done,
  deferred to a time (a throttle, never a failure), failed with a backoff (one minute doubling to an
  hour; poisoned after `eddi.rag.ingestion.work.max-attempts`, default 5), or released unchanged.
  Completion is conditional on the claimer and the claimed `work_version`, so newer work queued
  meanwhile is not lost. A document is attempted at most once per run.
- **Crash safety.** Claims carry a lease longer than the run's stale deadline; the reaper returns a
  dead run's claims to pending at once, and an expired lease can be claimed regardless. A document
  processed again after a crash is unchanged by its recorded version, so it is not embedded twice.
- **Continuations.** A run that leaves work arms a one-shot schedule,
  `rag-ingestion-cont:{kb}:{source}` (`RagIngestionContinuations`), for when the next row is due — and,
  at the first queued document (and the drain's first claim), one for after the claim lease, so a node
  that dies while listing or draining is followed up. Its fire
  (`RagSourceIngestionService.processContinuationFire`, routed by `ScheduleFireExecutor`) drains under
  the knowledge base's current version with the new trigger `CONTINUATION`, lists nothing, and starts no
  run when nothing is queued. Disabling or removing a source and purging it withdraw it. A budget stop
  arms none: the budget stays a per-run limit.
- **T1's throttle onto `notBefore`.** A throttled document is deferred to `resumeAfter`, or
  `eddi.ingestion.throttle.cooldown` from now when the provider named no time; the run still stops
  `THROTTLED`. A complete listing now reconciles deletions even when its drain is throttled; a partial
  listing still reconciles nothing and withdraws no queued work, and a complete one withdraws the work
  of documents it no longer lists (`cancelUnlistedWork`), which keeps S's scope removal intact. The
  orphan sweep waits while any work is queued, deferred or failed.
- **The shared cooldown** (§3.3). `IProviderCooldownStore` (`provider_cooldowns` on PostgreSQL and
  MongoDB) holds one row per quota, keyed by `ProviderThrottleKey`: provider, endpoint host, model and
  credential scope (the project, or a truncated SHA-256 of the key). `ProviderCooldowns` caches reads for
  5 s. `ThrottledEmbeddingModel` records every throttle it meets and, before each call, waits out a
  cooldown that fits the deadline or stops without calling the provider; the drain checks it before
  claiming, so nothing is downloaded only to be deferred. Rows only move later.
- **Drive's quota in units** (§5.5). `DriveQuota` charges 100 units for a listing or metadata read and
  200 for a download or export against a token bucket per connection
  (`eddi.rag.throttle.googleDrive.units-per-minute`, default 250,000), waiting within the deadline. A
  Drive throttle writes the shared cooldown, so every node stops calling that connection; a download
  the drain meets it on is deferred, not failed.
- **REST and Manager.** `GET …/sources/{sourceId}/work` (VIEW) returns queued, deferred, in-flight,
  done and failed counts and `nextAttemptAt`; `POST …/sources/{sourceId}/retry-failed` (EDIT) re-arms
  poisoned rows and wakes the drain. The Manager's source card shows the work queue with **Retry
  failed**, and a `Continued` badge for continuation runs, in all 11 locales.
- **Operator** (revision 87): knows the work table, continuations and retry-failed. No endpoint was
  added to its allow-list.
- **Docs:** `docs/rag.md` — the work table, the shared cooldown, Drive units, the two endpoints.

### Behaviour changes

- A `THROTTLED` run of a queued source (Drive, uploads) can tombstone: a throttle only stops embedding,
  and its listing was complete, so documents that left the source or its scope are removed. The Manager's
  THROTTLED text (11 locales), the operator prompt (revision 87) and `docs/rag.md` say so.
- `documentsThrottled` counts the documents the provider actually refused; queued documents the drain
  did not reach are not counted there but stay queued (`GET …/work`).
- The three new properties are in `docs/configuration-reference.md`.

### After review

- A continuation that finds the run slot held (a run, or a file delete's maintenance claim) re-arms
  itself 30 s later instead of being consumed.
- A run releases its claims in `finishRun` too, and the owning run takes over any claim another run
  holds, so a release that did not land strands nothing until the lease.
- A listing writes the table a page (up to 1,000 documents) at a time: three batched statements on
  PostgreSQL, one read and one unordered bulk write on MongoDB. MongoDB's `workCounts` is one
  aggregation. Both claim indexes carry the `document_id` tiebreak (`idx_ingestion_work_due_v2`, the
  old one is dropped).
- A document never ingested whose work is done at the same version (a file with no text) is not
  queued again, so it is not downloaded every run. Ingested documents are always re-queued when listed
  as changed.
- Continuations are named `rag-ingestion-cont:{kb}:{source}`, which no cron name can collide with.
- The Drive quota key names the connection's tenant; cooldown reads are a bounded cache; passed
  cooldown rows are removed (a TTL index on MongoDB, a delete on write on PostgreSQL); MongoDB's
  `failWork` stores the error as a `$literal`; queued-only rows are left out of the document listing.

### Rollout

Run the new build on every node before relying on continuations. A node on the previous build that
claims a `rag-ingestion-cont:` schedule refuses it (its name check knows only the cron name), logs the
fire as failed and the one-shot is spent; the work stays queued and the source's next cron or **Run
now** drains it.

### Design decisions

- **Slices run on the run's own worker, not inside the schedule fire.** The plan wants each fire to
  do its slice before returning so the poller's lease covers it. The fire timeout is 5 minutes and
  `processScheduledFire` documents why runs left the fire thread; a slice is still one run bounded by
  `timeBudgetMinutes`. What bounds the loss after a crash is the claim lease (the run's stale threshold)
  and the safety continuation armed before the first claim.
- **One run per source at a time** (`maxConcurrentSlices` stays 1): the single-RUNNING-run index and
  the fence stay as they are, and row claims are exclusive regardless.
- **The attempt cap and claim batch are deployment properties**, not per-source settings.

### Not done (later in Q or after)

From §11's phase Q: slice fires inside the schedule lease (see the design decisions);
`maxConcurrentSlices` above 1; the cluster-wide worker cap (`eddi.rag.ingestion.max-workers`, a slot
table) and round-robin fairness across sources and tenants; `FileRef` streaming downloads with the
temp-disk quota; run records aggregating their slices. From §3.3: the optional `requestsPerMinute` and
`tokensPerMinute` ceilings. From §4.2: the `parent_id`, `in_scope` and `tenant_id` columns (phase L and
multi-tenancy). From §12: a slice IT with two schedulers on one database and 5,000 files, and the
pipeline scenarios on real databases (they run on the in-memory double; the store contract runs on
both databases).

CI follow-up: `provider_cooldowns` joins `StoreParameterChecks.EDDI_TABLES`, the throttle meters
(`eddi_ingestion_throttled_total`, `eddi_provider_throttle_wait_seconds`) get panels in the Full Metrics
dashboard, the cooldown test fixture key is reworded (plus a gitleaks fingerprint for its first commit), and the
operator lineage and OpenAPI operation snapshot are refreshed.

Review fixes: "Retry failed" requires USE on the source's connection in the requested and in the current version
(the drain reads the current one); firing a continuation by hand checks the connection of the knowledge base's
current version; a transient knowledge-base read failure in a continuation fire arms the next fire instead of
consuming the only wake-up of a source without a cron; arming a continuation writes the new one before retiring the
old, so a failed write leaves the old wake-up; a work-table page that fails to queue arms the wake-up before the run
fails; a Google-native file (no version token) is queued under its Drive validator, and the segment limit is part of
the queued work, so a document settled empty or too large is queued again once it is edited or the limit is raised;
`provider_cooldowns` times are bound and read as UTC, so nodes in different JVM zones agree on a cooldown's end.
