## fix(ingestion): stale media schedules, oversize image replacements, a deletion that outlives a failed fetch (2026-12-22)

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
- **A live item too large for the work table** still withdraws the deletion queued before it. When
  its fetch then answers not-found (for Google Drive, also "no longer readable by the service
  account"), the deletion is queued again and applied in the same run. A timeout, a throttle or a
  refused credential says nothing about the file, so its chunks stay.

### Design decisions

- The withdrawal is not moved behind the fetch: a fetch that fails to answer would leave the DELETE
  queued, and the drain would remove a file discovery had just reported as present.
