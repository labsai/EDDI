## feat(ingestion): Google Drive change feed between full listings, phase L (2026-11-23)

**Repo:** EDDI (`feat/ingestion-change-feed`, on `feat/ingestion-work-table`)

### What changed and why

Phase L of `planning/rag-large-scale-multimodal-ingestion-plan.md` (branch
`docs/rag-scale-multimodal-plan`, §5.2): a Drive source no longer lists its whole scope on every run.
It takes `changes.getStartPageToken` before the first listing, and later runs read `changes.list`
from the stored token and queue only what changed.

- **Cursor storage.** The feed's cursor is the connector's per-partition cursor, stored through the
  fenced partition cursor store (`IIngestionStateStore.saveCursor` / `cursors`, the same one every
  connector's `checkpoint` writes), dropped by `purgeSource`. A reaped run cannot move the cursor of the
  run that replaced it. The older single-cursor methods (`changeCursor`, `recordChangeCursor`) remain
  in the stores for a later cleanup but the feed no longer uses them.
- **Durable before the cursor moves.** `DiscoveryContext.keepsCursor()` and `commitCursor(next)`: the
  framework flushes the queued work first, then moves the cursor, and refuses when anything was fenced
  or the run lost its source. A document processed in place rather than queued that did not settle
  stops the cursor too. `cursor()` is empty when every document must be embedded again.
- **Deletions are work-table rows.** `WorkPayloads` encodes a `DELETE` (`"a":"delete"`) under the
  token `IngestionWorkQueue.DELETE_TOKEN`, so it re-arms over pending ingest work (two null tokens of a
  Google-native file would otherwise read as equal) and the reverse; `cancelUnlistedWork` keeps it. The
  drain's `onDeleted` now settles its row: `DONE` after the vectors are gone, a retry when the store
  failed.
- **Folder chains on rows.** `WorkRequest.folderChain`, `DocumentState.folderChain`,
  `recordFolderChain` (written when an unchanged document's chain differs) and
  `documentsUnderFolder(folder, after, limit)` (`LIKE '%/id/%'` with `_` escaped; a quoted regex on
  Mongo). Drive reports a moved or trashed folder, not the files below it, so the feed finds them here.
- **`DriveChangeFeed`.** Each page is decided in full, then handed over, then committed. A file's
  scope is decided by `DriveScope.retrievalScope()` — the same `DriveRetrievalScope.admits` predicate
  retrieval applies — on its recorded chain while it stays in the same folder, its real ancestry once
  it moves. Out of scope, excluded, trashed, removed, in another drive or no longer readable: a
  deletion, only for a document the source holds. A folder that left the scope deletes the documents
  below it; one that entered (or moved within) it has its subtree listed; a rename in place lists
  nothing. A configured folder, or one above it, gone from the drive fails the run. Any lookup failure
  but "gone" does not stall the feed: a passing one (5xx, throttle) stops the page and keeps the cursor
  before it, so it is read again; one that would repeat every run sets that entry aside and owes a full
  listing, the cursor moving on (see No stalls below), and a subtree over `maxFiles` owes one too.
- **Drain.** A queued deletion claimed while the embedding provider's cooldown runs is applied, not
  released.
- **`DriveApi`.** `getStartPageToken` and `listChanges` (`driveId`, `includeItemsFromAllDrives`,
  `supportsAllDrives`, `includeRemoved`, `pageSize=1000`, `parents,trashed,driveId` in the field
  mask), charged 100 units each through `DriveQuota`. A `400`/`404`/`410` on `changes.list` is
  `SourceError.CursorInvalid`.
- **When a full listing comes back** (`FeedCursor`, versioned JSON with token, drive, scope signature,
  `listedAt`, `relistOwed`): no cursor, another drive or scope signature, a refused token, an
  unfinished last listing, a folder-shortcut change, and every `googleDrive.fullRelistEveryDays`
  (default 30). `googleDrive.changeFeed: false` lists on every run. A partial fallback listing deletes
  nothing.
- **Run history.** `IngestionRun.changeFeed` (`STARTED`, `APPLIED`, `APPLIED_THEN_LISTED`, `RESET`,
  `STOPPED`) and `changesSeen` on both stores; the Manager's run details say it in 11 locales. The
  The Platform Operator's prompt is unchanged: it is at its size budget, so the feed is described in docs/rag.md, which the operator reads on demand.
- **Docs:** `docs/rag.md` → "The change feed", the two new fields, the run record and the connector SPI.

### After review

- **A file that comes back keeps its vectors.** `DocumentState` and `FolderMember` say whether the
  row's queued work is a deletion (and `DocumentState.holdsAnything()`). Such a document is never judged
  unchanged, so a restore before the drain queues ingest work over the deletion. A folder restored
  with deletions of its documents still queued is listed again.
- **Shortcut-reached folders are left to the listing.** The listing records the shortcut targets it
  followed in the cursor (at most 100; beyond, every run lists). Any change through one, to one, or to
  a folder above one owes a full listing instead of being decided.
- **No stalls.** Each entry is decided on its own. A failure that would repeat sets that entry aside
  and owes a listing. A subtree that is over `maxFiles`, out of time or partly unreadable also owes a
  listing, and the cursor moves on. A feed stopped by a read error still lists when a listing is due.
  The deadline is checked within a page, and work is handed over in batches of at most 5,000.
- **Scope and filter changes.** On a scope change the old token is read on under the new scope, after
  the change's own deletions are queued (documents under a removed root or a new exclusion; the cursor
  now records root and excluded ids), and then the new scope is listed. A hash of formats, name
  patterns and `maxFileBytes` in the cursor triggers a listing when the filters change.
- **The folder lookup is indexed:** a GIN expression index over the chain on
  PostgreSQL, and a `folderIds` array with a `{sourceId, folderIds}` index on MongoDB, migrated on
  start. A removed entry the source holds as a file skips the lookup.
- **Smaller fixes:**
  - Feed-queued files carry the listing's full path.
  - Subtree walks get their own `maxFiles` budget.
  - A Drive throttle on the feed ends the run `THROTTLED` with Drive's `resumeAfter`.
  - A change without usable parents owes a listing instead of a deletion.
  - No second deletion for a row already gone.
  - A rebuilt store reports `RESET`.

**Rolling upgrade.** Upgrade every node before any SharePoint or Google Drive run executes the new
version's work. SharePoint runs queue deletions too, and a node of the earlier build decodes a
queued deletion (`{"a":"delete"}`) as an upsert and its complete listings withdraw queued deletions.

**Review round: cursors, queue collapse, PostgreSQL DDL.**

- Drive stores a full listing as still owed and marks it done only after its reconciliation ran to
  the end, including every miss reaching `tombstoneAfterMissedRuns`.
- Every per-partition cursor clear a run makes is fenced on that run (`clearCursorOwnedBy`).
- A document named twice in one page is judged by its last request in all stores.
- A document whose superseded chunks could not be removed keeps its work queued.
- The folder-id index is an expression index, so upgrading does not rewrite the document table.

### Tests

`IngestionChangeFeedContract` (cursor CAS and purge, folder chains and paging, literal `_`, deletions
as work) on MongoDB, PostgreSQL and the in-memory double. `GoogleDriveChangeFeedPipelineTest` through
the real pipeline against `FakeDrive`, which gained a change log, `getStartPageToken` and `changes.list`
that refuse a call without the Shared Drive parameters, and expired tokens. `GoogleDriveChangeFeedTest`
for the parameters, the units, unusable cursors and a trashed folder above a root. Mutation-checked:
an excluded-subtree change ingested, a move out of scope not removed, a token error deleting, and the
cursor moved before the work is queued — each fails its test. The listing-only suites
(`GoogleDriveIngestionPipelineTest`, `GoogleDriveScopeChangePipelineTest`) set `changeFeed: false`.

### Not done

The backfill frontier (§5.1) — a full listing that does not fit in one run's time budget still starts
over — the `rag_ingestion_folders` index and `MAX_FOLDERS` 500 (§5.3, §5.7), scope-change `DELETE`
rows instead of the immediate reconciliation S already does, and `maxFiles` on the feed. `documentsUnderFolder` is an indexed lookup (a GIN index on
the folder chain in PostgreSQL, `{sourceId, folderIds}` in MongoDB), run once per folder the feed decides. Unverified against Google: the status of an expired token (400/404/410 are all
treated as one) and the unit cost of `changes.list` (100 assumed). A folder
reached only through a shortcut is judged by the path the listing took while its files stay put; a
file inside it that moves is judged by its real ancestry.

- *Review round 6.* One invariant, stated on `IngestionWorkQueue`: a reachable document never loses its
  vectors through a queued deletion. A shortcut target is recorded even when the walk reached it directly
  first, and the targets the feed's own folder listings meet are stored in the cursor. A folder entry no
  longer deletes a document that an earlier change of the same run moved out from under it. A live item
  processed at once (too large to queue) withdraws the document's queued deletion
  (`cancelQueuedDeletion`, fenced, all three stores). A run that could not take a start token records `NOT_STARTED`.

```decision-log
| 2026-11-23 | A Drive change feed decides scope with the retrieval predicate on the chain each document row records, and a folder entry finds its documents by that chain | Drive does not report the files below a moved folder; one predicate keeps the feed and retrieval from disagreeing | A full listing on every folder entry (as slow as no feed in a busy drive); trusting Drive to report descendants |
```

- *Test pinned:* a deletion listed after a queued change of the same document wins. The work row is replaced by the deletion, so the document is never fetched again and its chunks are gone (IngestionWorkTableTest).

- *Review round.* A poisoned deletion still reads as a queued deletion, so a restored file is queued over it instead of judged unchanged. A change whose parent folder cannot be read keeps a known file and owes a full listing, rather than deleting it. A folder move reads the folder afresh from Drive, not from the run's cache. A start-page-token request that keeps failing now costs only the cursor: the source is still listed in full.
- *Two more.* A file moved into scope is no longer removed when the folder it left is trashed later on the same change page, and a queued deletion reads run ownership again after acquiring the vector store, just before it removes anything.
- *Merged onto the phase F cursors.* The Drive feed now stores its cursor through the per-partition cursor store (`checkpoint`/`commitCursor` write the fenced partition cursor), no longer through its own single change cursor. A change feed's final cursor that owes a listing is stored even when a document of the run was reported failed. A state-store outage while a queued deletion clears the indexed version no longer counts as a failed attempt, and a cooling-down drain checks the run's deadline between deletions.
- *Second merge round.* A poisoned upsert still counts as held work for folder membership, so a folder that leaves the scope replaces it with a deletion. A cursor cleared for its size is not stored again at the end of the run.
- *Feed switched off over a stored cursor.* A connector that never asked for the stored cursor keeps its full-listing coverage, so the run still reconciles deletions.
- *Review round 4.* A deletion still buffered when the same document is discovered live again is no longer read as unchanged, so the live discovery replaces it. A blank-page withdrawal or unreadable-file cleanup that fails is retried by the work table instead of being completed, and a citation update that fails after the feed moved past the document drops the cursors, so the next run lists in full (reason `drain-failure`).
- *Review round 5.* The `drain-failure` reset happens before the work row is completed, so a crash in between cannot lose it, and it is fenced on the run (`clearCursorsOwnedBy`, as in the phase F follow-ups), so a run that lost its source clears nothing and leaves the row queued. A document processed where it was found and deferred by a budget now holds a change feed's cursor. Queued deletions are claimed before anything else (with a partial index for them in both databases), and a run stopped by a cost ceiling, the segment budget or a throttle still applies them.

- *Folder chains kept current.* Two nested folders moved before a run are both kept in the chain of the documents below them (a second folder entry rebases the chain the run already gave the document, not the row's older one), and a file processed at once (too large to queue) records its folder chain, so a folder that later leaves the scope finds it.
