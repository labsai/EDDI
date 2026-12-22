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

## fix(ingestion): current-version media permission, lowered limits and media accounting (2026-12-22)

**Repo:** EDDI (`feat/ingestion-multimodal-m1`)

### What changed

- **Media permission is taken from the current version** of the knowledge base, at upload admission and
  before each image is decoded or sent to a provider, on top of the version the request or schedule
  names. The smaller `maxMediaBytes` applies. An unreadable current version admits and sends nothing.
- **A lowered `maxMediaBytes` withdraws unchanged uploads**, judged by their stored size. The limit is
  not part of the media change key, which would have embedded and captioned every image again.
- **An image is counted as stored once its vectors are**, also when removing the superseded ones fails.
- **`BOTH` debits the calls that ran.** A caption still owed to a throttled or failing companion model
  is not charged.
- **Upgrade advice:** images are enabled only once every node runs the new version.

## 🔒 fix(docs-site): parse5 8.1.1 so the merge queue's Trivy scan passes (2026-12-22)

**Repo:** EDDI (`docs-site/`) — unrelated to image ingestion, carried on this branch.

`docs-site/package-lock.json` moves `parse5` 7.3.0 → 8.1.1 for GHSA-wp8c-jm64-5g84 (CVE-2026-133245), with `hast-util-from-html` 2.1.0 and `entities` 9.0.0. The advisory reached Trivy's database after this branch's own checks had passed, and the scan then failed in the merge queue. The lockfile is the one of #1756.
