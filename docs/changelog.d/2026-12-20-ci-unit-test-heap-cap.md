## fix(ci): cap the unit-test forks' heap and sample the runner in Build & Test (2026-12-20)

**Repo:** EDDI (`fix/ci-unit-test-heap-cap`)

### Evidence

`Build & Test` ended with `##[error]The runner has received a shutdown signal` on 2026-12-17 in five
attempts: `chore/image-g1-gc` (twice, after 15.8 and 11.5 min), `chore/quarkus-4.0.2-token-cache`
(10.3 min), `fix/export-scrubber-false-positive` (11.0 min) and the merge-group run of #1695 (14.7 min).
The five Dec 15-16 red `Build & Test` jobs whose logs were read do not show it; they
are ordinary test failures. Each kill came during the surefire phase, at a different test
(`GroupConversationStore on PostgreSQL`, `ToolNameResolverTest`, `PdfStructureExtractorTest`, ...), after
40-48k log lines. No log has an `OutOfMemoryError`, a surefire "forked VM terminated" or "No space left"
line before the kill: the runner agent itself was taken down, which is what a 16 GB hosted runner under
memory pressure looks like. That is a hypothesis, not a measurement: the logs carry no memory figures.

The configuration that makes it plausible: `ci.yml` runs three surefire forks (`-Dsurefire.forkCount=3`,
since 2026-11-30) and no `-Xmx` is set anywhere, so each fork may grow to a quarter of the machine (4 GB)
on a runner that also hosts Maven, the Docker daemon and the Testcontainers databases the unit suite
starts. The suite has grown by the document-ingestion tests of 2026-12-15/16 (PDF fixtures, heap probes),
which is when the kills started.

It has since become systematic: `main` at `aab618f8` and at `48d863ad` (#1698) lost `Build & Test` to the
same shutdown signal on every attempt (three each, 2026-12-19/20), each time in the surefire phase.

### What changed

- `pom.xml`: a new `surefire.heapArgs` property, empty by default, is added to surefire's `argLine` after
  JaCoCo's agent. `ci.yml`, `Build & Test`, now runs two forks (`-Dsurefire.forkCount=2`, was 3) and passes
  `-Dsurefire.heapArgs=-XX:MaxRAMPercentage=22`, about 3.5 GB of heap each. Three forks at 15% (2.4 GB)
  passed once, then one fork ran out of heap under the Jazzer fuzz agent while the runner was down to
  868 MB available: three forks do not fit with a heap any of them can live in. Local runs keep the default heap. A first attempt passed
  `-DargLine=-XX:MaxRAMPercentage=18` on the command line; it never reached the forks, because
  `jacoco:prepare-agent` rebuilds `argLine` from the project's own value. The sampler showed the forks at
  3.5-4.4 GB RSS and 278 MB available memory just before the runner was killed. That
  is strong evidence for memory pressure, not proof of why the runner stopped. With three capped forks one
  run passed with at least 1.7 GB available and no swap in use, the next did not (above).
- Same step: a background sampler prints a `RUNNER-MON` line every 10 s (available memory, swap, free disk,
  the largest processes by RSS). It is in the step's own output because a killed step leaves no later step
  to print anything.

### What's next

If a shutdown signal still appears, treat the `RUNNER-MON` lines as clues, not a diagnosis: a spike can come
and kill the runner between two 10-second samples. Falling `mem_avail` suggests memory (lower the percentage
or `forkCount`, or move the Testcontainers-backed tests to the integration job), a small `disk_avail`
suggests disk, and healthy figures right up to the kill make the runner host more likely, without ruling
out a short spike from this repository. Remove the sampler once the cause is settled.
