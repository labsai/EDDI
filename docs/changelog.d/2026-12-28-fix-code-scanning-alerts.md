## fix(logging): log lines flagged by code scanning are sanitized (2026-12-28)

**Repo:** EDDI (`fix/code-scanning-alerts`)

All 31 open code scanning alerts were checked against the code before 6.8.0.

**What changed and why:**

- The values in the 20 lines flagged as `java/log-injection` go through `LogSanitizer.sanitize`. The console was already protected by `LogCaptureFilter`; a file or syslog handler that an operator adds is not. Only log text changes.

**Decisions:**

- Nine CodeQL alerts were traced and dismissed as false positives, each with its reason on the alert. One of them, the page counter in `DictionaryStore.readExpressions` (`java/tainted-arithmetic`), was first taken for an endless loop with `limit=0`. It is not one: `ResultManipulator.limitEntities` turns 0 into the list size, so the second page is empty and ends the loop.
- Two Scorecard alerts stay open and do not block the release: the npm package in the optional MCP sidecar image is pinned by version and not by hash, and the branch protection of `main` is not the strictest possible.
