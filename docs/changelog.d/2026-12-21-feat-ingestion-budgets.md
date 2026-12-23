## feat(ingestion): run and day dollar ceilings, a Drive unit ceiling, and vector-store sizing refusals, phase B (2026-12-21)

**Repo:** EDDI (`feat/ingestion-budgets`)

### What changed and why

Phase B of `planning/rag-large-scale-multimodal-ingestion-plan.md` (§5.4–5.6), rebuilt on Phase F's cost
ceilings (#1715): a source could already be capped per month and by the tenant's budget, and this adds the
windows that were still missing, as part of the same mechanism rather than beside it.

- **Three more ceilings, all off until set.** `settings.maxCostPerRunUsd` and `settings.maxCostPerDayUsd`
  cap the dollars of embedding per run chain (a run and the continuations that drain what it queued) and
  per source per UTC calendar day; `googleDrive.maxQuotaUnitsPerDay` caps the Drive quota units a source
  spends per UTC day (a listing 100, a download 200). Validated on save: a dollar ceiling between one
  micro-dollar and $1,000,000, a unit ceiling between one download and Drive's whole day, and at least
  what one full listing needs.
- **One price, one stop reason, one spend.** All the dollar ceilings read the price Phase F already
  resolves (`costPerMillionTokens`, else the model price catalog) — now one static rule,
  `IngestionBudgets.pricePerMillionTokens`, which also names the provider's default model when none is
  configured. They all stop a run with `BUDGET_EXHAUSTED`; there is no second stop reason. What a document
  cost is worked out once, when the provider has answered, and is what the month's counter, the tenant's
  budget, the day's and the run's counters and the new `SpendEvent.Kind.INGESTION` record. A run or day
  ceiling that nothing prices is refused on save, on import and at run start.
- **Cluster-safe ledger for the new windows.** `IIngestionBudgetStore` (`rag_ingestion_budgets` on
  PostgreSQL and MongoDB) keeps one counter per source and day, and one per run chain, in micro-dollars or
  units. A document's estimate is reserved with one conditional statement that only succeeds while the
  total stays within the ceiling, so two nodes cannot both take the last of a window; it is settled at the
  real cost once the provider answers, or handed back when no call was paid for.
- **A budget stop is never a failure.** The run ends `COMPLETED` with `BUDGET_EXHAUSTED`, nothing failed
  and nothing removed for the stop itself, `documentsThrottled` counting what waits. The day's dollars and Drive's units carry a
  `resumeAfter` (midnight UTC): every queued document still due moves to it in the work table, the
  continuation wakes the source then. No scheduled run is held: only a listing finds what was deleted
  or had its access revoked, and applying that costs nothing, so a source with a `cron` keeps listing
  while its window is spent; a queued deletion the run had no time for wakes the drain early. The
  per-run, monthly and tenant ceilings name no time. A document that alone costs more than a whole
  ceiling is counted failed with its price, so it cannot stop every run at itself. Drive's units are
  charged in `DriveApi.pace` through `DriveQuota.chargeDaily`; a refusal is the new
  `SourceError.BudgetSpent`, reported as a budget stop even when the change feed reports it as a throttle.
- **A web crawl goes on past a dollar ceiling.** A crawled page arrives with its content, so the crawl
  embeds as it lists, and stopping it would leave deleted pages searchable for as long as the ceiling
  stays spent. After the stop it keeps fetching within its limits, pays for nothing, records changed and
  new pages as waiting without advancing their version, and reconciles deletions if it completes.
  Sitemap sources share the path. The orphan sweep waits while pages are deferred.
- **Sizing refused, not warned.** `KnowledgeBaseSizing`: a source that may ingest more than 20,000
  documents per run is refused on the `in-memory` store, on a pgvector table wider than 2,000 dimensions
  with HNSW on, and when the model's known output size differs from the pgvector `dimension`. Judged
  across the whole knowledge base, on the REST save and again at run start against what is already stored
  or queued.
- **Manager.** The run history shows `BUDGET_EXHAUSTED` as paused, until the window's end when it has one,
  and counts "Waiting (budget)"; a budget-stopped run is not taken as the previous full run. 11 locales.
  The Platform Operator prompt's `BUDGET_EXHAUSTED` line now speaks of cost and Drive-unit ceilings,
  reworded to stay within its size budget.
- **Docs.** `docs/rag.md` (Budgets; Sizing for large sources), `docs/configuration-reference.md`,
  `docs/model-pricing.md`.

### Fixed in review

- Queued deletions were not claimed when the run's or the day's dollars were already spent.
- A run chain's counter expired 30 days after its first reservation; every reservation now extends it,
  and the run that started a chain is found however many continuations followed. A failing ledger or
  run history ends the run instead of counting against a document or opening a fresh ceiling.
- A Drive request that is never sent takes no daily units.
- The tenant id the spend sinks see is the one the tenant counter was charged under, and a charge the
  counter could not take reaches no sink.
- Sizing counts every source type at its effective limit, `dimensions` only for the providers that
  apply it, and no index for the pgvector `v1` layout; a lenient write (import rollback) is not refused.
- A document priced above a whole ceiling is taken again once a ceiling covers it: its queued row
  keeps the price (no new column), and the next listing run forgets its version token and drops the
  change cursors.
- A scheduled fire of a stale schedule runs under the newest version's run, day and unit ceilings.
- `folders: [null]` with a unit ceiling is a 400, not a 500.
- A retired page a crawl meets again after a dollar stop stays retired until it is embedded. Seeing it
  used to lift the tombstone, so a page holding nothing read as a known one.
- A failing Drive unit ledger, or a run history that cannot be read for the run chain, ends the run
  and counts no attempt against a document.
- The bulk deferral after a budget stop is fenced on the run, on all stores: a superseded run moves
  nothing.
- A run chain's counter is kept 45 days after its last reservation, so a chain a monthly ceiling
  stopped still has it when the month turns.
- The budget table's migration asks about the table the `ALTER` would change (`to_regclass`), and its
  creation runs through `PostgresSchema.runOnce`.
- Sizing counts a crawl with no `maxPages` as 200, judges `azure-openai` by explicit `dimensions` only,
  and counts held documents in the store, so retired rows no longer hide an oversized knowledge base.
- The lower bound for `maxQuotaUnitsPerDay` counts folders named by path.
- A stale schedule takes the higher of the two versions' prices and the lower `maxFiles`.
- The orphan sweep's marker row is not counted as a held document.
- A listing run makes documents a daily stop moved to midnight due again, so a raised or removed
  daily ceiling takes them at once.
- After a run-ceiling stop, a continuation stays armed while a queued document waits for a retry, so a
  deletion in its backoff is applied; it shares the chain's ceiling.
- A schedule of an older version is skipped while the newest version cannot be read.
- The PostgreSQL ledger works for a role without DDL rights on a provisioned table, and refuses a
  zoneless `expires_at` it could not migrate.
- An omitted embedding model is compared as the provider's default.
- A run a ceiling stopped reports a budget's window end or no `resumeAfter`, not a throttle's time.
  The run history and the operator no longer say that all remaining work is queued.

### Differences from the first version of this phase

The first version (written before Phase F) carried its own stop reason `BUDGET`, its own tenant check and
charge, a `costPerThousandSegments` fallback, settlement per batch, a conservative token estimate and
media failing closed. These are gone or folded into Phase F's: images are priced per paid call, as
multimodal ingestion (#1717) does, and a document is settled at the provider's reported tokens, as Phase F
does.

### With multimodal ingestion (#1717)

- An image's paid calls (`mediaCostPerItemUsd` each) go through the never-fits check and the run and day
  reservation before the first call is made; only the calls that ran are settled. Drive's daily units cover
  image downloads, and #1717's current-permission check stays in front of any budget.
- A scheduled fire of a stale schedule takes the higher of the two versions' `mediaCostPerItemUsd`.
- When a later call of an image fails, the image is not stored; the media calls that were answered
  before the failure are charged. A caption the model answered with a refusal counts as answered, a caption
  request that failed does not.
- Rows a spent Drive day holds wait until exactly the day's end, so a raised ceiling releases them too, and
  two Azure deployments count as two models when a stale schedule looks for a price.
- Removals need no budget: an image the source no longer reads, or an upload over `maxMediaBytes`, is
  removed while the source is listed instead of waiting in the queue behind a spent ceiling. A Drive file
  that changed to one over the limit still needs its download. `docs/rag.md` says so.

### Not done

`unitPrices` for media, the preview's cost projection and `confirmCost`, `maxBytesPerDay`, `halfvec` and
deferred indexing, and the `embedding_signature` check for external stores. The Manager has no editor for
the new fields yet (they are set in the JSON). A Drive unit's cost is unverified against Google's
documentation. Not tested against a live Drive or Gemini account.

### Rollout note

A stored knowledge base with a crawl of `maxPages` above 20,000 on the default `in-memory` store now
fails its runs with the sizing message, and cannot be saved until its store or limit changes. An
import of such a knowledge base still succeeds; its runs are refused.

```decision-log
| 2026-12-21 | The run and day dollar ceilings and Drive's unit ceiling stop a run with Phase F's `BUDGET_EXHAUSTED` and settle at the cost Phase F's charge computes | One stop reason and one figure of spend across every window; a second ledger beside the month's counter could disagree with it | A separate `BUDGET` stop reason with its own tenant charge and price rule |
| 2026-11-23 | Ingestion budgets reserve in a shared ledger before each call, and a budget stop defers rows to the window's end rather than failing them | Two nodes must not both spend the last of a day; a budget says nothing about a document | A read-then-write check (overspends under a race); counting a stop as a failed attempt (poisons documents for money) |
| 2026-11-23 | Vector-store sizing is refused only for sources above 20,000 documents per run | Small 3,072-dimension pgvector knowledge bases work today, unindexed; refusing them would make them unsaveable | Refusing every unindexable dimension; warning only |
```

### Docs site packages

- `domutils` 4.1.2, `es-toolkit` 1.54.0 and `postcss-selector-parser` 7.2.1 in `docs-site/`, with an override for
  `domutils`: the published advisories fail the Trivy scan on every branch. The same change is in #1762.
