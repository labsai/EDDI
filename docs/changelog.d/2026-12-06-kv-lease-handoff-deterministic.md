## Test: deterministic handoff-grace test for the KV lease manager (2026-12-06)

**Repo / branch:** EDDI, `test/kv-lease-handoff-deterministic`

**What changed:** `KvLeaseManagerTest.handoffGraceYieldsToOtherNode` timed out twice on CI (merge-group run 47632876113 for #1395, and the Build & Test job of #1591): `TimeoutException` at `bWaiting.get(...)` after 10 s. The test asserts that a node which has just released a lease to another node's waiter holds back its own next acquire for `eddi.cluster.lease.handoff-grace`, 25 ms by default. It measured that grace on the system clock, so a runner that stalled the main thread between the release and the re-acquire, or an I/O thread before the waiting node was woken, for longer than 25 ms let node `a` take the lease back first. Nobody then released it, and node `b` waited until its `get` timed out. A 60 ms pause injected at that point fails the old test every time.

`KvLeaseManager` measures the handoff grace on a `LongSupplier` clock: `System::nanoTime` in production, given through a new package-private constructor in the test. The test freezes that clock while it checks that `b` wins, then moves it past the grace before `b` releases, so `a`'s held-back acquire completes. Deadlines, lease validity and the heartbeat keep the system clock.

**The same flaw in sibling tests:** a stress run turned up a second wall-clock race. `heartbeatAll()` waits at most one heartbeat interval (100 ms in the test config) for the renewals it runs on the I/O executor, and `heartbeatConflictFiresOnLost` asserted the outcome straight after it. A stalled executor let the assertion run before the conflict was handled, and it failed once in 5 loaded runs. A package-private `heartbeatAll(Duration budget)` runs the same renewal pass with a longer wait, which returns as soon as the renewals finish. The nine call sites in `KvLeaseManagerTest`, `KvLeaseManagerScaleTest`, `KvLeaseManagerAdminTest` and `KvLeaseManagerValidityTest` that assert a renewal's outcome use it with a 10 s bound. The tests that measure the production budget itself (`heartbeatRenewsInParallel`, the two blocked-renewal tests and `renewalsAreBounded`) keep `heartbeatAll()`.

**Review follow-up (CodeRabbit):**
- `heartbeatIoFailureKeepsLeaseOnlyUntilItsValidityRunsOut` waits for its renewal, and the lease validity in that test is 200 ms. If the shared I/O pool started the renewal more than 200 ms after the acquire, `renewOne` found the lease expired and lost it before the "one missed renewal is within the margin" assertion. The test now builds its manager with a same-thread executor, so the renewal runs inside `heartbeatAll` on the test thread.
- Moving the grace to nanoseconds made a grace too long for a `long` of nanoseconds (about 292 years) throw `ArithmeticException` in the middle of a release, after the KV delete and before the waiting nodes were told. `KvLeaseManager.handoffGraceNanos` saturates at `Long.MAX_VALUE`, so such a grace holds back indefinitely, as it did on milliseconds. It is not rejected in `ClusterConfig.validate()`, which would refuse a configuration that boots today. `ClusterConfig.withLeaseHandoffGrace` is a new test mutator; `handoffGraceBeyondNanosStillNotifiesWaiter` covers the case.

**Design decisions:**
- The grace now runs on the monotonic clock (`nanoTime`) instead of `currentTimeMillis`; the hold-back check itself already used `nanoTime`. Nothing else changes: the grace length, the hold-back and the clean-up in the tick are the same.
- Both seams are as narrow as the tests need. A fully injectable clock would have touched about 40 call sites.
- A longer timeout would not have fixed the handoff test: once `a` re-acquires, `b` never gets the lease, whatever the timeout.

**Verification:** a temporary `@RepeatedTest` harness, removed before committing, ran in one JVM. Before the fix, 30 of 30 plain runs passed and 3 of 3 runs with a 60 ms stall failed with the CI signature. After the fix, with 14 busy-loop processes saturating the CPU:
- the harness passed 40 of 40, 10 of them with the stall;
- `handoffGraceYieldsToOtherNode` as `@RepeatedTest(50)` passed 500 of 500 across 10 Maven runs;
- all four `KvLeaseManager*Test` classes passed 5 of 5 runs once the renewal seam was in.
