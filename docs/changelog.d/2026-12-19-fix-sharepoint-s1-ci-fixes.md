## SharePoint source: CI fixes on the PR, and Phase F's fourth review round merged (2026-12-19)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1` (PR labsai/EDDI#1716)

The first full CI run of the PR failed in two places, and one code-quality finding was made explicit
(commit `d3d5abcca6`). Phase F's latest fix commit was then merged in.

**What changed**

- `ReservedPrincipalsTest`: the SharePoint connector's string prefixes `qxh:` and `etag:` (file
  version tokens) and `drive:` (the Microsoft Graph concurrency key of one drive) are classified in
  `NOT_PRINCIPALS`. None of them is ever a principal, so they do not belong in
  `ReservedPrincipals.PREFIXES`.
- `ui/manager/src/test/mocks/openapi-operations.json`: refreshed to what the `OpenAPI Snapshot` job
  generates — Phase F's `POST /ragstore/rags/{id}/sources/{sourceId}/reset-cursor` and the
  `eddiVersion` of the build.
- `IngestionSource.sameScopeAs` checks `other == null` before anything else. `sameTypeAs(null)`
  already returned `false`, so the behaviour is unchanged; the guard makes it visible to the
  code-quality analysis, which flagged the four dereferences of `other` below it.
- Merged `feat/rag-phase-f-cursors` at `45b3b0b756`. Its only conflict was `IngestionSource`: both
  sides had added the helper that treats `web` and `sitemap` as one kind. Phase F's `lifecycleFamily`
  is kept and this branch's identical `family` is dropped.

**Design decisions**

- The prefixes are documented as non-principals rather than renamed: the test exists to make every
  principal-shaped prefix a conscious choice, and these are validators and a lock key.

## SharePoint source: first CodeRabbit round (2026-12-19)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1` (PR labsai/EDDI#1716)

**What changed**

- `GraphClient.downloadContent` holds the concurrency-key permit for the whole download, including
  the redirected transfer to the pre-authenticated URL. It used to release the permit after the first
  request, so with one permit configured a second download for the same drive could start while the
  first one's bytes were still arriving. Permit acquisition is now one helper (`acquirePermit`), and
  the single `send` no longer carries an always-false redirect parameter.
- `Microsoft365FilesSourceConnector` reports each file's citation (name and `webUrl`) at discovery
  and declares `reportsCitationAtDiscovery()`. A file renamed without a content change keeps its
  quickXorHash or cTag and is not downloaded, so before this its chunks kept the old title and link.
- Manager: a failed cursor reset is shown inside the confirmation dialog, which stays open; the
  status line behind it only appears once the dialog is closed, and opening the dialog again clears
  the old result. The reset messages no longer promise
  that the next run removes deleted files. They say a deleted file goes only after a complete
  single-pass listing and the configured number of misses. All 11 locales are updated.
- `docs/configuration-reference.md`: the `User-Agent` example escapes its pipes, so the table row
  keeps its three cells.
- Tests: `GraphClientTest` keeps the first request blocked while it checks that another key goes
  through, and has a new test for the permit across the redirect.
  `Microsoft365FilesIngestionPipelineTest` has a rename test. The SharePoint and Drive page tests
  use the dialog's test ids instead of English button names.
- Operator: the prompt names `microsoft365Files` on a line of its own, so Phase F's lineage line
  stays verbatim and `check-operator-revision.mjs` passes. The revision note
  `2026-12-19-feat-sharepoint-s1` and its regenerated prompt-lineage fragment replace the shared
  revision number this branch used to bump, following main's #1701.
- Merged the outside push `6c66b5e65b` (main and Phase F merged, the stale-schedule check that
  compares the concrete type after a web-to-sitemap switch). Phase F's `lifecycleFamily` is kept
  over that push's duplicate `family` helper. Then merged the outside push `b4d85a146d` (a resync
  of an ingested library is listed whole; a failed spend write is carried to the next charge).

**Left open for a decision** (checked against the code, not fixed here): a purge or a cursor reset
on a `startFromLatest` source is treated as a fresh source and skips the existing library; a resync
of an ingested library that the run deadline cuts short still reconciles no deletions (`b4d85a146d`
lifted the `maxFiles` cut for that case); and a throttled site or library lookup fails the run
instead of stopping it as `THROTTLED`. Plausible from the code but not reproduced:
queued work rows from before a library change can still be fetched from the old drive, because the
save does not retire them and `fetch` reads the drive recorded on each row.
