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

## perf(secrets): a credential word in prose no longer opens the redaction gate (2026-12-16)

**Repo:** EDDI (`refactor/perf-redaction-audit`)

- **What changed:** for each credential word, the pre-scan in `SecretRedactionFilter` now checks what every pattern
  using that word requires right after it, not only whether the word occurs:
  - `token`, `secret`, `password`, the three `api[_-]?key` spellings, `authorization`, `cookie` and
    `subscription-key` need backslashes, at most one quote, regex whitespace and then `=` or `:`.
  - `bearer` needs whitespace and 20 value characters; `basic` needs whitespace and 8 base64 characters.
  - The connection-string schemes need `://`, directly or after their optional suffix.
  - The provider prefixes stay plain literals.

  A system prompt that mentions "300 tokens", "basic plan", "password policy" or "secret" now takes the fast path.
  Before, it ran the whole pipeline: about 1.3 ms for 4,000 characters.
- **Why it stays exact:** each condition is the pattern text that follows the word, loosened (backslashes are skipped
  and the quote is optional). So the gate opens whenever a match is possible, and sometimes when it is not. The proof
  comment above `ANCHORS` names the pattern each condition comes from, one line per pass. Whitespace means exactly
  regex `\s` without `UNICODE_CHARACTER_CLASS`.
- **Tests:** `SecretRedactionFilterFastPathTest` adds:
  - a grid of 251,748 strings: every keyword × 0-8 backslashes × no quote, `"` or `'` × every whitespace run of 0-3
    characters from the six whitespace characters × `=`, `:` or another character;
  - the bearer and Basic value lengths around their floors;
  - the schemes in front of near-misses of `://`;
  - prose that must leave the gate closed and return the same instance.

**Files:** [`SecretRedactionFilter.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilter.java),
[`SecretRedactionFilterFastPathTest.java`](../../src/test/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilterFastPathTest.java),
[`RedactionFastPathBenchmark.java`](../../src/test/java/ai/labs/eddi/secrets/sanitize/perf/RedactionFastPathBenchmark.java)

## fix(audit): a stored sequence of -2 no longer reads as "no rows"; redaction gate review fixes (2026-12-16)

**Repo:** EDDI (`refactor/perf-redaction-audit`)

- **Audit seed sentinel:** `NO_ENTRIES` (-2) was derived from the value read. A corrupt or hand-edited row holding -2
  (or, on PostgreSQL, any maximum of -2 or less) therefore read as "no rows" and seeded the chain at 0, which re-issued
  positions and made verify report `BROKEN`. Now `NO_ENTRIES` is decided only by whether a row was found:
  - MongoDB: no document returned, in the new `AuditStore.seedAnswer`.
  - PostgreSQL: SQL NULL from `MAX`.

  Every other negative value answers `UNSEQUENCED`, so the count fallback runs. A PostgreSQL result with no row at all
  is `UNSEQUENCED` too. `maxSequence` keeps returning the raw value.
- **`PostgresAuditStore.maxSequence` and negative maxima:** a stored negative maximum such as -2 is returned as it is.
  That is what `main` already did, and what MongoDB's `maxSequence` does. Earlier on this branch, -2 had briefly been
  mapped to `UNSEQUENCED` (-1). The batched `maxSequences` behind `detectForeignSequenceAllocation` is a separate query
  and was never affected; that check treats any negative maximum as below the counter.
- **Redaction gate tests:**
  - `SecretRedactionFilter.PATTERNS` lists every pattern a pass searches free text with, and a comment above the
    patterns says a new one must be added there and to the anchors. A new test asserts that no listed pattern matches
    any of 200,000 generated strings, nor any collected test literal, for which the gate stays closed.
  - The generator gains supplementary characters, lone surrogates, Unicode whitespace that `\s` does not match,
    backslash runs up to 40 and keywords as the last characters of the string.
  - A linear-time guard runs the pre-scan on six 1 MB adversarial inputs, each under 2 s.
- **Review follow-ups:**
  - `AuditLedgerService.prewarmSequenceCounter` reads the seed outside the lock. An eviction between that read and the
    install could drop a counter another submitter had allocated from (and flushed), so a stale seed of 0 was installed
    and position 0 handed out twice. Evictions now bump an epoch under the write lock; the seed is installed under the
    read lock only if the epoch is unchanged since before the read, and is read again otherwise (three attempts, then
    the in-lock path of `nextSequence` seeds it). Test: `staleSeedIsNotInstalledAfterEviction`.
  - The default `IAuditStore.maxSequenceOrNoEntries` now maps every negative maximum to `UNSEQUENCED` itself, as its
    Javadoc says, instead of forwarding a stored -2 as `NO_ENTRIES`.
  - Eviction reads the in-flight batch before the queue (and `undelivered` last). A failed flush re-queues and then clears the batch without the eviction lock, so scanning the queue first could miss an entry re-queued after that scan, evict its counter and re-seed it from an empty store, duplicating its position. Test: `evictionKeepsCounterOfEntryRequeuedMidScan`.
  - Test and benchmark only: the literal lexer in the redaction test ends a text block only after an even run of
    backslashes; the benchmark times the hand scan against the `Pattern` only where both give the same answer.

**Files:** [`AuditStore.java`](../../src/main/java/ai/labs/eddi/engine/audit/AuditStore.java),
[`PostgresAuditStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresAuditStore.java),
[`IAuditStore.java`](../../src/main/java/ai/labs/eddi/engine/audit/IAuditStore.java),
[`SecretRedactionFilter.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilter.java),
[`SecretRedactionFilterFastPathTest.java`](../../src/test/java/ai/labs/eddi/secrets/sanitize/SecretRedactionFilterFastPathTest.java)
