## Review fixes for the TLS floors and audit checkpoints PR (2026-12-06)

**Repo / branch:** EDDI, `feat/pqc-tls-floors-checkpoints`

**What changed and why:** `main` moved (operator revision 93, the dashboards' split point), and review of the checkpoint and TLS work found these defects.

- **Checkpoint schedule is never dead-lettered.** `SchedulePollerService.onFireFailed` re-arms the audit checkpoint heartbeat at a fixed interval instead of counting a lapsed claim toward `eddi.schedule.max-retries`. A run that ignores the watchdog interrupt reports nothing, and each lapse used to count, so the heartbeat could stop for good.
- **`UNSIGNED` redaction match is a ledger failure.** An erasure-shaped row that names an original HMAC and carries none of its own was rewritten, not erased (a real erasure reseals the row), so verification now counts it under `ledgerFailedEntries`.
- **No leaf reads for an unauthenticated checkpoint.** Verification stops at a failed signature before reading as many leaves as the forged row's `leafCount` claims.
- **Vault down fails a run on a warm node too.** `AuditCheckpointKeys.signingKey` checks the vault before it uses a cached key.
- **Key listing after a rollback.** `/auditstore/checkpoints/keys` and `/status` list retained key versions above the configured one.
- **Manual fire of the checkpoint schedule is `eddi-admin` only**, like `POST /auditstore/checkpoints`; with workspace restrictions off an editor could otherwise reach it through `POST /schedules/{id}/fire`.
- **PostgreSQL store:** `latest()` and `range()` leave out rows numbered below 0, as MongoDB does, and the tables are created through `PostgresSchema.runOnce`, so replicas starting together cannot race.
- **`eddi_tls_hybrid_kex_available`** is 1 only when the default protocols include TLS 1.3, the only protocol with a hybrid group.
- **Snapshot and copies:** `ui/manager/src/test/mocks/openapi-operations.json` now lists the checkpoint endpoints; the Kubernetes dashboard copies are regenerated; operator revision renumbered after the merge of `main`.
- **Docs:** offline verification needs the HMAC key or a public commitment to see content; the window claim is limited to entries the scan observed; lost-key recovery needs the old key back; `eddi.email.tls13-only` does not cover plaintext system mail; the DKIM `pass` counter says nothing about alignment; hybrid groups other than `X25519MLKEM768`; the timestamp of a checkpoint is the signing node's clock.

**Not changed, on purpose:** window snapshot guarantees against someone who can write to the database (see the PR thread), and the per-request verification work budget; both are tracked as follow-ups. Checkpoint coverage was fixed afterwards (`2026-12-08-pqc-pr1-checkpoint-coverage.md`).
