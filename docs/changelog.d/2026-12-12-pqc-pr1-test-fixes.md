## PQC part 1: two failing tests (2026-12-12)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

- `PostgresAuditCheckpointStore`: a code comment began "CREATE TABLE IF NOT EXISTS leaves a table ...", which `StoreParameterChecksTablesTest` scans as a table named `leaves`. The comment is reworded; `audit_checkpoint_leaves` was already on `EDDI_TABLES`.
- `RestAuditCheckpointsTest`: the rollback-past-a-gap test appended a late entry two hours old, beyond the one-hour look-back, so the key-version-3 run wrote no checkpoint and `/keys` rightly served only version 1. The test now asks for a longer look-back (`P1D`) and asserts the checkpoint was created. The service is unchanged: every version that signed a checkpoint is served.
