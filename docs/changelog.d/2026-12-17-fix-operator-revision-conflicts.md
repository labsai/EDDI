## Operator revision notes — operator PRs stop conflicting on one number (2026-12-17)

**Repo / branch:** labsai/EDDI, `fix/operator-revision-conflicts`

**Problem.** Every PR that touched the Platform Operator's prompt, allow-list or gate
edited the same two lines of `ui/manager/src/lib/operator/operator-revision.json`
(`revision` + `fingerprint`) and regenerated `operator-prompt-lineage.json`, whose
`throughRevision` / `renderedCommits` header changed on every run. Two open operator
PRs therefore always conflicted, and each merge re-conflicted every other one (eight
re-merge rounds to land four PRs in October). Moving the number into per-PR files is
not enough on its own: any stored value derived from the whole provisioning state
(the fingerprint) still conflicts, or, if it merges, leaves `main` with a value
neither PR recorded.

**What changed.**

- **Revision = base + notes.** `operator-revision.json` now holds only
  `baseRevision: 127` and is never edited again. A change to the operator adds one
  file, `ui/manager/src/lib/operator/revisions/YYYY-MM-DD-<slug>.txt` (format in that
  directory's README). `operator-revision.ts` counts them with `import.meta.glob`.
  Two merged notes are two revisions, which is right for the combined change, and
  this PR adds none, so the revision stays 127 and no deployed operator is flagged.
- **The fingerprint test is replaced by a base-vs-head check.**
  `scripts/check-operator-revision.mjs` renders `operatorProvisioningSource()` at
  `HEAD^1` and `HEAD` out of git (the lineage generator's module loader) and fails
  when it changed without an added note, or when a note was removed. It runs as the
  `Operator revision note` step of CI's `UI Manager Checks` (checkout `fetch-depth: 2`).
  The source moved to `provisioning-source.ts`, which imports only the prompt,
  allow-list and brand so the loader can render it; a unit test pins its direct
  imports (a transitive npm import would make the check fail, loudly, on that PR).
- **The git module loader caches one `git ls-tree` per commit** instead of a
  `git cat-file` per candidate extension: a render took about 2 minutes on Windows,
  now about 15 seconds. It also no longer mistakes a directory for a file.
- **Backend.** `maven-antrun-plugin` (`list-operator-revision-notes`, `process-resources`)
  writes the note file names to `eddi-manager/operator-revision-notes.txt`;
  `OperatorRevisionCheck` adds their count to `baseRevision`. A new test checks that the
  list on the classpath matches the source directory.
- Notes are `.txt`, not `.md`: CI's backend path filter matches `ui/**/*.md` (for the
  documentation link test), so a Markdown note would run the whole Java suite on every
  operator PR. Both globs are eager `?raw`: a lazy glob would make every note a dynamic
  import, which vitest never loads but `vite build` would try to bundle.
- Note and source listings use `git ls-tree -z`, so a non-ASCII file name is not
  quoted out of recognition.
- The check also fails when `baseRevision` is edited. On a pull request it compares
  `HEAD^1` and `HEAD`. It also runs as `Operator revision note (integrated)` on every
  merge-queue entry and every push to `main`, with the explicit range
  (`merge_group.base_sha`..`head_sha`, or the push's `before`..`sha`; only the base
  commit is fetched, shallow) and `--integrated`: so a change that reaches `main`
  without a note, a note or fragment lost in a merge, or a path that bypassed the PR
  step is caught at the integration boundary, without any stored value that could
  conflict. (A range can hold several PRs; the check asks only that provisioning
  changing in the range comes with a note in the range.)
- **The lineage is a directory of fragments too.** `operator-prompt-lineage.json` became
  `ui/manager/src/lib/operator/prompt-lineage/history.txt` (one hash per line, no
  counters), and `prompt-lineage.ts` reads every `.txt` there. `prompt-lineage.test.ts`
  now requires every line of *today's* default to be on the list, in the same PR that
  writes them, instead of `throughRevision >= revision - 1`;
  `UPDATE_OPERATOR_LINEAGE=<revision note name> npx vitest run …` writes the missing
  ones to `prompt-lineage/<note name>.txt`. A single sorted file was tried first: without
  `merge=union` (a local merge driver GitHub's merge cannot be relied on to apply) two PRs adding 30 lines each
  conflicted in 27 of 40 simulated merges. The generator still re-renders history
  into `history.txt`, keeping what is there, and is needed only to repair the list.
- E2E specs compute the revision from the files (`e2e/operator/operator-revision.ts`).
- Docs: root `AGENTS.md` §4.6 item 6, `ui/manager/AGENTS.md` (Platform Operator),
  `docs/architecture.md`.

**Lineage provenance.** A fragment is named after the revision note of the change that
wrote it and says so in its header; the update command rewrites that one file (never
appends), so wording dropped between two regenerations leaves the list. Otherwise it
would stay, and the upgrade dialog would read an admin's own line equal to abandoned
wording as a shipped older default and preselect "replace". Enforced twice:
`prompt-lineage.test.ts` (every fragment has a note of the same name and header) and
`check-operator-revision.mjs` (a fragment must be named after a note added in the same
change, a merged fragment is never edited or deleted, and on a PR every hash of an added
fragment must be a line of the default the PR leaves; skipped on the integrated range,
where a later PR may have removed such a line).

**Release tags and retractions.** A tag build runs the integrated check from the previous
release tag reachable from it that has a published GitHub Release (a rejected tag has
none; filtered by the release-tag pattern the docker job uses; unshallow; skipped when
there is none, failing on a lookup error other than "not found"), so an RC on an enabling commit
followed by a release on a later commit whose provisioning change had no note fails the
release build. Range check rather than per commit: a render costs about 15 s and a
release range can hold hundreds of commits. A merged lineage fragment stays immutable,
but a newer fragment (named after its own note) can carry `# retracts: <hash> …`; the
Manager drops those hashes from older files only (`shippedHashes` applies files oldest
first, so a later default can list the wording again), the check accepts a retraction only in a
fragment the change adds and refuses to retract a line of the default the change leaves,
and `gen-operator-prompt-lineage.mjs --retract <hashes> --note <name>` writes it.

**Decisions.** Kept the integer rather than comparing a runtime fingerprint: stored
`provisionedRevision` values, the backend's ordering (a rollback does not nag about a
newer operator), the UI strings and the upgrade e2e all keep working, and no operator
is flagged once just because the format changed.

**Open operator PRs** conflict once more with this change: take `main`'s
`operator-revision.json` and lineage file, add a revision note, and re-run
`prompt-lineage.test.ts` with `UPDATE_OPERATOR_LINEAGE=<your revision note's name, without .txt>`. Prompt text that two PRs
both edit still collides in `system-prompt.ts`; that conflict is real.

**Known gap.** Two PRs can each change one *rendered* line from different sources (two
models added to the same provider: one catalogue line, two edits in different files)
and merge cleanly. Each PR's lineage file then covers only its own version of the line,
so `prompt-lineage.test.ts` goes red on `main` until someone runs the update command it
prints. The old shared file forced that re-run as a conflict instead.

**Not updated:** plans under `planning/` (the `operator-followups/` specs among them)
still say to bump `operator-revision.json`. CI now refuses that edit with a message
that says what to do instead.

**Test stability:** `McpClientCacheBoundsTest.evictionWaitsForTheCallInFlight` used a 50 ms idle window, which
the entry could outlive before the call took its lease on a slow runner; it now uses 500 ms.
