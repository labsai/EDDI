## feat(ingestion): Google Drive Shared Drive source, Phase G1 (2026-11-18)

**Repo:** EDDI (`feat/google-drive-ingestion`)

### What changed and why

A knowledge base can now keep itself in sync with a Google **Shared Drive**, or folders of one —
Phase G1 of [`rag-ingestion-source-types-plan.md`](../../planning/rag-ingestion-source-types-plan.md)
§6. The `OAUTH2_JWT_BEARER` auth type it needs already existed; this is the source.

- **Config.** `IngestionSource.TYPE_GOOGLE_DRIVE` (`"googleDrive"`) with a `googleDrive` block:
  `connection`, `sharedDriveId`, `folderIds`, `includeSubfolders`, `mimeTypes` (format names:
  `google-docs`, `google-sheets`, `google-slides`, `pdf`, `docx`, `xlsx`, `pptx`, `text`, `markdown`,
  `csv`, `html`), `excludeNamePatterns`, `maxFiles`, `maxFileBytes`. `captureAcl: true` is **refused**
  at save, since `DOCUMENT_ACL` does not exist. Ids are held to `[A-Za-z0-9_-]` because they are
  spliced into Drive's query; the connection name to the connections framework's rule.
- **Credentials (§3.4 SERVICE plumbing).** `SourceContext` gains `credentials()`, a `SourceCredentials`
  the pipeline field-injects (`ServiceConnectionCredentials` over `ConnectionResolver`; a pipeline
  built by hand gets `SourceCredentials.NONE`, which refuses). It reads the binding first and refuses
  `PER_USER` and `CALLER_SUPPLIED` by name before anything is resolved, then resolves with no
  principal, per request, for that request's URL — so `baseUrlAllowlist` holds on every call.
- **Connector** (`modules/ingestion/drive`). `GoogleDriveSourceConnector` behind a `DriveTransport`
  seam (`OutboundDriveTransport` over `OutboundHttp`, `DEFAULT` profile); `DriveApi` makes the calls,
  retries throttles with capped backoff charged to the run's deadline, and classifies errors by
  Drive's `reason` — `403 rateLimitExceeded` is a throttle, `403 insufficientPermissions` is access.
  Listing is breadth-first, Shared-Drive-scoped (`corpora=drive`), follows folder shortcuts with a
  cycle guard and skips file shortcuts. A root that lists nothing has its access re-checked
  (`drives.get` / `files.get`) before the listing counts as coverage. Docs export as Markdown (HTML
  fallback, inlined base64 images stripped), Sheets as XLSX (CSV carries only the first sheet),
  Slides as text; stored files are typed from their bytes. Citation: `webViewLink`.
- **Framework.** `DiscoveryContext.reportSkipped` counts a deliberately skipped document as skipped,
  not failed. `DiscoveryResult.summary` is returned as a preview's `message`, and logged for a run.
  A source whose `type` changes (not only upload ↔ web) now counts as removed, so what it ingested is
  discarded (`IngestionSource.sameTypeAs`). The documents listing gives a non-web document no URL.
- **Manager.** A third source type, **Google Drive**, with its fields, the audience warning, and the
  preview summary; strings in all 11 locales; MSW mocks for a Drive-fed knowledge base and a
  `google-drive-sa` connection. The Platform Operator learns the type and its failure checklist
  (revision 84).
