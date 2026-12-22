## fix(ingestion): stale media schedules, oversize image replacements (2026-12-22)

**Repo:** EDDI (`feat/ingestion-multimodal-m1`)

### What changed

- **A schedule left behind by a failed save** is skipped when the newest version of the knowledge
  base no longer lets the source read all of the media the scheduled version reads, so withdrawing
  media permission cannot be undone by an old schedule.
- **An image replaced by one over `settings.media.maxMediaBytes`** (an upload after the limit was
  lowered) now removes the earlier picture's vectors. A refused or failed removal behaves as for
  media switched off.
- **A companion model named by a variable** (`modelName`, `model` or `deploymentName`) is hashed by
  its value, so changing the variable captions the images again. Credentials stay hashed as written.
