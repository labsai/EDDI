## Dependabot batch of 2026-11-23, combined and checked together (2026-11-30)

**Repo:** EDDI · **Branch:** `chore/deps-combined-check`

One commit carrying the Maven, npm and Docker bumps from the open Dependabot PRs that
are safe today, so they can land as one grouped PR instead of nine separate ones.

- **Maven** (#1533, #1532): Maven wrapper 3.10.1 → 3.10.2 (the zip's SHA-256 matches the
  pinned `distributionSha256Sum`; #1533's CI only failed because Central had not served it
  yet), `jnats` 2.26.4 → 2.27.0, `swagger-parser` 2.1.48 → 2.1.49, langchain4j 1.23.0 →
  1.24.0 (beta 1.24.0-beta34).
- **langchain4j 1.24 fix:** `StreamableHttpMcpTransport` gained its own 20 MiB message limit
  (langchain4j#6954). It sat below EDDI's `eddi.llm.max-response-bytes` (32 MB by default), so
  it overrode the configured cap and failed `McpTransportResponseCapTest`.
  `McpToolProviderManager` now sets `maxMessageSize(Integer.MAX_VALUE)`, which leaves the
  bounded backend (`BoundedJdkHttpClient`) as the only cap, as it was on 1.23.
- **jnats 2.27 fix:** jnats now verifies the TLS host name itself, and does so by default
  (nats.java#1640). `eddi.nats.tls.verify-hostname=false` therefore no longer turned the check
  off. `NatsConnectionManager.buildOptions` now passes the setting through with
  `tlsVerifyHostname(...)`, and `NatsConnectionManagerTlsTest` asserts both values.
- **npm, `ui/`** (#1539 without mermaid, #1538): the 18 minor/patch bumps and vitest /
  `@vitest/coverage-v8` 5.1.1. The lockfile was regenerated in a Linux `node:26` container,
  with `npm install` then `npm dedupe`, both `--before=2026-11-20T21:40Z` (Dependabot's 3-day
  cooldown) so that it resolves exactly Dependabot's versions. That keeps the wasm32-wasi
  children (`npm run lockfile:check` passes) and hoists vitest to the root. #1538's own lock
  had nested `@vitest/coverage-v8` under `manager/`, and that is why its `vitest --coverage`
  could not find the package.
- **npm, docs-site/** (#1537): already in main (astro 7.4.13, Starlight 0.43.2); nothing left to bump.
- **Docker** (#1534): dropped on the merge with main. main's digest (6110c80..., #1505) is confirmed to carry the Java4Shell-fixed JDK; 727dae6... is not, so the pin stays.

Held back, not in this commit:

- **mermaid 12.3.0** (#1383, and the mermaid part of #1539): it pulls in `elkjs` 0.12.1,
  licensed `EPL-2.0 OR GPL-3.0-or-later`. Dependency Review and
  `docs-site/scripts/licenses.test.mjs` both reject it. Allowing the dual licence is a
  decision about the policy in `dependency-review.yml`.
- **swagger-annotations 3.0.0** (#1216): the Jackson 3 line.
  `BuildQualityGatesTest#swaggerAnnotationsKeepsItsShippedVersion` pins 2.2.55, which is what
  swagger-parser 2.1.49 is built against.
- **msw 3** (#1430): `onUnhandledRequest` is gone from msw's types, so the move needs its own
  migration.
- **vitest at the `ui/` root**: the regenerated lockfile nested vitest under every workspace, so the hoisted `@testing-library/jest-dom` lost its `Assertion` augmentation (`toBeInTheDocument` TS2339 in the UI typechecks). `ui/package.json` now lists vitest as a root devDependency so one copy is hoisted again.
- **Lockfile platform entries**: the regenerated `ui/package-lock.json` had dropped the optional per-platform packages (`lightningcss-*`, `@rolldown/binding-*`, `fsevents`, `napi-windows-process-start-time`), so every `npm ci` in CI failed with "Missing ... from lock file". The entries are restored.
- **coverage-v8 hoisted**: the lockfile nested `@vitest/coverage-v8` under `manager/` and `workforce/`, so the root vitest could not resolve it (`ERR_MODULE_NOT_FOUND` in every UI Manager Unit shard). It is hoisted to the root entry again.
- **MCP SSE cap**: `maxMessageSize` is `Integer.MAX_VALUE - 5`, because langchain4j adds the `data:` length as an int and `Integer.MAX_VALUE` wrapped negative, rejecting every SSE reply.

```decision-log
| 2026-11-30 | Lift langchain4j's MCP transport message cap (maxMessageSize = Integer.MAX_VALUE - 5) | EDDI's eddi.llm.max-response-bytes on BoundedJdkHttpClient stays the single, operator-configurable bound; the library's fixed 20 MiB would silently override it | Keeping the 20 MiB default (silently lowers the configured cap); mirroring the EDDI cap into it (two caps that measure different things) |
| 2026-11-30 | Pass eddi.nats.tls.verify-hostname to jnats' tlsVerifyHostname | jnats 2.27 verifies host names by default; without it the documented opt-out stopped working | Leaving jnats' default on regardless of the setting |
```
