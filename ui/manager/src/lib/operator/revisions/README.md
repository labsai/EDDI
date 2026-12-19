# Operator revision notes

**A change to the Platform Operator's prompt, endpoint allow-list or approval gate
adds one file here.** Nothing else: do not edit `../operator-revision.json`.

The operator revision is `baseRevision` in `../operator-revision.json` plus the
number of `.txt` files in this directory (plain text, not Markdown: CI runs the
whole Java suite for any `.md` under `ui/`). Every existing operator was provisioned at some revision; when this Manager's revision is higher,
the Manager shows an Upgrade banner and the backend logs a startup warning
(`OperatorRevisionCheck`). A note is how your change reaches operators that are
already running.

## Why a file and not a number

The revision used to be one integer that every operator PR incremented, stored
beside a fingerprint of the whole provisioning source. Two open operator PRs
therefore always edited the same two lines, and each merge re-conflicted every
other open one. A new file under a name no other branch picks merges silently,
and two merged notes count as two revisions, which is right for the combined
change. Same idea as [`docs/changelog.d/`](../../../../../../docs/changelog.d/README.md).

## Writing one

Name it `YYYY-MM-DD-<slug>.txt`, today's date and a lower-case slug unique to your
branch (the branch name usually works). Say in a line or two what an existing
operator gains or loses by upgrading:

```text
Knows the documentSplit task source and when to use it; can read
`GET /documents/estimate`.
```

Never delete or rename a note: the count would go down, and a lower revision tells
no operator anything. Reverting a change is a change too, so it adds a note.

## What checks it

- **The `Operator revision note` steps of CI's `UI Manager Checks`** run
  `scripts/check-operator-revision.mjs` on pull requests and, with `--integrated`,
  on every merge-queue entry and every push to `main` over the range that landed
  (so a change that bypassed the PR path with no note at all is still caught). It asks
  only that provisioning changing in the range comes with a note somewhere in the
  range: it cannot tell an unnoted change from a noted one in the same range, which
  the per-PR check covers. On a PR it
  renders `operatorProvisioningSource()` (`../provisioning-source.ts`) at the PR's
  base and at its head, and fails when they differ and no note was added, when a
  note was removed, or when `baseRevision` was edited. Run it yourself from `ui/manager` after committing:
  `node scripts/check-operator-revision.mjs` (Node 23 or later; compares your
  committed HEAD with its merge-base on `origin/main`).
- **Release tags.** The `Operator revision note (since the previous release tag)` step
  runs the same `--integrated` check from the previous release tag reachable from
  the tag being built to that tag. The predecessor is the nearest reachable release tag
  with a published GitHub Release (a tag this check rejected has none, so it cannot
  become the next baseline); the step is skipped when there is none, and fails if the
  lookup errors for any reason but "not found". Without it an RC tagged on an enabling commit followed by a
  release on a later commit whose provisioning change brought no note of its own
  would ship with no revision bump: the queue and `main` checks each saw a range
  that held a note. It is a range check, not one per commit, because a render costs
  about 15 s and a release range can hold hundreds of commits.
- **Correcting a merged fragment.** A merged fragment is never edited or deleted. To
  withdraw an entry that was wrong, add a revision note and a fragment of the same
  name with a `# retracts: <hash> <hash>` header (`node
  scripts/gen-operator-prompt-lineage.mjs --retract <hashes> --note <note name>`).
  The Manager drops retracted hashes from the shipped list; a retraction withdraws a
  hash only from OLDER files (`history.txt`, then fragments by name, dates first), so a
  later default that needs the wording again simply lists it in its own fragment. The check accepts a
  retraction only in a fragment the change adds (an edit to an old one is already
  rejected), and refuses to retract a line of the default the change leaves.
- **Prompt-lineage fragments.** If your change alters the default prompt text, run
  `UPDATE_OPERATOR_LINEAGE=<your note's name, without .txt> npx vitest run
  src/lib/operator/__tests__/prompt-lineage.test.ts` from `ui/manager`. It writes
  `../prompt-lineage/<your note's name>.txt` with the lines of today's default that
  no earlier file has, and rewrites (never appends to) that file on every run, so
  wording you dropped between two runs does not stay. The name is the fragment's
  provenance: the test and the check fail on a fragment with no note of the same
  name, on a merged fragment that is edited or deleted, and (on a PR) on a hash that
  is in no default the PR leaves.
- **`operator-revision.test.ts`** checks the revision the Manager computes against
  the files here.
- **`OperatorRevisionCheckTest`** checks that the Maven build listed the same files
  for the backend.
