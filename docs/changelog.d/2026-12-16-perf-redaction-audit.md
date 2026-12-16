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
