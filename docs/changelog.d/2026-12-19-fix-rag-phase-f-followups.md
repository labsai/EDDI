## RAG Phase F: review follow-ups after #1715 (2026-12-19)

Repo `labsai/EDDI`, branch `fix/rag-phase-f-followups`. #1715 was queued and merged while the fixes for CodeRabbit's review of `4f2cc9f` were still waiting for approval to push. It took only part of them (`45b3b0b`: the spend-month cache, the citation and blank-page cursor holds, and web and sitemap as one family in `sameTypeAs`). This PR adds the rest.

**Cursors and deletions**

- **A deletion withdraws the upsert queued before it.** A change feed could queue document X, then report it deleted on a later page or in a later run. The deletion removed the vectors and set the tombstone, but the pending work row stayed. The drain then fetched X and indexed it again after the cursor had passed the deletion. `onDeleted` now does two things before it removes the vectors:
  - it drops X from the listing buffer;
  - it withdraws X's queued work through the new `IngestionWorkQueue.cancelWork` (MongoDB, PostgreSQL and in-memory), fenced on the run like `cancelUnlistedWork`.

  If the withdrawal fails, the cursor holds. An upsert listed after the deletion still runs.
- **A provider throttle met while listing holds the cursor.** The throttle stops before a work row exists, so nothing would hand the document over again once the checkpoint had passed it. In the drain, the deferred row already carries it.
- **A cursor save the fence refuses is a hold.** `saveCursor` returned `false` and the result was discarded. Now the partition is marked held, `eddi.ingestion.cursor.held` counts it, the event is logged, and no further save is attempted for that partition.
- **PostgreSQL `saveCursor` locks the run row.** The fence was an `EXISTS` subquery that read the statement snapshot. A reap that committed while the insert ran could therefore let a reaped run's cursor land. It now selects the run row `FOR SHARE`, as `recordStateGeneration` does. MongoDB's fence is a single-document update and had no such window.

**Sitemap source**

- **A save that omits the source id matches the stored source by family.** `IngestionSourceIdentity` still compared raw types, so switching website to sitemap in such a save created a new id and discarded what was ingested.
- **The stale-schedule check compares the type as written.** #1716 brought the same check to `main` (`RagSourceIngestionService.stoppedSince`); this PR keeps `main`'s version and adds a test (`aWebToSitemapSwitchStopsTheFire`).
- **Manager: switching keeps the scope.**
  - Switching a website source to Sitemap now carries over its exclusion patterns and request settings. Before, only the sitemaps, the path prefix and the robots flag carried over, so excluded pages could be ingested.
  - Switching a sitemap source to Website now creates the web block, carries the shared fields over and leaves the Start URL empty. Before, the save was refused with "needs a 'web' block".

**Wording**

- Run history: the two `THROTTLED` messages no longer say that a throttle only stops embedding, since a throttled listing stops discovery too. `BUDGET_EXHAUSTED` no longer says that nothing was deleted, since a complete listing can reconcile before the drain meets the ceiling. None of the three says that every missing document was removed: a complete listing removes those missing for `tombstoneAfterMissedRuns` runs, or outside a changed scope. All eleven locales are updated, and French names the embedding provider "fournisseur d’embeddings".
- Source editor: the monthly cost ceiling's hint says the ceiling applies only when the embedding model has a price (`costPerMillionTokens` or the price catalog). All eleven locales.
- `docs/metrics.md` and `docs/rag.md`:
  - An incomplete listing authorizes no deletion.
  - A budget stop or a throttle in the drain does not undo a complete listing's reconciliation.
  - A spend write that fails is carried to the run's next charge (from #1716) and tried once more when the run ends; only a charge that still fails then is lost, and logged with its amount.
  - A new cursor-reset reason, `removal_pending`, also in the dashboard's panel description (both copies).
- `2026-12-07-feat-rag-phase-f-review-fixes.md`:
  - A literal tab character had turned `tenantMonthly` into "<tab>enantMonthly". That line is rewritten.
  - The fragment no longer claims that the run history shows the quota service's refusal reason. It shows only the scope.
- Operator, revision note `2026-12-19-fix-rag-phase-f-followups.txt`: a budget stop is not a failure, and its queued work resumes when the UTC month turns, or on a run once the ceiling is raised. The line is shortened to keep the prompt within its 125,000-character budget.
- Javadoc of `IngestionReport.resumeAfter` and `IngestionRun.resumeAfter`: a budget-stopped run that met a throttle carries one too. The `toReport` comment now says a budget stop always wins over a throttle.
- Code Quality:
  - The `firstFailure` dereference has an explicit null guard.
  - A test override is `synchronized`.
  - The cursor test feed treats an unparsable cursor as one the provider rejects.
- Tests assert on `data-testid` instead of translated copy: the sources section toggle, the type radiogroup, the type-change question and its Cancel button.

