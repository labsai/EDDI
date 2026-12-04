## feat(documents): document jobs — durable record, MongoDB and PostgreSQL stores, cluster-safe claim, sweeper, erasure participant (2026-12-04)

**Repo:** EDDI (`feat/doc-jobs-store`, into `integration/pdf-documents-wave4`). Work package WP-4.3a of the PDF documents plan; depends on WP-4.2 (windowed PDF). Nothing user-visible yet: no code path requests a job until the runner and its stages land (WP-4.3b).

### What changed and why

Processing a 5,000-page PDF cannot happen inside a chat turn, and the "the fire starts the run and returns" pattern of RAG ingestion leaves a run that no lease or heartbeat covers once the fire logged `COMPLETED`. So a background document job has its own record, which is both the queue and the authority for its state.

- **`DocumentJob`** (`engine/documents/job`): owner scope and key, root, stages (`OUTLINE`, `STRUCTURE`, `INDEX`, `SUMMARY`), config hash, state (`QUEUED`, `RUNNING`, `READY`, `PARTIAL`, `FAILED`, `CANCELLED`), the owner snapshot it acts as (`actingAs {userId, teams, tenantId}`), `requestedBy`, `claimedBy`, `heartbeatAt`, `attempts`, progress (windows done, failed windows, pages done/total, cost), a reason, `createdAt`, `updatedAt`. Instants are kept at millisecond precision.
- **`IDocumentJobStore`** with **MongoDB** (`datastore/mongo/MongoDocumentJobStore`, collection `document_jobs`) and **PostgreSQL** (`datastore/postgres/PostgresDocumentJobStore`, table `document_jobs`) implementations, selected in `DataStoreProducers`. Every state change is one conditional write:
  - `create` is idempotent on the unique key `(ownerKey, rootRef, stages, configHash)` — the owner is in the key, never a content hash alone. MongoDB refuses to insert while its unique index could not be created.
  - `claim` is a compare-and-set `QUEUED → RUNNING`, `attempts + 1`, so of any number of concurrent claimers exactly one wins.
  - `heartbeat` and `finish` succeed only for the holder of the current claim (`state = RUNNING`, `claimedBy`, `attempts`): the attempt number is a fencing token, so a stalled runner whose job was re-queued and claimed again cannot write over the new claim, even on the same node.
  - Cancels touch only `QUEUED` and `RUNNING` jobs, so a finished job is never rewritten.
  - `requeueStale` / `failStale`, `queuedRoundRobin` (each owner's oldest first, interleaved in shared Java so both databases order the queue identically), `cancelByRoot` / `deleteByRoot`, `cancelByUser` / `deleteByUser` (rows the user acts as or requested), `rekeyOwner`, `reopen`, and counts per instance, user and team library.
- **`DocumentJobService`**: `request` (idempotent; a `FAILED` or `CANCELLED` job is queued again; refused with the limit named beyond `max-queued-per-user` / `max-queued`, for a restricted user, for a missing root or a derived ref), `cancel`, `status` / `statusOfRoot`, and the guarded writes `heartbeat` / `finish`, which first re-check that the root exists and the user is not restricted (GDPR Art. 18) and cancel the job otherwise. When that check cannot be made, nothing is cancelled: the write is withheld and the job is left to the staleness rule.
- **`DocumentJobSweeper`**, run by the new **`document-job-sweeper`** system schedule (`DocumentJobSchedules` marker + `DocumentJobSweeperSchedule.ensure()` at startup and, throttled, on every request — the shape of `AlertSchedules` / `AlertMaintenanceSchedule`). One pass fails stale jobs out of attempts, re-queues the other stale ones, claims queued jobs round-robin within the per-node, per-user and per-team limits (cancelling those whose root is gone or whose user is restricted), and hands each to the runner. `ScheduleFireExecutor` gets one fast-path branch before the creator check; an idle pass writes no fire log.
- **`DocumentJobStage`**: the SPI a runner calls, one CDI bean per stage, with a `Context` whose `heartbeat` says when to stop. A job is claimed only when every one of its stages has a bean; no stage bean ships in this package, so nothing is claimed in production. The runner of this package runs the stages inline on the sweeping thread; WP-4.3b replaces it with one virtual thread per job.
- **`DocumentJobLifecycleListener`**: `AttachmentRootDeleted` → cancel and delete the root's jobs; `AttachmentOwnerChanged` → re-key them to the new owner (a running job continues). Observers never throw; a job a failed delete leaves behind is cancelled by the sweeper.
- **`DocumentJobGdprParticipant`** (name `documentJobs`, both SPIs): `stopInFlightWork` cancels the user's queued and running jobs, cluster-wide through the shared record; `erase` cancels again, then deletes every row the user acts as or requested; `export` lists state, stages, progress, reason and timestamps — no storage references or owner keys.
- **`RestScheduleStore`**: a body claiming the sweeper's name or marker is refused (`400`) and the stored sweeper is a system schedule (`409 SYSTEM_SCHEDULE`), like `alerts-maintenance`.
- **Operator properties** `eddi.documents.processing.max-concurrent` (2), `.max-concurrent-per-user` (1), `.max-concurrent-per-team` (2), `.max-queued-per-user` (3), `.max-queued` (50), `.max-attempts` (3), `.heartbeat-stale-seconds` (300, at least 30), read at every sweep through `DocumentSettings.jobLimits()`.
- **Meters** `eddi.document.jobs.queued`, `eddi.document.jobs.running` (gauges set by the sweep, so a scrape never queries the database), `eddi.document.job.requeued`, `eddi.document.job.refused{reason}`.

### Design decisions

- **Deviations from the plan's signatures, forced by the code:** `heartbeat` takes the claim's attempt number besides the instance id (fencing; "CAS on `claimedBy`" alone lets a re-claim on the same node be overwritten by the stalled runner); `rekeyOwner` takes the new `OwnerScope` from the event (the root-exists check of a library root goes by owner key, a conversation root by its owning conversation); the store gains `finish`, `cancel`, `deleteByRoot`, `reopen`, `findByKey`, `findByRoot` / `findByUser` and `failStale` (re-queue and fail are two conditional updates). The job stores `ownerScope`.
- **Per-team means the owning team library** (`OwnerScope.TEAM`, by owner key), as `SpendOwner.teamSpaceId` does — the design's per-team limit is the team's `maxConcurrentJobs`. The teams snapshot is stored for later authorization.
- **The instance id is `nodeId/bootId`**, so a restarted node's old claims do not count against its new capacity; they go stale and are re-queued.
- **A stored stage list naming a stage this release does not know reads as no stages**, and such a job is never claimed, so an older node in a rolling upgrade never runs part of a newer job as if it were the whole.
- **Limits are soft at the margin.** The queue limits are a count then an insert; per-user and per-team running limits rely on one sweeper at a time (the schedule's lease). An overlapping pass can exceed them by a job; every state change itself stays a compare-and-set.
- **A failed or cancelled job is re-opened by a fresh request** rather than staying a dead end for that document and configuration.
- **Platform Operator: no change.** No endpoint, tool or designer key is added and nothing requests a job yet; the plan assigns the phase-4 operator text to WP-4.6. `operator-revision.json` is not bumped.

### Docs

`docs/scheduling.md` (new "Document job sweeper"), `docs/gdpr-compliance.md` (category 19, `documentJobs`; Art. 18 effect), `docs/configuration-reference.md` (new "Documents: background jobs"), `docs/metrics.md` (new "Document Job Metrics"), the Full Metrics dashboard, `application.properties`.

### Tests

`DocumentJobStoreContract` (create and read-back, idempotent key with the owner in it, 8 concurrent creates → one job, 8 concurrent claimers → one winner, fenced heartbeat and finish, stale recovery, round-robin order, cancels only active jobs, by root, by user, re-key with clash, re-open, counts) runs against MongoDB (`MongoDocumentJobStoreIT`), PostgreSQL (`PostgresDocumentJobStoreIT`) and the in-memory double (`InMemoryDocumentJobStoreTest`). `DocumentJobErasureIT` runs erasure (zero rows, running job stopped), root deletion and processing restriction on both databases. Plus `DocumentJobServiceTest`, `DocumentJobSweeperTest` (a no-op stage proves the machinery; recovery; every limit; round-robin fairness; cancel instead of claim; FAILED and PARTIAL; cancel mid-run), `DocumentJobGdprParticipantTest`, `DocumentJobLifecycleListenerTest`, `DocumentJobSchedulesTest`, a sweeper case in `ScheduleFireExecutorTest` and `RestScheduleStoreExpandedTest`, and a WP-4.3a block in `DocumentSettingsDefaultsTest`.

### What's next

WP-4.3b: `DocumentJobRunner` (one virtual thread per job under its own per-node semaphore, replacing the inline run), the `OUTLINE` and `STRUCTURE` stages, the per-day page counter (deleted by this participant) and the recovery IT.
