## fix(ingestion): removals are retried until done and never take a newer version (2026-12-24)

**Repo:** EDDI (`fix/ingestion-durable-removals`) · issues #1573, #1745, #1764

### What changed

- **Failed removals are retried (#1745).** When the vector store failed to delete a document that had
  left its source, had become empty or unreadable, or was an image no longer indexed, the retry depended on the next
  listing. The deletion is now queued in the work table and retried there. Queued deletions are no
  longer given up after `eddi.rag.ingestion.work.max-attempts`; past it they are tried once a day.
- **Late removals spare newer content (#1745, #1573).** A document's row now lists the runs that wrote
  its chunks. A delete names those runs, and marking a document gone is fenced on the run that removed
  it. A worker that hangs in a delete and loses its source can no longer remove or retire the version a
  later run published.
- **A deletion that could not be queued is recorded with the source (#1573).** Later runs apply it before
  they process older queued work, so deleted content is not indexed again.
- **Removing or changing the type of a source (#1573).** The removal is recorded before the update is stored. A run of
  the replacing source waits for it, and it is decided under the source's claim. An update that is refused,
  or that never reaches the database, deletes nothing. A removal that cannot be done at once waits for a retry. What a run left behind
  for a source that changed under it is now recorded and retried when the delete fails.
- **Google Drive downloads leave units for listings (#1764).** With `maxQuotaUnitsPerDay` set, downloads
  stop short of the ceiling by the estimate for one listing, at most a quarter of it.
- **A source refused for its size still removes (#1764).** Its run lists the source, removes what is gone,
  embeds and queues nothing, and ends `FAILED` with the same message as before. Google Drive's change feed and
  a SharePoint library are read on in such a run without moving the cursor, as far as the time budget and the
  day's Drive units allow. Deletions beyond that point are found once the size problem is fixed.

### Review follow-ups and the merge with #1775

- Settling an owed removal locks the run row on PostgreSQL, so a run reaped meanwhile settles nothing.
- Deleting an uploaded file keeps it when the delete lost its claim at the vector store.
- A run refused for its size still arms the continuation for a deletion that waits for its retry, that
  the run had no time for, or that the source still owes.
- A page that fails to queue owes only the deletions that are still its last request for a document.
- With no run listed (after a purge), a failed late delete owes that run's chunks only, not the source's.
- A retry reads the announced record again after the knowledge base's version, so a listing older than
  the confirmation does not drop the removal.
- With personal knowledge bases (#1775): erasure drops the announcement of an update that was never
  stored, which would otherwise keep the erasure from completing, and an announced removal forgets the
  account the source read, as an immediate one does.

### Second review round

- A removal announced before its update now forgets the content of any state at its destination, not only of
  the generation it recorded. A source purged and rebuilt before the update was stored lost its chunks to
  the removal but kept rows that called the documents unchanged.
- A SharePoint folder scope is listed past `maxFiles` in a run refused for its size, as a whole library
  already was, so it reaches what was removed.
- A removal owed for what a run wrote is recorded on MongoDB also when the source has no state row left
  (a purge or a rename while the run was in flight), as PostgreSQL already did.
- A run or monthly cost ceiling no longer takes the wake-up of a removal the source still owes. A stop at
  the segment budget with documents still queued arms nothing.
- A queued deletion that a node of an earlier release gave up on is re-armed by the source's next run on an
  upgraded node (`rearmFailedDeletions`).
- `docs/rag.md`: which failures remove a document, and what stays searchable on a store that cannot delete
  by metadata.

### Storage

`rag_ingestion_documents` has two new fields, `chunk_runs` and `chunk_runs_at` (`chunkRuns` and
`chunkRunsAt` on MongoDB). Owed removals are in the new PostgreSQL table `rag_ingestion_owed_removals`,
and in the source's row on MongoDB. All are created on startup. Rows without the new fields are handled
as before until their document is embedded again.

### Design decisions

- The work table was already a durable, leased and bounded record of deletions, so failed removals go
  there instead of into a new store. The owed-removals record holds only what has no document row to
  live on, up to 1,000 per source.
- A delete at the vector store cannot be fenced on a claim, so it is fenced by naming the run ids it may
  match. All five external stores and the in-memory one support that filter.
- The removal an update announces is a record under a key of its own that names the version it replaces.
  It is confirmed only while that version is still the newest, so it is always older than the version that
  drops the source, and a retry deletes only when that version really dropped it.
- Saving an update stops only a run that was working for the removed source before the update was stored.
  Any other holder of the source (a later run, a purge, another removal) keeps its claim.
- The list of runs is stamped with the time of the ingest it belongs to, so a node of an earlier
  release that writes the document during a rolling upgrade voids it instead of leaving it incomplete.

**Files:** [`IngestionPipeline.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/IngestionPipeline.java),
[`RagSourceIngestionService.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/RagSourceIngestionService.java),
[`IIngestionStateStore.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/IIngestionStateStore.java) and its
MongoDB and PostgreSQL stores, [`DriveQuota.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/drive/DriveQuota.java),
[`rag.md`](../rag.md)