**Answered on #1715, not built**

- Fencing `clearCursor` and `clearCursors` on the claim. A stale clear costs one redundant full listing, and no change is lost.
- Remembering listed partitions across cursor resets. This is latent: no connector here returns more than one partition.
- Reserving the tenant budget before the embedding call. The overshoot is bounded to one estimate per concurrent source, and reservations are opt-in.
- A durable, idempotent spend ledger. The carry now reaches the end of the run (see below); a charge whose write still fails then is lost to the ceiling, and a write that committed but reported failure is counted twice, which errs towards stopping early.

**Second round: what #1716's review left for Phase F, and CodeRabbit's review of this PR**

- **A failed citation update in the drain keeps its work row.** The discovery half was fixed in `45b3b0b`; in the drain, `onCitationPending` still settled the row as DONE, after the listing may already have moved the cursor past it. It is now retried through the work table's backoff.
- **A page with a FENCED document does not move the cursor (MongoDB).** `flushQueue` ignored `FENCED` outcomes, so a superseded run could save a checkpoint past a change it did not queue. A FENCED row now counts as unsettled, and the checkpoint checks again after the flush.
- **A failed removal during reconciliation resets the cursors.** The complete listing's final cursor was saved before the removals ran; a removal that failed was then retried only by a full resync. The cursors are now cleared (`eddi.ingestion.cursor.resets{reason="removal_pending"}`), so the next run lists in full and removes it. A store that cannot delete at all is excluded, or it would list in full on every run.
- **A throttled partition lookup stops as THROTTLED.** `listPartitions` wrapped every `SourceException` in `OperatorFailureException`, so a 429 on SharePoint's site or library lookup failed the run with no resume time. A `Throttled` error now stops the run cleanly, with the source's `Retry-After`, as a throttled partition already did. Other errors still fail the run.
- **The spend ledger, narrowed.** The tenant charge ignored an "accounting unavailable" result, so that charge was dropped; it is now carried like a thrown failure, as Dream carries its own. Both carries (source and tenant) are tried once more when the run ends.
- **A cost-ceiling stop arms the continuation for the next UTC month.** It disarmed it, so a source with no cron never resumed by itself. Both ceilings count by UTC calendar month. The segment budget still disarms.
- **`cancelWork` also withdraws a row a closed run left claimed.** A crash or a failed release could leave the row CLAIMED; the successor's drain would take it over and fetch the deleted document again. The run's own claims are left alone.
- **Same-named sources keep their ids by type.** `IngestionSourceIdentity` matched the first source of the same family, so a save listing a sitemap `docs` before a website `docs` swapped their ids. It now matches the exact type first, then the family.
- **MongoDB `finishRun` releases the claims even when releasing the cursor fence fails**, and an operator cursor reset whose claim release fails no longer reports the reset as failed.
- **Tests:** the spend-read test asserts that the run went on to the next document and stopped at the ceiling.

**Verification**

- Backend unit tests (targeted classes and the repo guards) are green.
- The work-queue contract also passed against MongoDB and PostgreSQL in Testcontainers before the move to this branch.
- Manager: the RAG source pages and editors, the operator tests and the i18n gates are green.
- Mutation checks: each of these new tests fails when its fix is reverted.
  - The refused save.
  - `cancelWork`.
  - The buffer withdrawal.
  - The id matching by family.
  - The stale-schedule type check.
  - The exclusion carry-over.
  - The web-block init.
- The listing-throttle hold has no dedicated test.
- Second round: new tests for each fix (`failedCitationUpdateInTheDrainKeepsTheWork`, `fencedPageHoldsTheCursor`, `failedRemovalResetsTheCursors`, `throttledPartitionLookupIsACleanStop`, `spendUnwrittenAtTheEndIsWrittenThen`, `unavailableTenantAccountingIsCarried`, `costCeilingArmsTheContinuationForNextMonth`, `deletionWithdrawsWorkAClosedRunLeftClaimed`, `cancelWorkLeavesTheRunsOwnClaim`, `sameNamedSourcesKeepTheirIdsByType`). The MongoDB `finishRun` change has no test that can make the fence release fail.
- **Review round.** A save without source ids matches stored sources of the exact type first, across all unclaimed ones, and uses the website/sitemap family only for what is left, so same-named sources keep their own ids whatever order the body lists them in. The French throttling messages name the embedding provider (`fournisseur d'embeddings`). The budget-run test now asserts the spend is read again and the stop reason.

- **Review round 4.** A vault grant refused while a deleted document's chunks are removed now also resets the change cursors (`removal_pending`), so the next listing starts in full and retries the removal. A continuation armed after a monthly cost-ceiling stop wakes at the start of the month after the stop month, also when the run's closing work crosses midnight.

**Review round 5: the findings first deferred to #1740, and two more**

