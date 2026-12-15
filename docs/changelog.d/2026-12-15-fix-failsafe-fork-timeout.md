## fix(ci): raise the Failsafe fork timeout, the integration suite outgrew 15 minutes (2026-12-15)

**Repo:** EDDI (`fix/failsafe-fork-timeout-2`).

- **What changed:** `forkedProcessTimeoutInSeconds` for `maven-failsafe-plugin` in `pom.xml` goes from 900 to 1800.
- **Why:** every integration test runs in one forked JVM, and the suite's classes alone now add up to about 820 s on a
  CI runner (1825 tests). With JVM start and Quarkus boot on top, a slow runner crossed 900 s and Failsafe killed the
  fork with "There was a timeout in the fork" after the last class had already passed. Five pull requests and one
  merge-queue run failed that way on 2026-12-14 and 2026-12-15, each needing a manual rerun.
- **Design:** the limit stays a hang guard, set at roughly twice a healthy run. The `Integration Tests` job has no
  `timeout-minutes` of its own, so nothing else caps it first. Splitting the suite across forks would shorten the run
  but is a larger change, left for later.
