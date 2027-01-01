## 🔧 fix(changelog): the nightly changelog PR no longer tells its reviewer how to review (2026-12-29)

**Repo:** EDDI (`fix/collate-pr-description`)

### What changed and why

The description of the PR the nightly collation opens said that nothing in it
needs reviewing line by line. The merge gate never approves a PR whose
description directs the review, whoever wrote it, so every collation PR would
have been held. The template now only states what the job did: entries moved
verbatim, one `../` dropped from each relative link, fragment files deleted.

**Files:** [`changelog-collate.yml`](../../.github/workflows/changelog-collate.yml)
