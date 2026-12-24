## docs(ingestion): correct how image calls are charged and when an oversized Drive image goes (2026-12-23)

**Repo:** EDDI (`docs/ingestion-image-budget-followup`), follow-up to labsai/EDDI#1772

### What changed

- `docs/rag.md`: only media calls the provider answered are charged. A Google Drive image that grew
  over `maxMediaBytes` is recognised at the listing, not when it is downloaded.
- Comments in `RagSourceIngestionService` say that a stale schedule runs under the newest version's
  ceilings, and that it is skipped when it reads media differently.
- Two tests in `MultimodalIngestionPipelineTest`: an answered image call is charged once to the run,
  the day and the month while one that broke off is free, and an image still leaves search under a
  spent day after an earlier queued removal was dropped.

### Design decisions

- No behaviour changes. labsai/EDDI#1772 was already in the merge queue, which locks its branch.
