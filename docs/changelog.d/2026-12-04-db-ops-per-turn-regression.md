## DB-ops gate: count the Agent Health turn row instead of failing on it (2026-12-04)

**Repo / branch:** EDDI, `fix/db-ops-per-turn-regression`

**What changed:** the `Load Test DB Ops` gate had been red on every nightly run since 2026-11-27 (first red run 45935933105 on `ff5427c8fb5`, last green run 45750851296 on `4621e990880`), and on PR #1594, with `update` (all) at 3.2 per turn against a ceiling of 2.3. The whole rise is one collection: `healthturns` update 1.1 per turn, which did not exist before. `conversationmemories` (1.0) and `descriptors` (1.1) updates are unchanged from the green run. The row comes from Agent Health 1/N (#1386, `ff5427c8fb5`): `ConversationService.reportHealthTurn` hands every finished turn to `HealthTurnRecorder`, whose worker writes it with one `MongoHealthTurnStore.upsert` (`updateOne` with `upsert`) — 100 turns plus the 10 start turns of the scenario. None of the PRs merged on 2026-12-04 changed a per-turn write.

- [`scripts/loadtest/thresholds/db-ops-mongo.json`](../../scripts/loadtest/thresholds/db-ops-mongo.json): `max_ops_per_turn.update` 2.3 → 3.5 (measured 3.2 plus the default 0.3 headroom), and a new `max_collection_ops_per_turn.healthturns.update` of 1.4 (measured 1.1 plus 0.3). The `measured` block was edited by hand for those two counters only (`ops_per_turn.update` 3.2, `per_collection.healthturns.update` 1.1); every other ceiling and measurement is left as it was, so this is not a `gate --record` run, which would have rewritten (and lowered) every ceiling.
- [`scripts/loadtest/README.md`](../../scripts/loadtest/README.md#regression-gate): the list of per-collection gates names `healthturns`.
- [`planning/agent-health-plan.md`](../../planning/agent-health-plan.md): the "Write load — not load-tested yet" risk now carries the measured numbers.

**Design decisions:**

- **The write is the feature, so the ceiling moves.** Agent Health records one fact row per turn execution, by design ("one small async replace per turn", plan §8; one row per execution, §9). No code change removes it: an `insertOne` for the first write would only move the count from `update` to `insert` (3.2 → 4.3 against 3.5), batching does not reduce the per-statement counter, and switching health off in the scenario would hide exactly the cost the gate exists to show. The store's upsert semantics (first-recorded `day`, newest `updatedAt` wins, sticky `discarded`) stay untouched.
- **`healthturns` is gated by name.** It is written once per turn, not on a timer, so it does not belong in the report-only "clock-driven" line. A second write per turn to it now fails the gate on its own counter rather than only on the total.
- **Not fixed here, reported:** the same window doubled `query` per turn (4.49 → 9.94): the erasure guard on the health worker reads `erasuretombstones` (4.4) and `erasuremeta` (1.1) per turn (#1450). That stays under the 22.7 total ceiling and is left for a separate change.

**Verification:** this PR's own `Load Test DB Ops` run (the workflow triggers on `scripts/loadtest/**`). No Java changed, so there is no unit test to add or mutation-check.
