## 🐛 fix(deps): domutils, es-toolkit, postcss-selector-parser and semver for nine npm advisories (2026-12-23)

**Repo:** EDDI (`chore/release-6.8.0-prep`)

### What changed and why

OpenSSF Scorecard's Vulnerabilities check flagged nine advisories, all in npm trees. No Java dependency is affected. The docs-site packages build the documentation site, and `es-toolkit` also ships in its pages through mermaid. The ui packages are development-only.

- **`domutils` 3.2.2 → 4.1.2 (docs-site)**: GHSA-42h4-gpjh-8xhf, GHSA-5pwf-qwq7-cwxj, GHSA-67qx-9g9r-35qr, GHSA-f3vc-4w2g-4762, GHSA-pvqx-4ghw-x6gp and GHSA-qx47-vpjg-465w (deeply nested documents cost quadratic time or overflow the stack). It arrives through svgo → css-select 6.0.0, which declares `domutils@^3.2.2`, and the only fixed release is the 4.x major. `docs-site/package.json` therefore gets an `overrides` entry, `"domutils": "^4.1.0"`. Remove it once svgo depends on css-select 7, which uses domutils 4 itself.
- **`es-toolkit` 1.53.0 → 1.54.0 (docs-site)**: GHSA-mc5p-3gj7-h877 (`compat` `template` compiles attacker-controlled options into source). `ui/` already had the fixed 1.53.1.
- **`postcss-selector-parser` → 7.2.1 (docs-site from 7.1.7, ui from 7.1.6)**: GHSA-67xj-gfww-g738 (quadratic selector parsing). The existing ui override is raised from `^7.1.6` to `^7.1.8`.
- **`semver` 7.8.5 → 7.8.6 and 6.3.1 → 6.3.2 (ui, dev only)**: GHSA-rfgr-cjwv-66j6 (ReDoS in range parsing).

The lockfile changes are limited to these packages and their direct dependencies.

**Files:** [`docs-site/package.json`](../../docs-site/package.json), [`docs-site/package-lock.json`](../../docs-site/package-lock.json), [`ui/package.json`](../../ui/package.json), [`ui/package-lock.json`](../../ui/package-lock.json)
