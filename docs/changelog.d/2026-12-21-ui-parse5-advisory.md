## UI: parse5 8.1.1 for GHSA-wp8c-jm64-5g84 (2026-12-21)

**Repo:** EDDI (`ui/`)
**Branch:** `fix/ui-parse5-advisory`

**What changed:** `ui/package-lock.json` moves `parse5` to 8.1.1. The two nested 7.3.0 copies are gone.

- `hast-util-raw` 9.1.0 → 9.2.2 and `hast-util-from-html` 2.0.3 → 2.1.0: these releases accept parse5 8, so no `overrides` entry is needed.
- `entities` 8.1.0 → 9.0.0 comes with parse5 8.1.1.

**Why:** the advisory (high, denial of service through incorrect low-surrogate pairing) covers parse5 `>= 7.0.0, < 8.1.1`. The UIs ship parse5: it parses the raw HTML in chat Markdown before the sanitizer runs. `UI Manager Checks` runs `npm run audit:prod`, so the advisory failed every PR and every merge-queue run that builds the UIs.

**Design decision:** update rather than add the advisory to the allowlist in `ui/manager/scripts/audit-prod.mjs`. The parser reads model and user text, so the affected code is reachable.
