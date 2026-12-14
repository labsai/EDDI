## 🐛 fix(deps): css-what 8.1.0 in docs-site and minimatch 11.0.12 in ui for four npm advisories (2026-12-10)

**Repo:** EDDI (`fix/npm-css-what-minimatch-advisories`)

### What changed and why

OpenSSF Scorecard's Vulnerabilities check flagged four advisories, all in build-time npm trees. None of them ships in the jar or the container image.

- **`css-what` 7.0.0 → 8.1.0 (docs-site)**: GHSA-2xp8-p559-r942 and GHSA-9j36-46c5-8qff (deeply nested selectors overflow the call stack when parsing or serializing) and GHSA-4x64-245j-54h4 (raw CSS delimiters are re-emitted in selectors). They arrive through astro → svgo 4.1.0 / css-select 6.0.0. Both still declare `css-what@^7.0.0`, and the only fixed release is the 8.x major, so `docs-site/package.json` gets an `overrides` entry, `"css-what": "^8.1.0"`. Remove it once svgo and css-select depend on css-what 8 themselves.
- **`minimatch` 11.0.8 → 11.0.12 (ui, dev only)**: GHSA-3924-r96c-gp9w (a `__proto__` key gets around the cache-key weighting of the shared matcher cache). Dependabot alert #92 has been open since 2026-12-05 without a security PR. The existing `ui/package.json` override is raised from `^11.0.1` to `^11.0.10`.

Both lockfiles were edited entry by entry (version, tarball, integrity, and the css-what `engines` field) rather than regenerated. Running `npm install` on Windows prunes the wasm32-wasi/`@emnapi` children from both locks, which then breaks `npm ci` on the Linux runners. `npm run lockfile:check` at `ui/` passes, and `npm ci` plus `npm run build` at `docs-site/` succeed with css-what 8.1.0.

**Files:** [`docs-site/package.json`](../../docs-site/package.json), [`docs-site/package-lock.json`](../../docs-site/package-lock.json), [`ui/package.json`](../../ui/package.json), [`ui/package-lock.json`](../../ui/package-lock.json)
