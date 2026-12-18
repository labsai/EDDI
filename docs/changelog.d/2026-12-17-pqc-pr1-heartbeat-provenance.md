## PQC part 1: the checkpoint heartbeat needs server-owned provenance (2026-12-17)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

- Merged `origin/main` (6.8.0 pom, Helm chart 3.0.1, Quarkus 4.0.2.1, the health, document-job and HITL system schedules). The Helm chart is now `3.1.0` for this PR's own `helm/` change; operator revision 128.
- A stored schedule runs as the checkpoint job, and is adopted at startup, only with the server's own shape: the `auditCheckpointType` marker, the exact name `audit-checkpoints`, no agent and a heartbeat trigger (`AuditCheckpointSchedules.isServerOwned`). A legacy row that only carries the marker (any editor could save arbitrary metadata before 6.8) is an ordinary schedule again, so it no longer skips the creator's access check.
- Startup requeues the heartbeat when an older node dead-lettered it, and warns instead of failing quietly when a foreign schedule holds the reserved name.
- Docs: the rollout order and rollback behaviour are in [Upgrading from 6.5](../upgrading-from-6.5.md#audit-checkpoints-switch-them-on-only-after-every-node-runs-68).
- Tests: the executor, startup and poller paths for a marker-only row, a foreign name holder and a dead-lettered heartbeat.
