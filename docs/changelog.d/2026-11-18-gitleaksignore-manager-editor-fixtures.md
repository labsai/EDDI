## chore(ci): gitleaks ignore entries for five made-up keys in Manager test fixtures (2026-11-18)

**Repo:** EDDI (`chore/gitleaksignore-manager-editor-fixtures`)

### What changed and why

`Secret Scanning` fails on PR #1470 (`fix/manager-pages-and-editors`) with five findings of the
`generic-api-key` rule. All five are made-up values in Manager tests added by commit `eb9c4afa65` of
that branch: the literal typed into `SecretKeyPicker` in `secret-key-picker-literal.test.tsx` (four
lines) and the `apiKey` of the fixture document in `mask-credentials.test.ts` (one line). They exist
so that the tests have a plaintext literal for the picker to warn about and for the diff mask to hide.

A later commit of the same branch already rebuilt those fixtures so the current tree does not match
the rule. That does not clear the check: gitleaks scans every commit of the pull request's range, and
`ci.yml` restores `.gitleaksignore` from the base branch on a pull request, so a PR cannot allowlist
its own findings. The entries therefore have to reach `main` first, in their own change.

`.gitleaksignore` gains the five fingerprints with a comment saying what they are. The fingerprints
were produced by gitleaks 8.30.1 (the version `ci.yml` pins) over the range of #1470, not written by
hand; with them the same scan reports no leaks.

A sixth entry covers #1487 (`fix/streaming-contract`): a 50-character digits-and-letters payload in
`SseChannelLoadTest`, added by its commit `5afab5abc3`. Unlike #1470, that branch still carried the
line, and a commit-scoped fingerprint cannot match the squash commit `main` receives, so the entry
alone would have turned the finding red on `main` after the merge. #1487 was rewritten to build the
payload with `"x".repeat(50)` and merged that way (`274fa3477f`), so the literal never reached `main`.
The entry was needed for #1487's own pull-request scan, which read every commit of its range. It now
matters only to a pull request from a branch that still contains `5afab5abc3`, and can be removed once
no such branch is left.

### Design decisions

- Fingerprints name the commit, file, rule and line, so they ignore exactly these six occurrences
  and nothing else in those files or commits.
- No `.gitleaks.toml` path allowlist: a path rule would also hide a real credential pasted into a
  test later.

### What's next

After this is merged, #1470 needs one more push (or a re-run on a new event) so that its scan reads
the new base; a re-run of the old event keeps the old base and stays red.

## fix(test): serialise RestImportServiceOversightGuardTest across surefire forks (2026-12-01)

**Repo:** EDDI (`chore/gitleaksignore-manager-editor-fixtures`, carried here so it lands with the next merge)

### What changed and why

`main` went red after #1545 merged: its new `SharedWorkingDirTmpGuardTest` requires every test that
shares `<working directory>/tmp/` with `RestImportService` to carry `@SharedWorkingDirTmp`, and
`RestImportServiceOversightGuardTest`, added by #1403 a day earlier, did not. Each PR was green
against the `main` it was tested on; together they broke the build. The class now carries the
annotation, so the surefire forks serialise it with the other shared-tmp tests.

## chore(ci): gitleaks ignore entries for #1392, #1398 and #1514 test fixtures (2026-12-02)

**Repo:** EDDI (`chore/gitleaksignore-manager-editor-fixtures`)

`.gitleaksignore` gains four more fingerprints, each checked by hand at its commit: two copies of the
made-up AWS-shaped access key in the credential-redaction tests of #1392, and in #1514 a false
positive on the signature of `SmimeCertificateCheck.matches` plus a PEM header followed by a
placeholder string in a test. Later commits of both branches
already removed them, so their squashed diffs are clean; the entries only let the PR-level scan,
which checks every commit of the range against `main`'s ignore file, pass.
A fifth entry covers #1398: a made-up `sk-` style key in
`InMemoryConversationCoordinatorTest`, also removed by a later commit of that branch.

## chore(ci): keep secret-shaped text out of the ignore file's own comments (2026-12-03)

**Repo:** EDDI (`chore/gitleaksignore-manager-editor-fixtures`)

`Secret Scanning` flagged this branch itself: commit `8df047dfd3` quoted the #1392 fixture key and
the #1514 method signature in a `.gitleaksignore` comment and in this fragment, and those quotes
match the `aws-access-token` and `generic-api-key` rules. The comment and the fragment now describe
the values instead of quoting them, so the squashed change scans clean. The PR-level scan of this
branch still reports that commit, because it reads `main`'s ignore file; it clears once the squash
merge replaces the commit. Also merged `origin/main`, which brings react-router 7.18.7 (#1570) and
clears the Trivy finding on this branch.
