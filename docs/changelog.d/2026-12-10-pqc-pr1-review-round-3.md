## PQC part 1: review round 3 (2026-12-10)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

Merged `origin/main` again (Agent Health, PDF images) and answered the open review threads:

- `OrgEntryPointBindingTest` pins `RestAuditCheckpoints` in `PLATFORM_PLANE` (it carries `@PlatformPlane` on purpose; the test list had not followed).
- Signing key: `AuditCheckpointService` reads the vault record on every write decision (`AuditCheckpointKeys#liveKey`) instead of trusting the decoded cache, so a warm node refuses to sign when the vault has lost the key, exactly as a cold one does.
- Verification: a stored leaf without a hash is reported as `ROOT_MISMATCH` instead of aborting the scan with a `NullPointerException`.
- MongoDB: a leaf position that is an array holding an integer is no longer taken for an integer position (the `integral` predicate excludes arrays).
- `GET /auditstore/checkpoints/keys` serves every key version that signed a checkpoint (new `IAuditCheckpointStore#signingKeyVersions`) plus versions 1 to the current one, so a rollback past a gap or above 50 still publishes the key for offline verification.
- PostgreSQL: the store refuses to start on an existing table named `audit_checkpoints` or `audit_checkpoint_leaves` that lacks the checkpoint columns (a knowledge-base vector table), leaving it untouched.
- Docs: `audit-ledger.md` no longer infers late arrival from an uncovered entry, states the full coverage rule in the `uncoveredEntries` summary and that the 50,000-leaf budget does not bound the window scans; the readiness plan requires an independently dated pre-break checkpoint before calling a covered signature legacy.
- Operator: the `verify` operation description and the allow-list comment say `allValid` covers only the returned page and to continue through `nextFrom`; revision 107 (main is 106), fingerprint to be refreshed from CI.