- **Docs.** [`docs/rag.md`](../rag.md#google-shared-drive-type-googledrive): the source, the
  service-account setup, how a run reads the drive, failure modes.

### Design decisions

- **No change feed yet.** The pipeline does not persist cursors (`Discovery.cursor()` is always empty
  and `nextCursor` is dropped), so the connector is listing-only (style C) and reports
  `FULL_LISTING`. Version tokens make an unchanged drive cost only its listing. `changes.list` is the
  next step once cursors are stored.
- **Native version as a validator, not the change key.** Drive's `version` moves on renames and
  sharing changes, so it is stored as the document's validator (`etag`) and an equal one reports
  `UNCHANGED` without exporting; a different one exports, and the export's hash decides.
- **Preview downloads nothing.** A Drive preview is a listing pass: counts, bytes and MIME types
  in its `message`. A cheap dry run, rather than a new endpoint.
- **Export overflow is a skip.** An export over Google's limit or a download over `maxFileBytes` is
  returned as empty text, which the pipeline counts as skipped.
- `SourceFilters` / `SourcePartitions` (the shared config models) are not adopted: the source follows
  the plan's §6 config shape. Unifying them is a later decision.

### Code-quality follow-up

- `SegmentMetadataUpdates.updateMetadata` now declares the `UnsupportedFeatureException` its
  Javadoc documents (the ingestion pipeline catches it), so the `@throws` tag is no longer flagged.
- The embedding-model and store-factory stubs in `GoogleDriveIngestionPipelineTest`,
  `IngestionCitationRefreshTest` and `RagSourceTypeChangeCleanupTest` name their unused lambda
  parameters `_`.
- `OutboundDriveTransport` reads the body as a capped stream, so an answer over `maxFileBytes`
  keeps its status. Only a 2xx answer becomes a size skip; an oversized error answer is classified
  and retried like any other, where it used to come back as a size skip with status 200 (the file
  was then skipped, not marked seen, and could be tombstoned). Pinned by `OutboundDriveTransportTest`.
- `OutboundDriveTransport.declaredLength` parses `Content-Length` directly inside its
  `try` instead of through a `Long::parseLong` method reference, so the `NumberFormatException`
  catch it already had is visible to the code-quality scan. Behaviour is unchanged: an unparsable
  or overflowing value counts as absent and the body is still read under the stream cap. Pinned by
  two new `OutboundDriveTransportTest` cases.

### Review follow-up (2026-12-04)

- **Naming a connection needs USE on it.** A Drive source copies whatever its connection's account
  can read, so EDIT on the knowledge base no longer suffices: `SourceConnectionAccess` looks the
  connection up by name and calls `ResourceAccessGuard.requireUseAccess`, the check a
  connection-backed channel integration makes on its connection. Applied on create and update
  (`RestRagStore`, `400`), on import of a new knowledge base (`RestImportService`, `403`) and on a
  caller's run or preview (`RestRagIngestion`, `403`, for the version asked for). A missing and a
  forbidden connection get one answer. A scheduled run has no caller and runs on its save's authority.
- **A stored file's checksum is computed from what was downloaded**, not copied from the listing, so a
  file edited between listing and download, then edited back, is read again rather than left stale.
- **Preview counts a rename as a re-embedding** where the store cannot update metadata in place, as a
  run would, asking `EmbeddingStoreFactory.updatesMetadataInPlace` instead of taking the write store.
- A failed run-scoped delete during a type-change cleanup is logged as an error, no longer as a
  completed cleanup. It and the citation-refresh race are documented as known limits in `rag.md`.
- Tests: the failed-save cleanup test seeds an earlier run's chunk; the Drive source UI test finds the
  sources section by `data-testid`.
- **CI after merging `main`:** `MD5` is added to the crypto inventory (`docs/cryptography.md`,
  `CryptoInventoryTest.ALLOWED`) for the downloaded-checksum comparison above, since Drive reports
  `md5Checksum` and nothing else for a binary file; it detects change only, never secrecy. The
  sources section's `testId` prop, which `main` had added to `Section` too, is declared once.

### Review follow-up (2026-12-05)

- **USE on the connection is checked on every remaining way in.** An upgrade or sync that creates a
  knowledge base (`UpgradeExecutor`, recorded as that resource failing), a duplicate (`RestRagStore`,
  `400`), and a manual fire of an ingestion schedule (`RestScheduleStore.fireNow`, `403`, against the
  version the fire runs; a knowledge base that cannot be read is refused). A merge that updates an
  existing knowledge base also needs USE on the connections its current version names
  (`RestImportService.requireRestorable`), since a failed import writes that version back and
  `RestRagStore.updateRag` would refuse it, leaving the merged version and its schedules in place.
- **Citation updates are a compare-and-set.** Chunks carry `citationHash` in their metadata and an
  in-place update matches it, so a run superseded between its ownership check and the write changes
  nothing while the chunks carry a different fingerprint from the one it read. Chunks from before the key re-embed on their next
  rename, once. (A newer run that leaves the citation as it was does not move the fingerprint; that
  case, and a later rename back to the title the older run read, are in `rag.md`'s known limits, see the review of 2026-12-06 below.)
- **No validators over a cleared hash.** `recordSeen` with validators writes them only while the row
  has a content hash, in the same write (MongoDB and PostgreSQL), so a stale run cannot restore them
  after `invalidateContent`. Contract test `validatorsStayClearedAfterContentWasInvalidated`.
- **A lost seen-mark stops reconciliation.** When a listed document fails and its `recordUnreachable`
  write fails too, the run reconciles nothing rather than count the document missing.
- **Drive discovery.** Every empty folder below a root is confirmed with `files.get` before it counts
  as coverage, not only shortcut targets. A shortcut target in someone's My Drive (no `driveId` in a
  well-formed answer) is out of scope and no longer makes every run partial. A stored file whose bytes
  are a format `mimeTypes` leaves out is skipped. The run's deadline is set before the access check and
  carried on `SourceContext`, so the access check and every fetch wait on Drive's rate limit only
  within it, and no request starts after it.
- `EmbeddingStoreFactory.updatesMetadataInPlace` answers from the store type, without opening a
  store; a test pins the type list against the store classes. MD5 is allowed in
  `GoogleDriveSourceConnector` only (`CryptoInventoryTest.CONFINED`).
- Code-quality: the impossible `@throws` tags are prose, `SourceConnectionAccess` throws directly,
  and the test stubs no longer have unused lambda parameters.
- **pgvector citation refresh works through the factory's wrapper.** Since #1489 every pgvector
  store the factory returns is a `TableMissingTolerantStore`, which did not implement
  `SegmentMetadataUpdates`, so on pgvector every renamed document was embedded again while previews
  reported an in-place update. The wrapper now passes `updateMetadata` through to the
  `EddiPgVectorEmbeddingStore` it wraps; a store without the capability gets
  `UnsupportedFeatureException` (the caller re-embeds), and a table dropped underneath evicts the
  cached store and fails, so the old citation stays until the next run rather than being re-embedded
  into a table that is gone. `AbsentTableStore` (the read lookup's empty stand-in) is unchanged:
  ingestion takes its store with the write lookup, which never returns it. `PgVectorMetadataUpdateIT`
  now takes the store as ingestion does (`getOrCreateForIngestion`) and asserts the capability on
  what the factory returns, not on the raw store class.
- **Review of 2026-12-06 (after merging `main`, operator revision 91).**
  - A stored file's version token carries the stored formats `mimeTypes` lets in
    (`md5:<hash>#pdf,text`), and the download keeps the tag. A file listed as `text/plain` whose
    bytes are a PDF was indexed while `pdf` was on and, with its checksum unchanged, never downloaded
    again once `pdf` was dropped, so the detected-format check never ran and it stayed indexed. A
    changed filter now reads every stored file once.
  - A `Retry-After` a request could not wait out is held for the rest of the run
    (`DriveApi.Cooldown`, per source and run): the next request waits it out when a retry could (at
    most 30 s, within the deadline) and is otherwise not sent, so discovery stops with partial
    coverage and later files are recorded unreachable instead of each calling Drive again.
  - The deadline is checked again after the credential resolves, so a slow token refresh cannot start
    a request past it.
  - An error answer may bring 64 KB of body whatever `maxFileBytes` is, so a small cap no longer
    hides the `reason` that tells a 403 rate limit (retried) from a refused grant.
  - An empty subfolder is listed again after its access check, and only that listing counts.
  - An in-place citation update clears the document's content version first and restores it only
    after the new citation is recorded, so a failed state write makes the next run embed it again
    instead of leaving the chunks on a title the row no longer vouches for.
  - Re-embedding a knowledge base needs USE on the connections its sources name, as a run does
    (`403`).
  - `rag.md`'s settings step converts the `GET /connectionstore/settings` answer before the `PUT`.
  - The operator prompt points at `rag.md` for the Drive setup checklist instead of repeating it,
    which keeps the merged `read_write` prompt within its 125,000-character budget.
- **Merge of `main` on 2026-12-06 (#1393, #1498, #1590, #1395, #1607), operator revision 94.**
  `UpgradeExecutor`'s knowledge-base create keeps both checks: `main`'s `maxBytesPerPage` clamp, then
  this PR's USE check on the source connections.
- **Review of 2026-12-06, second round (no operator change).**
  - An in-place citation update now marks the row's **citation** pending (`IngestionPipeline.CITATION_PENDING`)
    instead of clearing its content version. Clearing and restoring the content version could not tell
    its own null from a concurrent `invalidateContent`, so a cleanup during the update was undone by the
    restore. The pending mark matches no chunk and no citation, so it forces one re-embedding when the
    final state write fails, as before. An update that throws is no longer read as "nothing changed": the
    store may have applied it and lost the acknowledgement, so the row stays pending and the next run
    embeds the document again (a failed update used to be retried in place). Tests:
    `invalidationDuringACitationUpdateSurvives`, `citationUpdateWithLostAcknowledgementIsNotTrusted`.
  - Drive discovery: every folder whose first page is empty, roots included, is confirmed, listed
    again, and if still empty confirmed once more. An empty root used to be checked at the end of
    discovery without a second listing, so access lost during its listing and back by the check emptied
    it. A folder listed directly in the drive that answers `files.get` from another Shared Drive makes
    the run partial (a shortcut into another drive is still out of scope).
  - A listing page whose `files` is present but not an array is rejected (an object iterated as
    nothing and could become full coverage). A missing `files` is still read as empty.
  - A listed file whose download or export answers `404` is reported as a failure to look (`AUTH`), not
    `NOT_FOUND`: Drive answers 404 for a file the account can no longer read, which used to lose its
    chunks in that run. A deleted file goes once a later complete listing omits it.
  - A stored file's version token carries the format it is listed as (`md5:<hash>#text;csv,pdf,text`),
    so `prices.txt` renamed `prices.csv` with the same bytes is downloaded and read as CSV.
  - `Retry-After` as an HTTP date is read against the run's clock and gets the same wait limit and
    cooldown as seconds.
  - `rag.md`: the setup commands send an administrator bearer token, the settings step stops before the
    `PUT` when the read fails or does not answer settings, source removal is described as an attempt
    whose failure is logged, an editor who lost USE can still remove the only source naming the
    connection, the in-place rename is qualified by store support, a file-fetch `403`/`404` row joins the
    failure table, and two known limits (the superseded-run citation case, access that flickers between
    requests) are listed.
- **Review of 2026-12-06, third round (no operator change).**
  - Drive listing entries are validated before they count: an entry that is not an object, lacks a
    valid `id` or a `mimeType`, or is a shortcut to a folder without a valid target is rejected, and so
    is a `nextPageToken` that is not non-empty text. Each used to be dropped (or, for the token, read
    as the last page) on a non-empty page that skipped the empty-listing check, so the run could report
    full coverage and reconcile the missing files away. Test: `malformedEntryIsNotCoverage`.
  - A folder first reached through a shortcut and also listed directly in the drive — on the same page
    or later — no longer passes as an out-of-scope shortcut target when it answers from another drive:
    discovery records each dismissal and makes the run partial if the drive lists that folder
    directly. Tests: `shortcutBeforeTheFolderOnTheSamePage`, `shortcutBeforeTheFolderInALaterFolder`.
  - A document whose citation is pending is no longer offered to connectors as a known version, so a
    crawled page back at its stored validators is fetched (no `304`) and re-embedded, and a Google Doc
    is exported. A preview counts a pending citation as a re-embedding, as the run does. Tests:
    `pendingCitationIsNotRevalidated`, `previewCountsAPendingCitationAsReembedding`.
  - `cancelledDuringAccessCheck` and `deadlineDuringAccessCheck` now fire on the second `drives.get`,
    so they exercise the checks after the final confirmation rather than the one between the two.
  - `rag.md`: the settings step warns that its `GET`-then-`PUT` has no conditional write, and the
    Drive section states that `folderIds` selects what is listed and is not an access boundary.
  - Follow-ups CodeRabbit left on threads of the second round: the settings step saves the `GET` to a
    file so `curl`'s own exit status stops it, and `jq -e` also refuses a non-default setting without a
    `value` and an allowlist that is not a list; the citation compare-and-set is described as blocking
    a superseded run only while the chunks carry another fingerprint (changelog, `rag.md`,
    `IngestionPipeline` comments); "a version change alone does not re-embed a document"; and the
    `403`/`401` failure row is scoped to listings and access checks.
- **Review of 2026-12-07: a scope changed while a run is in flight (no operator change).** A Drive
  source that keeps its id, type and vector location but is narrowed or redirected during a run
  (`connection`, `sharedDriveId`, `folderIds`, `includeSubfolders`, `mimeTypes`,
  `excludeNamePatterns`) went unnoticed by the post-run cleanup, so the old run's publishes —
  including files the new scope never lists — stayed retrievable. `IngestionSource.sameScopeAs`
  (with `GoogleDriveSource.listsSameFilesAs`: order, duplicates and "empty formats = all formats"
  do not count, nor do `maxFiles`/`maxFileBytes`) now tells the configurations apart, and
  `RagSourceIngestionService.cleanUpAfterRun` removes the chunks tagged with the run's id and
  forgets every document's content hash, so the next run embeds what the new scope lists. The save
  does not cancel the run: a run and a maintenance claim (re-embed, purge) hold the same slot and
  cannot be told apart, so cancelling would let a run start under a re-embed. The window until the
  run ends, and old-scope files from earlier runs (removed after `tombstoneAfterMissedRuns` complete
  runs; a purge does not speed this up) are documented as a known limit in
  [`rag.md`](../rag.md#google-shared-drive-type-googledrive). Test: `RagSourceScopeChangeCleanupTest`.
- **Review of 2026-12-07 on d8f8cc5 (no operator change).**
  - `RagSourceIngestionService`: a withdrawn run's cleanup forgets the documents' content hashes
    **before** it deletes the run's chunks (both in the scope-change path and in the "another run owns
    the source" branch of a removed source's cleanup). If forgetting fails, the chunks are kept:
    deleting them under rows that still call their documents unchanged would leave files the new scope
    lists out of the store for good. Test: `RagSourceScopeChangeCleanupTest.failedInvalidationKeepsTheRunsChunks`.
  - `processScheduledFire` reads the knowledge base's newest version before it runs a schedule that
    names an older one, and skips the fire when that version disabled the source, cleared its `cron`
    or removed it. A save commits the version before it syncs the schedule, so a failed sync used to
    leave a schedule reading with the connection's account behind a configuration that showed the
    source stopped. The newest version can only stop a fire; an unreadable one lets it run as before.
    Tests: three in `RagSourceIngestionServiceTest.ScheduledFire`.
  - `IngestionPipeline.unchangedVersion` no longer accepts a row whose citation is pending, so a
    listing that carries no citation cannot skip the re-embedding the pending mark asks for. Test:
    `IngestionCitationRefreshTest.pendingCitationWithoutACitationIsNotUnchanged`.
  - `rag.md`: the scope-change cleanup removes only the in-flight run's chunks and can fail;
    `timeBudgetMinutes` is not a hard stop for a request already under way; a purge removes no vectors
    (the sweep needs `tombstoneAfterMissedRuns` complete runs after it); in-place citation updates by a
    withdrawn run are not undone; the stale-schedule guard is a known-limits entry.

  - A scheduled fire is also skipped when the newest version changed what a Drive source lists
    (`sameScopeAs`); a stale schedule listing the old folder in full could otherwise tombstone what
    the new scope's runs indexed. A cron-only change still runs. Test:
    `RagSourceIngestionServiceTest.ScheduledFire.aStaleDriveScopeStopsTheFire`.
  - Whole-source cleanup after a removed or retyped source needs proof, not a wall clock: the run's
    claim row must still be listed (a save that purged it may have let a replacement in) and no other
    run may have started within ten minutes of it (nodes' clocks differ). Otherwise only the ending
    run's chunks are removed. A failed delete now logs that the chunks may stay retrievable and that no
    cleanup is scheduled, instead of promising a sweep.
  - `UpgradeExecutor.requireMayCreate` also checks a knowledge base's connections, so the new-workflow
    preflight refuses before an earlier extension is written. Test:
    `UpgradeExecutorReviewFixesTest.refusedConnectionOnARagLeavesNoEarlierExtensionBehind`.
  - `rag.md`: a `cannotDownloadFile` / `cannotExportFile` 403 is permanent and is not preserved by the
    unreachable rule.

- **Merge of `main` on 2026-12-10 (#1452, #1521), operator revision 107.** The prompt keeps its one-line Drive pointer into `rag.md`; the lineage file is the union of both sides' lines (the Manager UI Unit shard failed because `throughRevision` lagged the bumped revision).

### Not done

- No save-time check of the connection's binding or allowlist (the run refuses, naming the rule);
  only the caller's USE access to it is checked on save.
- `changes.list` cursors, `captureAcl` / `DOCUMENT_ACL`, per-user Drive (Phase A), slide numbers as
  citation metadata, the `sourceType` meter tag.
- Run once against a real Shared Drive (68 files): 49 failed at the embedding quota, not in the Drive path. The rerun after the quota resets is still open, so a clean end-to-end pass of every file type is not yet recorded.

Review fixes: a re-embed checks the caller's USE right only on the connections of enabled sources (a disabled source is never run, so it no longer blocks it), and the Drive connector strips inline data images in one forward pass per line instead of re-lowercasing the line per image.

Review round of 2026-12-12 (13 CodeRabbit findings, merge of `main`, operator revision 113):

- A scheduled fire is stopped when the newest version has a different `googleDrive.maxFileBytes`; excluded-name patterns are compared case-folded, as the connector matches them.
- The Drive API rejects a drive lookup that does not name the drive, a listing whose `incompleteSearch` is not a boolean, and a shortcut without a target type. A `Retry-After` on a 5xx now holds the run's cooldown too, and an unbounded hint is capped at the run deadline instead of throwing.
- An empty folder listing is confirmed after its last page, not only when the first page is empty; a PDF named as text is filtered as a PDF; embedded-image stripping keeps one forward scan; an error body that cannot be read keeps its status and `Retry-After`.
- Source cleanup forgets content before removing chunks also when no run is listed; a leftover `googleDrive` block on a source of another type no longer needs its connection.
- Review follow-ups: scope comparison uses the effective root folders (an empty folder list equals the drive's own id); a `Retry-After` cooldown is capped at the run's deadline, not a fetch's shorter window; on a store without in-place metadata updates a renamed document is marked citation-pending before it is re-embedded.
- Review follow-ups (round 3): a Drive JSON answer with trailing content, a `files.get` that names another file, or a non-boolean `canListChildren` no longer confirms an empty listing; a repeated page token ends a folder listing as partial; an interrupted retry sleep still records the `Retry-After` cooldown; error bodies are cut at the 64 KiB allowance under any file cap; each preview has its own cooldown identity; a citation state write that fails no longer stops discovery, and a fallback re-embed leaves the citation pending; `draft*` and `draft**` compare equal for scope changes; a reference image no longer swallows a later data link.
- Review follow-ups (round 4): an empty last page after listed files confirms access before the listing may be full; the access check looks at each distinct root once; a `Retry-After` keeps its expiry from the answer; a successful Drive body is read only one byte past the cap; embedded-image stripping leaves code spans and fenced code alone and looks for a closing parenthesis only once an image owns the marker; a citation refresh that did not land counts as a failed document instead of an unchanged one. A rename first seen on the run after the upgrade keeps its old title until the content changes (documented in the RAG guide).
