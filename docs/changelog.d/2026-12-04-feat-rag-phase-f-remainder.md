## RAG Phase F, the rest: sitemap source, embedding cost and monthly ceilings, throttled stops, `sourceType` (2026-12-04)

**Repo:** EDDI · **Branch:** `feat/rag-phase-f-cursors`

This completes the Phase F row of `planning/rag-ingestion-source-types-plan.md` §10, on top of the
stored cursors and multi-partition runs from the same branch. §3.6 (1), framing retrieved context as
data, was already built (`markRagProvenance`, default on).

**What changed**

- **`type: "sitemap"`** (§4), served by `SitemapSourceConnector`.
  - It reads exactly the pages the sitemaps list. It runs the web crawler in a new sitemap-only mode
    (`CrawlRequest.sitemapOnly`): the seed only names the site, and no link is followed.
  - Validation is the web source's, through `SitemapSource.toWebSource()`.
  - It reports `FULL_LISTING` only when every sitemap was read completely within the limits and at
    least one page was listed. An empty listing is never believed.
  - `CrawlSummary.sitemapPages` reports how many pages were listed.
  - `<lastmod>` is not used yet: conditional requests and content hashes decide.
- **Embedding cost** (§3.13, reconciled with phase B of the large-scale plan).
  - A run is priced from tokens: the provider's count when it reports one, otherwise characters ÷ 4.
  - The price is the source's new `settings.costPerMillionTokens`, else the model price catalog's
    input price for the knowledge base's embedding model, else the old `costPerThousandSegments`.
  - A preview reports the projected cost.
- **Ceilings.**
  - The new `settings.maxCostPerMonthUsd` and the tenant's budget (`TenantQuotaService`) are checked
    before each document is embedded, and charged after it.
  - A refusal stops the run like the segment budget: stop reason `BUDGET_EXHAUSTED`, coverage
    `PARTIAL`, the document unrecorded, and the cursor held.
  - Spend is kept per source and month in `rag_ingestion_spend`. The increment is atomic on both
    stores, and a purge does not remove it.
- **`THROTTLED`.** A connector that throws `SourceError.Throttled` from discovery now ends the run
  cleanly, where before it failed the run. Coverage is `PARTIAL`, the cursor stays at its
  checkpoint, and no further partition is asked.
- **New stop reasons and meters.**
  - `THROTTLED` and `BUDGET_EXHAUSTED` are added to both stop-reason enums.
  - New meters `eddi.ingestion.throttled` and `eddi.ingestion.budget.exhausted{scope}`, with
    dashboard panels 473 and 474.
- **`sourceType` tag.** Every run meter now carries it. All tags come from one builder, and a
  Prometheus-registry test checks that each meter name keeps one set of tag keys.
- **Manager.**
  - A third source type, Sitemap, with its own fields. The shared scope and politeness fields write to
    whichever block the type uses.
  - A monthly cost ceiling field on every source.
  - Run-history labels for the two new stop reasons.
  - The type switch of an upload source confirms for any target type.
  - 13 strings in all 11 locales.
- **Platform Operator** (revision 83).
  - The prompt names the source types.
  - It says that a `THROTTLED` or `BUDGET_EXHAUSTED` run paused on purpose and is not a failure.
- **Docs:**
  - [`rag.md`](../rag.md#sitemap-only-type-sitemap): the sitemap source and the cost settings;
  - [`model-pricing.md`](../model-pricing.md#what-gets-priced-where): ingestion embeddings are now
    priced;
  - [`metrics.md`](../metrics.md): the new meters and tags.

**From the local review** (each covered by a test and mutation-checked where it is behaviour)

- In sitemap-only mode, a sitemap that answers 404 or comes back empty makes the run `PARTIAL`. For a
  crawl that answer means "no sitemap here", but for this source the sitemaps are the listing: a
  sitemap that moved would otherwise have every page it listed tombstoned.
- A listed page's `rel=canonical` is not followed, so no unlisted page is fetched.
- An embedding is charged the moment the provider answers, so a vector-store failure afterwards no
  longer leaves a paid call uncounted.
- A non-finite or negative catalog price counts as unpriced.
- A `maxCostPerMonthUsd` on a source with no price logs a warning once per run instead of passing
  silently.
- Docs: the ceiling needs a price; it is checked on an estimate, so a document can overshoot it by the
  difference; and the first sitemap should be on the site's own host.
- Manager: switching a website source to Sitemap carries over its sitemaps and scope.

**Decisions**

- **The "a scheduled source needs a finite ceiling" rule of §3.13 is not enforced.**
  - Placed in `validate()`, it would fail every existing scheduled run and import.
  - Placed on the save path, it depends on what an unset price means: "unknown" breaks existing
    configs on their next save, and "zero" makes the rule toothless.
  - Left for a product decision.
- **Monthly ceilings only.** The large-scale plan's per-day and per-slice budgets
  (`maxCostPerDayUsd`), `SpendEvent.Kind.INGESTION` and `confirmCost` remain with its phase B. The
  pricing source and the tenant metering here are the parts both plans share.
- **Spend is keyed by the source's state key and survives a purge.** Purging and re-ingesting is
  exactly the spend the ceiling exists to bound.

**Operator revision 83 is a serial-landing hotspot:** any other operator PR merged first means
re-bumping.
