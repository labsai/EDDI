## chore(ci): gitleaks ignore entries for two test fixtures of #1653 (2026-12-17)

**Repo:** EDDI (`chore/gitleaksignore-1653`)

### What changed and why

`Secret Scanning` fails on PR #1653 (`fix/caller-token-reference-policy`) with two findings of the
`generic-api-key` rule, both in commit `194d982f7d`: made-up fixture values in
`ConversationMemoryUtilitiesTest` and `RequestRedactorTest` that the tests expect to be redacted.
Neither is a real credential.

A later commit of that branch (`c0dac35345`) rewrites the fixtures so the tree no longer matches the
rule. That does not clear the check: gitleaks scans every commit of the pull request's range, and
`ci.yml` restores `.gitleaksignore` from the base branch, so a PR cannot allowlist its own findings.
The two commit-scoped fingerprints are added here, to land on `main` first. The values are not quoted
in the file, because the rule would match `.gitleaksignore` itself.

### Also: one entry for #1694

PR #1694 (`chore/quarkus-4.0.2-token-cache`) commit `e2e828d51a` put an upper-case placeholder bearer
token in a curl example in `docs/gdpr-compliance.md` (rule `curl-auth-header`). The branch's next commit
replaced it with an environment variable; its commit-scoped fingerprint is added here for the same reason.
