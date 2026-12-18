## PQC checkpoints: review round 5 and main merge (2026-12-13)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

- Merged `origin/main` (email `reply-audience-thread` warning joined the `create_channel_integration` description; operator revision 117).
- A checkpoint key record whose two halves are not a pair is refused when it is read (sign and verify a fixed challenge).
- A timestamp group of exactly `MAX_PAGE` ledger rows is accepted; only a larger group is refused.
- The missing-head-key error no longer offers a new key version as recovery; the head can only be extended while its own key is held.
- `verify` no longer wraps around at checkpoint number `Long.MAX_VALUE`.
- Checkpoint durations are capped at 3650 days so `Duration.toMillis()` cannot fail every scheduled run.
- Mongo: a leaf row whose `checkpointId` or `entryId` is not a string is left out of coverage candidates instead of throwing.
- The TLS startup message and the gauge use one decision (hybrid group and TLS 1.3).
- Docs: checkpoint timestamps need an independently dated copy of the root; offline verification authenticates the root, not entry content.
- Tests: concurrent-rounds test asserts a checkpoint per round; the admin-only schedule test isolates the checkpoint guard; the TLS gauge test includes TLS 1.3.
