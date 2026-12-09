## Deterministic cascade duration-ceiling tests (2026-11-29)

**Repo:** EDDI · **Branch:** `fix/cascade-duration-ceiling-flaky-test`

`CascadingModelExecutorCoverageTest.durationCeiling_returnsBest` and
`durationCeiling_deterministicReturnsBestAndRecordsMetric` failed at random on CI (on
#1492's run and on `main` after #1469), with the code under test unchanged. The cause
was the real clock. The tests gave the cascade a 50–60 ms `maxTotalDurationMs`, and
the cascade caps every buffered step's timeout to the remaining budget, so **step 0's
own** timeout was 50–60 ms of real time. On a loaded runner the virtual-thread start
plus the mock call took longer, step 0 timed out, and there was no best answer to
return.

- **`CascadingModelExecutor`**: a `LongSupplier clock` field, `System::currentTimeMillis`
  by default, with a package-private `setClock` test seam. The cascade's own
  measurements read it: the run start, the pre-step ceiling check, the remaining-budget
  cap on a step's timeout, and each step's traced `durationMs`. Production behaviour
  is unchanged. The real-time bound on a step's future and the format-retry
  `RemainingBudget` deadline still use the wall clock.
- **The two tests** now use an `AtomicLong` clock that each mocked model advances as it
  answers, with budgets in seconds. The budget is spent by simulated time alone, so
  nothing depends on scheduling. The middle-step test lands exactly on the boundary
  (`elapsed == maxTotalDurationMs`). It asserts the metric fires exactly once and that
  step 1's model timeout was clamped to the 8 s left of the budget
  (`modelTimeoutClampedMs`). The first test asserts step 1 is never called and that
  step 0's traced duration comes from the cascade's clock.
- **Mutation check**: with the ceiling check removed both tests fail; with `>=`
  turned into `>` the boundary test fails; with the remaining-budget cap removed the
  clamp assertion fails.
- **Verification**: the test class passed 50 times in a row locally (23/23 each, a
  fresh JVM per run). All 15 `CascadingModelExecutor*Test` classes, `ImportStyleTest`,
  `BuildQualityGatesTest` and `ChangelogFragmentTest` pass.
