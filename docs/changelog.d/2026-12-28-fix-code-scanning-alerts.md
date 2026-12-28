## fix(dictionary, logging): an expression lookup with limit 0 ends, and flagged log lines are sanitized (2026-12-28)

**Repo:** EDDI (`fix/code-scanning-alerts`)

All 31 open code scanning alerts were checked against the code before 6.8.0.

**What changed and why:**

- **An endless loop.** `GET /dictionarystore/dictionaries/{id}/expressions?limit=0` and `GET /expressions?limit=0` page through the dictionary until a page has no words. A limit of 0 means "everything", so every page held the same words. With fewer than 20 matching expressions the request kept reading the dictionary from the database. `DictionaryStore.readExpressions` now stops after the one page. CodeQL pointed at the loop counter (`java/tainted-arithmetic`).
- **Log lines.** The values in the lines flagged as `java/log-injection` go through `LogSanitizer.sanitize`. The console was already protected by `LogCaptureFilter`; a file or syslog handler that an operator adds is not.

**Decisions:**

- Eight CodeQL alerts were traced and dismissed as false positives, each with its reason on the alert.
- Two Scorecard alerts stay open and do not block the release: the npm package in the optional MCP sidecar image is pinned by version and not by hash, and the branch protection of `main` is not the strictest possible.
