## RAG ingestion: review findings deferred from #1725 (2026-12-21)

Repo `labsai/EDDI`, branch `fix/rag-ingestion-deferred-review`. #1725 was queued with two findings deferred to #1740 and two more answered as follow-ups. This closes them.

- **A deletion whose queued work cannot be withdrawn still removes the chunks.** A failed `cancelWork` returned before the vector removal, so a document the source had deleted stayed retrievable until a listing replayed the deletion. The chunks now go at once and the document is tombstoned. The row's content hash is cleared before the removal, as the reconciliation already does, so a tombstone write that fails cannot leave a hash vouching for chunks that are gone (a document restored unchanged was then never embedded again); if that clear fails too, the chunks stay until the replay. The cursor still holds, so the replayed deletion withdraws the work. A vault refusal of that removal counts one error, not two.
- **The cursor reset after a failed removal is fenced on the run (#1740).** The pipeline checked ownership, then cleared by source key, so a run reaped in between could discard its successor's progress. New `IIngestionStateStore.clearCursorsOwnedBy(sourceId, runId)` uses the fence `saveCursor` has: the source row's fencing run id on MongoDB, and the RUNNING run row taken `FOR SHARE` in the same transaction on PostgreSQL.
- **Carried spend keeps its month (#1740).** A charge whose ledger write failed before the UTC month turned was written to the new month. The source's carry now goes to the month it was spent in; if that still fails once the month has ended, it is dropped and logged. The tenant ledger charges only its current window, so a tenant carry from an ended month is dropped and logged.
- **The month of a cost-ceiling stop is the month the ceiling was checked in**, not a second clock read after a store write. The spend and ceiling months now read the pipeline's clock.
- **Tests.** `cancelWork` taking a claim that a closed run left behind is now covered on MongoDB and PostgreSQL. The note in #1725 that this state cannot be set up there was wrong.

**Not tested:** midnight falling between the ceiling check and the write that follows it.

**Left for a maintainer:** whether a website run already admitted should be retired when a save without source ids switches the source to a sitemap. Today it finishes, and the next complete sitemap listing reconciles what it added.
