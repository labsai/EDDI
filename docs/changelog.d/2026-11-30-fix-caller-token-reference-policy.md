## 🔒 fix(security): `${caller:token}` runs only in a workflow and agent an author assembled (2026-11-30)

**Repo:** EDDI (`fix/caller-token-reference-policy`)

### What changed and why

A review on 2026-11-30 found a confused-deputy weakness in how `${caller:token}`
is released. `CallerTokenAuthorPolicy` stops an editor from *saving* an
httpcalls, mcpcalls or LLM configuration that contains `${caller:token}`, but
nothing checked who *referenced* one: who wrote the workflow and the agent
around it, and so who decided what else runs in the turn that carries the
chatting user's token. `RestWorkflowStore.requireAccessToReferences` checks read
access only, and is a no-op whenever workspaces are off. Activating the Platform
Operator under OIDC always creates administrator-written caller-token configs,
so deployments that use it hold such configurations.

The token is the chatting user's, so whoever decides what runs around the call
has to be vouched for too. [`CallerTokenChainPolicy`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainPolicy.java)
adds two checks with the same roles (`eddi.caller-identity.author-roles`):

1. **Save time, in the stores.** `WorkflowStore` and `AgentStore` refuse, on
   every create and update, a workflow that references a configuration
   containing `${caller:token}`, or an agent one of whose workflows does, when
   the caller holds no author role. The 403 names the configuration (and the
   workflow, for an agent) and the property. The check is in the stores rather
   than the REST layer so that every writer passes it: REST create, update,
   duplicate and `updateResourceUri`, the agent cascade, setup-api, import,
   sync, the upgrade executor and the MCP admin tools. Re-saving a version whose
   references are unchanged is not exempt, because adding a step next to an
   administrator's call is the attack. The walk is one level deep (agent →
   workflow → step configs). An LLM step's tools come from the agent's
   workflows, not from references inside the LLM document. Steps naming an agent
   or group are skipped, since that agent runs its own chain. A reference that
   does not exist is skipped. One that cannot be read refuses the save.
   `RestImportService` refuses a merge up front when it would replace such a
   workflow or agent, because its rollback writes back through the same stores.
   `AgentCascadeService` maps a store's 403 to a new `FORBIDDEN` kind, so
   `POST /agentstore/agents/{id}/cascade` answers 403 with the policy's reason
   instead of 500. `StructuralMatcher` ignores the new mark when comparing,
   like `compatibilityGeneration`, so a sync does not see every agent and
   workflow as changed.
2. **Release time, in `CallerIdentityResolver.resolveToken`.** This is the one
   place both the httpcalls header and the MCP `apiKey` paths pass. Agent and
   workflow versions carry a new store-owned field, `callerTokenAuthor`. It is
   `true` when the writer held an author role and `false` otherwise, never
   absent, so an absent mark means "saved before this release". The store sets
   it from the request's identity, never from the body, an import or a sync. `LifecycleManager` binds the running agent version and its own
   workflow version as an
   [`ExecutingChain`](../../src/main/java/ai/labs/eddi/engine/security/ExecutingChain.java)
   around its tasks and around a HITL revision. It restores the previous chain
   afterwards, so a nested agent is judged by its own chain. Every other
   workflow of the agent version that runs a caller-token configuration must be
   marked too, because LLM tools are discovered across all of an agent's
   workflows. A new agent version that differs from the previous one only in
   its signing identity (key generated or revoked) carries the previous mark,
   or its absence, forward, so rotating a key neither vouches for nor withdraws
   anything. A save with no change at all still takes the writer's mark, since
   that is how an administrator re-marks a version.
   `CallerIdentityContext.propagate` carries the chain to tool and cascade
   threads. The token is released only when both versions carry the mark. The
   verdict is cached per chain, because versions and their marks are immutable.
   A store failure refuses the release but is not cached.

**"Last written by"** is the writer of the exact version that runs. References
pin versions and versions are immutable, so an editor's later version is a
different version with no mark.

### Upgrade note

Versions written before this change carry no mark. By default, every existing
caller-token agent, the Platform Operator included, stops releasing the token
until an administrator saves its workflow and agent again and redeploys, or
upgrades the operator from the Manager. This fails closed deliberately: nothing
recorded who wrote those versions, and an editor may have. Three things soften
it:

- **Startup warning.** [`CallerTokenChainStartupCheck`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainStartupCheck.java)
  logs one `[CALLER-TOKEN]` WARN at startup (with authorization on, off the
  startup thread). It names, with id and live version, every agent whose current
  version runs a caller-token configuration from a chain that will not release
  it, so operators see what stops working before users do. A second WARN names
  every group whose member turns run with the caller's credentials withheld,
  which after the upgrade is every group saved before it. No admin
  notification is raised: the notification inbox has a fixed set of types the
  Manager renders, and adding one is a Manager change of its own.
