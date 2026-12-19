## SharePoint document libraries as a knowledge source (phase S1) (2026-12-04)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1` (on `feat/rag-phase-f-cursors` and the Graph client
cherry-picked from `feat/graph-mail-transport`)

A new ingestion source type, `microsoft365Files`, reads one SharePoint document library through the
shared Microsoft Graph client with an app-only `SERVICE` connection. It is the first source that keeps
a change cursor (RAG Phase F).

**What changed**

- `IngestionSource.Microsoft365FilesSource`: `connection`, `site` + `driveName` (default `Documents`)
  or `driveId`, `startFromLatest`, `maxFiles` (2,000 per run), `maxFileBytes` (25 MB, at most 50 MB).
  `captureAcl: true` is refused rather than ignored. `site` and `driveId` are pattern-checked, because
  both are spliced into Graph paths.
- `Microsoft365FilesSourceConnector` (style B, Graph `delta`):
  - The first run pages `/drives/{id}/root/delta` and checkpoints each `@odata.nextLink`. The final
    `@odata.deltaLink` is the cursor, so a large library is read over several runs.
  - `410` / `resyncRequired` is `CURSOR_INVALID`, so the framework lists the library again.
  - Files are keyed by item id and versioned by `cTag`, which changes with the content only. A
    `deleted` item the knowledge base holds is a `DELETE`.
  - Folders, unreadable formats and oversize files are skipped.
  - A Graph 403 names both Selected grants.
  - Ids Graph returns are checked before they are spliced into a path.
- `GraphClient.downloadContent` follows the `/content` 302 to the pre-authenticated download URL once:
  no `Authorization`, no header of the call but `Accept`, https only and without user info, under the
  same SSRF policy and body cap. Every other Graph call still refuses redirects.
- A change of a source's type (web ↔ SharePoint) now counts as a different source, so its old content
  is discarded (`IngestionSource.sameTypeAs`, identical to the method #1495 adds). The preview copies
  the new block and `fullResyncEveryDays`.
- Docs: [`rag.md`](../rag.md#sharepoint-document-library-type-microsoft365files) covers the
  configuration, the least-privilege grants (`Sites.Selected` per site,
  `Lists.SelectedOperations.Selected` per library), how it reads, what is not built, and what is not
  verified on a live tenant.

**From the local review** (each covered by a test and mutation-checked)

- `maxFiles` counts downloads, not files seen. Before, a limit smaller than a delta page replayed the
  same page on every run.
- `startFromLatest` applies only to a source that has never ingested anything
  (`DiscoveryContext.hasIngestedDocuments`). After a reset, an expired link or a resync, the
  library is listed in full; starting from now there would silently skip changes.
- The deadline is checked per item.
- A held file renamed to an unreadable format, or grown past `maxFileBytes`, is deleted.
- The library list is followed across pages. Ids made only of dots are refused.
- Non-ASCII site paths are accepted.
- The download hop gets 30 s plus 1 s per 256 KB of the cap. A `410` from it is `NOT_FOUND`, not an
  invalid cursor.

**Manager**

- A SharePoint source type with fields for connection, site, library, drive id, start-from-now, max
  files and max file size. Site and drive id are exclusive: typing a drive id clears the site.
- The crawl fields are hidden for this type.
- **List in full next run** (`POST …/reset-cursor`) asks first, and reports a 409 while a run is in
  flight.
- 19 strings in all 11 locales.
- Platform Operator revision 84: the prompt names `microsoft365Files`. This is a serial-landing
  hotspot after Phase F's revision 83.

**Decisions**

- The whole library, no folder scope. On SharePoint, `delta` runs on a library's root only and reports
  no item paths, so scoping needs a folder index. One knowledge base per library also matches the
  narrowest grant.
- `captureAcl` waits for `DOCUMENT_ACL`. The least-privilege conflict is documented: sharing changes
  in delta need `Sites.FullControl.All`. Re-reading `/permissions` on changed items works under the
  Selected scopes but misses changes to permissions alone.
- The Manager form follows the four-type shape the Phase F commit set up (`SOURCE_TYPES`, a block per
  type), as #1495 does for Drive, so the merge with it is mechanical.

**Not verified (needs a live tenant)**

- Delta and `/content` under `Sites.Selected` and `Lists.SelectedOperations.Selected`.
- The CDN host of the download redirect passing the outbound policy.
- Site and drive ids sent unencoded in paths.
- Real page sizes.

- *Review round.* A stale scheduled web source no longer runs after the source was switched to sitemap (the concrete type counts for the stale-schedule check, while content retention still treats the two as one family). The shared findings of the phase F branch flow in through the merge.
- *Deleted files after a reset.* A SharePoint listing from nothing over a library that already holds documents is no longer cut short by maxFiles: it lists the whole library in one run (the deadline and a cancel still stop it), so the run reconciles the deletions Graph does not report for a fresh enumeration. A spend write the ledger refused is carried to the next charge instead of being lost.
