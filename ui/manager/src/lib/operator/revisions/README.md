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

- **The `Operator revision note` step of CI's `UI Manager Checks`** runs
  `scripts/check-operator-revision.mjs` on pull requests. It
  renders `operatorProvisioningSource()` (`../provisioning-source.ts`) at the PR's
  base and at its head, and fails when they differ and no note was added, when a
  note was removed, or when `baseRevision` was edited. Run it yourself from `ui/manager` after committing:
  `node scripts/check-operator-revision.mjs` (Node 23 or later; compares your
  committed HEAD with its merge-base on `origin/main`).
- **`operator-revision.test.ts`** checks the revision the Manager computes against
  the files here.
- **`OperatorRevisionCheckTest`** checks that the Maven build listed the same files
  for the backend.
