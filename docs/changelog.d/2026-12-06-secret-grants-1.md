## 🔒 fix(secrets): agent grants at resolution time, part 1 of 3 — resolver, connections and infrastructure call sites (#1179) (2026-12-06)

**Repo:** EDDI (`fix/secret-grants-1`, part 1 of the split of PR #1463)

### Why a split

PR #1463 touched 317 files, over CodeRabbit's 300-file limit, and nothing merges here without a CodeRabbit review. Its content now lands as three stacked PRs, each reviewable on its own. Together they equal #1463 merged with `main`; the full description of the change is the fragment that part 3 carries (`2026-11-07-fix-1179-secret-grant-enforcement.md`). The secret-create change (201 with a warning instead of 409), the grant endpoint's wording and the Manager come last, in part 3, so that the create-time refusal is not dropped before every call site checks the grant at resolution.

### What part 1 contains

- **The resolver.** `SecretAccess` (new), `SecretResolver` with the grant checked before its cache, `requireGranted`, `invalidateGrant`, `SecretNotGrantedException` / `SecretMissingException` and the `eddi.vault.grant.refusals` counter (documented in `docs/metrics.md`, charted on both dashboards). `VaultGrantService` (a grant append evicts the cached grant), `VaultGrantChecker`, `VaultSecretProvider` and `SecretMetadata`.
- **Connections.** `ConnectionResolver`, `CredentialReferenceResolver`, `ConnectionRegistry`, `OAuthTokenService`, `RestConnectionAuthorization`, `ConnectionException.Reason.SECRET_NOT_GRANTED` and `SecretNotGrantedExceptionMapper` (403).
- **The call sites outside the LLM pipeline.** `ApiCallExecutor` (agent), and the ones outside agent grants: `OutboundHttp`, `SystemMailer`, `AlertSenders`, `ChannelTargetRouter`, `RestChannelIntegrationStore`, the email transport and S/MIME signing. `GlobalVariableResolver.expandFully`.
- Their tests, including `SecretResolverGrantTest`, `ConnectionResolverGrantTest` and `SecretNotGrantedExceptionMapperTest`.

### Transitional overloads (removed by part 2)

The call sites part 2 migrates (the LLM task and its model, MCP, A2A and RAG caches, ingestion, the parser, Dream, group summaries) still call the old signatures here. So that this part compiles on its own, it keeps them as overloads that resolve **outside agent grants**, which is exactly what `main` does today (no grant is read at resolution): `SecretResolver.resolveValue(String)` and `resolveSecrets(Map)`, and `ConnectionResolver.resolve` / `resolveForDiscovery` without one. `SecretCapture`, whose only callers are the model and store factories, stays as on `main` until part 2. Until part 2 lands those call sites are not grant-checked at resolution, as on `main`. Part 2 migrates every caller and deletes the overloads, so the compiler again names every site that has to decide.
