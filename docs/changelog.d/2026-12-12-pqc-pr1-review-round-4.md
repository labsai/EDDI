## PQC part 1 review round 4 (2026-12-12)

Branch `feat/pqc-tls-floors-checkpoints`.

- Checkpoint writes read the head's signing key from the live vault, not the decoded cache, so a warm node refuses to extend a chain whose head key the vault no longer holds, as a cold node does.
- `verify` checks each checkpoint signature once and charges the leaf budget only for authenticated, non-negative counts. A forged count neither ends the call early nor credits it.
- A stray leaf row after the signed leaves no longer hides a missing or changed signed entry: entries are checked on the signed prefix and the stray row is reported as `ROOT_MISMATCH`.
- `EmailControl.MinimumKey.fromJson` is a delegating `@JsonCreator`, so REST (Jackson 3) accepts `"Strong"` and padded values as documented.
- The checkpoint run outcome label uses `Locale.ROOT`.
- The checkpoint-age dashboard expression no longer filters out the never-checkpointed value 0, so the large age shows.
- Merged `origin/main`; operator revision 113 (fingerprint to be refreshed from CI).
