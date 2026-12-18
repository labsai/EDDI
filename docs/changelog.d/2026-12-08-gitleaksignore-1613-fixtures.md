## chore(ci): gitleaks ignore entry for a false positive in the DKIM verifier of #1613 (2026-12-08)

**Repo:** EDDI (`chore/gitleaksignore-1613-fixtures`)

### What changed and why

`Secret Scanning` fails on PR #1613 (`feat/pqc-tls-floors-checkpoints`) with one finding of the
`generic-api-key` rule, in commit `9f9c44a15f`: a local variable of `DkimVerifier` that holds a DKIM
key's size in bits, assigned from a constant. It is no secret and holds no value of any kind.

A later commit of that branch renames the variable, so the tree no longer matches the rule. That
does not clear the check: gitleaks scans every commit of the pull request's range, and `ci.yml`
restores `.gitleaksignore` from the base branch, so a PR cannot allowlist its own findings. The
entry reaches `main` first, in its own change.

`.gitleaksignore` gains the fingerprint with a comment saying what it is, without quoting the
line. The fingerprint comes from gitleaks 8.30.1 (the version `ci.yml` pins) run over the range of
#1613; with it the same scan reports no leaks.
