## chore(ci): gitleaks ignore entries for two made-up values in the agent-test HITL tests (2026-12-08)

**Repo:** EDDI (`chore/gitleaksignore-1569-fixtures`)

### What changed and why

`Secret Scanning` fails on PR #1569 (`feat/agent-tests-hitl`) with two findings of the
`generic-api-key` rule. Both are made-up test values: the stand-in secret a mocked vault resolver
returns in `AgentTestRunnerHitlSafetyTest` (commit `254fabdce7`), and an accepted `fixture_` marker
next to a token literal in `AgentTestSuiteValidatorHitlTest` (commit `43455cbf45`).

Commit `d051489092` of that branch rewrote both, so the current tree no longer matches the rule. That
does not clear the check: gitleaks scans every commit of the pull request's range, and `ci.yml`
restores `.gitleaksignore` from the base branch, so a PR cannot allowlist its own findings. The
entries reach `main` first, in their own change.

`.gitleaksignore` gains the two fingerprints with a comment saying what they are, without quoting the
values. The fingerprints come from gitleaks 8.30.1 (the version `ci.yml` pins) run over the range of
#1569; with them the same scan reports no leaks.
