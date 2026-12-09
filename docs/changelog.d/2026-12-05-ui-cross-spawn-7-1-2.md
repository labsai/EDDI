## UI: cross-spawn 7.1.2 for GHSA-ghv9-86vm-4v8m and GHSA-m6qr-m48x-3xhh (2026-12-05)

**Repo / branch:** EDDI, `fix/ui-cross-spawn-7.1.2`

**What changed:** `ui/package-lock.json` moves `cross-spawn` from 7.0.6 to 7.1.2, which fixes [GHSA-ghv9-86vm-4v8m](https://github.com/advisories/GHSA-ghv9-86vm-4v8m) (critical) and [GHSA-m6qr-m48x-3xhh](https://github.com/advisories/GHSA-m6qr-m48x-3xhh) (high). `cross-spawn` is a transitive development dependency (through `eslint` and `execa` under `@stryker-mutator/core`), so only the lockfile changes. The same hunk aligns the lockfile's record of the Manager's `@stryker-mutator/vitest-runner` range with `ui/manager/package.json`, which already pins `10.1.1`.

This is the change of Dependabot PR #1582, applied unchanged from its diff against its merge base. CodeRabbit does not review Dependabot PRs, so it comes in as our own PR, as #1589 did for #1585. It supersedes #1582.

**Design decisions:** the lockfile entry is bumped, not added to an audit allow-list, because the advisories concern the package itself.

**Verification:** `npm ls cross-spawn --package-lock-only` in `ui/` resolves 7.1.2 for every copy, both `eslint` and `execa`.
