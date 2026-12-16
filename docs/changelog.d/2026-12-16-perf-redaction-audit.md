## perf(secrets): one anchor pre-scan before the redaction pipeline (2026-12-16)

**Repo:** EDDI (`refactor/perf-redaction-audit`)

- **What changed:** `SecretRedactionFilter.redact` and `redactCredentialShapes` first scan the string once for any
  *anchor*, a literal at least one pass needs in order to match anything (`token`, `bearer`, `sk-`, `eyJ`, `mongodb`
  and 25 more). With none present they return the same `String` instance; with any present they run every pass exactly
  as before, now in the package-private `redactFull` / `redactCredentialShapesFull`. A profile attributed 18 % of the
  server's CPU to `redact`: the audit ledger calls it for every string of every entry, and `LogRecordRedactor` for
  every log record.
- **Why it is exact:** every pass returns its input unchanged when its pattern finds no match, so by induction the
  pipeline is the identity when no pass matches the original. The anchor table in `SecretRedactionFilter` names, one
  line per pass, the literal each match must contain. The `(?i)` patterns compile without `UNICODE_CASE`, so Java folds
  ASCII letters only; the scan folds A-Z only, and a test pins that the Kelvin sign, dotted and dotless I and the long
  s match nothing.
- **Tests:** `SecretRedactionFilterFastPathTest` asserts `redact(s).equals(redactFull(s))` over every string literal
  of the existing redaction tests, each rule's positive example embedded at random offsets in random case and up to
  three levels of escaped JSON, and 200 000 seeded strings built from anchors, near-anchors, quotes, backslashes and
  Unicode look-alikes (both directions counted, neither allowed to be vacuous); one case per anchor proves that anchor
  alone opens the gate. Microbenchmark: `RedactionFastPathBenchmark` (test sources, run with `main`).

**Files:** [`SecretRedactionFilter.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilter.java),
[`SecretRedactionFilterFastPathTest.java`](../../src/test/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilterFastPathTest.java)

## perf(audit): a new conversation's sequence seed takes one store read, not two (2026-12-16)

**Repo:** EDDI (`refactor/perf-redaction-audit`)

- **What changed:** `IAuditStore.maxSequenceOrNoEntries` answers `maxSequence` plus `NO_ENTRIES` when the store holds
  no row for the conversation, from the same single read. `AuditLedgerService.seedSequence` uses it: a conversation
  with no rows starts at 0 without the `countByConversation` read that could only have returned 0. Rows without a
  sequence (legacy) still answer `UNSEQUENCED` and still seed from the count, and the default method delegates to
  `maxSequence`, so a store that does not override it keeps the count fallback.
- **Stores:** MongoDB — no document is `NO_ENTRIES`, a top document without a numeric sequence is `UNSEQUENCED`.
  PostgreSQL — `MAX(sequence)` is NULL only for no rows, because the column is `NOT NULL DEFAULT -1`, so legacy rows
  answer -1. `maxSequence`'s own contract is unchanged on both.

**Files:** [`IAuditStore.java`](../../src/main/java/ai/labs/eddi/engine/audit/IAuditStore.java),
[`AuditLedgerService.java`](../../src/main/java/ai/labs/eddi/engine/audit/AuditLedgerService.java),
[`AuditStore.java`](../../src/main/java/ai/labs/eddi/engine/audit/AuditStore.java),
[`PostgresAuditStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresAuditStore.java),
[`audit-ledger.md`](../audit-ledger.md)

## test(audit): HMAC microbenchmark, and why `AuditHmac` keeps `Mac.getInstance` per entry (2026-12-16)

**Repo:** EDDI (`refactor/perf-redaction-audit`)

- **What changed:** `AuditHmacBenchmark` (test sources, run with `main`) times `computeHmac` on a v5 entry against the
  same canonical string signed with a clone of a pre-initialised `Mac`. `Mac.getInstance` plus `init` cost about
  0.35-0.65 µs of 15-19 µs on a 2 KB entry (about 3 %), and the cloned variant was within noise of the current code in
  every round, so the change was not made: the bar was 10 % on the 2 KB entry. Canonicalisation and the digest itself
  are the cost.

**Files:** [`AuditHmacBenchmark.java`](../../src/test/java/ai/labs/eddi/engine/audit/perf/AuditHmacBenchmark.java)
