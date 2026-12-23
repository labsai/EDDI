## RAG Phase F: fixes from an independent review (2026-12-07)

**Repo:** EDDI · **Branch:** `feat/rag-phase-f-cursors`

A second, independent review of the Phase F branch (stored cursors, sitemap source, embedding cost)
found one way to lose a knowledge base and several smaller holes. Each fix has a test, and each
behavioural test was mutation-checked: with the fix reverted, it fails.

**What changed**

- **A sitemap run that reads no page deletes nothing.** The sitemap source reported a complete
  sitemap set as `FULL_LISTING`, which skips the "did the run learn anything" check. A site whose
  robots.txt now disallows every page, whose pages all redirect off the host, or that answers every
  page with a challenge page yielded no document and counted everything as missed. It now reports
  `FULL_TRAVERSAL`, as `web` does (`SitemapSourceConnector`).
- **A throttled download stops the run.** A `THROTTLED` from `fetch` was recorded per document, and
  discovery moved on to the next download. Microsoft's scan guidance says to pause every request
  after a 429. The run now stops exactly as for a throttled listing: nothing more is fetched, no
  further partition is asked, the cursor holds, nothing is concluded deleted
  (`IngestionPipeline.Collector.throttledFetch`).
- **A ledger failure no longer re-embeds a paid document.** `charge()` read the month's spend from the
  store on the first charge of every run, even without a ceiling, and called the tenant ledger without
  a guard. Either could throw after the provider was paid, so the document failed and was embedded,
  and paid for, again next run. The spend is now read only for a ceiling check, before anything is
  paid, and both ledger writes are guarded. A source-spend write that fails is logged and carried to
  the run's next charge; only a charge still unwritten when the run ends is lost to later runs.
- **The tenant budget applies to unpriced models too.** An embedding model with no price skipped
  the tenant gate entirely. It is now asked with a zero estimate, so a tenant already past its
  monthly budget (LLM spend counts too) ingests nothing more, as the docs already said.
- **A partition that drops out of the list is not deleted on the first miss.** Document rows do not
  record their partition, so a drive a transient fault left out of `listPartitions` had all its
  documents counted as missed. The run that first misses a partition now concludes nothing; one
  still missing in the next run is reconciled.
- **MongoDB reaper:** the source row's fence is released before the document fences, so a reaped
  worker cannot move a cursor in the moment its document writes already match nothing. PostgreSQL
  already fenced `saveCursor` on the run row.
- Sitemap pages carry `provider: sitemap`, not `web`. Docs: the stored id of a sitemap page is the
  URL after redirects; `cursor.held` counts partitions; the unpriced tenant gate; the throttled stop;
  Graph's 410 is `410 Gone`.

**Refuted or left, with the reason**

- *A backfill unfinished after `fullResyncEveryDays` restarts and may never reconcile absence.* It
  restarts, but what it already recorded comes back unchanged, and a connector with version tokens
  skips the download, so the restarted listing passes it quickly and the first resync after the
  backfill fits one run. A listing that cannot finish within one run still reconciles deletions only
  through the feed's own `DELETE` items; this is documented in `rag.md`.
- *A quota store that cannot be read is reported as `tenantMonthly`.* That is the tenant service's
  fail-closed policy. The run history shows the scope only, not the reason the service gave, so a
  spent budget and an unreadable quota store look the same there.
- *Review round: three more fixes.* The monthly spend balance is cached only after its read succeeds, so a failed read can no longer let the next document check the ceiling against zero. A citation refresh or a blank-page withdrawal that fails now holds the cursor, as an unrecorded document does. Switching a source between web and sitemap keeps what it ingested (the two share a lifecycle).
