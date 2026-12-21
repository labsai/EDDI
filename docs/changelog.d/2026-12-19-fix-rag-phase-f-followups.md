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

- Run history: the two `THROTTLED` messages no longer say that a throttle only stops embedding, since a throttled listing stops discovery too. `BUDGET_EXHAUSTED` no longer says that nothing was deleted, since a complete listing can reconcile before the drain meets the ceiling. All eleven locales are updated.
- `docs/metrics.md` and `docs/rag.md`:
  - An incomplete listing authorizes no deletion.
  - A budget stop or a throttle in the drain does not undo a complete listing's reconciliation.
  - A spend write that fails is carried to the run's next charge (from #1716); only a charge still unwritten when the run ends is lost.
- `2026-12-07-feat-rag-phase-f-review-fixes.md`:
  - A literal tab character had turned `tenantMonthly` into "<tab>enantMonthly". That line is rewritten.
  - The fragment no longer claims that the run history shows the quota service's refusal reason. It shows only the scope.
- Operator, revision note `2026-12-19-fix-rag-phase-f-followups.txt`: a budget stop is resumed by the source's cron or a manual run. Nothing wakes it by itself.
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
- A carry of a failed spend write across runs. #1716 carries it within the run, which covers a short ledger outage.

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

- **Review round.** A save without source ids matches stored sources of the exact type first, across all unclaimed ones, and uses the website/sitemap family only for what is left, so same-named sources keep their own ids whatever order the body lists them in. The French throttling messages name the embedding provider (`fournisseur d'embeddings`). The budget-run test now asserts the spend is read again and the stop reason.
