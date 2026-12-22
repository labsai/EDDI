## Start-turn secret refusals, refusal texts, import placeholders and quota PUTs (2026-12-19)

**Repo:** EDDI · **Branch:** `fix/start-and-secret-refusals`

Fixes from the 2026-12-19 pre-release live test (security F1–F4, hitl N5, upgrade F3/F5, health F1).
Each was replayed against the product image on MongoDB and PostgreSQL before and after.

- **A vault refusal on the `CONVERSATION_START` turn is a typed answer, not a bare 500.** The grant is
  checked whenever a secret is resolved, so a refusal on the start turn reached `POST
  /agents/{agentId}/start` wrapped in a `ResourceStoreException` and bypassed
  `SecretNotGrantedExceptionMapper`. `RestAgentEngine.startSecretRefusal` now answers, in the endpoint's
  flat envelope: `403 secret_not_granted` for a grant that leaves the agent out (the status every grant
  refusal escaping REST answers, per [secrets-vault.md](../secrets-vault.md#deploy-time-and-resolution-time)),
  `422 agent_misconfigured` for a secret that does not exist (an LLM task's deleted key, hitl N5, which
  [troubleshooting.md](../troubleshooting.md) now describes correctly), and `503 secret_changing` with
  `Retry-After` for one being changed. The message (reference names, agent id, the admin fix) goes only to
  callers with `eddi-admin`, or `eddi-editor` with permission to view the agent; anyone else (a chat user, or an
  editor who may only use the agent) gets the code with a generic sentence.
  This also applies to the existing httpcall `agent_misconfigured` answer. `SecretChangingException` extends the refusal class, so the marker
  interface was deliberately not put on the base class.
- **EDDI's own refusal texts survive the provider-body redactor.** `LifecycleManager.replaceJsonErrorBody`
  took the span from the first `{` to the last `}` as a provider JSON body, so `${vault:…}` and the
  `{"allowedHosts": [...]}` of the fix turned the reference, destination, allow-list and fix into
  `$(details omitted)`. It now replaces only a span that opens at a `{` not preceded by `$`, closes at its
  matching brace (outside JSON strings) and parses as a JSON object; a body cut off before its closing
  brace is still dropped, also when it opens pretty-printed (`{` + whitespace + `"`) or with a single quote.
  A balanced span that does not parse but holds a `:` (a Python-repr body, JSON with `NaN`, a bad escape or
  unquoted keys) is dropped too, unless it is EDDI's own `{"allowedHosts": [...]}` text; brace text without a
  `:` (a template expression) is kept. Not changed: the 200-character digest cap still cuts the long grant refusal
  before its fix call. The start answer (`403 secret_not_granted` etc.) and the server log of the start carry the refusal bounded to `MAX_REFUSAL_MESSAGE_CHARS`, (1000 characters). A grant refusal that long would lose the fix call it ends with; the refusals the engine writes are a few hundred characters.
- **Review follow-ups.** An import's `${vault:REDACTED}` warning names the document it is in, so two documents with the placeholder at one path each get a warning; an upgrade reports the placeholder for every document type it writes, not only LLM configurations and workflows; the redactor's brace matching tracks single-quoted Python-repr values (a `}` inside one no longer ends the body early); the export scrubber judges a string inside an array like a scalar under that name in its container (an array under `id` in a query-parameter map is no longer taken for a resource id).
- **Start refusals no longer claim nothing was called.** A start refusal stops the turn at the secret, so an earlier task of the `CONVERSATION_START` turn may already have called an external service: the REST reference and the operator's guidance now say so (a 503 retry may repeat those calls). The export's `persistentConversationId` is documented as not transferable.
- **A grant-append dry run reports the secret's `allowedHosts`.** `VaultGrantService.withGrant` used the
  constructor without hosts, so a dry run answered `allowedHosts: []` (= any host) for a host-restricted
  secret.
- **An unknown `eddi.datastore.type` fails at once.** `DataLayoutGuard` runs before `DatastoreTypeGuard`
  and retried the wrapped parse error for the whole `eddi.org.layout-guard.wait`, then said "Check the
  database connection". It now runs the datastore-type check first.
- **Import flags `${vault:REDACTED}` in every config type, for every caller.** 6.7.1 exports scrubbed
  httpcall paths and bodies to the placeholder; the import scanned LLM configs only, for admins only, and
  answered a silent 201. `ImportRedactedPlaceholders` checks every created or merged document, created
  snippets and imported schedules (not a schedule's `$.id`, which the import assigns), and adds an import
  warning naming the config type and JSON paths. Connections are not checked: an archive carries only their
  references. Warn, not refuse: a current export of a config holding a literal key carries the placeholder
  too, and the #1492 intent is "not silently". The missing-vault-reference scan no longer repeats the
  placeholder as a missing secret. A current export also scrubbed generated ids; see the next item.
- **An export keeps the ids EDDI generated.** A UUID scores over the scrubber's entropy threshold about half
  the time, so an export wrote a schedule's `id` and, on PostgreSQL, its `persistentConversationId` as
  `${vault:REDACTED}` (the imported schedule lost the conversation it continues). `SecretScrubber` now
  exempts a value of exactly UUID or ObjectId shape in a field named `id`, `…Id`, `…_id` or `…-id` — never
  in a credential-named field, a field whose name before the id suffix contains `secret`, `key`, `token`,
  `password` or `credential` (a HashiCorp AppRole `secret_id` is a UUID credential), a header or query map, an embedded document or the strict view used by
  `containsCredential`. A random token in such a field is still judged. A snippet `content` scrubbed in
  the same upgrade test could not be reproduced from a freshly created snippet on either database.
- **Channel migration warns about an unregistered legacy type.** `ChannelConnectorMigration` copies the
  type as declared (guessing `eddi://ai.labs.channel.slack` → `slack` would change the routing key) and
  now logs a WARN naming the type and the registered ones.
- **A tenant quota PUT that leaves out a field is refused.** Absent limits were stored as `0`
  (`maxAgentsPerTenant: 0` blocked every deploy with a 429) and an absent `enabled` as `false`. The PUT
  body is now `TenantQuotaUpdate`; every limit and `enabled` are required and a missing one answers 400
  naming it. Absent-as-unlimited was rejected: it would silently lift a cap. `enabled` is required too,
  because an absent one silently switched enforcement off. See
  [tenant-quotas.md](../tenant-quotas.md#quota-shape).

**Docs.** secrets-vault.md (start-turn answers), troubleshooting.md (N5 sentence), rest-api-reference.md
(403/503 rows, 422 row), tenant-quotas.md (required fields). Operator prompt updated with a revision note.

**Tests.** `SecretScrubberResourceIdTest` (uses a UUID the live export scrubbed, and first asserts that the
entropy heuristic flags it outside an id field, so the test cannot pass on a low-scoring value),
`RestAgentEngineConfigurationRefusalTest` (403/422/503), `LifecycleManagerTest` (both refusal
texts verbatim, provider body after a reference, truncated body), `VaultGrantServiceTest.dryRunKeepsAllowedHosts`,
`DataLayoutGuardTest` (no read, no sleep on an unknown type), `RestImportServiceUnresolvableReferenceTest`
(non-admin import of a scrubbed httpcall path), `ImportVaultReferencesTest`, `ChannelConnectorMigrationTest`,
`RestTenantQuotaTest` (body through Jackson). Mutation check: nine mutants, one per fix, each killed by its
test (the F2 mutant accepts any brace span as JSON). The operator prompt-size test was not run locally (no
`node_modules` in the worktree); the prompt grew by about 130 characters.
