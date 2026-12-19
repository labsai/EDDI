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