- **Operator revision bumped** (to 84 when this was written, 95 after the
  merge of `main` on 2026-12-08 and 115 after the ones on 2026-12-12, each one
  above `main`'s — see the entries below)
  ([`operator-revision.json`](../../ui/manager/src/lib/operator/operator-revision.json);
  prompt and allow-list unchanged, so the fingerprint is `main`'s, and so is
  the prompt lineage list). The Manager and
  `OperatorRevisionCheck` therefore prompt every deployment to upgrade its
  operator, which re-provisions it as the administrator and so writes marked
  versions.
- **Opt-out: `eddi.caller-identity.grandfather-pre-upgrade-versions`**
  (default `false`). When `true`, a version with no mark counts as saved by an
  author. Every version a store writes since this release carries `true` or
  `false`, so the switch covers only versions saved before the upgrade, whenever
  it is switched on, and never a later edit. No stored document is rewritten.
  **What it accepts:** every chain that already existed, whoever assembled it.
  Turn it on only when you know no editor assembled a workflow or agent around
  a caller-token configuration before the upgrade. A version saved while
  authorization was off carries `false` and is not covered.

A literal startup pass that stamped every version existing at that moment was
considered and rejected. Left switched on, or switched on later, it would also
stamp versions an editor saved after the upgrade. Grandfathering by `ownerId` or
by the agent named in `platform.operator` was rejected too: `ownerId` is only
the creator of the first version, and `platform.operator` is editor-writable.

Docs: [`httpcalls.md`](../httpcalls.md#who-may-assemble-around-it),
[`security.md`](../security.md#caller-identity-forwarding--calleridentityresolver),
[`configuration-reference.md`](../configuration-reference.md),
[`upgrading-from-6.5.md`](../upgrading-from-6.5.md).

### Tests

- `CallerTokenChainPolicyTest`: assembling a workflow or agent (author,
  non-author, inactive, `${caller:userId}`, upper-case host, missing and
  unreadable references, agent steps), the mark, release verdicts, the resolver
  wiring, the merge-import restore check, `propagate` and the `LifecycleManager`
  binding.
- `CallerTokenChainEndToEndTest` drives the reported chain through the real
  `WorkflowStore`, `AgentStore`, policy and resolver, on an in-memory storage.
  The editor is refused for the workflow, for an update of an administrator's
  workflow and for the agent. The administrator may assemble the same chain and
  the token is released. A pre-fix chain and a body claiming the mark release
  nothing, and neither does an administrator's agent on an editor's pre-fix
  workflow. The opt-out releases from the pre-fix chain but not from a version
  marked `false`.
- `CallerTokenChainStartupCheckTest`: the warning names affected agents at their
  live version, pages past 200 agents, and survives an unreadable one.
- Mutation-checked before the opt-out was added. Each of these reverts made the
  new tests fail: no workflow check in the store, no agent check in the store,
  no release check in the resolver, the body's mark kept, no chain bound by
  `LifecycleManager`, `propagate` dropping the chain, the release ignoring the
  workflow's mark, and every writer marked as an author.

### Replays

- **PostgreSQL replay of `cb765856b6`**: it behaved as on MongoDB in every
  case. Two properties were noted and documented, not changed:
  - Downgrades. A version saved while the deployment ran an older release
    carries no mark, so the opt-out switch accepts it. The switch's description
    now says so.
  - Hand-written stored values. A stored string `"true"` or number `1` reads as
    `true`, because Jackson's lenient coercion accepts both. That needs write
    access to the database, which allows far worse; not changed.

- **Replayed live on MongoDB with Keycloak**, against `cb765856b6`. It
  confirmed the behaviour before the fix and that this build refuses the turn.
  It also confirmed the startup WARN, the save-time 403, an admin chain
  releasing, the opt-out, the sibling-workflow tool route refused, the cascade
  403, the body mark ignored, and key rotation carrying the mark. The replay
  found four rough edges, fixed afterwards and not replayed again:
  - The client-facing refusal was cut before the property names, and showed a
    placeholder where the reference was. It now leads with the property and
    names the reference in words.
  - The WARN's first agent name was redacted by the log scrubber, which reads
    "token: …" as a credential. The list now follows "Affected agents".
  - An editor's deep copy answered 500 instead of 403, because
    `RestWorkflowStore.duplicateResource` wrapped the store's refusal.
  - The documented remedy was too short: re-saving vouches for the chain, so
    the docs, the WARN and the refusal now say to check what the agent and its
    workflows run before re-saving.

### Further fixes in this branch

- **Sharing writes are owner-checked while workspaces are not enforced.**
  `ResourceSharingService` decided share, revoke, setVisibility and
  moveToSpace through `requireAccess(OWN)` and `canAccess(OWN)`, which answer
  OWN for everyone while enforcement is off, so the owner check did not apply
  to sharing writes in that state. The recorded state became
  authoritative when enforcement was switched on. The writes now ask the same
  structural question as reading the grant list
  (`ResourceAccessGuard.requireMayManageSharing` / `mayManageSharing`): the
  admin role, or real ownership, whatever the flag. The per-target check of a
  cascade asks it too. An unowned resource stays admin-only to share, as under
  enforcement. Existing grants are kept as they are;
  [`workspaces.md`](../workspaces.md) says how to review them by `grantedBy`
  before switching enforcement on.
- **One failure no longer ends audit writing.** `AuditLedgerService`
  scheduled `flush()` bare, and a scheduled executor cancels every later run
  once one throws. After that the queue filled and every audit entry was
  dropped until restart. The scheduler now runs `flushGuarded()`, which logs at
  ERROR. Re-signing a queued entry while redacting it for an erasure, which
  could throw inside the drain loop and lose the batch, now keeps the entry
  redacted and unsealed (never raw). `AuditClusterSupport.publishDeadLetter`
  treats any runtime failure as "not published", so the file fallback takes
  over.
- **Chain verification no longer reports a split tie group as tampering.**
  `verifyConversation` paged by timestamp, which is
  floored to milliseconds. A window that cut through one turn's same-millisecond
  entries kept some sequences and dropped others, and the chain check graded
  the gap BROKEN. It now reads through the new
  `IAuditStore.getEntriesInChainOrder`, ordered by sequence and served by the
  existing (conversation, sequence) indexes on MongoDB and PostgreSQL. The
  erasure sweep's per-user paging (`getEntriesByUserId`) gets a unique
  tie-breaker, with a new MongoDB index (userId, timestamp desc, _id desc), so
  no row can fall between two pages. Tests run on real MongoDB and PostgreSQL.
  The chain-order test fails without the fix; the per-user test passes either
  way, because both databases happened to return ties in a stable order in the
  test. After review: the MongoDB chain-order read breaks ties by `_id` as
  PostgreSQL does by `id`, so rows without a sequence page once each;
  `RestAuditStoreTest` now fails if verification reads `getEntries` again; and
  both final flushes at shutdown run guarded, so a throw no longer skips the
  dead-letter drain (not pinned by a test).
- **OpenAPI schema conversion is bounded in total.**
  `OpenApiArgumentSchemas` expanded a component again at every place it was
  referenced, with only a depth cap, so the size of a converted schema was not
  bounded by the size of the spec. One conversion now produces at
  most `MAX_NODES` (10,000). Past that, a node is untyped (accepts any value),
  which is how the converter already treats what it cannot read, so the tool
  still works and only its argument check is looser.
- **And bounded per spec, not only per schema.** The spec is converted
  once per parameter and per body of every operation, so the per-schema bound
  alone was multiplied by the number of operations. All
  conversions of one spec now share `MAX_SPEC_NODES` (100,000), which also keeps
  the stored httpcalls config small. Past it a schema is untyped (a parameter a
  string), and the import logs one WARN. After review the bound is hard:
  an object stops adding properties once the budget is spent (it used to store
  an empty node for every remaining one, so one wide component outgrew every
  cap) and then accepts the rest with any value; a node too deep to convert
  still costs one; and descriptions, property names and enum values share a
  per-spec text budget (`MAX_SPEC_TEXT_CHARS`, 2,000,000), since a component's
  text is copied wherever it is expanded.
- **Generated API tools get a valid function name.**
  `McpApiToolBuilder` named a tool after the spec's `operationId` verbatim.
  Providers refuse a function name outside `[A-Za-z0-9_-]` or over 64
  characters, for every request of the agent, so an id such as
  `repos/list-for-org` imported cleanly and failed at conversation time. Such
  characters now become `_`, an id over 64 characters is cut and ends in eight
  hex digits of its SHA-256, and the de-duplicating suffix never pushes a name
  past 64. The import's WARN lists each rename. Agents imported before this
  change keep their names; re-import the spec (or rename the tool in the
  httpcalls config) to fix one. A re-sync renames them, and a name-based
  approval gate (`requireApproval: ["pets.delete"]`) would then match nothing
  and let the renamed tool run ungated. `setup-api/sync` refuses a
  `requireApproval` pattern on the agent or an LLM task that named a removed
  tool and matches no remaining one, as it refuses quotas and exemptions.
  That check was written here first and reached `main` separately,
  in #1437, which also refuses a surviving name rebound to another endpoint;
  after the merge of `main` this branch carries #1437's version and none of
  its own. Endpoint gates (`http.delete:/pets/{id}`) keep matching and pass.
- **`…-Key` headers are credentials on the runtime path too.**
  Config reads and exports redacted any header named "…key" (and `Cookie`).
  The runtime request record stored in conversation memory did not, so a
  literal `Ocp-Apim-Subscription-Key`, `X-Functions-Key` or
  `DD-APPLICATION-KEY` value was kept in full and returned by
  `returnDetailed`. `RequestRedactor` now applies
  `ConfigSecretRedactor.isRuntimeCredentialHeaderName`: the export rule, with
  `Idempotency-Key` left visible. The detailed view applies the same rule to a
  stored `headers` map, which covers records written before this change.
- **An export keeps a vault pointer inside an absolute URL.**
  `SecretScrubber` handed absolute URLs to the runtime `UriRedactor` rule. That
  rule redacts any value containing `${vault:`, so
  `?api_key=${vault:prodKey}` and `https://svc:${vault:pw}@host` were exported
  as `${vault:REDACTED}`, losing the key name, while the relative form kept
  the pointer. The export now uses
  `UriRedactor.redactUriKeepingReferences`, which keeps a query value or
  userinfo password that is one whole reference and judges everything else as
  before. A live value beside a pointer is still redacted. The runtime rule is
  unchanged.
- **Transient cluster events are signed.**
  `JetStreamEventBus.publishTransient` published on core NATS without a
  signature, and the transient dispatcher passed only the body to `receive`.
  With `eddi.cluster.signing.required=true`, every other node therefore refused
  every `USER_EVENT`. With a key but `required=false`, each one counted as
  unsigned and logged the warning operators are told to wait out. Transient
  events are now signed. They are verified over their real subject and headers,
  with the signer's own window, since they are never replayed from a stream.
  That makes `docs/clustering.md`'s "every cluster event carries an Eddi-Sig
  header" true.
- **The same rule for groups and for an agent calling an agent.** A group
  decides where its members' answers go, because the moderator and every later
  speaker read the transcript, and nothing checked who assembled the group
  around a caller-token agent. Fix:
  - Groups carry the same store-owned mark. `AgentGroupStore` refuses a
    non-author's group whose member, moderator or nested group runs a
    caller-token configuration.
  - `MemberTurnExecutor.executeAgentTurn` and the member follow-up in
    `GroupLifecycleOps` run a member turn of a group whose current version no
    author saved with the caller's credentials withheld. The token and
    caller-supplied connection credentials are dropped; the user id is kept.
  - The withholding is a thread flag that
    `CallerIdentityContext.captureOrCurrent()` applies to every identity it
    hands out, the request's own included, and that `propagate` carries. A
    nested group, or a thread a turn starts, gets nothing either.
  - Strict about co-members. A group names its members by id, not version, so
    an author's group would otherwise vouch for an editor's member agent
    edited after the group was saved. The group's current version and every
    agent it seats must all be author-written: members, moderator, facilitator,
    nested groups' seats, and agents that joined the discussion at runtime. A
    member's HITL pause that the group resolves itself runs through
    `MemberTurnExecutor` and is withheld with the turn; a decision sent straight
    to the member's conversation is covered by the last entry below.
  - The same rule covers an agent calling an agent:
    `ConversationService.callerForTurn` withholds credentials from a turn
    started inside the pipeline of a chain no author assembled. So an
    editor's agent that calls an administrator's caller-token agent gets a
    turn whose `${caller:token}` call fails, not its token-derived answer.
  - After review: a group that can no longer be found withholds, because a
    discussion keeps running on the configuration it loaded. And a seat is
    judged by every deployed version as well as the current one, because the
    member that speaks is a deployed version.
  - A withheld turn also loses `CALLER_SUPPLIED` connection credentials and the
    token that tools calling EDDI back (creating a sub-agent, for example) carry
    over the loopback. That is intended: they are the chatting user's
    credentials. The identity now carries a `credentialsWithheld` marker, so the
    `${caller:token}` and connection refusals say the credentials were withheld
    and why, instead of blaming the calling system; the loopback filter logs it
    and no longer falls back to the live request's token for such a turn. Each
    discussion that runs withheld is logged once, and the startup check names
    every group whose member turns run withheld.
  - The group and nested-turn code is tested with mocked stores; it has not run
    against MongoDB or PostgreSQL.
- **MCP `create_agent` refused by the author rule** answers `FORBIDDEN` with
  EDDI's message. The loopback REST client turns a 403 into a plain
  `WebApplicationException`, which MCP tools reported as an internal failure.
- The startup warning for agents judges each agent's current version, and it
  does not list agents that call other agents, since nothing marks an agent as
  one that does. Their refusals name the cause.

### Scope

- **Prompt lineage.** `main`'s list, through every merge (entries below):
  [`operator-prompt-lineage.json`](../../ui/manager/src/lib/operator/operator-prompt-lineage.json).
- The Platform Operator's prompt was not changed. It can read the docs, and the
  release-time error names the property and the remedy.
- The opt-out, the startup check, the cascade 403 and the sync comparison were
  not mutation-checked.
- A conversation already running on an unmarked version keeps failing after
  the re-save unless the save is declared compatible.
- A token reached through a global variable (an MCP `apiKey` that expands to
  `${caller:token}`) passes the same release check: it is released only from
  an author-assembled chain.

## 🔀 chore(security): `main` merged into the caller-token branch; the schema budget also covers a closed object's synthesized keys (2026-12-08)

**Repo:** EDDI (`fix/caller-token-reference-policy`)

### What changed and why

The branch was cut from a `main` of 2026-11-30. `main` at `415bc2abd0` (72
commits later) is merged in; nothing was rebased.

- **Conflicts, both sides kept.** The chain policy stands beside `main`'s LLM
  provider policy and vault-reference guard in
  [`RestImportService`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java).
  [`WorkflowStore`](../../src/main/java/ai/labs/eddi/configs/workflows/mongo/WorkflowStore.java)
  runs `main`'s save validation, URI trimming and document-index refusal first
  and the chain policy last, so the policy judges the trimmed references.
  `ConversationService` starts a turn as `callerForTurn()` with `main`'s
  `TurnOrigin`. `JetStreamEventBus` verifies a transient event against the
  signer's own window and keeps `main`'s resync after a full nonce cache.
  `McpToolUtils` has `loopbackRefusal` beside `main`'s `clientErrorCode`.
- **Superseded by `main`.** The sync check for an approval gate that names a
  removed tool (#1437) and the prompt lineage: the branch carries `main`'s
  `ApiAgentSyncService`, its test and its lineage file unchanged.
- **Operator revision 95**, one above `main`'s 94. The branch changes no
  prompt, allow-list or gate, so the fingerprint is `main`'s and every line of
  the default is already in `main`'s lineage (which stays "through 94", as
  `main` itself left it after its own bumps without a prompt change). The
  generator was run and its output not committed: on this history it renders
  159 commits where `main`'s list was built from 185, adds no line and would
  drop 129.
- **Audit drain: the catch moved to the drain loop.** `main` (#1477) counts a
  queued entry redacted only after it was prepared, pins that a failing
  re-sign throws, and relies on that throw for a held dead letter: one that
  cannot be prepared stays held and is prepared again on the next flush. The
  branch caught the failure inside `rewriteForErasure`, because in the drain
  loop of `flush` the throw lost the batch in hand; merged as it was, that
  catch also ended the dead letters' wait (and the merge commit changed
  `main`'s test to match). Now only the drain catches
  ([`AuditLedgerService.pseudonymiseOnDrain`](../../src/main/java/ai/labs/eddi/engine/audit/AuditLedgerService.java)):
  there the entry lands redacted and unsealed and is counted as kept
  unverified. `rewriteForErasure` and `main`'s test are `main`'s again, and a
  held dead letter keeps waiting.
- **Schema budget through `main`'s new paths.** #1393 added three conversions
  to
  [`OpenApiArgumentSchemas`](../../src/main/java/ai/labs/eddi/engine/mcp/OpenApiArgumentSchemas.java):
  when a property is forbidden (its schema is `false`) the contract is closed,
  and every required key the object does not declare is declared under the
  `additionalProperties` schema, for one object and across an `allOf`. Merged
  as they were, each of those conversions would have started a budget of its
  own. They now draw on the caller's. Three things beside that:
  - a synthesized key costs its name and a node, like a declared property (an
    untyped one used to be free, 30,000 of them for 30,000 required names);
  - an `allOf` part's `additionalProperties` schema is converted once and placed
    under every required key another part leaves undeclared; each placement is
    now counted as what it serializes to (1,000 keys × a 51-node component
    made 51,000 nodes from one counted conversion);
  - an object cut short by the budget accepts the rest with any value, unless
    it forbids a property: then it stays closed, wherever that property stands.
    Closing is the direction in which the tool can only send less.

  Past the budget a synthesized key is left out of the closed contract and
  cannot be sent. That differs from the rest of the conversion, which loosens
  past the budget; here loosening would reopen a contract the spec closed.

### Checked, not changed

- `AgentStore.stampDynamicOrigin` (new on `main`) writes a version without
  going through `update`. It writes the stored configuration back with only
  the marker added, so the `callerTokenAuthor` mark of the version it replaces
  is carried, and no content changes that the chain policy would have to judge.
- No new route starts a member turn or captures the caller's identity: the
  call sites in the group engine are the ones the branch already covers.
- The operator end-to-end specs were read, not run. The real-upgrade spec runs
  on the stack without authorization, where the chain policy is inactive. The
  Keycloak spec activates the operator on a fresh datastore as a user holding
  `eddi-admin`, so every version it writes carries the mark. Both are expected
  to pass; CI decides.

### Tests

- `OpenApiArgumentSchemasTest`: four new tests for the three points above.
  Checked against the merged file without the budget on `main`'s conversions
  (51,001 nodes) and without the two charges (10,613, 51,001 and 30,000):
  the three bound tests fail on both.
- `CallerTokenChainEndToEndTest`: an editor's reference to the caller-token
  configuration written with padding or an extra query parameter is refused.
  It pins the order in `WorkflowStore` (canonicalise, then judge): with the
  policy first, the `&x=1` form was let through.
- `AuditLedgerErasureRedactionTest`: a flush whose re-signing fails stores the
  whole batch (it throws with the drain calling the strict form), and the
  drain's count.
- The test classes of every class the merge touched on both sides: 211
  classes, about 3,800 tests. The ones that open a loopback socket
  (`OpenApiSpecFetcherTest` and two neighbours) fail here under a long temp
  directory and pass with a short one.

### Scope

- A required list longer than the node budget, on an `allOf` that closes,
  spends the budget on the keys' own nodes before any shared schema is placed,
  so none of the keys is declared. No real spec is near that.

## 🔀 chore(security): `main` merged into the caller-token branch twice more; operator revision 115 on `main`'s prompt lineage (2026-12-12)

**Repo:** EDDI (`fix/caller-token-reference-policy`)

### What changed and why

`main` at `1b143477c4` (36 commits after the merge of 2026-12-08) is merged
in, and then `main` at `630d7283d9` (one commit later, #1634); nothing was
rebased. No fix of the branch has reached `main` by another route since, so
nothing was dropped.

- **Conflicts of the first merge, both sides kept.**
  [`ConversationService`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java)
  starts a turn as `callerForTurn()` and passes `main`'s tool ceiling
  (`TurnToolCeiling`) to `deriveResolutionPrincipal`.
  [`LoopbackCallerAuthFilter`](../../src/main/java/ai/labs/eddi/engine/runtime/client/factory/LoopbackCallerAuthFilter.java)
  imports both `CallerTokenChainPolicy` and `main`'s `TurnOrigin`; the filter
  forwards `main`'s origin taint first and withholds the token as before.
  `MemberTurnExecutorTest` has the withheld-credentials test followed by
  `main`'s two taint tests. `docs/upgrading-from-6.5.md` has the caller-token
  section followed by `main`'s OAuth grant section.
- **Conflicts of the second merge.** Only
  [`operator-revision.json`](../../ui/manager/src/lib/operator/operator-revision.json)
  and the prompt lineage file, resolved as the next two points say. #1634
  changed the operator's prompt on `main` (revision 114); the branch takes it
  unchanged.
- **Operator revision 115**, one above `main`'s 114, with `main`'s
  fingerprint: the branch still changes no prompt, allow-list or gate (its one
  change under `ui/manager/src/lib/operator` is a comment). After the first
  merge it was 113, over `main`'s 112.
- **Prompt lineage: `main`'s list, with the number moved.**
  `prompt-lineage.test.ts` requires the list to cover the revision a bump
  leaves behind (114), and `main`'s
  [`operator-prompt-lineage.json`](../../ui/manager/src/lib/operator/operator-prompt-lineage.json)
  says "through 113". The generator was run on the merged history and its
  output compared with `main`'s list, not committed: it rendered 173 of 175
  commits and 2,745 lines, added no line that `main`'s list lacks, and would
  have dropped 734 that `main`'s list holds (`main`'s was built from 245
  rendered commits). Every line of the current default is therefore already
  on `main`'s list, and the branch carries that list with only
  `throughRevision` moved from 113 to 115. The first merge of this day had
  committed the generator's output instead, which left out lines `main`'s list
  holds. An operator whose stored instructions carry one of those wordings
  would have had it read as the administrator's own edit by the upgrade
  dialog; the second merge takes `main`'s list back. The merge commit taken
  alone fails `prompt-lineage.test.ts` (113 is below 114); the commit after it
  moves the number.

### Checked, not changed

- For every file both sides changed (22), the lines the branch adds and
  removes are the same before and after the merge, and so are `main`'s. The
  one exception is the revision number.
- `main` added no call site that captures or binds a caller's identity
  (`captureOrCurrent`, `capture`, `withIdentity`, `new CallerIdentity`) and no
  new route into a member turn: the counts per file are those of the merge
  base. `ConversationStepRunner` still starts its turn as `callerForTurn()`
  after `main`'s tool-ceiling changes.
- The organization packages (#1527 to #1540) put `@OrgBound` on the REST
  store facades, and the policy reads a workflow's configurations through
  them (`IResourceClientLibrary`). This release runs in single mode only
  (`eddi.org.mode=multi` is refused at startup), and there the interceptor
  binds the default org without looking at a request. So the startup check,
  which runs on a thread of its own with no request, and the policy's reads
  inside a turn work as before; the stores below the facades do not ask for
  an org yet. With a resolver that needs a request, the startup thread would
  be refused. The policy counts a configuration it cannot read as a
  caller-token reference, so the startup warning would then name too many
  agents, not too few; the check needs a binding of its own by then.
- `main` now checks an upgrade's or sync's agent settings before the first
  write (`UpgradeExecutor`). The chain policy's refusal stays where it was, in
  `WorkflowStore` and `AgentStore` at the write. Unchanged by these merges.

### Tests

After the first merge: compiled (`test-compile`) on the merged tree, and run
on it the test classes of the files with a conflict, of the files both sides
changed and of the branch's own changes, the three operator Vitest files
(`operator-revision`, `prompt-lineage`, `reconstruct-endpoint`) and the
repository guards for docs and imports. After the second: a clean build with
the chain-policy, store, cascade, caller-identity and HITL resume test classes
(see the next entry), `operator-revision.test.ts` and `prompt-lineage.test.ts`,
and the guards for docs and imports. Not run: the full suite, the UI
end-to-end specs and anything that needs a database or a running instance; CI
decides those.

## 🔒 fix(security): a cascade never vouches for a caller-token chain; a decision sent to a withheld group member carries no credentials (2026-12-12)

**Repo:** EDDI (`fix/caller-token-reference-policy`)

### What changed and why

Follow-ups from a second review of the branch. None of this was released: the
mark and the withholding exist only on this branch.

- **A write that only re-points references keeps the mark it replaces.** The
  stores stamped every new workflow and agent version with the writer's mark.
  The agent cascade (`POST /agentstore/agents/{id}/cascade`, MCP
  `apply_agent_changes`) writes both through the REST facades as the caller,
  so an author who cascaded a pointer change wrote versions marked `true`
  whatever the versions before them carried, without having looked at what
  the chain runs. Now a version the cascade writes carries the mark of the
  version it replaces and never a higher one:
  [`CallerTokenChainPolicy.workflowMark`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainPolicy.java)
  (new, used by
  [`WorkflowStore`](../../src/main/java/ai/labs/eddi/configs/workflows/mongo/WorkflowStore.java),
  which now reads the version it replaces) and `agentMark` answer the previous
  mark when the writer holds an author role (`true`, `false` or absent) and
  `false` otherwise, and `false` for a write under that origin that replaces
  nothing. Key rotation already worked this way. `WorkflowStore.update` reads
  the version it replaces on every update for this, as `AgentStore` already
  did.
  - **How a cascade is told.** `AgentCascadeService` binds
    `ChangeOrigin.CASCADE` around its writes, and its loopback requests carry
    that origin in the signed `X-EDDI-Change-Context` header, which the stores
    read through `ConfigChangeContext`. A client cannot claim the origin, and
    claiming it could only lower a mark. The other design, comparing the new
    version with the previous one and treating a pointer-only difference as a
    cascade, was rejected: after an administrator re-saves a workflow, the
    agent save that follows differs only in a pointer, and the documented
    remedy would no longer work.
  - **What vouches for a chain now.** A save of the workflow and of the agent
    themselves by an author: `PUT` the workflow, then the agent pointing at
    the new workflow version (a save without changes is enough), or save both
    in the Manager's editors. A cascade or `apply_agent_changes` never does.
    [`httpcalls.md`](../httpcalls.md#who-may-assemble-around-it),
    [`upgrading-from-6.5.md`](../upgrading-from-6.5.md) and the release-time
    refusal say so.
  - **An unmarked version stays unmarked** under an author's cascade, as under
    a key rotation, so "no mark" now means "saved before the upgrade, or
    re-pointed since by an author". The opt-out
    (`eddi.caller-identity.grandfather-pre-upgrade-versions`) therefore still
    accepts such a version; it still never covers a version anyone *saved*
    after the upgrade. [`configuration-reference.md`](../configuration-reference.md)
    says so.
- **A decision sent straight to a member's conversation of a withheld group
  carries no credentials.** The group resumes a member's pause on its own
  thread, which is withheld. A decision sent to the member's conversation
  itself arrives on a request thread that knows nothing of the group, and
  [`ConversationHitlService`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationHitlService.java)
  bound the deciding person's identity as it was. It now asks
  `ConversationService.resumeRunsWithheld`: when the paused step's `groupId`
  (a context value only the group engine can set) names a group whose member
  turns run withheld, both bindings (the turn's caller when the owner decides,
  the approver of the approved calls otherwise) lose the token and the
  caller-supplied connection credentials, and the resumed turn runs with the
  withheld flag, so whatever it dispatches does too. The decision itself is
  applied as usual and the user id is kept. A resume started from inside a
  chain no author assembled is treated like a turn started there
  (`forNestedTurn`). The group rule itself is unchanged. Agents that joined
  at runtime are judged while the discussion runs on the node that takes the
  decision; otherwise the group is judged by the seats it names. A group that
  cannot be judged withholds. [`hitl.md`](../hitl.md) has the sentence.
- **`PostgresAuditStore.getEntriesInChainOrder`: no `NULLS LAST`.** Checked,
  not changed. The column is `sequence BIGINT NOT NULL DEFAULT -1`, on a new
  table and on one that gets the column added, so there is no NULL to order;
  an unsequenced row holds -1 and sorts last under `DESC`, where MongoDB puts
  a document without the field. `NULLS LAST` would change nothing and would
  keep the sort from walking `idx_audit_conv_seq` backwards.
- **A comment said "half an hour"** where the release verdict cache expires
  after ten minutes (`CallerTokenChainPolicy.decide`).
- **[`workspaces.md`](../workspaces.md): reviewing existing grants.** Grants
  written before sharing writes were owner-checked are kept; the page now
  says to read the grant lists and revoke those whose `grantedBy` is neither
  the owner nor an administrator before switching enforcement on.

### Tests

- `CallerTokenChainEndToEndTest`, on the real stores, policy and resolver: an
  administrator's cascade over a pre-upgrade chain leaves both versions
  unmarked and the release refused, and a save of both afterwards releases;
  an administrator's cascade that moves a step of an editor's chain to a
  caller-token configuration leaves both versions `false` and the release
  refused; an administrator's cascade over an author's chain keeps `true` and
  releases; an editor's cascade writes `false`, and is refused for a chain
  with a caller-token call; a create under the cascade origin is marked
  `false`. With the policy not recognising a cascade (the code before this
  change), all three tests fail.
- `AgentCascadeServiceTest`: the workflow and the agent are written under the
  `CASCADE` origin, and it is unbound afterwards.
- `ConversationServiceResumeTest`: a decision on a member's conversation of a
  withheld group, by its owner and by another approver, binds no token for the
  turn, for an approved call or for what the turn dispatches, and runs with
  the withheld flag; a releasing group, a conversation of its own and a group
  that cannot be judged. With the decision's identity bound as it was captured
  (the code before this change), the test fails.
- Run against mocked and in-memory stores, not against a running instance.
  The change-context header's forwarding and verification have their own
  tests (`LoopbackChangeContextForwardingTest`, `ConfigChangeRequestFilterTest`).

## 🔒 fix(security): a group's credentials follow the version a discussion runs and the discussion a resume belongs to (2026-12-13)

**Repo:** EDDI (`fix/caller-token-reference-policy`)

### What changed and why

Follow-ups from the review of the pull request. None of this was released: the
mark and the withholding exist only on this branch.

- **A running discussion is judged by the group version it executes.** A leg
  of a discussion keeps executing the configuration it loaded when it started,
  but the release decision read only the group's current version, so the two
  could be different versions. `executeDiscussion` now records the
  configuration a leg runs on the discussion (`GroupConversation.governingConfig`,
  transient), and
  [`CallerTokenChainPolicy.discussionReleasesCallerTokens`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainPolicy.java)
  requires that configuration and its seats to be author-written **and** the
  current version and its seats, as before. A member turn without a recorded
  configuration runs withheld. A resume re-reads the current version and
  records that; a tie-break resolution records the configuration it read
  before its moderator turn. A follow-up, which runs outside a leg, is judged
  by the current version (`releasesCallerTokensOutsideLeg`).
- **A decision sent to a paused member's conversation is judged like that
  member's turn, or runs withheld.**
  [`ConversationService.resumeRunsWithheld`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java)
  took an empty runtime roster when the discussion was not running on the
  node. It now establishes the discussion first: the live one while a leg runs
  here (its recorded configuration and everyone who joined at runtime), else
  the stored one, and only when it lists the conversation as a member, belongs
  to the same group and no leg of it is running. Anything else withholds. The
  decision is also taken again where the identities are bound, on the thread
  that runs the resumed turn
  ([`ConversationHitlService.bindResumeIdentities`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationHitlService.java)),
  and can only add withholding to what was decided when the resume was queued.
- **One list of seats for saving and for releasing.** The save-time walk did
  not look at a group's facilitator, and the release-time walk counted a
  facilitator that is switched off. Both now use
  `CallerTokenChainPolicy.seatedAgentIds`: moderator, the facilitator when it
  is enabled, and the agent members.
- **The startup warning names what blocks a group.** Deploying a re-saved
  agent does not undeploy the version deployed before it, and that version
  keeps a group withheld. `groupWithholdingBlockers` returns the group or
  agent version that is not author-written, and
  [`CallerTokenChainStartupCheck`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainStartupCheck.java)
  prints it per group. The sweep's thread is started through `OrgPropagation`,
  as the organisation hand-off guard requires.
- **Smaller fixes.** `LoopbackCallerAuthFilter` checks the withholding before
  it reads a bound identity's token. The detailed conversation view replaces
  the value of a credential-named header in a stored request whatever its
  length (a vault reference is kept; other keys are masked as before). An MCP
  tool name derived from an `operationId` gets a leading `_` when it would
  start with neither a letter nor an underscore, inside the 64-character
  bound.
- **Docs.** [httpcalls.md](../httpcalls.md#restoring-credentials-to-a-group)
  describes how to restore a group's credentials (find the blocking
  deployments, what happens to their conversations and schedules, verify with
  a new discussion) and that the grandfathering switch goes by the stored
  mark, not by the save date;
  [upgrading-from-6.5.md](../upgrading-from-6.5.md) and `application.properties`
  say the same. [hitl.md](../hitl.md#who-may-decide) names the member's
  resume whose discussion cannot be established.
  [workspaces.md](../workspaces.md) no longer tells an operator
  to revoke every grant made by someone other than the owner or an
  administrator: a user who held an explicit `OWN` grant could share.

### Design decisions

- The executed configuration is judged **in addition to** the current one, not
  instead of it. The new rule therefore never releases where the old one
  withheld, and a group deleted mid-run still releases nothing.
- The recorded configuration is the object the group store returned, so its
  mark is the store's. It is not persisted: every leg entry reads the current
  version and records it again.
- The withholding of a resume is decided per turn, like a member turn's
  (`MemberTurnExecutor`): at the start of the turn, on its thread. A change
  saved while a turn is running applies from the next turn.

### Tests

- `CallerTokenGroupRouteTest`: a leg's version without a mark or with `false`
  withholds although the current version releases, a seat only that version
  names is judged, no recorded configuration withholds, the current version
  and a deleted group still count; the moderator's mark alone changes the
  decision; an enabled facilitator is a seat at save and at release, a
  disabled one at neither; the blockers name the deployed version.
- `GroupConversationServiceLiveDiscussionTest`: `executeDiscussion` records
  the configuration, and a member turn is judged with it.
- `ConversationServiceResumeTest`: a member's resume is withheld when its step
  names no discussion, the discussion is not stored, is another group's, does
  not list the conversation, runs on another node or cannot be read; it is
  judged by the live discussion and its recorded configuration while a leg
  runs here; a group that stops releasing after the resume was queued
  withholds the resumed turn.
- `CallerTokenChainStartupCheckTest`, `LoopbackCallerAuthFilterTest`,
  `ConversationMemoryUtilitiesTest`, `McpApiToolBuilderHelpersTest`: the cases
  above. `ResourceSharingServiceTest` adds a case with a real guard and
  enforcement off, and `JetStreamEventBusHardeningTest` delivers its transient
  event through the dispatcher the bus creates.
- `AgentSyncIT` appended a step to a workflow by splicing text before the
  closing bracket of the body, which assumed `workflowSteps` is the last
  property. With `callerTokenAuthor` after it the splice changed nothing and
  the sync correctly promoted nothing. The helper now edits the parsed
  document and fails when an edit changes nothing.
