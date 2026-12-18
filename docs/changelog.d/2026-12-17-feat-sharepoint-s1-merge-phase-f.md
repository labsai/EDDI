## SharePoint S1 on Phase F and the work table (2026-12-17)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1` (merge of `feat/rag-phase-f-cursors`, which carries
`origin/main` with the work table of #1674)

**What changed.**

- **SharePoint files go through the work table, as Drive files do.** The delta listing queues each new
  or changed file (`WorkItem.upsert` with S1's `versionOf` token, the drive id as partition, and the
  hints the download needs), and the drain downloads it under a claim. The queue key is the item token
  plus an empty Drive validator plus the segment limit (`WorkPayloads.storedToken`). A checkpoint writes
  the queued files before the delta link is stored, so the cursor never passes a file that is neither
  ingested nor queued. A throttled download now defers that file to the time Graph named and stops the
  drain; the cursor no longer waits for it. A download URL answering `404`/`410` is a transient failure
  whose queued row is retried after a backoff. `maxFiles` counts files handed over to the queue.
  [`rag.md`](../rag.md#sharepoint-document-library-type-microsoft365files) says so.
- **Both connectors in one `IngestionSource`**: the `googleDrive` and `microsoft365Files` blocks,
  constants, validation cases and the supported-types message. S1's `sameTypeAs` with `family()` (web
  and sitemap are one kind) replaces the plain one, next to main's `sameScopeAs` for Drive. A SharePoint
  library change (another `driveId` or `site`) is still handled by the dropped-partition reconciliation,
  not by `sameScopeAs`.
- **`DiscoveryContext`** keeps S1's `hasIngestedDocuments` next to main's `reportSkipped`,
  `resolvedScope` and `recordResolvedScope`. `discardRemovedSources` takes main's side: its `sameTypeAs`
  filter already lives in `sourcesToDiscard`.
- **Secret grants (#1179).** `ConnectionResolver.resolve` now needs a `SecretAccess`. `GraphClient`'s
  per-user branch, which has no caller yet, passes `SecretAccess.withoutAgent("Microsoft Graph per-user
  call")`: only grants open to every agent resolve until a caller that knows its agent exists (phase A).
  The service branch (`resolveService`) is unchanged.
- **Manager.** Five source types (`web`, `upload`, `sitemap`, `googleDrive`, `microsoft365Files`) in the
  type choice and the arrow-key order; a new SharePoint source starts with `driveName: "Documents"`. S1's
  rule stays: a saved source asks before any change of type family, not only when leaving an upload
  source. The reset-cursor action sits next to main's work-table panel and retry action.
- **Operator.** The sources sentence names Google Drive and `microsoft365Files` in main's compact form;
  revision 129. The lineage keeps the union of both sides' hashes (the clone is shallow, so regenerating
  it from history would drop hashes main's list holds).
- **Dashboard.** S1's Graph panels moved from 469/470 (taken on main by the streaming panels) to
  495/496; the k8s split was regenerated and only part 2 changed.
- The S1 review-fixes fragment's hotspot line now says the hotspots are resolved.

**Tests.** `Microsoft365FilesIngestionPipelineTest.throttledDownloadIsQueuedNotHeld`: a throttled
download leaves the cursor at the new delta link, defers the file and leaves the next one queued, never
downloaded. Test call sites follow main's `SecretAccess` and embedding-factory signatures. Main's
Drive test that switches a saved website source to Drive now confirms the change-type dialog first: S1
asks before any family change of a saved source (the backend discards its documents on save), where main
asked only for uploads. The test also asserts nothing switches before the confirmation.

Mutation check on the merged code: 12 of 12 mutants killed (control green), including two new ones:
SharePoint items not queued (`WorkPayloads.encode` returning null) and the per-user Graph call resolving
with agent access instead of `SecretAccess.withoutAgent`.

**Not verified.** Still no live tenant (see the S1 fragments). A SharePoint scope change relying on the
dropped-partition reconciliation is covered by Phase F's tests with a generic connector, not by a
SharePoint test.

**2026-12-18: Phase F merged again** after it took origin/main (4d2afaacd4) and the drain fixes
(`2026-12-18-fix-rag-phase-f-drain-stops.md`). Only generated files conflicted, plus the operator sentence
naming the sources. Operator revision is 132 (Phase F 131, main 130). The SharePoint clause is shortened
to keep the read_write prompt within its 125,000-character cost budget. Graph panels stay at 495/496,
and the k8s parts were regenerated (parts 2 and 3 differ from main).
Phase F's second-round fixes were merged in afterwards. To stay within budget again the SharePoint
clause now reads "`microsoft365Files`: SharePoint, delta-synced"; docs/rag.md has the detail. The
revision stays 132 with a new fingerprint.
