## Audit checkpoints: coverage binds the entry, merge of main (2026-12-08)

**Repo / branch:** EDDI, `feat/pqc-tls-floors-checkpoints`

**What changed and why:** `main` was merged in again (operator revision 96, the Agent Health schedules and dashboard panels, the configuration change log), and the remaining review findings on the checkpoint work were fixed.

- **A checkpoint covers an entry only through a leaf that binds it.** `AuditCheckpointService` used to count an entry as covered when any checkpoint row with a valid signature listed it. The signed root binds each leaf's hash, not the entry id stored next to it, so someone who can write to the database could point a real leaf at an entry and keep it out of every later checkpoint. The writer and `uncoveredEntries` now accept a leaf only when the checkpoint's signature verifies, its stored leaves at the signed positions hash to its root, and the leaf recomputes from the entry as stored (or through its erasure marker). Each checkpoint's leaves are read once per run or verification call. An entry altered after its checkpoint is uncovered from then on: the old checkpoint reports it as changed, and a run whose look-back reaches it signs it as it is now.
- **MongoDB: integer positions only.** A leaf `index` or a checkpoint `_id` such as `0.5` compared like an integer but read back truncated. Leaf reads and coverage now accept only integer types; such a leaf row counts as stray, such a checkpoint row as outside the chain.
- **Public-only key type.** `AuditCheckpointKeys.CheckpointKey` (with its private half) is package-private; the REST API gets `PublicCheckpointKey`.
- **Tests:** a repointed leaf, a leaf set that no longer hashes to its root, a row beyond the signed count, an erased entry that must stay covered, the losing replica of a key pin, the checkpoint heartbeat's lapsed claim at the retry limit, fractional MongoDB positions; `AuditLedgerTestFactory` ledgers are shut down after each test; `AuditCheckpointIT` checks the ledger verdicts of its own conversation and follows `nextFrom`.
- **CI:** a comment in `PostgresAuditCheckpointStore` read as a `CREATE TABLE` statement to `StoreParameterChecksTablesTest` and is reworded. A local variable in `DkimVerifier` matched gitleaks' `generic-api-key` rule and is renamed; the commit that introduced it needs an ignore entry on `main`.
- **Docs:** `docs/audit-ledger.md` says what covers an entry, and that a redaction-shaped row is checked only as far as the leaf reaches.

**Not changed, on purpose:** the window still is not bound to a database snapshot (the docs limit its claim to the entries the scan observed, and the look-back covers late flushes), and the window scan of `verify` is not charged to the per-call leaf budget. Both are follow-ups.
