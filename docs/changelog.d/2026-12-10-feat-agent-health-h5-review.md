## Agent Health H5: CI fix and review round (2026-12-10)

Repo and branch: EDDI, `feat/agent-health-h5`.

CI: the H5 tests called the one-argument `upsert` of the outcome store, which `main`'s fenced write replaced, so test compilation failed; they now use the contract's revision-aware helper and `any()` for the observed map. Operator revision 105 with the fingerprint CI printed, lineage regenerated.

Review fixes: a business count measure reports `tested = true` (it runs the significance test); an unreadable reference salt (`hashing_unavailable`) is a retryable refusal, so a request refused only for it is 503; business events tied on `at` and receipt time are ordered by id, so the decisive event does not depend on the database's row order; the Mongo outcome store's reference lookup reads the committed collection and tolerates another node dropping the old refs index first (code 27); the Postgres event table is created through `PostgresSchema.runOnce`; the retention sweep deletes a conversation's business events before its session rows, so a failed event delete leaves the discovery row for the next sweep. `docs/webhook-triggers.md` says to resend refused events of a partial `202` as a new delivery.

Answered without a code change (design items tracked as follow-ups): per-event receipts in cached duplicate answers, erased-event accounting in `accepted`, matcher/evaluator ordering and a bounded matcher in the rollup pass, hash-compatible lookup across `hashRefs` changes, step-scoped reference capture, agent-store reads in the recorder.
