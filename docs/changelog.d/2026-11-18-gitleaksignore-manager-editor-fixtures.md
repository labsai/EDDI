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

### Design decisions

- Fingerprints name the commit, file, rule and line, so they ignore exactly these five occurrences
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
made-up access key `AKIALITERALACCESSKEY` in the credential-redaction tests of #1392, and in #1514 a
false positive on the method signature `matches(PrivateKey key, X509Certificate certificate)` plus a
PEM header followed by the placeholder `fixturefixture` in a test. Later commits of both branches
already removed them, so their squashed diffs are clean; the entries only let the PR-level scan,
which checks every commit of the range against `main`'s ignore file, pass.
A fifth entry covers #1398: the made-up key `sk-abcdefghij1234567890abcdef` in
`InMemoryConversationCoordinatorTest`, also removed by a later commit of that branch.