- **A deletion whose queued work cannot be withdrawn still removes the chunks.** A failed `cancelWork` returned before the vector removal, so a document the source had deleted stayed retrievable until a listing replayed the deletion. The chunks now go at once and the document is tombstoned. The row's content hash is cleared before the removal, as the reconciliation already does, so a tombstone write that fails cannot leave a hash vouching for chunks that are gone (a document restored unchanged was then never embedded again); if that clear fails too, the chunks stay until the replay. The cursor still holds, so the replayed deletion withdraws the work. A vault refusal of that removal counts one error, not two.
- **The cursor reset after a failed removal is fenced on the run (#1740).** The pipeline checked ownership, then cleared by source key, so a run reaped in between could discard its successor's progress. New `IIngestionStateStore.clearCursorsOwnedBy(sourceId, runId)` uses the fence `saveCursor` has: the source row's fencing run id on MongoDB, and the RUNNING run row taken `FOR SHARE` in the same transaction on PostgreSQL.
- **Carried spend keeps its month (#1740).** A charge whose ledger write failed before the UTC month turned was written to the new month. The source's carry now goes to the month it was spent in; if that still fails once the month has ended, it is dropped and logged. The tenant ledger charges only its current window, so a tenant carry from an ended month is dropped and logged.
- **The month of a cost-ceiling stop is the month the ceiling was checked in**, not a second clock read after a store write. The spend and ceiling months now read the pipeline's clock.
- **Tests.** `cancelWork` taking a claim that a closed run left behind is now covered on MongoDB and PostgreSQL too.

**Review round 6: CodeRabbit's review of `41e9ddd`**

- **Queued work of a deleted document is not indexed while it cannot be withdrawn.** The withdrawal is tried again before the drain and after it. Until it succeeds, the drain leaves that document alone, and any continuation is withdrawn, because a continuation lists nothing and would index it. If it never succeeds in that run, the source's other queued work waits for its next scheduled or manual run, whose listing replays the deletion. A version of the document listed after the deletion is indexed as usual.
- **A deletion checks run ownership again right before it removes the chunks**, as the reconciliation already does, so a run reaped during the withdrawal or the hash clear does not remove what its successor published. The window of the single removal call itself remains (#1745).
- **The cursors are reset after a failed removal even when the tombstones cannot be written.** The exception left before the reset, and later incremental runs would not have retried the removal.

**Review round 7: CodeRabbit's review of `8071270`**

- **A deleted document stays held back when the run's claims could not be released.** The late withdrawal reports nothing withdrawn for a row this run still claims, and the hold was dropped as if it had worked.
- **A late call no longer resets a tenant's new month.** Both database stores rolled the month whenever the stored one differed, so a call that read its clock just before the month turned, or a node whose clock lags, set the new month's spend back to zero. Only an earlier month is rolled now; a late charge or reservation counts into the later month, and the budget check and the usage snapshot read that month's spend instead of zero, as the day and minute windows already did (`MongoTenantQuotaStore`, `PostgresTenantQuotaStore`). The rule is older than this PR, but the PR's retry when a run ends added a way to reach it.

**Not tested:** midnight falling between the ceiling check and the write that follows it.

**Left for a maintainer:** whether a website run already admitted should be retired when a save without source ids switches the source to a sitemap. Today it finishes, and the next complete sitemap listing reconciles what it added.

## Phase F follow-ups merged with the Drive change feed (2026-12-22)

`main` took #1713 (the change feed, deletions as work rows) while this branch was open. What the merge decided, in `IngestionPipeline`:

- **A feed deletion is now a work row, and that row is the withdrawal.** Queued in place of the upsert, it also takes over a row a closed run left claimed. The withdrawal and hold logic of this branch (`cancelWork`, `holdBack`) now runs only for a deletion processed where it was listed, which a production run does not do; it stays for that path.
- **A queued deletion keeps both sides' outcome rules:** every failure is retried with a backoff, a state-store outage is left to the drain, and the row is not withdrawn a second time.
- **A citation that cannot be stored in the drain** drops the cursors (#1713) *and* retries the row (this branch). A persistent failure can therefore list in full once per retry, up to the attempt cap.
- **A page that carries a deletion and fails to queue arms no continuation:** the upsert the deletion was to replace may still be queued, and a continuation lists nothing and would index it. Deletions of that page that did land wait for the next scheduled or manual run.
- **A continuation is armed or withdrawn only by a run that still owns its source** (CodeRabbit's review of `68ceacd`). Continuations are named by knowledge base and source, so this narrows the window in which a stalled run cancels its successor's wake-up; it does not close it.

## License step no longer asks Maven Central for missing descriptors (2026-12-22)

`pom.xml`, execution `generate-third-party` (profile `license-gen`): `useRepositoryMissingFiles` is off. The lookup asked Maven Central on every full build for third-party descriptor files that do not exist, and an HTTP 429 answer failed the build. `THIRD-PARTY.txt` is unchanged.
