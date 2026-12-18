## RAG Phase F: cost ceilings and listing throttles on the work table (2026-12-18)

**Repo:** EDDI · **Branch:** `feat/rag-phase-f-cursors`

Found by the pre-push review of the merge onto main's work table. Both bugs came from Phase F's stop
rules being written for fetch-during-listing, where every download happened before discovery returned.

- **A cost ceiling met in the drain is reported as `BUDGET_EXHAUSTED`.** On the work table, queued
  documents (Drive, SharePoint, any source that lists without content) are embedded and charged in the
  drain, after discovery. Only discovery mapped the ceiling to `BUDGET_EXHAUSTED`, so a run that stopped
  in the drain was reported as `COMPLETED`, contradicting the `maxCostPerMonthUsd` row in
  `docs/rag.md`. `IngestionPipeline.afterDrain` now maps it too. Coverage stays the listing's: the
  reconciliation has already judged the listing, and a budget stop says nothing about what exists.
- **A throttled listing no longer starts the drain.** The listing catch only incremented a meter, so
  the drain then downloaded a whole batch of queued files from the provider that had just answered 429.
  Graph documents that pattern as the one that gets an app blocked. The new
  `Collector.listingThrottled` sets the source's own throttle time from the provider's `Retry-After`
  (else the throttle cooldown). Three effects follow:
  - the drain does not claim (`isCancelled`);
  - the run reports `THROTTLED`, with outcome `THROTTLED` as main's throttled drains already have;
  - the continuation is armed for that time, not for the default delay.

  No document counts as throttled, because none was fetched. `throttledIsACleanStop` now expects outcome
  `THROTTLED`, which matches what `docs/rag.md` says the REST outcome of a throttled run is.

**Docs.** The Drive throttling row and the "A throttled download stops the run" bullet in `docs/rag.md`
now say that the drain does not start after a throttled listing.

**Tests.**
- New: `IngestionPipelineCostTest.ceilingMetInTheDrainIsReported`, using a connector whose documents
  are queued; the existing cost tests use prefetched text, which never reaches the drain.
- New: `IngestionPipelineCursorTest.throttledListingSkipsTheDrain`, covering no download,
  `resumeAfter` no earlier than the 60 s the provider asked for, the item still queued, and the cursor
  kept.
- Mutation check: control green, and 3 of 3 mutants killed:
  - no drain budget branch;
  - the listing throttle reduced to a meter only;
  - `Retry-After` ignored.

Unrelated to this change: on Windows `PdfWindowReaderReadDeadlineTest.preScanInsideTheReadDeadline` (from
main) failed once in a full ingestion run and passed twice on its own. Its 1 ns read deadline depends on
the clock having moved, so the test is timing-sensitive.

**Second review round.**
- **The outcome follows a budget stop.** A source could meet the cost ceiling on a document handed over
  inline and then have its next listing page throttled. Such a run reported outcome `THROTTLED` with
  stop reason `BUDGET_EXHAUSTED`. The outcome now ignores the throttle once the stop reason is a budget
  stop, in the same order `afterDrain` uses. Test: `budgetStopWinsOverALaterListingThrottle`. Mutation
  check: the guard removed is killed.
- **Operator prompt.** After a throttled listing `documentsThrottled` is 0 while the queued documents
  wait, so the THROTTLED line now says "what is queued waits for a later run (`documentsThrottled`
  may be 0)". Revision 131 keeps its number with a new fingerprint (not pushed yet).
- **Not changed (follow-up).** A drain that reaches `maxSegmentsPerRun` still reports the listing's
  stop reason, and the continuation is withdrawn, so the rest waits for the next scheduled run. This
  predates Phase F: main's drain never mapped it. `afterDrain` also cannot tell whether the budget was
  reached on the last queued document, with nothing left.
